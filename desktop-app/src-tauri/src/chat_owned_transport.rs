//! Owned bounded transport for local Chat only. No arbitrary external endpoints.
use std::{path::PathBuf, process::{Command, Stdio}, time::Duration};
use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt},
    process::{Child, Command as AsyncCommand},
    sync::watch,
    time::{sleep_until, timeout_at, Instant},
};

const MAX_REQUEST: usize = 16 * 1024;
const MAX_RESPONSE: usize = 1024 * 1024;
const CLEANUP_BUDGET: Duration = Duration::from_secs(5);

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Route {
    Tags, Show, Chat,
    #[cfg(test)]
    FixtureLlamaModels,
    #[cfg(test)]
    FixtureLlamaChat,
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    OwnedLlamaHealth,
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    OwnedLlamaMissingAuth,
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    OwnedLlamaWrongAuth,
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    FixtureLlamaHealthProbe,
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    FixtureLlamaAuthProbe,
}

impl Route {
    fn path(self) -> &'static str {
        match self {
            Self::Tags => "/api/tags", Self::Show => "/api/show", Self::Chat => "/api/chat",
            #[cfg(test)]
            Self::FixtureLlamaModels => "/v1/models",
            #[cfg(test)]
            Self::FixtureLlamaChat => "/v1/chat/completions",
            #[cfg(all(test, windows, target_arch = "x86_64"))]
            Self::OwnedLlamaHealth | Self::FixtureLlamaHealthProbe => "/health",
            #[cfg(all(test, windows, target_arch = "x86_64"))]
            Self::OwnedLlamaMissingAuth | Self::OwnedLlamaWrongAuth | Self::FixtureLlamaAuthProbe => "/v1/models",
        }
    }
    fn needs_body(self) -> bool {
        match self {
            Self::Tags => false,
            Self::Show | Self::Chat => true,
            #[cfg(test)]
            Self::FixtureLlamaModels => false,
            #[cfg(test)]
            Self::FixtureLlamaChat => true,
            #[cfg(all(test, windows, target_arch = "x86_64"))]
            Self::OwnedLlamaHealth | Self::OwnedLlamaMissingAuth | Self::OwnedLlamaWrongAuth | Self::FixtureLlamaHealthProbe | Self::FixtureLlamaAuthProbe => false,
        }
    }
    #[cfg(test)]
    fn fixture_media(self) -> Option<&'static str> {
        match self {
            Self::FixtureLlamaModels => Some("application/json"),
            Self::FixtureLlamaChat => Some("text/event-stream"),
            #[cfg(all(test, windows, target_arch = "x86_64"))]
            Self::OwnedLlamaHealth | Self::OwnedLlamaMissingAuth | Self::OwnedLlamaWrongAuth | Self::FixtureLlamaHealthProbe | Self::FixtureLlamaAuthProbe => Some("application/json"),
            _ => None,
        }
    }
    fn deadline(self, absolute: Instant) -> Instant {
        match self {
            Self::Tags | Self::Show => absolute.min(Instant::now() + Duration::from_secs(10)),
            Self::Chat => absolute,
            #[cfg(test)]
            Self::FixtureLlamaModels => absolute.min(Instant::now() + Duration::from_secs(10)),
            #[cfg(test)]
            Self::FixtureLlamaChat => absolute,
            #[cfg(all(test, windows, target_arch = "x86_64"))]
            Self::OwnedLlamaHealth | Self::OwnedLlamaMissingAuth | Self::OwnedLlamaWrongAuth | Self::FixtureLlamaHealthProbe | Self::FixtureLlamaAuthProbe => absolute.min(Instant::now()+Duration::from_secs(10)),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(super) enum Failure { Cancelled, Deadline, InvalidInput, Spawn, Io, Http, ResponseLimit, Parser, Cleanup }

// One fixture caller owns the slot for its entire operation/reconciliation
// lifetime. An unreaped child stays here; never start another transfer or
// finalize a cancelled ticket until actual process exit is observed.
#[derive(Default)]
pub(super) struct TransferSlot {
    unreaped: Option<Child>,
}

impl TransferSlot {
    pub(super) fn retained(&self) -> bool { self.unreaped.is_some() }
    // Explicit reconciliation, never automatic admission. A caller must also
    // reconcile/finish the matching request ticket before allowing a retry.
    pub(super) fn observe_retained_exit(&mut self) -> bool {
        if let Some(child) = self.unreaped.as_mut() {
            if !matches!(child.try_wait(), Ok(Some(_))) { return false; }
        }
        self.unreaped = None;
        true
    }
}

#[derive(Debug)]
pub(super) struct Report {
    // Some(pid) only after exact child creation. reaped means Child.wait/try_wait
    // returned an actual exit status; never infer remote model/server stop.
    pub(super) pid: Option<u32>,
    pub(super) reaped: bool,
    pub(super) result: Result<usize, Failure>,
    // Numeric envelope is published only after complete body, stderr and an
    // independent successful curl exit. Semantic readiness is decided later.
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    pub(super) http_status: Option<u16>,
}

async fn cancelled(rx: &mut watch::Receiver<bool>) {
    loop {
        if *rx.borrow() { return; }
        if rx.changed().await.is_err() { return; }
    }
}

// No production authenticated route. The only additional header type exists
// in tests and carries a synthetic, non-secret fixture marker.
enum RequestAuth<'a> {
    None(std::marker::PhantomData<&'a ()>),
    #[cfg(test)]
    Fixture(&'a FixtureHeader),
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    Owned(&'a super::llama_candidate::owned_win::OwnedEndpoint),
}
impl RequestAuth<'_> {
    fn none() -> Self { Self::None(std::marker::PhantomData) }
}
fn curl_command(route: Route, port: u16, body: bool, auth: RequestAuth<'_>) -> Result<AsyncCommand, Failure> {
    if port == 0 || body != route.needs_body() { return Err(Failure::InvalidInput); }
    #[cfg(test)]
    {
        let fixture_route = matches!(route, Route::FixtureLlamaModels | Route::FixtureLlamaChat);
        #[cfg(all(test, windows, target_arch = "x86_64"))]
        let owned_route = matches!(route, Route::OwnedLlamaHealth | Route::OwnedLlamaMissingAuth | Route::OwnedLlamaWrongAuth);
        #[cfg(all(test, windows, target_arch = "x86_64"))]
        let synthetic_probe = matches!(route, Route::FixtureLlamaHealthProbe | Route::FixtureLlamaAuthProbe);
        #[cfg(all(test, windows, target_arch = "x86_64"))]
        let admitted = match &auth {
            RequestAuth::Fixture(_) => fixture_route || synthetic_probe,
            RequestAuth::Owned(_) => fixture_route || owned_route,
            RequestAuth::None(_) => !fixture_route && !owned_route && !synthetic_probe,
        };
        #[cfg(not(all(windows, target_arch = "x86_64")))]
        let admitted = fixture_route == matches!(&auth, RequestAuth::Fixture(_));
        if !admitted { return Err(Failure::InvalidInput); }
    }
    #[cfg(not(test))]
    let RequestAuth::None(_) = auth;
    let (path, windows_root) = system_curl()?;
    let parent = path.parent().ok_or(Failure::Spawn)?.to_owned();
    let mut command = Command::new(path);
    command.current_dir(parent);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000); // CREATE_NO_WINDOW
    }
    command.env_clear();
    #[cfg(windows)]
    if let Some(root) = windows_root { command.env("SystemRoot", root); }
    // Fixed endpoint construction, no renderer URL, no proxy, no redirects,
    // credentials, ambient curl config, shell, PATH lookup or response files.
    command.args(["-q", "--noproxy", "*", "--proto", "=http", "--http1.1"]);
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    let allow_status = matches!(route, Route::OwnedLlamaHealth | Route::OwnedLlamaMissingAuth | Route::OwnedLlamaWrongAuth |
        Route::FixtureLlamaHealthProbe | Route::FixtureLlamaAuthProbe);
    #[cfg(not(all(test, windows, target_arch = "x86_64")))]
    let allow_status = false;
    if !allow_status { command.arg("--fail"); }
    command.args(["--silent", "--no-buffer", "--connect-timeout", "5", "--max-time", "120", "--max-filesize", "1048576",
        "--write-out"]);
    #[cfg(test)]
    let write_out = if route.fixture_media().is_some() {
        // A printable separator avoids platform-specific text-mode LF/CRLF
        // conversion in curl's stderr write-out. Exact envelope only.
        "%{stderr}%{http_code}|%{content_type}"
    } else { "%{stderr}%{http_code}" };
    #[cfg(not(test))]
    let write_out = "%{stderr}%{http_code}";
    command.arg(write_out);
    if body {
        command.args(["--header", "Content-Type: application/json", "--data-binary", "@-"]);
    }
    #[cfg(test)]
    if let RequestAuth::Fixture(header) = &auth {
        header.verify()?;
        // Only the synthetic header-file LOCATION appears in argv, never
        // its content. No renderer input controls this file or command.
        let mut arg = std::ffi::OsString::from("@");
        arg.push(&header.path);
        command.arg("--header").arg(arg);
    }
    #[cfg(all(test, windows, target_arch = "x86_64"))]
    if let RequestAuth::Owned(endpoint) = &auth {
        if endpoint.check(endpoint.alias()).map_err(|_|Failure::InvalidInput)? != port {
            return Err(Failure::InvalidInput);
        }
        match route {
            Route::OwnedLlamaMissingAuth => (),
            Route::OwnedLlamaWrongAuth => { command.args(["--header","Authorization: Bearer intentionally-invalid-native-fixture"]); },
            _ => {
                let mut arg=std::ffi::OsString::from("@");
                arg.push(endpoint.header_path().map_err(|_|Failure::InvalidInput)?);
                command.arg("--header").arg(arg);
            }
        }
    }
    command.arg(format!("http://127.0.0.1:{}{}", port, route.path()))
        .stdin(if body { Stdio::piped() } else { Stdio::null() })
        .stdout(Stdio::piped()).stderr(Stdio::piped());
    let mut command = AsyncCommand::from(command);
    // Backup only: tests keep supervisor future alive and explicitly await
    // child exit, or retain an unreaped child in the blocked slot. Never abort
    // the supervisor. Test-runner teardown is not a successful cleanup receipt.
    command.kill_on_drop(true);
    Ok(command)
}

async fn write_body<W: AsyncWrite + Unpin>(mut writer: W, bytes: &[u8]) -> Result<(), Failure> {
    // Exactly one write_all future; never recreate after a select poll.
    writer.write_all(bytes).await.map_err(|_| Failure::Io)?;
    writer.shutdown().await.map_err(|_| Failure::Io)
}

async fn read_body<R, F>(mut reader: R, deadline: Instant, cancel: &watch::Receiver<bool>, mut on_chunk: F) -> Result<usize, Failure>
where R: AsyncRead + Unpin, F: FnMut(&[u8]) -> Result<(), Failure> {
    let mut total = 0usize;
    let mut bytes = [0u8; 4096];
    loop {
        let read = reader.read(&mut bytes).await.map_err(|_| Failure::Io)?;
        if *cancel.borrow() || cancel.has_changed().is_err() { return Err(Failure::Cancelled); }
        if Instant::now() >= deadline { return Err(Failure::Deadline); }
        if read == 0 { return Ok(total); }
        total = total.checked_add(read).ok_or(Failure::ResponseLimit)?;
        if total > MAX_RESPONSE { return Err(Failure::ResponseLimit); }
        on_chunk(&bytes[..read])?;
        if *cancel.borrow() || cancel.has_changed().is_err() { return Err(Failure::Cancelled); }
        if Instant::now() >= deadline { return Err(Failure::Deadline); }
    }
}

// --silent suppresses diagnostics; this separate pipe must contain exactly
// the three-byte curl status, never part of the streamed parser input.
async fn read_status<R: AsyncRead + Unpin>(mut reader: R, route: Route) -> Result<u16, Failure> {
    let mut status = Vec::new();
    #[cfg(test)]
    if let Some(media) = route.fixture_media() {
        (&mut reader).take(129).read_to_end(&mut status).await.map_err(|_| Failure::Io)?;
        let actual = std::str::from_utf8(&status).map_err(|_| Failure::Http)?.to_ascii_lowercase();
        #[cfg(all(test, windows, target_arch = "x86_64"))]
        let expected: &[u16] = match route {
            Route::OwnedLlamaHealth | Route::FixtureLlamaHealthProbe => &[200,503],
            Route::OwnedLlamaMissingAuth | Route::OwnedLlamaWrongAuth | Route::FixtureLlamaAuthProbe => &[401],
            _ => &[200],
        };
        #[cfg(not(all(windows, target_arch = "x86_64")))]
        let expected: &[u16] = &[200];
        if let Some(code) = expected.iter().copied().find(|code|
            actual == format!("{code}|{media}") || actual == format!("{code}|{media}; charset=utf-8")) {
            // Merely the exact status envelope. In particular, 503 is not
            // proof of loading and must not short-circuit body/child wait.
            return Ok(code);
        }
        // Shape diagnostic only, never raw status no matter what peer sends.
        eprintln!("Fixture write-out rejected: bytes={}, status_200={}, separator={}, crlf={}, media_exact={}",
            status.len(), actual.starts_with("200"), actual.as_bytes().get(3) == Some(&b'|'),
            actual.contains("\r\n"), actual.ends_with(media) || actual.ends_with(format!("{media}; charset=utf-8").as_str()));
        return Err(Failure::Http);
    }
    #[cfg(not(test))]
    let _ = route;
    (&mut reader).take(4).read_to_end(&mut status).await.map_err(|_| Failure::Io)?;
    if status.as_slice() != b"200" { return Err(Failure::Http); }
    Ok(200)
}

async fn reap_after_failure(child: &mut Child, cleanup_deadline: Instant) -> bool {
    // Exact owned process only. If it already exited, try_wait observes status.
    // If kill is denied/fails or races natural exit, await only until the
    // independent cleanup deadline. No status => unreaped and slot stays held.
    if matches!(child.try_wait(), Ok(Some(_))) { return true; }
    let _ = child.start_kill();
    matches!(timeout_at(cleanup_deadline, child.wait()).await, Ok(Ok(_)))
}

// OS-native resolution; inherited environment never selects an executable.
pub(super) fn system_curl() -> Result<(PathBuf, Option<PathBuf>), Failure> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStringExt;
        #[link(name = "kernel32")]
        extern "system" {
            fn GetSystemDirectoryW(buffer: *mut u16, size: u32) -> u32;
            fn GetSystemWindowsDirectoryW(buffer: *mut u16, size: u32) -> u32;
        }
        fn directory(api: unsafe extern "system" fn(*mut u16, u32) -> u32) -> Result<PathBuf, Failure> {
            let mut buffer = vec![0u16; 32768];
            let n = unsafe { api(buffer.as_mut_ptr(), buffer.len() as u32) } as usize;
            if n == 0 || n >= buffer.len() { return Err(Failure::Spawn); }
            let path = PathBuf::from(std::ffi::OsString::from_wide(&buffer[..n]));
            if !path.is_absolute() { return Err(Failure::Spawn); }
            Ok(path)
        }
        Ok((directory(GetSystemDirectoryW)?.join("curl.exe"), Some(directory(GetSystemWindowsDirectoryW)?)))
    }
    #[cfg(not(windows))]
    { Ok((PathBuf::from("/usr/bin/curl"), None)) }
}

pub(super) async fn transfer<F>(
    slot: &mut TransferSlot, route: Route, port: u16, body: Option<&[u8]>, absolute_deadline: Instant,
    rx: &mut watch::Receiver<bool>, on_chunk: F,
) -> Report
where F: FnMut(&[u8]) -> Result<(), Failure> {
    transfer_inner(slot, route, port, body, absolute_deadline, rx, on_chunk, RequestAuth::none()).await
}
#[cfg(test)]
pub(super) async fn transfer_fixture_llama<F>(
    slot: &mut TransferSlot, route: Route, port: u16, body: Option<&[u8]>, absolute_deadline: Instant,
    rx: &mut watch::Receiver<bool>, on_chunk: F, header: &FixtureHeader,
) -> Report
where F: FnMut(&[u8]) -> Result<(), Failure> {
    transfer_inner(slot, route, port, body, absolute_deadline, rx, on_chunk, RequestAuth::Fixture(header)).await
}
#[cfg(all(test, windows, target_arch = "x86_64"))]
pub(super) async fn transfer_owned_llama<F>(
    slot: &mut TransferSlot, route: Route, body: Option<&[u8]>, absolute_deadline: Instant,
    rx: &mut watch::Receiver<bool>, on_chunk: F, endpoint: &super::llama_candidate::owned_win::OwnedEndpoint,
) -> Report
where F: FnMut(&[u8]) -> Result<(), Failure> {
    let port = match endpoint.check(endpoint.alias()) {
        Ok(port) => port,
        Err(_) => return Report { pid:None, reaped:false, result:Err(Failure::InvalidInput), http_status:None },
    };
    transfer_inner(slot,route,port,body,absolute_deadline,rx,on_chunk,RequestAuth::Owned(endpoint)).await
}
async fn transfer_inner<F>(
    slot: &mut TransferSlot, route: Route, port: u16, body: Option<&[u8]>, absolute_deadline: Instant,
    rx: &mut watch::Receiver<bool>, on_chunk: F, auth: RequestAuth<'_>,
) -> Report
where F: FnMut(&[u8]) -> Result<(), Failure> {
    transfer_inner_validated(slot,route,port,body,absolute_deadline,rx,on_chunk,auth,||{}).await
}
#[cfg(all(test, windows, target_arch = "x86_64"))]
pub(super) async fn transfer_fixture_llama_validation_hook<F,H>(
    slot: &mut TransferSlot, route: Route, port: u16, body: Option<&[u8]>, absolute_deadline: Instant,
    rx: &mut watch::Receiver<bool>, on_chunk: F, header: &FixtureHeader, after_validation: H,
) -> Report
where F: FnMut(&[u8]) -> Result<(), Failure>, H: FnOnce() {
    transfer_inner_validated(slot,route,port,body,absolute_deadline,rx,on_chunk,RequestAuth::Fixture(header),after_validation).await
}
async fn transfer_inner_validated<F,H>(
    slot: &mut TransferSlot, route: Route, port: u16, body: Option<&[u8]>, absolute_deadline: Instant,
    rx: &mut watch::Receiver<bool>, on_chunk: F, auth: RequestAuth<'_>, after_validation: H,
) -> Report
where F: FnMut(&[u8]) -> Result<(), Failure>, H: FnOnce() {
    let early = |error| Report { pid: None, reaped: false, result: Err(error),
        #[cfg(all(test, windows, target_arch = "x86_64"))]
        http_status: None,
    };
    if slot.unreaped.is_some() { return early(Failure::Cleanup); }
    if *rx.borrow() || rx.has_changed().is_err() { return early(Failure::Cancelled); }
    let deadline = route.deadline(absolute_deadline);
    if Instant::now() >= deadline { return early(Failure::Deadline); }
    if body.is_some_and(|bytes| bytes.is_empty() || bytes.len() > MAX_REQUEST) {
        return early(Failure::InvalidInput);
    }
    let mut command = match curl_command(route, port, body.is_some(), auth) {
        Ok(command) => command,
        Err(error) => return early(error),
    };
    // The command builder performs synchronous held-file/identity checks.
    // Stop or deadline may have crossed there; recheck immediately before
    // spawning, with no other synchronous preparation after these guards.
    after_validation();
    if *rx.borrow() || rx.has_changed().is_err() { return early(Failure::Cancelled); }
    if Instant::now() >= deadline { return early(Failure::Deadline); }
    let mut child = match command.spawn() {
        Ok(child) => child,
        Err(_) => return early(Failure::Spawn),
    };
    let pid = child.id();
    // Take handles exactly once. Missing handles enter the same cleanup path.
    let stdin = child.stdin.take();
    let stdout = child.stdout.take();
    let stderr = child.stderr.take();
    let reader_cancel = rx.clone();
    let result = tokio::select! {
        biased;
        _ = cancelled(rx) => Err(Failure::Cancelled),
        _ = sleep_until(deadline) => Err(Failure::Deadline),
        result = async {
            let writer = async {
                match (stdin, body) {
                    (Some(stdin), Some(bytes)) => write_body(stdin, bytes).await,
                    (None, None) => Ok(()),
                    _ => Err(Failure::Io),
                }
            };
            let reader = async {
                let stdout = stdout.ok_or(Failure::Io)?;
                read_body(stdout, deadline, &reader_cancel, on_chunk).await
            };
            let status_reader = async { read_status(stderr.ok_or(Failure::Io)?, route).await };
            let (_, count, envelope) = tokio::try_join!(writer, reader, status_reader)?;
            // EOF is not enough; require actual successful process exit.
            let status = child.wait().await.map_err(|_| Failure::Io)?;
            if !status.success() { return Err(Failure::Http); }
            Ok((count, envelope))
        } => result,
    };
    // A synchronous preview callback is not preemptible. If it returned
    // after either deadline or Stop, never treat its late success as valid.
    let result = if result.is_ok() && (*rx.borrow() || rx.has_changed().is_err()) {
        Err(Failure::Cancelled)
    } else if result.is_ok() && Instant::now() >= deadline {
        Err(Failure::Deadline)
    } else { result };
    // The select has dropped the losing IO future (owned stdin/stdout/stderr).
    // Do not return a cancellation receipt until the exact child is reaped.
    let reaped = if result.is_ok() {
        true
    } else {
        reap_after_failure(&mut child, Instant::now() + CLEANUP_BUDGET).await
    };
    if !reaped {
        // Retain the exact Child handle in the caller-owned slot. Production
        // must hold both this slot and the matching ticket until actual exit.
        slot.unreaped = Some(child);
    }
    Report {
        pid,
        reaped,
                #[cfg(all(test, windows, target_arch = "x86_64"))]
        http_status: if reaped { result.as_ref().ok().map(|(_,code)|*code) } else { None },
        result: if reaped { result.map(|(count,_)|count) } else { Err(Failure::Cleanup) },
    }
}


#[cfg(test)]
pub(super) struct FixtureHeader {
    path: PathBuf,
    held: std::fs::File,
    bytes: Vec<u8>,
}
#[cfg(test)]
impl FixtureHeader {
    pub(super) fn new_fixture(root: &std::path::Path, marker: &str) -> Result<Self, Failure> {
        use std::io::Write;
        if !marker.starts_with("fixture-only-") || marker.len() > 64 ||
            !marker.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-') {
            return Err(Failure::InvalidInput);
        }
        // Fixtures create the root; no app-data path, real secret or external
        // file is ever supplied to this test-only constructor.
        let meta = std::fs::symlink_metadata(root).map_err(|_| Failure::Io)?;
        if !meta.is_dir() || meta.file_type().is_symlink() || !root.is_absolute() {
            return Err(Failure::InvalidInput);
        }
        #[cfg(windows)]
        {
            use std::os::windows::fs::MetadataExt;
            if meta.file_attributes() & 0x400 != 0 { return Err(Failure::InvalidInput); }
        }
        let path = root.join("llama-fixture-header.txt");
        let bytes = format!("Authorization: Bearer {marker}\n").into_bytes();
        let mut options = std::fs::OpenOptions::new();
        options.write(true).create_new(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            options.mode(0o600);
        }
        let mut created = options.open(&path).map_err(|_| Failure::Io)?;
        created.write_all(&bytes).and_then(|_| created.sync_all()).map_err(|_| Failure::Io)?;
        drop(created);
        let mut read = std::fs::OpenOptions::new();
        read.read(true);
        #[cfg(windows)]
        {
            use std::os::windows::fs::OpenOptionsExt;
            read.custom_flags(0x00200000).share_mode(1);
        }
        let held = read.open(&path).map_err(|_| Failure::Io)?;
        let header = Self { path, held, bytes };
        header.verify()?;
        Ok(header)
    }
    fn verify_identity(&self) -> Result<(), Failure> {
        let held = self.held.metadata().map_err(|_| Failure::Io)?;
        let path = std::fs::symlink_metadata(&self.path).map_err(|_| Failure::Io)?;
        if !held.is_file() || !path.is_file() || path.file_type().is_symlink() ||
            held.len() != self.bytes.len() as u64 || path.len() != held.len() {
            return Err(Failure::InvalidInput);
        }
        #[cfg(windows)]
        {
            use std::os::windows::fs::MetadataExt;
            if held.file_attributes() & 0x400 != 0 || path.file_attributes() & 0x400 != 0 {
                return Err(Failure::InvalidInput);
            }
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::MetadataExt;
            if held.dev() != path.dev() || held.ino() != path.ino() { return Err(Failure::InvalidInput); }
        }
        Ok(())
    }
    fn verify(&self) -> Result<(), Failure> {
        use std::io::{Read, Seek, SeekFrom};
        self.verify_identity()?;
        // Read the retained exact handle, never reopen a path for data.
        // try_clone shares the file offset, so seek explicitly for every
        // verification. The single extra byte detects unexpected growth
        // without an unbounded allocation.
        let mut clone = self.held.try_clone().map_err(|_| Failure::Io)?;
        clone.seek(SeekFrom::Start(0)).map_err(|_| Failure::Io)?;
        let mut actual = Vec::new();
        Read::take(clone, (self.bytes.len() + 1) as u64)
            .read_to_end(&mut actual).map_err(|_| Failure::Io)?;
        if actual != self.bytes { return Err(Failure::InvalidInput); }
        self.verify_identity()?;
        Ok(())
    }
}
