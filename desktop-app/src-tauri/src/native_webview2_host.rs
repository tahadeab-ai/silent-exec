//! Qualification-only Windows host observer. Never merge this module into product main.
//! Fixed CPU/native identity reads, one local document, no renderer IPC or actions.

use crate::native_webview2_gate::{CallbackGate, Hold, Observation, FIXED_READ_ONLY_SCRIPT};
use std::{
    ffi::c_void,
    fs::{self, OpenOptions},
    io::{Read, Write},
    os::windows::{fs::{MetadataExt, OpenOptionsExt}, io::{AsRawHandle, FromRawHandle, OwnedHandle}},
    path::{Component, Path, PathBuf, Prefix},
    sync::{atomic::{AtomicBool, AtomicU8, Ordering}, mpsc::{sync_channel, Receiver, RecvTimeoutError}, Arc},
    thread,
    time::{Duration, Instant},
};
use tauri::{webview::{NewWindowResponse, PageLoadEvent, PlatformWebview},
    Manager, WebviewWindow, WebviewWindowBuilder, Wry};

const URL: &str = "http://tauri.localhost/";
const ROOT_NAME: &str = "silentexec-native-webview2-758d2457";
const RECEIPT_NAME: &str = "native-webview2-host-ready.txt";
const CONFIG: &str = r#"{"language":"en","mode":"dry_run","backend":"ollama","ollama_url":"http://127.0.0.1:11434","ollama_model":"fixture-chat:1b","safe_mode":true,"fast_router_enabled":true}"#;
const HISTORY: &str = r#"{"next_id":2,"sessions":[{"id":1,"title":"Fixture unrelated conversation","messages":[{"role":"user","content":"Fixture unrelated question"},{"role":"assistant","content":"Fixture unrelated answer 9201"}]},{"id":2,"title":"Fixture current conversation","messages":[{"role":"user","content":"Fixture selected question"},{"role":"assistant","content":"Fixture selected answer 3817"}]}]}"#;
const SUMMARIES: &str = r#"{"next_id":0,"records":[]}"#;
const NAV_NEW: u8 = 0;
const NAV_ALLOWED: u8 = 1;
const NAV_STARTED: u8 = 2;
const NAV_FINISHED: u8 = 3;
const NAV_REVOKED: u8 = 4;
const NAV_EPOCH: u64 = 1;
const CAP: usize = 32;

// Exact Win32 SDK ABI: BOOL=i32, DWORD=u32, HANDLE=pointer,
// JOBOBJECTINFOCLASS=32-bit enum, ULONG_PTR=usize.
// No extra dependency, no job handle duplication or process mutation.
#[repr(C)]
struct JobPidList { assigned: u32, count: u32, ids: [usize; CAP] }
#[link(name = "kernel32")]
extern "system" {
    fn QueryInformationJobObject(job: *mut c_void, class: i32, out: *mut c_void,
        bytes: u32, returned: *mut u32) -> i32;
    fn OpenProcess(access: u32, inherit: i32, pid: u32) -> *mut c_void;
    fn GetProcessId(process: *mut c_void) -> u32;
    fn WaitForSingleObject(handle: *mut c_void, milliseconds: u32) -> u32;
}
const JOB_BASIC_PID_LIST: i32 = 3;
const PROCESS_QUERY_LIMITED_INFORMATION: u32 = 0x1000;
const SYNCHRONIZE: u32 = 0x0010_0000;
const WAIT_TIMEOUT: u32 = 0x102;
const REPARSE_POINT: u32 = 0x400;
const FILE_FLAG_OPEN_REPARSE_POINT: u32 = 0x0020_0000;

type GateResult<T> = Result<T, Hold>;
fn require(ok: bool) -> GateResult<()> { if ok { Ok(()) } else { Err(Hold::Invalid) } }

fn path_dir(path: &Path) -> GateResult<()> {
    let mut parts = path.components();
    require(matches!(parts.next(), Some(Component::Prefix(p)) if matches!(p.kind(),Prefix::Disk(_))))?;
    require(matches!(parts.next(),Some(Component::RootDir)) && parts.all(|p| matches!(p,Component::Normal(_))))?;
    for ancestor in path.ancestors() {
        let m = fs::symlink_metadata(ancestor).map_err(|_| Hold::Invalid)?;
        require(m.is_dir() && m.file_attributes() & REPARSE_POINT == 0)?;
    }
    Ok(())
}
fn env_path(name: &str) -> GateResult<PathBuf> {
    std::env::var_os(name).map(PathBuf::from).ok_or(Hold::Invalid)
}
fn fixed_file(path: &Path, exact: &str) -> GateResult<()> {
    let metadata = fs::symlink_metadata(path).map_err(|_| Hold::Invalid)?;
    require(metadata.is_file() && metadata.file_attributes() & REPARSE_POINT == 0
        && metadata.len() == exact.len() as u64)?;
    let file=OpenOptions::new().read(true).share_mode(1)
        .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT).open(path).map_err(|_|Hold::Invalid)?;
    let mut data=Vec::new();
    file.take((exact.len()+1) as u64).read_to_end(&mut data).map_err(|_|Hold::Invalid)?;
    require(data==exact.as_bytes())
}

pub(crate) struct Setup {
    window: tauri::utils::config::WindowConfig,
    receipt: PathBuf,
    deadline: Instant,
}

// Called before normal app config/history initialization; fail closed if not
// the disposable, exact parent-seeded fixture. The native parent independently
// proves all roots, staged executable, file identities, and Job ownership.
pub(crate) fn prepare(ctx: &mut tauri::Context<Wry>) -> GateResult<Setup> {
    let cwd = std::env::current_dir().map_err(|_| Hold::Invalid)?;
    require(cwd.file_name().and_then(|x| x.to_str()) == Some("work"))?;
    let root = cwd.parent().ok_or(Hold::Invalid)?;
    require(root.file_name().and_then(|x| x.to_str()) == Some(ROOT_NAME))?;
    path_dir(root)?;
    for (name, leaf) in [("HOME","home"),("USERPROFILE","home"),("LOCALAPPDATA","local"),
        ("APPDATA","roaming"),("TEMP","temp"),("TMP","temp"),("WEBVIEW2_USER_DATA_FOLDER","wv")] {
        let expected = root.join(leaf);
        path_dir(&expected)?;
        require(env_path(name)? == expected)?;
    }
    path_dir(&cwd)?;
    let config = root.join("local").join("silent-exec");
    path_dir(&config)?;
    require(silent_exec_pc::AppConfig::default_config_dir() == config)?;
    fixed_file(&config.join("config.json"),CONFIG)?;
    fixed_file(&config.join("local-chat-history.json"),HISTORY)?;
    fixed_file(&config.join("agent-task-summaries.json"),SUMMARIES)?;
    let receipt = cwd.join(RECEIPT_NAME);
    require(matches!(fs::symlink_metadata(&receipt),Err(e) if e.kind()==std::io::ErrorKind::NotFound))?;
    for key in ["WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS","WEBVIEW2_BROWSER_EXECUTABLE_FOLDER",
        "WEBVIEW2_PIPE_FOR_SCRIPT_DEBUGGER","WEBVIEW2_RELEASE_CHANNEL_PREFERENCE","HTTP_PROXY","HTTPS_PROXY","ALL_PROXY"] {
        require(std::env::var_os(key).is_none())?;
    }
    let windows = &mut ctx.config_mut().app.windows;
    require(windows.len()==1 && windows[0].label=="main" && windows[0].create)?;
    let mut window=windows[0].clone();
    require(!window.use_https_scheme && window.data_directory.is_none())?;
    window.data_directory=Some(root.join("wv"));
    windows[0].create=false;
    Ok(Setup {window,receipt,deadline:Instant::now()+Duration::from_secs(20)})
}

fn nav_ok(state:&AtomicU8, deadline:Instant) -> GateResult<()> {
    if Instant::now()>=deadline { return Err(Hold::Deadline); }
    if state.load(Ordering::SeqCst)!=NAV_FINISHED { return Err(Hold::Stale); }
    Ok(())
}
fn transition(state:&AtomicU8,from:u8,to:u8) -> bool {
    if state.compare_exchange(from,to,Ordering::SeqCst,Ordering::SeqCst).is_ok(){true}
    else {state.store(NAV_REVOKED,Ordering::SeqCst);false}
}
fn revoke(state:&AtomicU8) {state.store(NAV_REVOKED,Ordering::SeqCst);}

fn own_job_contains(pid:u32) -> GateResult<()> {
    let mut list=JobPidList {assigned:0,count:0,ids:[0;CAP]};
    // NULL queries the immediate caller Job, including nested-job semantics.
    // The parent separately retains its exact Job handle and proves membership.
    let ok=unsafe {QueryInformationJobObject(std::ptr::null_mut(),JOB_BASIC_PID_LIST,
        (&mut list as *mut JobPidList).cast(),std::mem::size_of::<JobPidList>() as u32,std::ptr::null_mut())};
    require(ok!=0 && list.assigned==list.count && (2..=CAP as u32).contains(&list.count))?;
    let ids=&list.ids[..list.count as usize];
    require(ids.iter().enumerate().all(|(i,v)|*v>0 && *v<=u32::MAX as usize && !ids[..i].contains(v)))?;
    require(pid!=std::process::id() && ids.contains(&(std::process::id() as usize)) && ids.contains(&(pid as usize)))
}
#[derive(Clone)]
struct Browser {pid:u32, hwnd:usize, handle:Arc<OwnedHandle>}
impl Browser {
    fn open(pid:u32,hwnd:usize) -> GateResult<Self> {
        own_job_contains(pid)?;
        let raw=unsafe {OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION|SYNCHRONIZE,0,pid)};
        require(!raw.is_null())?;
        let handle=Arc::new(unsafe {OwnedHandle::from_raw_handle(raw)});
        let owner=Self{pid,hwnd,handle};owner.live()?;Ok(owner)
    }
    fn live(&self) -> GateResult<()> {
        own_job_contains(self.pid)?;
        let raw=self.handle.as_raw_handle();
        require(unsafe{GetProcessId(raw)}==self.pid && unsafe{WaitForSingleObject(raw,0)}==WAIT_TIMEOUT)
    }
}
struct Native {owner:Browser, focused:bool, width:u32,height:u32}
fn browser_pid(platform:&PlatformWebview) -> GateResult<u32> {
    let core=unsafe {platform.controller().CoreWebView2()}.map_err(|_|Hold::Invalid)?;
    let mut pid=0u32;
    unsafe {core.BrowserProcessId(&mut pid)}.map_err(|_|Hold::Invalid)?;
    require(pid!=0)?;Ok(pid)
}
fn snapshot(window:&WebviewWindow<Wry>,platform:&PlatformWebview,expected:Option<&Browser>,
    state:&AtomicU8,deadline:Instant) -> GateResult<Native> {
    nav_ok(state,deadline)?;
    require(window.label()=="main" && window.url().map_err(|_|Hold::Invalid)?.as_str()==URL &&
        window.is_visible().map_err(|_|Hold::Invalid)? && !window.is_minimized().map_err(|_|Hold::Invalid)?)?;
    let hwnd=window.hwnd().map_err(|_|Hold::Invalid)?.0 as usize;
    require(hwnd!=0)?;
    let size=window.inner_size().map_err(|_|Hold::Invalid)?;
    require((1..=16384).contains(&size.width)&&(1..=16384).contains(&size.height))?;
    let focused=window.is_focused().map_err(|_|Hold::Invalid)?;
    let pid=browser_pid(platform)?;
    let owner=match expected {
        Some(old)=>{require(old.pid==pid && old.hwnd==hwnd)?;old.clone()},
        None=>Browser::open(pid,hwnd)?,
    };
    owner.live()?;
    require(browser_pid(platform)?==owner.pid)?;
    nav_ok(state,deadline)?;
    Ok(Native{owner,focused,width:size.width,height:size.height})
}
fn recv<T>(rx:&Receiver<GateResult<T>>,deadline:Instant)->GateResult<T> {
    let left=deadline.checked_duration_since(Instant::now()).ok_or(Hold::Deadline)?;
    match rx.recv_timeout(left){Ok(v)=>v,Err(RecvTimeoutError::Timeout)=>Err(Hold::Deadline),
        Err(RecvTimeoutError::Disconnected)=>Err(Hold::Disconnected)}
}
fn final_snapshot(window:&WebviewWindow<Wry>,owner:&Browser,state:&Arc<AtomicU8>,deadline:Instant)->GateResult<Native> {
    let (tx,rx)=sync_channel(1); let win=window.clone();let expected=owner.clone();let s=state.clone();
    window.with_webview(move |p|{let _=tx.try_send(snapshot(&win,&p,Some(&expected),&s,deadline));})
        .map_err(|_|Hold::Invalid)?;
    recv(&rx,deadline)
}
fn publish(receipt:&Path,native:&Native,document_focused:bool,width:u16,height:u16)->GateResult<()> {
    // One-way private test receipt only; no renderer IPC or parent ack claim.
    // Parent keeps original Job/HWND authority and independently checks before
    // reporting success. The app remains alive, awaiting owned Job teardown.
    let text=format!("SILENTEXEC_NATIVE_WEBVIEW2_READY_V1 app={} browser={} hwnd={} epoch=1 native_focus={} document_focus={} width={} height={} native_width={} native_height={}\n",
        std::process::id(),native.owner.pid,native.owner.hwnd,u8::from(native.focused),u8::from(document_focused),
        width,height,native.width,native.height);
    require(text.len()<=512)?;
    let mut f=OpenOptions::new().write(true).create_new(true).share_mode(0)
        .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT).open(receipt).map_err(|_|Hold::Invalid)?;
    f.write_all(text.as_bytes()).map_err(|_|Hold::Invalid)?;
    f.sync_all().map_err(|_|Hold::Invalid)
}
fn coordinate(window:WebviewWindow<Wry>,state:Arc<AtomicU8>,setup_complete:Arc<AtomicBool>,receipt:PathBuf,deadline:Instant)->GateResult<Browser> {
    while state.load(Ordering::SeqCst)!=NAV_FINISHED || !setup_complete.load(Ordering::SeqCst) {
        if state.load(Ordering::SeqCst)==NAV_REVOKED{return Err(Hold::Stale);}
        if Instant::now()>=deadline{return Err(Hold::Deadline);}
        thread::sleep(Duration::from_millis(20));
    }
    let start=deadline.checked_sub(Duration::from_secs(20)).ok_or(Hold::Invalid)?;
    let mut gate=CallbackGate::new(NAV_EPOCH,start)?;
    let mut owner:Option<Browser>=None;
    loop {
        nav_ok(&state,deadline)?;
        let callback=gate.begin(NAV_EPOCH,Instant::now())?;
        let (tx,rx)=sync_channel(1);
        let win=window.clone();let expected=owner.clone();let s=state.clone();
        // Same UI turn: native owner and navigation reproof before fixed eval.
        // The native script execution remains asynchronous, not atomic.
        window.with_webview(move |platform|{
            let result=snapshot(&win,&platform,expected.as_ref(),&s,deadline).and_then(|native|{
                nav_ok(&s,deadline)?;
                win.eval_with_callback(FIXED_READ_ONLY_SCRIPT,callback).map_err(|_|Hold::Invalid)?;
                Ok(native)
            });
            let _=tx.try_send(result);
        }).map_err(|_|Hold::Invalid)?;
        let before=recv(&rx,deadline)?;
        owner=Some(before.owner.clone());
        let observed=loop {
            nav_ok(&state,deadline)?;
            if let Some(result)=gate.poll(NAV_EPOCH,Instant::now())?{break result;}
            thread::sleep(Duration::from_millis(20));
        };
        let after=final_snapshot(&window,&before.owner,&state,deadline)?;
        require(before.width==after.width && before.height==after.height)?;
        match observed {
            Observation::Pending=>{thread::sleep(Duration::from_millis(210));}
            Observation::Ready{document_focused,width,height}=>{
                nav_ok(&state,deadline)?;
                after.owner.live()?;
                gate.finish_ready(NAV_EPOCH,Instant::now())?;
                publish(&receipt,&after,document_focused,width,height)?;
                return Ok(after.owner);
            }
        }
    }
}

pub(crate) fn start(app:&mut tauri::App<Wry>,setup:Setup)->Result<Arc<AtomicBool>,Box<dyn std::error::Error>> {
    let state=Arc::new(AtomicU8::new(NAV_NEW));
    let setup_complete=Arc::new(AtomicBool::new(false));
    let ready=setup_complete.clone();
    let nav=state.clone();let popup=state.clone();let page=state.clone();
    let window=WebviewWindowBuilder::from_config(app,&setup.window)?
        .on_navigation(move |url|{
            if url.as_str()!=URL {revoke(&nav);return false;}
            transition(&nav,NAV_NEW,NAV_ALLOWED)
        })
        .on_new_window(move |_,_|{revoke(&popup);NewWindowResponse::Deny})
        .on_page_load(move |w,payload|{
            if w.label()!="main"||payload.url().as_str()!=URL{revoke(&page);return;}
            match payload.event() {
                PageLoadEvent::Started=>{transition(&page,NAV_ALLOWED,NAV_STARTED);}
                PageLoadEvent::Finished=>{transition(&page,NAV_STARTED,NAV_FINISHED);}
            }
        }).build()?;
    thread::Builder::new().name("native-webview2-qualification".into()).spawn(move ||{
        let result=coordinate(window.clone(),state.clone(),ready,setup.receipt,setup.deadline);
        if let Ok(owner)=result {
            // Retain native browser HANDLE while the external parent independently
            // verifies live ownership. No additional script or input is issued.
            let retire_deadline=Instant::now()+Duration::from_secs(20);
            while Instant::now()<retire_deadline {
                if state.load(Ordering::SeqCst)!=NAV_FINISHED || owner.live().is_err(){break;}
                thread::sleep(Duration::from_millis(20));
            }
        }
        revoke(&state);
        window.app_handle().exit(23);
    })?;
    Ok(setup_complete)
}
