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
pub(super) enum Route { Tags, Show, Chat }

impl Route {
    fn path(self) -> &'static str {
        match self { Self::Tags => "/api/tags", Self::Show => "/api/show", Self::Chat => "/api/chat" }
    }
    fn deadline(self, absolute: Instant) -> Instant {
        match self {
            Self::Tags | Self::Show => absolute.min(Instant::now() + Duration::from_secs(10)),
            Self::Chat => absolute,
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
}

async fn cancelled(rx: &mut watch::Receiver<bool>) {
    loop {
        if *rx.borrow() { return; }
        if rx.changed().await.is_err() { return; }
    }
}

fn curl_command(route: Route, port: u16, body: bool) -> Result<AsyncCommand, Failure> {
    if port == 0 || body != (route != Route::Tags) { return Err(Failure::InvalidInput); }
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
    command.args(["-q", "--noproxy", "*", "--proto", "=http", "--http1.1", "--fail", "--silent",
        "--no-buffer", "--connect-timeout", "5", "--max-time", "120", "--max-filesize", "1048576",
        "--write-out", "%{stderr}%{http_code}"]);
    if body {
        command.args(["--header", "Content-Type: application/json", "--data-binary", "@-"]);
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
async fn read_status<R: AsyncRead + Unpin>(mut reader: R) -> Result<(), Failure> {
    let mut status = Vec::new();
    (&mut reader).take(4).read_to_end(&mut status).await.map_err(|_| Failure::Io)?;
    if status.as_slice() != b"200" { return Err(Failure::Http); }
    Ok(())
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
    let early = |error| Report { pid: None, reaped: false, result: Err(error) };
    if slot.unreaped.is_some() { return early(Failure::Cleanup); }
    if *rx.borrow() || rx.has_changed().is_err() { return early(Failure::Cancelled); }
    let deadline = route.deadline(absolute_deadline);
    if Instant::now() >= deadline { return early(Failure::Deadline); }
    if body.is_some_and(|bytes| bytes.is_empty() || bytes.len() > MAX_REQUEST) {
        return early(Failure::InvalidInput);
    }
    let mut command = match curl_command(route, port, body.is_some()) {
        Ok(command) => command,
        Err(error) => return early(error),
    };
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
            let status_reader = async { read_status(stderr.ok_or(Failure::Io)?).await };
            let (_, count, ()) = tokio::try_join!(writer, reader, status_reader)?;
            // EOF is not enough; require actual successful process exit.
            let status = child.wait().await.map_err(|_| Failure::Io)?;
            if !status.success() { return Err(Failure::Http); }
            Ok(count)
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
        result: if reaped { result } else { Err(Failure::Cleanup) },
    }
}


#[cfg(all(test,windows,target_arch="x86_64"))]
#[path = "chat_workspace_llama_transport.rs"]
pub(super) mod workspace_llama;
