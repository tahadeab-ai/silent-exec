//! Test-only fixed OpenAI SSE transport for the exact owned synthetic child.
//! Reuses the actual Chat TransferSlot and bounded IO/reap primitives; no
//! product route, arbitrary port, URL, user header, or real model endpoint.
use super::*;
use super::super::llama_candidate::owned_win::OwnedWorkspaceFixture;

#[derive(Clone,Copy)]
pub(in crate::local_chat::live) enum WorkspaceRoute { Models, Chat }
impl WorkspaceRoute {
    fn path(self)->&'static str { match self {Self::Models=>"/v1/models",Self::Chat=>"/v1/chat/completions"} }
    fn media(self)->&'static str { match self {Self::Models=>"application/json",Self::Chat=>"text/event-stream"} }
    fn body(self)->bool { matches!(self,Self::Chat) }
    fn deadline(self,absolute:Instant)->Instant {
        if self.body() {absolute} else {absolute.min(Instant::now()+Duration::from_secs(10))}
    }
}
fn command(route:WorkspaceRoute,port:u16)->Result<AsyncCommand,Failure> {
    if port==0 {return Err(Failure::InvalidInput);}
    let (path,root)=system_curl()?;
    let parent=path.parent().ok_or(Failure::Spawn)?.to_owned();
    let mut command=Command::new(path); command.current_dir(parent);
    use std::os::windows::process::CommandExt;
    command.creation_flags(0x08000000);
    command.env_clear(); if let Some(root)=root {command.env("SystemRoot",root);}
    command.args(["-q","--noproxy","*","--proto","=http","--http1.1","--fail","--silent",
        "--no-buffer","--connect-timeout","5","--max-time","120","--max-filesize","1048576",
        "--write-out","%{stderr}%{http_code}|%{content_type}"]);
    if route.body(){command.args(["--header","Content-Type: application/json","--data-binary","@-"]);}
    command.arg(format!("http://127.0.0.1:{}{}",port,route.path()))
        .stdin(if route.body(){Stdio::piped()}else{Stdio::null()})
        .stdout(Stdio::piped()).stderr(Stdio::piped());
    let mut command=AsyncCommand::from(command); command.kill_on_drop(true); Ok(command)
}
async fn status<R:AsyncRead+Unpin>(mut reader:R,route:WorkspaceRoute)->Result<(),Failure>{
    let mut bytes=Vec::new();
    (&mut reader).take(129).read_to_end(&mut bytes).await.map_err(|_|Failure::Io)?;
    let actual=std::str::from_utf8(&bytes).map_err(|_|Failure::Http)?.to_ascii_lowercase();
    if actual!=format!("200|{}",route.media()) && actual!=format!("200|{}; charset=utf-8",route.media()) {
        return Err(Failure::Http);
    }
    Ok(())
}
pub(in crate::local_chat::live) async fn transfer<F>(
    slot:&mut TransferSlot, route:WorkspaceRoute, endpoint:&OwnedWorkspaceFixture,alias:&str,
    body:Option<&[u8]>,absolute:Instant,rx:&mut watch::Receiver<bool>,on_chunk:F
)->Report where F:FnMut(&[u8])->Result<(),Failure> {
    let early=|error|Report{pid:None,reaped:false,result:Err(error)};
    if slot.retained(){return early(Failure::Cleanup);}
    if *rx.borrow()||rx.has_changed().is_err(){return early(Failure::Cancelled);}
    let deadline=route.deadline(absolute);
    if Instant::now()>=deadline{return early(Failure::Deadline);}
    if body.is_some()!=route.body()||body.is_some_and(|x|x.is_empty()||x.len()>MAX_REQUEST){
        return early(Failure::InvalidInput);
    }
    let port=match endpoint.check(alias){Ok(port)=>port,Err(_)=>return early(Failure::InvalidInput)};
    let mut command=match command(route,port){Ok(cmd)=>cmd,Err(e)=>return early(e)};
    // Reprove exact Job/listener immediately before cancellation/deadline and
    // child creation; no arbitrary address or response-file fallback.
    if endpoint.check(alias)!=Ok(port){return early(Failure::InvalidInput);}
    if *rx.borrow()||rx.has_changed().is_err(){return early(Failure::Cancelled);}
    if Instant::now()>=deadline{return early(Failure::Deadline);}
    let mut child=match command.spawn(){Ok(child)=>child,Err(_)=>return early(Failure::Spawn)};
    let pid=child.id(); let stdin=child.stdin.take();let stdout=child.stdout.take();let stderr=child.stderr.take();
    let reader_cancel=rx.clone();
    let result=tokio::select! {
        biased;
        _=cancelled(rx)=>Err(Failure::Cancelled),
        _=sleep_until(deadline)=>Err(Failure::Deadline),
        result=async {
            let writer=async {match (stdin,body){(Some(stdin),Some(bytes))=>write_body(stdin,bytes).await,(None,None)=>Ok(()),_=>Err(Failure::Io)}};
            let reader=async {read_body(stdout.ok_or(Failure::Io)?,deadline,&reader_cancel,on_chunk).await};
            let status_reader=async {status(stderr.ok_or(Failure::Io)?,route).await};
            let (_,count,())=tokio::try_join!(writer,reader,status_reader)?;
            let status=child.wait().await.map_err(|_|Failure::Io)?;
            if !status.success(){return Err(Failure::Http);}
            Ok(count)
        }=>result,
    };
    let result=if result.is_ok()&&(*rx.borrow()||rx.has_changed().is_err()){Err(Failure::Cancelled)}
        else if result.is_ok()&&Instant::now()>=deadline{Err(Failure::Deadline)}
        else{result};
    let reaped=if result.is_ok(){true}else{reap_after_failure(&mut child,Instant::now()+CLEANUP_BUDGET).await};
    if !reaped {slot.unreaped=Some(child);}
    // Never infer server retirement from curl completion. Native owner
    // requires a separate exact Job exit/listener absence before receipt.
    let result=if !reaped {Err(Failure::Cleanup)}
        else if endpoint.check(alias)!=Ok(port){Err(Failure::InvalidInput)}
        else if result.is_ok()&&(*rx.borrow()||rx.has_changed().is_err()){Err(Failure::Cancelled)}
        else if result.is_ok()&&Instant::now()>=deadline{Err(Failure::Deadline)}
        else{result};
    Report{pid,reaped,result}
}
