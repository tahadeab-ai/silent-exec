//! Ignored hosted-only real local Chat qualification. No production entry,
//! renderer route, external inference, or user data.
use super::*;
use super::owned_auth::AuthMaterial;
use super::owned_stage::VerifiedStage;
use super::super as adapter;
use adapter::{ChatStore, TemporaryChats, History, Role, create_session, save, load, reserve,
    cancel_request, StreamControl, StreamResult, Ticket, TransferSlot, Outcome, StopResult, Route, Failure,
    Value, transport, watch};
use tokio::time::Instant as AsyncInstant;
type ChatResult<T> = std::result::Result<T,String>;

// Fixed 3 GiB, single-process job inherited from reviewed native owner.
// More CPU time than the 30-second self fixture: max 900 CPU seconds,
// independent per-turn 120s wall bounds and final outer job wall limit.
const REAL_CPU_100NS: i64 = 900 * 10_000_000;
const REAL_DEADLINE: Duration = Duration::from_secs(120);

pub(in crate::local_chat::live) struct OwnedEndpoint {
    process: Option<OwnedFixture>,
    stage: Option<VerifiedStage>,
    auth: Option<AuthMaterial>,
    launch_attempted: bool,
    cleanup_complete: bool,
}
fn append_path(command: &mut OsString, path: &Path) -> Result<()> {
    // Paths are owned and absolute, never user model arguments. Windows
    // quoted filename tokens cannot contain quotes or embedded NUL.
    let units=wide(path.as_os_str())?;
    require(path.is_absolute() && !units.contains(&(b'"' as u16)) && !path.as_os_str().encode_wide().last().is_some_and(|c|c==b'\\' as u16),
        "Native fixed argument path invalid")?;
    command.push("\"");
    command.push(path.as_os_str());
    command.push("\"");
    Ok(())
}
impl OwnedEndpoint {
    fn open(stage: VerifiedStage) -> Result<Self> {
        stage.verify()?;
        let auth=AuthMaterial::new_fixture()?;
        require(auth.root_path().parent().and_then(|p|p.canonicalize().ok()) == Some(stage.root().canonicalize().map_err(|_|"Native owned root canonicalization failed")?),
            "Native auth root outside exact stage")?;
        let mut result=Self {process:None,stage:Some(stage),auth:Some(auth),launch_attempted:false,cleanup_complete:false};
        let stage=result.stage.as_ref().ok_or("Native stage unavailable")?;
        let auth=result.auth.as_ref().ok_or("Native auth unavailable")?;
        let probe=TcpListener::bind((Ipv4Addr::LOCALHOST,0)).map_err(|_|"Native loopback allocation failed")?;
        let port=probe.local_addr().map_err(|_|"Native loopback allocation failed")?.port();
        // No listener reuse: release parent reservation, then creation gate
        // demands empty port and exact post-bind ownership. Collision fails.
        drop(probe);
        let (path,held,id)=stage.image()?;
        let mut command=OsString::new();
        append_path(&mut command,path)?;
        command.push(" --model "); append_path(&mut command,stage.model())?;
        command.push(format!(" --alias {} --host 127.0.0.1 --port {port} --api-key-file ",auth.alias()));
        append_path(&mut command,auth.key_path()?)?;
        command.push(" --threads 2 --ctx-size 4096 --parallel 1 --n-gpu-layers 0 --batch-size 256 --ubatch-size 128 --reasoning off --no-agent --no-webui --no-webui-mcp-proxy --no-slots --no-context-shift --cache-ram 0 --no-cache-prompt --log-disable");
        let image_held=held.try_clone().map_err(|_|"Native held server clone failed")?;
        let image=path.to_path_buf();
        let cwd=stage.runtime().to_path_buf();
        stage.verify()?; auth.verify()?;
        result.launch_attempted=true;
        result.process=Some(OwnedFixture::create_fixed(port,image,image_held,id,cwd,command,None,REAL_CPU_100NS)?);
        Ok(result)
    }
    pub(in crate::local_chat::live) fn alias(&self) -> &str {
        // Constructor establishes this invariant before any call.
        self.auth.as_ref().map(AuthMaterial::alias).unwrap_or("")
    }
    pub(in crate::local_chat::live) fn header_path(&self) -> Result<&Path> {
        self.auth.as_ref().ok_or("Native auth unavailable")?.header_path()
    }
    pub(in crate::local_chat::live) fn check(&self, alias: &str) -> Result<u16> {
        require(alias==self.alias() && adapter::valid_alias(alias) && !self.cleanup_complete,
            "Native owned model identity mismatch")?;
        self.stage.as_ref().ok_or("Native stage unavailable")?.verify()?;
        self.auth.as_ref().ok_or("Native auth unavailable")?.verify()?;
        let process=self.process.as_ref().ok_or("Native owned process unavailable")?;
        require(process.listener_ready(false)?,"Native exact listener unavailable")?;
        Ok(process.port)
    }
    fn wait_listener(&self, deadline: Instant) -> Result<()> {
        let process=self.process.as_ref().ok_or("Native owned process unavailable")?;
        loop {
            require(Instant::now()<deadline,"Native listener readiness deadline")?;
            if process.listener_ready(true)? {
                require(Instant::now()<deadline,"Native listener readiness deadline")?;
                return Ok(());
            }
            thread::sleep(Duration::from_millis(100).min(deadline.saturating_duration_since(Instant::now())));
        }
    }
    fn close(&mut self, transport_reaped: bool) -> Result<()> {
        require(transport_reaped,"Native transport cleanup unverified")?;
        self.process.as_mut().ok_or("Native process missing")?.reap()?;
        self.auth.as_mut().ok_or("Native auth missing")?.close()?;
        self.cleanup_complete=true;
        Ok(())
    }
}
impl Drop for OwnedEndpoint {
    fn drop(&mut self) {
        if self.cleanup_complete || !self.launch_attempted { return; }
        // Exact owned Job fallback only. Do not destroy auth files or drop
        // stage handles if launch/transport/process cleanup was uncertain.
        if let Some(process)=self.process.as_mut() { let _=process.reap(); }
        if let Some(auth)=self.auth.take() { std::mem::forget(auth); }
        if let Some(stage)=self.stage.take() { std::mem::forget(stage); }
    }
}
fn chat_error(value: Result<()>) -> ChatResult<()> { value.map_err(str::to_owned) }
fn check_transport(report: transport::Report, deadline: AsyncInstant) -> ChatResult<()> {
    if report.pid.is_none() || !report.reaped {
        return Err("Native owned transport cleanup/creation unverified".into());
    }
    adapter::verified_report(report,deadline)
}
async fn probe(endpoint: &OwnedEndpoint, slot: &mut TransferSlot, route: Route, deadline: AsyncInstant)
    -> ChatResult<adapter::ProbeState> {
    let port=endpoint.check(endpoint.alias())?;
    let (_cancel,mut rx)=watch::channel(false);
    let mut bytes=Vec::new();
    let cap=if route==Route::FixtureLlamaModels { 64*1024 } else { 1024 };
    let report=transport::transfer_owned_llama(slot,route,None,deadline,&mut rx,
        |chunk| {
            if bytes.len().saturating_add(chunk.len())>cap { return Err(Failure::ResponseLimit); }
            bytes.extend_from_slice(chunk);
            Ok(())
        },endpoint).await;
    if endpoint.check(endpoint.alias())?!=port { return Err("Native probe ownership changed".into()); }
    adapter::classify_probe(route,&report,&bytes,endpoint.alias(),deadline)
}
fn readiness(endpoint: &OwnedEndpoint, store: &ChatStore) -> ChatResult<()> {
    let start=Instant::now();
    endpoint.wait_listener(start+REAL_DEADLINE)?;
    let mut slot=store.1.slot.lock().map_err(|_|"Native transport state unavailable")?;
    let deadline=AsyncInstant::now()+REAL_DEADLINE.saturating_sub(start.elapsed());
    // Retry only exact b13368 loading JSON *and* complete successful
    // owned transport on HTTP503, never a generic server/network error.
    loop {
        adapter::check_deadline(deadline)?;
        match tauri::async_runtime::block_on(probe(endpoint,&mut slot,Route::OwnedLlamaHealth,deadline))? {
            adapter::ProbeState::Warming => {
                thread::sleep(Duration::from_millis(200).min(deadline.saturating_duration_since(AsyncInstant::now())));
            }
            adapter::ProbeState::Healthy => break,
            _ => return Err("Native health classification invalid".into()),
        }
    }
    for route in [Route::OwnedLlamaMissingAuth,Route::OwnedLlamaWrongAuth] {
        if tauri::async_runtime::block_on(probe(endpoint,&mut slot,route,deadline))? != adapter::ProbeState::AuthRejected {
            return Err("Native exact authentication denial missing".into());
        }
    }
    if tauri::async_runtime::block_on(probe(endpoint,&mut slot,Route::FixtureLlamaModels,deadline))? != adapter::ProbeState::ModelReady {
        return Err("Native exact model readiness missing".into());
    }
    adapter::check_deadline(deadline)?;
    println!("SILENTEXEC_NATIVE_REAL_AUTH_AND_MODEL_READY_PASS");
    Ok(())
}
async fn generate_owned<F>(slot: &mut TransferSlot, endpoint: &OwnedEndpoint, payload: Value,
    model: &str, rx: &mut watch::Receiver<bool>, deadline: AsyncInstant, mut preview: F) -> ChatResult<String>
where F: FnMut(String)->std::result::Result<(),Failure> {
    adapter::check_deadline(deadline)?;
    let port=endpoint.check(model)?;
    let mut models=Vec::new();
    check_transport(transport::transfer_owned_llama(slot,Route::FixtureLlamaModels,None,deadline,rx,
        |chunk| { models.extend_from_slice(chunk); Ok(()) },endpoint).await,deadline)?;
    adapter::exact_models(&models,model)?;
    if endpoint.check(model)?!=port { return Err("Native model ownership changed".into()); }
    let body=adapter::llama_body(payload,model)?;
    let mut parser=adapter::SseAccumulator::new(model)?;
    let report=transport::transfer_owned_llama(slot,Route::FixtureLlamaChat,Some(&body),deadline,rx,
        |chunk| {
            let delta=parser.push(chunk).map_err(|_|Failure::Parser)?;
            if !delta.is_empty() { preview(delta)?; }
            Ok(())
        },endpoint).await;
    // Every actual request, including interrupted generations, checks
    // exact process/listener after the supervised curl transfer returns.
    if endpoint.check(model)?!=port { return Err("Native model ownership changed".into()); }
    check_transport(report,deadline)?;
    let answer=parser.finish()?;
    adapter::check_deadline(deadline)?;
    Ok(answer)
}
fn run_owned<F>(temp: &mut TemporaryChats,path: &Path,ctl: &StreamControl,ticket: Ticket,
    endpoint: &OwnedEndpoint,preview: F) -> ChatResult<StreamResult>
where F: FnMut(String)->std::result::Result<(),Failure> {
    adapter::run_with_generator(temp,path,ctl,ticket,||endpoint.check(endpoint.alias()).map(|_|()).map_err(str::to_owned),
        AsyncInstant::now()+REAL_DEADLINE, |slot,payload,model,rx,deadline|
        tauri::async_runtime::block_on(generate_owned(slot,endpoint,payload,model,rx,deadline,preview)))
}
fn normalized_answer(content: &str) -> Option<String> {
    // Frozen comparator acceptance: one word, optional terminal punctuation,
    // Arabic diacritics ignored, no arbitrary words or contradiction.
    if content.is_empty() || content.chars().count()>128 { return None; }
    let value=content.trim().to_lowercase();
    let value:String=value.chars().filter(|c| !matches!(*c,'\u{064b}'..='\u{065f}'|'\u{0670}')).collect();
    let value=value.trim_end_matches(|c|matches!(c,'.'|'!'|'؟')).trim();
    if value.is_empty() || !value.chars().all(char::is_alphabetic) { return None; }
    Some(value.to_owned())
}
fn semantic_answer(content: &str, arabic: bool) -> bool {
    normalized_answer(content).is_some_and(|value| if arabic {
        matches!(value.as_str(),"أحمر"|"احمر"|"الأحمر"|"الاحمر")
    } else { value=="green" })
}
fn turn(store: &ChatStore, path: &Path, id:u64, input:&str, arabic:bool, endpoint:&OwnedEndpoint,
    expected_turns:usize, label:&str) -> ChatResult<()> {
    let mut temp=store.0.lock().map_err(|_|"Native Chat store lock unavailable")?;
    let ctl=&store.1;
    let ticket=reserve(&mut temp,path,ctl,id,input.into(),endpoint.alias().into(),None)?;
    let mut preview=String::new();
    let result=run_owned(&mut temp,path,ctl,ticket,endpoint,|delta| {
        preview.push_str(&delta);
        Ok(())
    }).map_err(|_| {
        println!("SILENTEXEC_NATIVE_REAL_TURN_FAIL {label} stream");
        "Native Chat stream request failed".to_owned()
    })?;
    let history=load(path)?;
    let session=history.sessions.iter().find(|s|s.id==id).ok_or("Native Chat session missing")?;
    let answer=session.messages.last().ok_or("Native Chat assistant turn missing")?;
    chat_error(require(result.receipt.outcome==Outcome::Committed && result.session.id==id &&
        session.messages.len()==expected_turns && result.session.messages.len()==expected_turns &&
        answer.role==Role::Assistant && session.messages[expected_turns-2].role==Role::User &&
        session.messages[expected_turns-2].content==input && !preview.is_empty() && preview==answer.content &&
        session.last_omitted_pairs==0, "Native real preview/history assertion failed")).map_err(|_| {
        println!("SILENTEXEC_NATIVE_REAL_TURN_FAIL {label} history");
        "Native Chat history failed".to_owned()
    })?;
    if normalized_answer(&answer.content).is_none() {
        println!("SILENTEXEC_NATIVE_REAL_TURN_FAIL {label} format");
        return Err("Native Chat response format failed".into());
    }
    if !semantic_answer(&answer.content,arabic) {
        println!("SILENTEXEC_NATIVE_REAL_TURN_FAIL {label} semantic");
        return Err("Native Chat semantic response failed".into());
    }
    println!("SILENTEXEC_NATIVE_REAL_TURN_PASS {label}");
    Ok(())
}
fn ensure_reaped(store:&ChatStore) -> bool {
    let Ok(mut slot)=store.1.slot.lock() else { return false; };
    let deadline=Instant::now()+Duration::from_secs(10);
    loop {
        if slot.observe_retained_exit() { return true; }
        if Instant::now()>=deadline { return false; }
        thread::sleep(Duration::from_millis(25));
    }
}
const EN1:&str="My box is green. What color is my box? Answer with one word.";
const AR1:&str="صندوقي أحمر. ما لون صندوقي؟ أجب بكلمة واحدة.";
const EN2:&str="What color did I tell you about earlier? Answer with one word.";
const AR2:&str="ما اللون الذي أخبرتك به سابقًا؟ أجب بكلمة واحدة.";
fn lifecycle(store:&mut ChatStore,endpoint:&OwnedEndpoint,path:&Path) -> ChatResult<()> {
    readiness(endpoint,store)?;
    let mut history=History::default();
    let en=create_session(&mut history)?.id;
    let ar=create_session(&mut history)?.id;
    save(path,&history)?;
    turn(store,path,en,EN1,false,endpoint,2,"EN1")?;
    turn(store,path,ar,AR1,true,endpoint,2,"AR1")?;
    chat_error(require(ensure_reaped(store),"Native initial transport cleanup unverified"))?;
    // Drop the complete old ChatStore and reconstruct; follow-ups use
    // only the actual durable history file, never test prompt/session cache.
    *store=ChatStore::default();
    turn(store,path,en,EN2,false,endpoint,4,"EN2")?;
    turn(store,path,ar,AR2,true,endpoint,4,"AR2")?;
    let reopened=load(path)?;
    chat_error(require(reopened.sessions.len()==2 &&
        [en,ar].iter().all(|id|reopened.sessions.iter().any(|s|s.id==*id && s.messages.len()==4)) &&
        reopened.sessions.iter().find(|s|s.id==en).is_some_and(|s|s.messages[0].content==EN1 && s.messages[2].content==EN2 && semantic_answer(&s.messages[1].content,false)) &&
        reopened.sessions.iter().find(|s|s.id==ar).is_some_and(|s|s.messages[0].content==AR1 && s.messages[2].content==AR2 && semantic_answer(&s.messages[1].content,true)),
        "Native reopened bilingual session isolation failed"))?;
    println!("SILENTEXEC_NATIVE_REAL_HISTORY_REOPEN_PASS");
    let before=fs::read(path).map_err(|_|"Native history snapshot unavailable")?;
    let mut temp=store.0.lock().map_err(|_|"Native Chat store lock unavailable")?;
    let ctl=&store.1;
    let ticket=reserve(&mut temp,path,ctl,en,"Write a long list of words beginning with the word green.".into(),endpoint.alias().into(),None)?;
    let mut preview=false;
    let mut accepted=false;
    let out=run_owned(&mut temp,path,ctl,ticket,endpoint,|delta| {
        if !delta.is_empty() && !preview {
            preview=true;
            accepted=matches!(cancel_request(ctl,ticket),Ok(StopResult::Accepted));
        }
        Ok(())
    });
    chat_error(require(out.err().as_deref()==Some("Fixture llama transfer failed: Cancelled.") && preview && accepted &&
        ctl.registry.last_receipt(ticket)?.is_some_and(|r|r.outcome==Outcome::Cancelled) &&
        fs::read(path).map_err(|_|"Native history snapshot unavailable")?==before,
        "Native real Stop/noncommit assertion failed"))?;
    println!("SILENTEXEC_NATIVE_REAL_STOP_NONCOMMIT_PASS");
    Ok(())
}
#[test]
#[ignore = "Dedicated hosted exact artifact owner qualification only"]
fn native_real_qwen35_owned_bilingual_chat() {
    // Raw content, prompts, paths and key never appear in failure reporting.
    let stage=VerifiedStage::from_hosted_holder().unwrap_or_else(|_|panic!("Native staged capability rejected"));
    let history=stage.root().join("native-chat-history.json");
    assert!(!history.exists() && !history.is_symlink(),"Native history path already exists");
    println!("SILENTEXEC_NATIVE_REAL_STAGED_HASH_AND_ID_PASS");
    let mut endpoint=OwnedEndpoint::open(stage).unwrap_or_else(|_|panic!("Native owned server launch rejected"));
    let mut store=ChatStore::default();
    let outcome=lifecycle(&mut store,&endpoint,&history);
    let cleanup=endpoint.close(ensure_reaped(&store));
    assert!(cleanup.is_ok(),"Native real runtime cleanup unverified");
    println!("SILENTEXEC_NATIVE_REAL_OWNED_RUNTIME_REAP_PASS");
    assert!(outcome.is_ok(),"Native real Chat qualification failed before all milestones");
    println!("SILENTEXEC_NATIVE_REAL_BILINGUAL_CHAT_PASS");
}
