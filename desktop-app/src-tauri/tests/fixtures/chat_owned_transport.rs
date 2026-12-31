//! Native test-only transport qualification. No production registration,
//! model credentials, actual Ollama process, external URL, shell, or provider.
//! Uses the existing system curl and a synthetic IPv4 loopback TCP listener.
use std::{net::{Ipv4Addr, SocketAddrV4}, path::PathBuf, process::{Command, Stdio}, time::Duration};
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
enum Route { Tags, Show, Chat }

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
enum Failure { Cancelled, Deadline, InvalidInput, Spawn, Io, Http, ResponseLimit, Parser, Cleanup }

// One fixture caller owns the slot for its entire operation/reconciliation
// lifetime. An unreaped child stays here; never start another transfer or
// finalize a cancelled ticket until actual process exit is observed.
#[derive(Default)]
struct TransferSlot {
    unreaped: Option<Child>,
}

impl TransferSlot {
    // Explicit reconciliation, never automatic admission. A caller must also
    // reconcile/finish the matching request ticket before allowing a retry.
    fn observe_retained_exit(&mut self) -> bool {
        if let Some(child) = self.unreaped.as_mut() {
            if !matches!(child.try_wait(), Ok(Some(_))) { return false; }
        }
        self.unreaped = None;
        true
    }
}

#[derive(Debug)]
struct Report {
    // Some(pid) only after exact child creation. reaped means Child.wait/try_wait
    // returned an actual exit status; never infer remote model/server stop.
    pid: Option<u32>,
    reaped: bool,
    result: Result<usize, Failure>,
}

async fn cancelled(rx: &mut watch::Receiver<bool>) {
    loop {
        if *rx.borrow() { return; }
        if rx.changed().await.is_err() { return; }
    }
}

fn curl_command(route: Route, port: u16, body: bool) -> Result<AsyncCommand, Failure> {
    if port == 0 || body != (route != Route::Tags) { return Err(Failure::InvalidInput); }
    // Trusted hosted OS fixture only: production must resolve System32 via
    // OS-native trusted system-directory APIs, not trust inherited env values.
    #[cfg(windows)]
    let path = PathBuf::from(std::env::var_os("SystemRoot").ok_or(Failure::Spawn)?)
        .join("System32").join("curl.exe");
    #[cfg(not(windows))]
    let path = PathBuf::from("/usr/bin/curl");
    if !path.is_absolute() { return Err(Failure::Spawn); }
    let mut command = Command::new(path);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        command.creation_flags(0x08000000); // CREATE_NO_WINDOW
    }
    command.env_clear();
    #[cfg(windows)]
    if let Some(root) = std::env::var_os("SystemRoot") { command.env("SystemRoot", root); }
    // Fixed endpoint construction, no renderer URL, no proxy, no redirects,
    // credentials, ambient curl config, shell, PATH lookup or response files.
    command.args(["-q", "--noproxy", "*", "--proto", "=http", "--http1.1", "--fail", "--silent",
        "--no-buffer", "--connect-timeout", "5", "--max-time", "120", "--max-filesize", "1048576"]);
    if body {
        command.args(["--header", "Content-Type: application/json", "--data-binary", "@-"]);
    }
    command.arg(format!("http://127.0.0.1:{}{}", port, route.path()))
        .stdin(if body { Stdio::piped() } else { Stdio::null() })
        .stdout(Stdio::piped()).stderr(Stdio::null());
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

async fn read_body<R, F>(mut reader: R, mut on_chunk: F) -> Result<usize, Failure>
where R: AsyncRead + Unpin, F: FnMut(&[u8]) -> Result<(), Failure> {
    let mut total = 0usize;
    let mut bytes = [0u8; 4096];
    loop {
        let read = reader.read(&mut bytes).await.map_err(|_| Failure::Io)?;
        if read == 0 { return Ok(total); }
        total = total.checked_add(read).ok_or(Failure::ResponseLimit)?;
        if total > MAX_RESPONSE { return Err(Failure::ResponseLimit); }
        on_chunk(&bytes[..read])?;
    }
}

async fn reap_after_failure(child: &mut Child, cleanup_deadline: Instant) -> bool {
    // Exact owned process only. If it already exited, try_wait observes status.
    // If kill is denied/fails or races natural exit, await only until the
    // independent cleanup deadline. No status => unreaped and slot stays held.
    if matches!(child.try_wait(), Ok(Some(_))) { return true; }
    let _ = child.start_kill();
    matches!(timeout_at(cleanup_deadline, child.wait()).await, Ok(Ok(_)))
}

async fn transfer<F>(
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
                read_body(stdout, on_chunk).await
            };
            let (_, count) = tokio::try_join!(writer, reader)?;
            // EOF is not enough; require actual successful process exit.
            let status = child.wait().await.map_err(|_| Failure::Io)?;
            if !status.success() { return Err(Failure::Http); }
            Ok(count)
        } => result,
    };
    // The select has dropped the losing IO future (owned stdin/stdout).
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

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::chat_stream_parser::StreamAccumulator;
    use super::super::chat_request_ticket::{Outcome, Snapshot, StopResult, TicketRegistry};
    use tokio::{
        net::{TcpListener, TcpStream},
        sync::oneshot,
        time::{sleep, timeout},
    };

    const MODEL: &str = "fixture:latest";
    const SHOW: &[u8] = br#"{"model":"fixture:latest"}"#;
    const CHAT: &[u8] = br#"{"model":"fixture:latest","messages":[{"role":"user","content":"synthetic"}],"stream":true}"#;
    const FIRST: &str = "{\"model\":\"fixture:latest\",\"message\":{\"role\":\"assistant\",\"content\":\"أهلاً\"},\"done\":false}\n";
    const END: &str = "{\"model\":\"fixture:latest\",\"message\":{\"role\":\"assistant\",\"content\":\" world\"},\"done\":true,\"done_reason\":\"stop\"}\n";

    async fn listener() -> (TcpListener, u16) {
        let listener = TcpListener::bind(SocketAddrV4::new(Ipv4Addr::LOCALHOST, 0)).await.unwrap();
        let addr = listener.local_addr().unwrap();
        assert!(addr.ip().is_loopback());
        (listener, addr.port())
    }

    async fn request(listener: &TcpListener, route: Route, expected_body: Option<&[u8]>) -> TcpStream {
        let (mut socket, peer) = listener.accept().await.unwrap();
        assert!(peer.ip().is_loopback());
        let mut all = Vec::new();
        let mut part = [0u8; 1024];
        let header_end = loop {
            if let Some(offset) = all.windows(4).position(|w| w == b"\r\n\r\n") { break offset + 4; }
            assert!(all.len() < 8192);
            let n = socket.read(&mut part).await.unwrap();
            assert!(n > 0);
            all.extend_from_slice(&part[..n]);
        };
        let headers = std::str::from_utf8(&all[..header_end]).unwrap();
        let method = if expected_body.is_some() { "POST" } else { "GET" };
        assert!(headers.starts_with(&format!("{method} {} HTTP/1.1\r\n", route.path())));
        assert!(!headers.lines().any(|line| line.to_ascii_lowercase().starts_with("authorization:")));
        let length = headers.lines().find_map(|line| {
            let (name, value) = line.split_once(':')?;
            if name.eq_ignore_ascii_case("content-length") { Some(value.trim().parse::<usize>().unwrap()) } else { None }
        }).unwrap_or(0);
        assert_eq!(length, expected_body.map_or(0, |body| body.len()));
        assert!(length <= MAX_REQUEST);
        while all.len() < header_end + length {
            let n = socket.read(&mut part).await.unwrap();
            assert!(n > 0);
            all.extend_from_slice(&part[..n]);
        }
        assert_eq!(&all[header_end..], expected_body.unwrap_or(b""));
        socket
    }

    async fn json_reply(mut socket: TcpStream, body: &[u8]) {
        socket.write_all(format!("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n",body.len()).as_bytes()).await.unwrap();
        socket.write_all(body).await.unwrap();
        socket.shutdown().await.unwrap();
    }

    async fn chunk_start(socket: &mut TcpStream) {
        socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Type: application/x-ndjson\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n").await.unwrap();
    }

    async fn chunk(socket: &mut TcpStream, bytes: &[u8]) {
        socket.write_all(format!("{:x}\r\n", bytes.len()).as_bytes()).await.unwrap();
        socket.write_all(bytes).await.unwrap();
        socket.write_all(b"\r\n").await.unwrap();
    }

    async fn end_chunks(mut socket: TcpStream) {
        socket.write_all(b"0\r\n\r\n").await.unwrap();
        socket.shutdown().await.unwrap();
    }

    async fn disconnected(socket: &mut TcpStream) {
        let mut one = [0u8; 1];
        let observed = timeout(Duration::from_secs(5), socket.read(&mut one)).await.expect("client did not disconnect");
        assert!(match observed {
            Ok(0) => true,
            Err(e) => matches!(e.kind(), std::io::ErrorKind::ConnectionReset | std::io::ErrorKind::ConnectionAborted),
            _ => false,
        });
    }

    #[tokio::test]
    async fn actual_loopback_delta_before_terminal_and_owned_successful_exit() {
        let mut slot = TransferSlot::default();
        let (listener, port) = listener().await;
        let (_cancel_tx, mut cancel_rx) = watch::channel(false);
        let (preview_tx, preview_rx) = oneshot::channel();
        let mut preview_tx = Some(preview_tx);
        let mut parser = StreamAccumulator::new(MODEL).unwrap();
        let mut deltas = String::new();
        let deadline = Instant::now() + Duration::from_secs(12);
        let client = transfer(&mut slot, Route::Chat, port, Some(CHAT), deadline, &mut cancel_rx, |bytes| {
            let delta = parser.push(bytes).map_err(|_| Failure::Parser)?;
            if !delta.is_empty() {
                deltas.push_str(&delta);
                if let Some(signal) = preview_tx.take() { let _ = signal.send(()); }
            }
            Ok(())
        });
        let server = async {
            let mut socket = request(&listener, Route::Chat, Some(CHAT)).await;
            chunk_start(&mut socket).await;
            let bytes = FIRST.as_bytes();
            let split = bytes.iter().position(|b| *b >= 128).unwrap() + 1;
            chunk(&mut socket, &bytes[..split]).await;
            chunk(&mut socket, &bytes[split..]).await;
            // Terminal is withheld until client actually decoded first delta.
            preview_rx.await.expect("no provisional delta before terminal");
            chunk(&mut socket, END.as_bytes()).await;
            end_chunks(socket).await;
        };
        let (report, server) = tokio::join!(client, timeout(Duration::from_secs(15), server));
        server.unwrap();
        assert!(report.pid.is_some() && report.reaped);
        assert!(report.result.is_ok());
        assert_eq!(parser.finish().unwrap(), "أهلاً world");
        assert_eq!(deltas, "أهلاً world");
    }

    #[tokio::test]
    async fn actual_blocked_metadata_read_cancel_reaps_curl() {
        let mut slot = TransferSlot::default();
        let (listener, port) = listener().await;
        let (tx, mut rx) = watch::channel(false);
        let (stalled_tx, stalled_rx) = oneshot::channel();
        let client = transfer(&mut slot, Route::Tags, port, None, Instant::now() + Duration::from_secs(12), &mut rx, |_| Ok(()));
        let server = async {
            let mut socket = request(&listener, Route::Tags, None).await;
            socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n").await.unwrap();
            stalled_tx.send(()).unwrap();
            disconnected(&mut socket).await;
        };
        let stop = async {
            stalled_rx.await.unwrap();
            // Let curl reach its body read; mock intentionally never supplies it.
            sleep(Duration::from_millis(150)).await;
            tx.send(true).unwrap();
        };
        let (report, server, stop) = tokio::join!(client, timeout(Duration::from_secs(15), server), timeout(Duration::from_secs(15), stop));
        server.unwrap();
        stop.unwrap();
        assert!(report.pid.is_some() && report.reaped);
        assert_eq!(report.result, Err(Failure::Cancelled));
    }

    #[tokio::test]
    async fn actual_partial_stream_cancel_no_commit_receipt_then_retry() {
        let mut slot = TransferSlot::default();
        let (listener, port) = listener().await;
        let registry = TicketRegistry::default();
        let snapshot = Snapshot {session_version: 1, evidence_version: 2, model_version: 3};
        let ticket = registry.reserve(7, snapshot).unwrap();
        registry.begin(ticket, snapshot).unwrap();
        let (tx, mut rx) = watch::channel(false);
        let (preview_tx, preview_rx) = oneshot::channel();
        let mut preview_tx = Some(preview_tx);
        let mut parser = StreamAccumulator::new(MODEL).unwrap();
        let client = transfer(&mut slot, Route::Chat, port, Some(CHAT), Instant::now() + Duration::from_secs(12), &mut rx, |bytes| {
            let delta = parser.push(bytes).map_err(|_| Failure::Parser)?;
            if !delta.is_empty() { if let Some(signal) = preview_tx.take() { let _ = signal.send(()); } }
            Ok(())
        });
        let server = async {
            let mut socket = request(&listener, Route::Chat, Some(CHAT)).await;
            chunk_start(&mut socket).await;
            chunk(&mut socket, FIRST.as_bytes()).await;
            preview_rx.await.unwrap();
            assert_eq!(registry.cancel(ticket).unwrap(), StopResult::Accepted);
            tx.send(true).unwrap();
            disconnected(&mut socket).await;
        };
        let (report, server) = tokio::join!(client, timeout(Duration::from_secs(15), server));
        server.unwrap();
        assert!(report.pid.is_some() && report.reaped);
        assert_eq!(report.result, Err(Failure::Cancelled));
        assert!(parser.finish().is_err());
        assert!(registry.begin_commit(ticket, snapshot).is_err());
        assert_eq!(registry.finish(ticket, Outcome::Cancelled).unwrap().outcome, Outcome::Cancelled);
        assert_eq!(registry.last_receipt(ticket).unwrap().unwrap().outcome, Outcome::Cancelled);

        // Retry with a fresh exact ticket and real loopback stream after reap.
        let next = registry.reserve(7, snapshot).unwrap();
        registry.begin(next, snapshot).unwrap();
        let (_retry_tx, mut retry_rx) = watch::channel(false);
        let mut retry_parser = StreamAccumulator::new(MODEL).unwrap();
        let client = transfer(&mut slot, Route::Chat, port, Some(CHAT), Instant::now() + Duration::from_secs(12), &mut retry_rx, |bytes| {
            retry_parser.push(bytes).map_err(|_| Failure::Parser)?;
            Ok(())
        });
        let server = async {
            let mut socket = request(&listener, Route::Chat, Some(CHAT)).await;
            chunk_start(&mut socket).await;
            chunk(&mut socket, FIRST.as_bytes()).await;
            chunk(&mut socket, END.as_bytes()).await;
            end_chunks(socket).await;
        };
        let (retry, server) = tokio::join!(client, timeout(Duration::from_secs(15), server));
        server.unwrap();
        assert!(retry.pid.is_some() && retry.reaped && retry.result.is_ok());
        assert_eq!(retry_parser.finish().unwrap(), "أهلاً world");
        registry.begin_commit(next, snapshot).unwrap();
        // Pure receipt fence only; real history persistence is separate.
        assert_eq!(registry.finish(next, Outcome::Committed).unwrap().outcome, Outcome::Committed);
    }

    #[tokio::test]
    async fn one_absolute_deadline_across_tags_show_and_chat() {
        let mut slot = TransferSlot::default();
        let (listener, port) = listener().await;
        let (_tx, mut rx) = watch::channel(false);
        let begin = Instant::now();
        let deadline = begin + Duration::from_secs(4);
        let client = async {
            let tags = transfer(&mut slot, Route::Tags, port, None, deadline, &mut rx, |_| Ok(())).await;
            assert!(tags.reaped && tags.result.is_ok());
            let show = transfer(&mut slot, Route::Show, port, Some(SHOW), deadline, &mut rx, |_| Ok(())).await;
            assert!(show.reaped && show.result.is_ok());
            transfer(&mut slot, Route::Chat, port, Some(CHAT), deadline, &mut rx, |_| Ok(())).await
        };
        let server = async {
            let tags = request(&listener, Route::Tags, None).await;
            sleep(Duration::from_millis(900)).await;
            json_reply(tags, b"{}").await;
            let show = request(&listener, Route::Show, Some(SHOW)).await;
            sleep(Duration::from_millis(900)).await;
            json_reply(show, b"{}").await;
            let mut chat = request(&listener, Route::Chat, Some(CHAT)).await;
            chunk_start(&mut chat).await;
            disconnected(&mut chat).await;
        };
        let (report, server) = tokio::join!(client, timeout(Duration::from_secs(10), server));
        server.unwrap();
        assert!(report.pid.is_some() && report.reaped);
        assert_eq!(report.result, Err(Failure::Deadline));
        assert!(Instant::now() >= deadline && begin.elapsed() < Duration::from_secs(7));
    }

    #[tokio::test]
    async fn async_write_backpressure_cancellation_without_recreated_write_all() {
        // Actual bounded async duplex, not a native curl pipe test. Verify the
        // IO primitive can cancel a partially written, stalled write future.
        let (writer, mut reader) = tokio::io::duplex(1);
        let (tx, mut rx) = watch::channel(false);
        let body = [b'x'; 128];
        let client = async {
            tokio::select! {
                biased;
                _ = cancelled(&mut rx) => Err(Failure::Cancelled),
                result = write_body(writer, &body) => result,
            }
        };
        let server = async {
            let mut one = [0u8; 1];
            reader.read_exact(&mut one).await.unwrap();
            assert_eq!(one, [b'x']);
            // Stop reading with 127 bytes remaining and capacity one.
            tx.send(true).unwrap();
        };
        let (result, _) = timeout(Duration::from_secs(3), async { tokio::join!(client, server) }).await.unwrap();
        assert_eq!(result, Err(Failure::Cancelled));
    }

    #[tokio::test]
    async fn malformed_stream_kills_and_reaps_owned_curl() {
        let mut slot = TransferSlot::default();
        let (listener, port) = listener().await;
        let (_tx, mut rx) = watch::channel(false);
        let mut parser = StreamAccumulator::new(MODEL).unwrap();
        let client = transfer(&mut slot, Route::Chat, port, Some(CHAT), Instant::now()+Duration::from_secs(12), &mut rx, |bytes| {
            parser.push(bytes).map_err(|_| Failure::Parser)?;
            Ok(())
        });
        let server = async {
            let mut socket = request(&listener, Route::Chat, Some(CHAT)).await;
            chunk_start(&mut socket).await;
            chunk(&mut socket, b"not-json\n").await;
            disconnected(&mut socket).await;
        };
        let (report, server) = tokio::join!(client, timeout(Duration::from_secs(15), server));
        server.unwrap();
        assert!(report.pid.is_some() && report.reaped);
        assert_eq!(report.result, Err(Failure::Parser));
        assert!(parser.finish().is_err());
    }

    #[tokio::test]
    async fn terminal_frame_with_failed_http_exit_is_not_committable() {
        let mut slot = TransferSlot::default();
        let (listener, port) = listener().await;
        let (_tx, mut rx) = watch::channel(false);
        let mut parser = StreamAccumulator::new(MODEL).unwrap();
        let client = transfer(&mut slot, Route::Chat, port, Some(CHAT), Instant::now()+Duration::from_secs(12), &mut rx, |bytes| {
            parser.push(bytes).map_err(|_| Failure::Parser)?;
            Ok(())
        });
        let server = async {
            let mut socket = request(&listener, Route::Chat, Some(CHAT)).await;
            chunk_start(&mut socket).await;
            chunk(&mut socket, FIRST.as_bytes()).await;
            chunk(&mut socket, END.as_bytes()).await;
            // Intentionally close without terminating HTTP chunk. A parser
            // seeing a normal model terminal frame is not sufficient.
            socket.shutdown().await.unwrap();
        };
        let (report, server) = tokio::join!(client, timeout(Duration::from_secs(15), server));
        server.unwrap();
        assert!(report.pid.is_some() && report.reaped);
        assert_eq!(report.result, Err(Failure::Http));
        // Prove the valid model terminal was actually decoded; a complete
        // parser alone is insufficient when HTTP transport exited unsuccessfully.
        assert_eq!(parser.finish().unwrap(), "أهلاً world");
        // No begin_commit call: HTTP transport failure forbids persistence.
    }

    #[tokio::test]
    async fn bounded_body_rejects_one_extra_byte() {
        // Real IO backpressure / bounded reader without external network or
        // giant native HTTP response. The same reader is used by curl.
        let (mut writer, reader) = tokio::io::duplex(4096);
        let produce = async {
            let block = [b'x'; 4096];
            for _ in 0..MAX_RESPONSE/4096 { writer.write_all(&block).await.unwrap(); }
            writer.write_all(b"x").await.unwrap();
            writer.shutdown().await.unwrap();
        };
        let mut seen = 0usize;
        let consume = read_body(reader, |bytes| { seen += bytes.len(); Ok(()) });
        let (_, result) = timeout(Duration::from_secs(5), async { tokio::join!(produce, consume) }).await.unwrap();
        assert_eq!(result, Err(Failure::ResponseLimit));
        assert_eq!(seen, MAX_RESPONSE);
    }

    #[tokio::test]
    async fn retained_owned_child_blocks_next_transfer_until_observed_exit() {
        // Exercise the actual slot gate with a real curl child deliberately
        // retained while its TCP request is stalled. This is not a reproduction
        // of OS termination denial; that path is explicitly unverified.
        let mut slot = TransferSlot::default();
        let (listener, port) = listener().await;
        let registry = TicketRegistry::default();
        let snapshot = Snapshot {session_version: 1, evidence_version: 2, model_version: 3};
        let ticket = registry.reserve(7, snapshot).unwrap();
        registry.begin(ticket, snapshot).unwrap();
        let mut command = curl_command(Route::Tags, port, false).unwrap();
        let child = command.spawn().unwrap();
        assert!(child.id().is_some());
        slot.unreaped = Some(child);
        let (tx, mut rx) = watch::channel(false);
        let (ready_tx, ready_rx) = oneshot::channel();
        let server = async {
            let mut socket = request(&listener, Route::Tags, None).await;
            socket.write_all(b"HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n").await.unwrap();
            ready_tx.send(()).unwrap();
            disconnected(&mut socket).await;
        };
        let client = async {
            ready_rx.await.unwrap();
            // Ensure child remains active while response bytes are withheld.
            assert!(!slot.observe_retained_exit());
            assert_eq!(registry.cancel(ticket).unwrap(), StopResult::Accepted);
            assert!(registry.last_receipt(ticket).unwrap().is_none());
            assert!(registry.reserve(7, snapshot).is_err());
            let report = transfer(&mut slot, Route::Tags, port, None, Instant::now()+Duration::from_secs(5), &mut rx, |_| Ok(())).await;
            assert_eq!(report.pid, None);
            assert_eq!(report.result, Err(Failure::Cleanup));
            assert!(slot.unreaped.is_some());
            let reaped = reap_after_failure(slot.unreaped.as_mut().unwrap(), Instant::now()+CLEANUP_BUDGET).await;
            assert!(reaped);
            assert!(slot.observe_retained_exit());
            // Only after real status do we permit the cancelled ticket receipt.
            assert_eq!(registry.finish(ticket, Outcome::Cancelled).unwrap().outcome, Outcome::Cancelled);
            drop(tx);
        };
        let (_, server) = tokio::join!(client, timeout(Duration::from_secs(15), server));
        server.unwrap();
    }

    #[tokio::test]
    async fn invalid_input_and_pre_cancel_do_not_spawn() {
        let mut slot = TransferSlot::default();
        let (_listener, port) = listener().await;
        let (_tx, mut rx) = watch::channel(true);
        let result = transfer(&mut slot, Route::Chat, port, Some(CHAT), Instant::now()+Duration::from_secs(5), &mut rx, |_| Ok(())).await;
        assert_eq!(result.pid, None);
        assert_eq!(result.result, Err(Failure::Cancelled));
        let (_tx, mut rx) = watch::channel(false);
        let result = transfer(&mut slot, Route::Chat, port, Some(&vec![b'x'; MAX_REQUEST+1]), Instant::now()+Duration::from_secs(5), &mut rx, |_| Ok(())).await;
        assert_eq!(result.pid, None);
        assert_eq!(result.result, Err(Failure::InvalidInput));
    }
}
