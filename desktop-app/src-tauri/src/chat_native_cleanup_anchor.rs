//! Windows x64 synthetic-only cleanup continuity primitive.
//! No public or path-open deletion route. A live metadata-only anchor keeps
//! the original object identity continuous during the data-hold transition.
//! No runtime ownership, aggregate journal, product cleanup or crash recovery.
use super::*;

// Opt-in observation only for one new diagnostic test. Every emitted token
// is a fixed stage/category; never format a path, ID, native error string or
// raw test output. Ordinary qualification tests keep diagnostics disabled.
std::thread_local! {
    static ANCHOR_DIAGNOSTIC: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
    // Negative boundary diagnostics must not delete a fixture even if an
    // existing target predicate unexpectedly admits it. Reaching this
    // additional test-only sentinel is a distinct HOLD, never a refusal pass.
    static ANCHOR_DIAGNOSTIC_FORBID_DISPOSITION: std::cell::Cell<bool> = const { std::cell::Cell::new(false) };
}
fn diag_enabled() -> bool { ANCHOR_DIAGNOSTIC.with(|enabled| enabled.get()) }
fn diag_stage(stage: &'static str) {
    if diag_enabled() { eprintln!("SILENTEXEC_ANCHOR_DIAG_STAGE {stage}"); }
}
fn diag_win32(stage: &'static str, code: u32) {
    if !diag_enabled() { return; }
    match code {
        2 | 3 | 5 | 6 | 18 | 32 | 33 | 50 | 87 | 122 | 123 | 145 | 183 | 267 | 303 | 995 =>
            eprintln!("SILENTEXEC_ANCHOR_DIAG_WIN32 {stage} {code}"),
        _ => eprintln!("SILENTEXEC_ANCHOR_DIAG_WIN32 {stage} OTHER"),
    }
}
fn diag_step<T>(stage: &'static str, run: impl FnOnce() -> Result<T>) -> Result<T> {
    if diag_enabled() { eprintln!("SILENTEXEC_ANCHOR_DIAG_STEP {stage} BEGIN"); }
    let result = run();
    if diag_enabled() {
        let status = if result.is_ok() { "PASS" } else { "HOLD" };
        eprintln!("SILENTEXEC_ANCHOR_DIAG_STEP {stage} {status}");
    }
    result
}

const FILE_READ_ATTRIBUTES: u32 = 0x80;
const READ_CONTROL: u32 = 0x0002_0000;
const DELETE: u32 = 0x0001_0000;
const GENERIC_READ: u32 = 0x8000_0000;
const SHARE_ALL: u32 = 7;
const OPEN_REPARSE_POINT: u32 = 0x0020_0000;
const BACKUP_SEMANTICS: u32 = 0x0200_0000;
const FILE_DISPOSITION_INFO: i32 = 4;
const FILE_ID_BOTH_DIRECTORY_INFO: i32 = 10;
const FILE_ID_BOTH_DIRECTORY_RESTART_INFO: i32 = 11;

#[link(name = "kernel32")]
extern "system" {
    fn ReOpenFile(original: Handle, access: u32, share: u32, flags: u32) -> Handle;
    fn GetFinalPathNameByHandleW(file: Handle, path: *mut u16, capacity: u32, flags: u32) -> u32;
    fn SetFileInformationByHandle(file: Handle, class: i32, data: *mut c_void, size: u32) -> i32;
}

const FIXTURE_BYTES: &[u8] = b"anchor-fixture-data";
const FIXTURE_PIN: Pin = Pin {
    name: "anchor-test.bin", size: FIXTURE_BYTES.len() as u64, magic: b"anchor",
    sha: "62ece45c14c9cb780984ca8bd1085aa7acda38a93435f16c56a8fe7a2f2571d0",
};

#[derive(Clone, Copy)]
enum TargetKind { File, Directory }
impl TargetKind {
    fn directory(self) -> bool { matches!(self, Self::Directory) }
    fn flags(self) -> u32 {
        OPEN_REPARSE_POINT | if self.directory() { BACKUP_SEMANTICS } else { 0 }
    }
}

fn reopen(file: &File, access: u32, share: u32, kind: TargetKind) -> Result<File> {
    // Never open a deletion target by path or FileID. The original object
    // stays alive through the anchor creation and exclusive re-open.
    let stage = if access == FILE_READ_ATTRIBUTES { "REOPEN_METADATA" }
        else if access == GENERIC_READ && share == 1 { "REOPEN_AUTH_READ" }
        else { "REOPEN_EXCLUSIVE" };
    diag_stage(stage);
    let raw = unsafe { ReOpenFile(file.as_raw_handle(), access, share, kind.flags()) };
    if raw.is_null() || raw as isize == -1 {
        let code = unsafe { GetLastError() };
        diag_win32(stage, code);
    }
    require(!raw.is_null() && raw as isize != -1, "Native cleanup handle reopen failed")?;
    Ok(unsafe { File::from_raw_handle(raw) })
}

fn exact_handle_path(file: &File, expected: &Path) -> Result<()> {
    // FILE_NAME_NORMALIZED|VOLUME_NAME_DOS (0). Retrieve from the same
    // live handle; don't canonicalize/open an exclusive target via path.
    let mut buffer = vec![0u16; MAX_PATH_UNITS + 8];
    diag_stage("HANDLE_PATH_QUERY");
    let n = unsafe { GetFinalPathNameByHandleW(file.as_raw_handle(), buffer.as_mut_ptr(),
        buffer.len() as u32, 0) } as usize;
    if n == 0 {
        let code = unsafe { GetLastError() };
        diag_win32("HANDLE_PATH_QUERY", code);
    }
    diag_stage("HANDLE_PATH_BOUND");
    require(n > 0 && n < buffer.len() && buffer[n] == 0,
        "Native cleanup final handle path unavailable")?;
    let value = String::from_utf16(&buffer[..n]).map_err(|_| "Native cleanup final handle path invalid")?;
    let dos = value.strip_prefix(r"\\?\").ok_or("Native cleanup final handle path not DOS")?;
    diag_stage("HANDLE_PATH_COMPARE");
    require(expected.to_str() == Some(dos), "Native cleanup final handle path differs")
}

fn check_identity(file: &File, id: FileIdentity, kind: TargetKind, path: &Path) -> Result<()> {
    diag_stage("HANDLE_IDENTITY_AND_TYPE");
    require(file_identity(file)? == id &&
        regular(&file.metadata().map_err(|_| "Native cleanup metadata unavailable")?, kind.directory()),
        "Native cleanup object identity or type differs")?;
    if kind.directory() {
        // Directories have filesystem-dependent link counts; require a
        // directory and absence of pending deletion, not a file link count.
        let mut standard: FileStandardInfo = unsafe { zeroed() };
        diag_stage("DIRECTORY_STANDARD_QUERY");
        let standard_ok = unsafe { GetFileInformationByHandleEx(file.as_raw_handle(), 1,
            (&mut standard as *mut FileStandardInfo).cast(), size_of::<FileStandardInfo>() as u32) };
        if standard_ok == 0 {
            let code = unsafe { GetLastError() };
            diag_win32("DIRECTORY_STANDARD_QUERY", code);
        }
        diag_stage("DIRECTORY_STANDARD_CHECK");
        require(standard_ok != 0 && standard.directory != 0 && standard.delete_pending == 0,
            "Native cleanup directory state differs")?;
    } else {
        diag_stage("HANDLE_SINGLE_LINK");
        require_single_link(file)?;
    }
    exact_handle_path(file, path)
}

// FileIdBothDirectoryInfo native Windows x64 layout. Do not rely on an
// unbounded path-based directory listing while the target is exclusive.
#[repr(C)]
struct DirectoryRecord {
    next: u32, index: u32,
    creation: i64, access: i64, write: i64, change: i64,
    end: i64, allocation: i64,
    attributes: u32, name_bytes: u32, ea: u32,
    short_length: i8, short_name: [u16; 12],
    id: i64, name: [u16; 1],
}
const NAME_OFFSET: usize = std::mem::offset_of!(DirectoryRecord, name);
const _: () = assert!(NAME_OFFSET == 104);
const _: () = assert!(std::mem::offset_of!(DirectoryRecord, name_bytes) == 60);

fn dword(bytes: &[u8], at: usize) -> Result<u32> {
    let raw = bytes.get(at..at.checked_add(4).ok_or("Native cleanup directory offset invalid")?)
        .ok_or("Native cleanup directory record truncated")?;
    Ok(u32::from_le_bytes(raw.try_into().map_err(|_| "Native cleanup directory record truncated")?))
}

fn check_empty_dir_handle(file: &File) -> Result<()> {
    // Bounded initialized 8-byte-aligned storage; native API gives no
    // byte-count output. Only complete, bounded dot/dot-dot records pass.
    // Require actual ERROR_NO_MORE_FILES (18), not an inferred empty result.
    let mut seen = [false; 2];
    for attempt in 0..4 {
        let mut storage = [0u64; 1024];
        let class = if attempt == 0 { FILE_ID_BOTH_DIRECTORY_RESTART_INFO } else { FILE_ID_BOTH_DIRECTORY_INFO };
        let stage = if attempt == 0 { "DIRECTORY_ENUM_RESTART" } else { "DIRECTORY_ENUM_NEXT" };
        diag_stage(stage);
        let ok = unsafe { GetFileInformationByHandleEx(file.as_raw_handle(), class,
            storage.as_mut_ptr().cast(), std::mem::size_of_val(&storage) as u32) };
        if ok == 0 {
            let error = unsafe { GetLastError() };
            diag_win32(stage, error);
            return require(error == 18, "Native cleanup directory enumeration failed");
        }
        diag_stage("DIRECTORY_ENUM_RECORDS_RETURNED");
        // Every byte was initialized before the call. Validate bounded
        // offsets/name lengths against the complete allocation before use.
        let bytes = unsafe { std::slice::from_raw_parts(storage.as_ptr().cast::<u8>(),
            std::mem::size_of_val(&storage)) };
        let mut pos = 0usize;
        loop {
            diag_stage("DIRECTORY_ENUM_RECORD_BOUNDS");
            let start = pos.checked_add(NAME_OFFSET).ok_or("Native cleanup directory offset invalid")?;
            require(start <= bytes.len(), "Native cleanup directory record truncated")?;
            let next = dword(bytes, pos)? as usize;
            let length = dword(bytes, pos + 60)? as usize;
            let end = start.checked_add(length).ok_or("Native cleanup directory name length invalid")?;
            require(length > 0 && length % 2 == 0 && end <= bytes.len(),
                "Native cleanup directory name length invalid")?;
            let limit = if next == 0 { bytes.len() } else {
                let n = pos.checked_add(next).ok_or("Native cleanup directory offset invalid")?;
                require(next % 8 == 0 && next >= NAME_OFFSET && n < bytes.len(),
                    "Native cleanup directory record offset invalid")?;
                n
            };
            require(end <= limit, "Native cleanup directory record truncated")?;
            let slot = match &bytes[start..end] {
                [46, 0] => { diag_stage("DIRECTORY_ENUM_DOT"); 0 },
                [46, 0, 46, 0] => { diag_stage("DIRECTORY_ENUM_DOTDOT"); 1 },
                _ => { diag_stage("DIRECTORY_ENUM_NON_DOT"); return Err("Native cleanup directory contains entry"); }
            };
            diag_stage("DIRECTORY_ENUM_DOT_UNIQUE");
            require(!seen[slot], "Native cleanup directory duplicate dot entry")?;
            seen[slot] = true;
            if next == 0 { diag_stage("DIRECTORY_ENUM_LAST_RECORD"); break; }
            pos = limit;
        }
    }
    Err("Native cleanup directory enumeration bound exceeded")
}

fn check_file_bytes(file: &File, deadline: Instant) -> Result<()> {
    diag_stage("FILE_SIZE");
    require(file.metadata().map_err(|_| "Native cleanup metadata unavailable")?.len() == FIXTURE_PIN.size,
        "Native cleanup file size differs")?;
    diag_stage("FILE_MAGIC");
    let mut reader = file.try_clone().map_err(|_| "Native cleanup file clone failed")?;
    reader.seek(SeekFrom::Start(0)).map_err(|_| "Native cleanup file seek failed")?;
    let mut head = vec![0; FIXTURE_PIN.magic.len()];
    reader.read_exact(&mut head).map_err(|_| "Native cleanup file magic read failed")?;
    require(head == FIXTURE_PIN.magic, "Native cleanup file magic differs")?;
    drop(reader);
    diag_stage("FILE_HASH");
    require(hash_file_checked(file, FIXTURE_PIN.size, deadline, &mut || Ok(()))? == FIXTURE_PIN.sha,
        "Native cleanup file digest differs")
}

// The credential variant can only be constructed inside the private synthetic auth child.
enum FileProof { Fixture, Auth(auth_fixture::AuthEvidence) }

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Phase { Held, Anchored, Quarantined, AcceptedAwaitingAbsence, Removed }

// This synthetic owner retains all unaffected ancestors and the original
// data handle until a valid live anchor is installed. If re-open fails
// later, the anchor and exact object state stay owned; no implicit Drop
// cleanup, no FileID-only or path fallback, no production capability.
struct CleanupAnchor {
    path: PathBuf,
    id: FileIdentity,
    kind: TargetKind,
    ancestors: Vec<HeldDir>,
    acl: OwnerAcl,
    hold: Option<File>,
    anchor: Option<File>,
    marked: Option<File>,
    phase: Phase,
    file_proof: Option<FileProof>,
}

impl CleanupAnchor {
    fn file(input: HeldInput, acl: OwnerAcl) -> Result<Self> {
        // Only the fixed inert fixture is admissible in this primitive.
        require(input.pin.name == FIXTURE_PIN.name && input.pin.sha == FIXTURE_PIN.sha &&
            input.pin.size == FIXTURE_PIN.size && input.pin.magic == FIXTURE_PIN.magic,
            "Native cleanup synthetic pin differs")?;
        input.verify()?;
        acl.verify(&input.file, false)?;
        let HeldInput { path, ancestors, file, id, .. } = input;
        Ok(Self { path, id, kind: TargetKind::File, ancestors, acl,
            hold: Some(file), anchor: None, marked: None, phase: Phase::Held,
            file_proof: Some(FileProof::Fixture) })
    }
    fn directory(held: HeldDir, ancestors: Vec<HeldDir>, acl: OwnerAcl) -> Result<Self> {
        held.verify()?;
        acl.verify(&held.file, true)?;
        let HeldDir { path, file, id } = held;
        Ok(Self { path, id, kind: TargetKind::Directory, ancestors, acl,
            hold: Some(file), anchor: None, marked: None, phase: Phase::Held,
            file_proof: None })
    }
    fn verify_file_bytes(&self, file: &File, deadline: Instant) -> Result<()> {
        match self.file_proof.as_ref().ok_or("Native cleanup file proof unavailable")? {
            FileProof::Fixture => check_file_bytes(file, deadline),
            FileProof::Auth(evidence) => evidence.verify(&self.path, file, deadline),
        }
    }
    fn verify_parent(&self) -> Result<()> {
        diag_stage("PARENT_REPROOF");
        diag_stage("PARENT_LAST_RELATION");
        require(self.ancestors.last().is_some_and(|dir| self.path.parent() == Some(dir.path.as_path())),
            "Native cleanup parent differs")?;
        for (index, dir) in self.ancestors.iter().enumerate() {
            diag_stage("PARENT_DIR_VERIFY");
            dir.verify()?;
            diag_stage("PARENT_ID_CHAIN");
            require(dir.id.volume == self.id.volume && dir.id != self.id &&
                self.ancestors[..index].iter().all(|prior| prior.id != dir.id),
                "Native cleanup ancestor identity differs")?;
            if index > 0 {
                diag_stage("PARENT_PATH_CHAIN");
                require(dir.path.parent() == Some(self.ancestors[index - 1].path.as_path()),
                    "Native cleanup ancestor path differs")?;
            }
        }
        Ok(())
    }
    fn verify_live_anchor(&self) -> Result<&File> {
        let anchor = self.anchor.as_ref().ok_or("Native cleanup anchor unavailable")?;
        check_identity(anchor, self.id, self.kind, &self.path)?;
        Ok(anchor)
    }
    fn install_anchor(&mut self, deadline: Instant) -> Result<()> {
        require(matches!(self.phase, Phase::Held | Phase::Quarantined) &&
            self.hold.is_some() && self.anchor.is_none() && self.marked.is_none(),
            "Native cleanup anchor phase differs")?;
        let result = (|| {
            require(Instant::now() < deadline, "Native cleanup deadline exceeded")?;
            self.verify_parent()?;
            let hold = self.hold.as_ref().ok_or("Native cleanup original hold unavailable")?;
            check_identity(hold, self.id, self.kind, &self.path)?;
            diag_stage("INSTALL_HOLD_ACL");
            self.acl.verify(hold, self.kind.directory())?;
            if !self.kind.directory() { self.verify_file_bytes(hold, deadline)?; }
            let anchor = reopen(hold, FILE_READ_ATTRIBUTES, SHARE_ALL, self.kind)?;
            // Compare two simultaneous live handles before transferring.
            diag_stage("INSTALL_LIVE_ID_PAIR");
            require(file_identity(hold)? == file_identity(&anchor)?,
                "Native cleanup anchor original identity differs")?;
            check_identity(&anchor, self.id, self.kind, &self.path)?;
            require(Instant::now() < deadline, "Native cleanup deadline exceeded")?;
            Ok(anchor)
        })();
        match result {
            Ok(anchor) => {
                self.anchor = Some(anchor);
                self.phase = Phase::Anchored;
                Ok(())
            }
            Err(reason) => {
                // No release: original hold and ancestors stay live.
                self.phase = Phase::Quarantined;
                Err(reason)
            }
        }
    }
    fn release_data_hold(&mut self) -> Result<()> {
        require(matches!(self.phase, Phase::Anchored | Phase::Quarantined) &&
            self.hold.is_some() && self.anchor.is_some() && self.marked.is_none(),
            "Native cleanup hold phase differs")?;
        let result = (|| {
            self.verify_parent()?;
            let hold = self.hold.as_ref().ok_or("Native cleanup original hold unavailable")?;
            check_identity(hold, self.id, self.kind, &self.path)?;
            let anchor = self.verify_live_anchor()?;
            diag_stage("RELEASE_LIVE_ID_PAIR");
            require(file_identity(hold)? == file_identity(anchor)?,
                "Native cleanup anchor original identity differs")
        })();
        if let Err(reason) = result {
            self.phase = Phase::Quarantined;
            return Err(reason);
        }
        drop(self.hold.take());
        self.phase = Phase::Anchored;
        Ok(())
    }
    fn mark_anchored(&mut self, deadline: Instant) -> Result<()> {
        require(self.phase == Phase::Anchored, "Native cleanup mark phase differs")?;
        self.attempt_mark(deadline)
    }
    fn retry_mark_with_fresh_proof(&mut self, deadline: Instant) -> Result<()> {
        // Explicit caller action only. Re-run every proof and never allow
        // a disposition that was accepted to enter this route again.
        require(self.phase == Phase::Quarantined && self.hold.is_none() &&
            self.anchor.is_some() && self.marked.is_none(), "Native cleanup retry phase differs")?;
        self.attempt_mark(deadline)
    }
    fn attempt_mark(&mut self, deadline: Instant) -> Result<()> {
        require(self.hold.is_none() && self.anchor.is_some() && self.marked.is_none(),
            "Native cleanup mark ownership differs")?;
        let result = (|| {
            require(Instant::now() < deadline, "Native cleanup deadline exceeded")?;
            self.verify_parent()?;
            let anchor = self.verify_live_anchor()?;
            let exclusive = reopen(anchor, GENERIC_READ | DELETE | READ_CONTROL | FILE_READ_ATTRIBUTES, 0, self.kind)?;
            // Both handles remain live. No FileID reuse interval and no
            // path-open fallback between continuity and deletion proof.
            diag_stage("MARK_LIVE_ID_PAIR");
            require(file_identity(anchor)? == file_identity(&exclusive)?,
                "Native cleanup exclusive identity differs")?;
            check_identity(&exclusive, self.id, self.kind, &self.path)?;
            diag_stage("MARK_EXCLUSIVE_ACL");
            self.acl.verify(&exclusive, self.kind.directory())?;
            if self.kind.directory() {
                check_empty_dir_handle(&exclusive)?;
            } else {
                self.verify_file_bytes(&exclusive, deadline)?;
            }
            self.verify_parent()?;
            diag_stage("MARK_FINAL_LIVE_ID_PAIR");
            require(file_identity(anchor)? == file_identity(&exclusive)?,
                "Native cleanup exclusive identity differs")?;
            check_identity(&exclusive, self.id, self.kind, &self.path)?;
            require(Instant::now() < deadline, "Native cleanup deadline exceeded")?;
            // FILE_DISPOSITION_INFO.DeleteFile is a one-byte BOOLEAN,
            // not Win32 BOOL. No POSIX/force/readonly/delete-on-close.
            if ANCHOR_DIAGNOSTIC_FORBID_DISPOSITION.with(|flag| flag.get()) {
                diag_stage("DIAGNOSTIC_UNEXPECTED_DISPOSITION_BLOCKED");
                return Err("Native diagnostic unexpected disposition boundary");
            }
            let mut disposition: u8 = 1;
            diag_stage("DISPOSITION");
            let accepted = unsafe { SetFileInformationByHandle(exclusive.as_raw_handle(),
                FILE_DISPOSITION_INFO, (&mut disposition as *mut u8).cast(), 1) };
            if accepted == 0 {
                let code = unsafe { GetLastError() };
                diag_win32("DISPOSITION", code);
            }
            require(accepted != 0, "Native cleanup disposition rejected")?;
            // Nothing except close may be done with the marked handle.
            Ok(exclusive)
        })();
        match result {
            Ok(marked) => {
                self.marked = Some(marked);
                self.phase = Phase::AcceptedAwaitingAbsence;
                Ok(())
            }
            Err(reason) => {
                // The exact metadata anchor and all outer ancestors remain
                // held. A later explicit attempt must prove this same live
                // identity and exact expected handle path again.
                self.phase = Phase::Quarantined;
                Err(reason)
            }
        }
    }
    fn close_marked_handles(&mut self) -> Result<()> {
        require(self.phase == Phase::AcceptedAwaitingAbsence && self.hold.is_none() &&
            self.marked.is_some() && self.anchor.is_some(), "Native cleanup close phase differs")?;
        drop(self.marked.take());
        drop(self.anchor.take());
        Ok(())
    }
    fn observe_absence(&mut self) -> Result<()> {
        require(self.phase == Phase::AcceptedAwaitingAbsence && self.hold.is_none() &&
            self.marked.is_none() && self.anchor.is_none(), "Native cleanup absence phase differs")?;
        self.verify_parent()?;
        // Only ERROR_FILE_NOT_FOUND (2) after our accepted disposition and
        // recorded closes under the still-held exact parent is success.
        // AccessDenied, ERROR_PATH_NOT_FOUND, replacement, etc. retain
        // AcceptedAwaitingAbsence; observation may repeat, deletion may not.
        diag_stage("ABSENCE_QUERY");
        let observation = fs::symlink_metadata(&self.path);
        match &observation {
            Ok(_) => diag_stage("ABSENCE_ENTRY_PRESENT"),
            Err(error) => {
                if let Some(code) = error.raw_os_error() {
                    diag_win32("ABSENCE_QUERY", code as u32);
                } else {
                    diag_stage("ABSENCE_ERROR_WITHOUT_CODE");
                }
            }
        }
        require(matches!(observation, Err(ref error) if error.raw_os_error() == Some(2)),
            "Native cleanup exact absence not established")?;
        self.verify_parent()?;
        self.phase = Phase::Removed;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn fixture_parent() -> PathBuf {
        let value = std::env::temp_dir().canonicalize().unwrap();
        PathBuf::from(value.to_str().unwrap().strip_prefix(r"\\?\").unwrap())
    }
    fn deadline() -> Instant { Instant::now() + Duration::from_secs(10) }
    struct Fixture { root: HeldDir, ancestors: Vec<HeldDir>, acl: OwnerAcl }
    impl Fixture {
        fn new() -> Self {
            let parent = fixture_parent();
            let ancestors = hold_parent(&parent).unwrap();
            let acl = OwnerAcl::new().unwrap();
            let root = create_private_dir(&parent.join(format!("silentexec-cleanup-anchor-{}", nonce().unwrap())), &acl).unwrap();
            Self { root, ancestors, acl }
        }
        fn file_at(&self, directory: &Path) -> (PathBuf, FileIdentity) {
            let path = directory.join(FIXTURE_PIN.name);
            let mut file = create_private_file(&path, &self.acl).unwrap();
            let id = file_identity(&file).unwrap();
            self.acl.verify(&file, false).unwrap();
            file.write_all(FIXTURE_BYTES).unwrap();
            file.sync_all().unwrap();
            (path, id)
        }
        fn finish(self) {
            let Self { root, ancestors, acl } = self;
            let path = root.path.clone();
            let mut cleanup = CleanupAnchor::directory(root, ancestors, acl).unwrap();
            remove(&mut cleanup);
            assert_eq!(cleanup.phase, Phase::Removed);
            assert!(matches!(fs::symlink_metadata(&path), Err(ref error) if error.raw_os_error() == Some(2)));
        }
    }
    fn fixture_file(path: &Path, id: FileIdentity) -> CleanupAnchor {
        let input = HeldInput::admit(path, FIXTURE_PIN, deadline()).unwrap();
        assert!(input.id == id);
        CleanupAnchor::file(input, OwnerAcl::new().unwrap()).unwrap()
    }
    fn remove(owner: &mut CleanupAnchor) {
        owner.install_anchor(deadline()).unwrap();
        owner.release_data_hold().unwrap();
        owner.mark_anchored(deadline()).unwrap();
        assert_eq!(owner.phase, Phase::AcceptedAwaitingAbsence);
        owner.close_marked_handles().unwrap();
        owner.observe_absence().unwrap();
    }

    // One disposable-host diagnostic, not a qualification or cleanup
    // substitute. At most the same file disposition once, and no retry.
    // The protected fixture root is intentionally retained even on file
    // success; do not claim whole-fixture cleanup or run a second mark.
    fn single_file_diagnostic() -> Result<()> {
        let parent = diag_step("FIXTURE_PARENT", || {
            let value = std::env::temp_dir().canonicalize().map_err(|_| "Diagnostic parent unavailable")?;
            let dos = value.to_str().and_then(|s| s.strip_prefix(r"\\?\"))
                .ok_or("Diagnostic parent not DOS")?;
            Ok(PathBuf::from(dos))
        })?;
        let ancestors = diag_step("FIXTURE_ANCESTORS", || hold_parent(&parent))?;
        let acl = diag_step("FIXTURE_ACL", OwnerAcl::new)?;
        let root = diag_step("FIXTURE_ROOT", || create_private_dir(
            &parent.join(format!("silentexec-cleanup-anchor-{}", nonce()?)), &acl))?;
        let fixture = Fixture { root, ancestors, acl };
        let path = fixture.root.path.join(FIXTURE_PIN.name);
        let mut file = diag_step("FIXTURE_FILE_CREATE", || create_private_file(&path, &fixture.acl))?;
        let id = diag_step("FIXTURE_FILE_ID", || file_identity(&file))?;
        diag_step("FIXTURE_FILE_ACL", || fixture.acl.verify(&file, false))?;
        diag_step("FIXTURE_FILE_WRITE_SYNC", || {
            file.write_all(FIXTURE_BYTES).map_err(|_| "Diagnostic fixture write failed")?;
            file.sync_all().map_err(|_| "Diagnostic fixture sync failed")
        })?;
        drop(file);
        let input = diag_step("FIXTURE_FILE_ADMIT", || HeldInput::admit(&path, FIXTURE_PIN, deadline()))?;
        diag_step("FIXTURE_ADMITTED_ID", || require(input.id == id, "Diagnostic admitted identity differs"))?;
        let mut owner = diag_step("FIXTURE_OWNER", || CleanupAnchor::file(input, OwnerAcl::new()?))?;
        let result = (|| {
            diag_step("INSTALL_ANCHOR", || owner.install_anchor(deadline()))?;
            diag_step("LIVE_ID_PAIR", || {
                let hold = owner.hold.as_ref().ok_or("Diagnostic hold unavailable")?;
                let anchor = owner.anchor.as_ref().ok_or("Diagnostic anchor unavailable")?;
                require(file_identity(hold)? == file_identity(anchor)?, "Diagnostic live identity differs")
            })?;
            diag_step("DATA_HOLD_DELETE_REFUSAL", || {
                let hold = owner.hold.as_ref().ok_or("Diagnostic hold unavailable")?;
                require(reopen(hold, GENERIC_READ | DELETE, 0, TargetKind::File).is_err(),
                    "Diagnostic ordinary hold did not deny exclusive reopen")
            })?;
            diag_step("RELEASE_DATA_HOLD", || owner.release_data_hold())?;
            diag_step("ANCHOR_RETAINED", || {
                let anchor = owner.anchor.as_ref().ok_or("Diagnostic anchor unavailable")?;
                require(owner.hold.is_none() && file_identity(anchor)? == id,
                    "Diagnostic anchor identity differs")
            })?;
            diag_step("MARK_FILE_ONCE", || owner.mark_anchored(deadline()))?;
            diag_step("PENDING_STATE_GUARDS", || {
                require(owner.phase == Phase::AcceptedAwaitingAbsence &&
                    owner.marked.is_some() && owner.anchor.is_some(), "Diagnostic pending state differs")?;
                // No second mark attempt, even as a negative test in this diagnostic.
                require(owner.observe_absence().is_err(), "Diagnostic pending absence guard failed")
            })?;
            diag_step("CLOSE_MARKED_HANDLES", || owner.close_marked_handles())?;
            diag_step("OBSERVE_EXACT_ABSENCE", || owner.observe_absence())?;
            diag_step("REMOVED_STATE", || require(owner.phase == Phase::Removed &&
                matches!(fs::symlink_metadata(&path), Err(ref error) if error.raw_os_error() == Some(2)),
                "Diagnostic removed state differs"))?;
            Ok(())
        })();
        if result.is_err() {
            // Keep the exact owner/anchor in scope until the fixed failure
            // state is reported. No emergency close/mark, recursive
            // cleanup, retries or success assertion. Hosted process exit
            // closes handles; no durable quarantine or absence claim.
            diag_stage(match owner.phase {
                Phase::Held => "HOLD_STATE_HELD",
                Phase::Anchored => "HOLD_STATE_ANCHORED",
                Phase::Quarantined => "HOLD_STATE_QUARANTINED",
                Phase::AcceptedAwaitingAbsence => "HOLD_STATE_ACCEPTED_AWAITING_ABSENCE",
                Phase::Removed => "HOLD_STATE_REMOVED",
            });
        }
        // Never invoke Fixture::finish here (it would mark a second object).
        // No Drop implementation deletes either owner or fixture paths.
        result
    }

    #[test]
    fn cleanup_anchor_single_file_disposition_diagnostic() -> Result<()> {
        struct ResetDiagnostic;
        impl Drop for ResetDiagnostic {
            fn drop(&mut self) { ANCHOR_DIAGNOSTIC.with(|enabled| enabled.set(false)); }
        }
        ANCHOR_DIAGNOSTIC.with(|enabled| enabled.set(true));
        let _reset = ResetDiagnostic;
        eprintln!("\nSILENTEXEC_ANCHOR_DIAG_STAGE DIAGNOSTIC_ENTRY");
        let result = single_file_diagnostic();
        if result.is_ok() {
            eprintln!("SILENTEXEC_ANCHOR_DIAG_OUTCOME FILE_ABSENCE_CONFIRMED_ROOT_RETAINED");
            Ok(())
        } else {
            eprintln!("SILENTEXEC_ANCHOR_DIAG_OUTCOME HOLD");
            Err("Native cleanup diagnostic HOLD")
        }
    }

    #[test]
    fn cleanup_anchor_protected_file_continuity_mark_and_exact_absence() {
        let fixture = Fixture::new();
        let (path, id) = fixture.file_at(&fixture.root.path);
        let mut owner = fixture_file(&path, id);
        owner.install_anchor(deadline()).unwrap();
        assert!(file_identity(owner.hold.as_ref().unwrap()).unwrap() ==
            file_identity(owner.anchor.as_ref().unwrap()).unwrap());
        // Actual incompatible DELETE reopen while the ordinary data hold
        // is live. Do not invoke any path-based deletion in the fixture.
        assert!(reopen(owner.hold.as_ref().unwrap(), GENERIC_READ | DELETE, 0, TargetKind::File).is_err());
        owner.release_data_hold().unwrap();
        assert!(owner.hold.is_none() && file_identity(owner.anchor.as_ref().unwrap()).unwrap() == id);
        owner.mark_anchored(deadline()).unwrap();
        assert_eq!(owner.phase, Phase::AcceptedAwaitingAbsence);
        assert!(owner.marked.is_some() && owner.anchor.is_some());
        assert!(owner.observe_absence().is_err()); // cannot claim absence before actual close
        assert!(owner.mark_anchored(deadline()).is_err());
        assert!(owner.retry_mark_with_fresh_proof(deadline()).is_err());
        owner.close_marked_handles().unwrap();
        owner.observe_absence().unwrap();
        assert_eq!(owner.phase, Phase::Removed);
        assert!(matches!(fs::symlink_metadata(&path), Err(ref error) if error.raw_os_error() == Some(2)));
        drop(owner);
        fixture.finish();
    }

    #[test]
    fn cleanup_anchor_actual_share_blocker_retains_live_anchor_then_explicit_retry() {
        let fixture = Fixture::new();
        let (path, id) = fixture.file_at(&fixture.root.path);
        let mut owner = fixture_file(&path, id);
        owner.install_anchor(deadline()).unwrap();
        // Real incompatible read handle, shares READ but denies DELETE.
        let blocker = open_held(&path, false).unwrap();
        assert!(file_identity(&blocker).unwrap() == id);
        owner.release_data_hold().unwrap();
        assert_eq!(owner.mark_anchored(deadline()).err(), Some("Native cleanup handle reopen failed"));
        assert_eq!(owner.phase, Phase::Quarantined);
        assert!(owner.marked.is_none() && file_identity(owner.anchor.as_ref().unwrap()).unwrap() == id);
        assert_eq!(fs::read(&path).unwrap(), FIXTURE_BYTES);
        assert!(owner.mark_anchored(deadline()).is_err());
        drop(blocker);
        owner.retry_mark_with_fresh_proof(deadline()).unwrap();
        owner.close_marked_handles().unwrap();
        owner.observe_absence().unwrap();
        drop(owner);
        fixture.finish();
    }

    #[test]
    fn cleanup_anchor_actual_rename_and_replacement_refused_both_preserved() {
        let fixture = Fixture::new();
        let (path, id) = fixture.file_at(&fixture.root.path);
        let mut owner = fixture_file(&path, id);
        owner.install_anchor(deadline()).unwrap();
        owner.release_data_hold().unwrap();
        let renamed = fixture.root.path.join("original-renamed.bin");
        // The metadata-only SHARE_ALL anchor keeps identity, not namespace.
        // Actual namespace mutation must be rejected by same-handle path proof.
        fs::rename(&path, &renamed).unwrap();
        let (replacement, replacement_id) = fixture.file_at(&fixture.root.path);
        assert_eq!(replacement, path);
        assert!(replacement_id != id && file_identity(owner.anchor.as_ref().unwrap()).unwrap() == id);
        assert!(owner.mark_anchored(deadline()).is_err());
        assert_eq!(owner.phase, Phase::Quarantined);
        assert!(owner.marked.is_none() && file_identity(owner.anchor.as_ref().unwrap()).unwrap() == id);
        assert_eq!(fs::read(&path).unwrap(), FIXTURE_BYTES);
        assert_eq!(fs::read(&renamed).unwrap(), FIXTURE_BYTES);
        // Independently owned, intentionally created fixture replacement;
        // exact separate identity, same qualified route, never path delete.
        let mut replacement = fixture_file(&path, replacement_id);
        remove(&mut replacement);
        drop(replacement);
        fs::rename(&renamed, &path).unwrap();
        owner.retry_mark_with_fresh_proof(deadline()).unwrap();
        owner.close_marked_handles().unwrap();
        owner.observe_absence().unwrap();
        drop(owner);
        fixture.finish();
    }

    #[test]
    fn cleanup_anchor_actual_protected_directory_empty_and_nonempty_refusal() {
        let fixture = Fixture::new();
        let empty = create_private_dir(&fixture.root.path.join("empty"), &fixture.acl).unwrap();
        let ancestors = hold_parent(&fixture.root.path).unwrap();
        let mut owner = CleanupAnchor::directory(empty, ancestors, OwnerAcl::new().unwrap()).unwrap();
        remove(&mut owner);
        drop(owner);

        let nonempty = create_private_dir(&fixture.root.path.join("nonempty"), &fixture.acl).unwrap();
        let (unknown, unknown_id) = fixture.file_at(&nonempty.path);
        let ancestors = hold_parent(&fixture.root.path).unwrap();
        let mut owner = CleanupAnchor::directory(nonempty, ancestors, OwnerAcl::new().unwrap()).unwrap();
        owner.install_anchor(deadline()).unwrap();
        owner.release_data_hold().unwrap();
        assert_eq!(owner.mark_anchored(deadline()).err(), Some("Native cleanup directory contains entry"));
        assert_eq!(owner.phase, Phase::Quarantined);
        assert!(owner.marked.is_none());
        assert_eq!(fs::read(&unknown).unwrap(), FIXTURE_BYTES);
        // This separately created exact fixture file survived the directory
        // refusal. Admit its exact tracked ID, then remove only by the
        // same continuity primitive, not through directory recursion.
        let mut known_fixture = fixture_file(&unknown, unknown_id);
        remove(&mut known_fixture);
        drop(known_fixture);
        owner.retry_mark_with_fresh_proof(deadline()).unwrap();
        owner.close_marked_handles().unwrap();
        owner.observe_absence().unwrap();
        drop(owner);
        fixture.finish();
    }
    // Distinct boundary diagnostics only. All inputs are disposable
    // protected fixtures on the hosted test machine. No automatic cleanup
    // on failure, no untracked deletion, and no repeat of the file-only
    // success already qualified. Every outward token is a fixed category.
    fn boundary_fixture() -> Result<Fixture> {
        let parent = diag_step("FIXTURE_PARENT", || {
            let value = std::env::temp_dir().canonicalize().map_err(|_| "Diagnostic parent unavailable")?;
            let dos = value.to_str().and_then(|s| s.strip_prefix(r"\\?\"))
                .ok_or("Diagnostic parent not DOS")?;
            Ok(PathBuf::from(dos))
        })?;
        let ancestors = diag_step("FIXTURE_ANCESTORS", || hold_parent(&parent))?;
        let acl = diag_step("FIXTURE_ACL", OwnerAcl::new)?;
        let root = diag_step("FIXTURE_ROOT", || create_private_dir(
            &parent.join(format!("silentexec-cleanup-boundary-{}", nonce()?)), &acl))?;
        Ok(Fixture { root, ancestors, acl })
    }

    fn boundary_file(fixture: &Fixture, directory: &Path) -> Result<(PathBuf, FileIdentity)> {
        let path = directory.join(FIXTURE_PIN.name);
        let mut file = diag_step("FIXTURE_FILE_CREATE", || create_private_file(&path, &fixture.acl))?;
        let id = diag_step("FIXTURE_FILE_ID", || file_identity(&file))?;
        diag_step("FIXTURE_FILE_ACL", || fixture.acl.verify(&file, false))?;
        diag_step("FIXTURE_FILE_WRITE_SYNC", || {
            file.write_all(FIXTURE_BYTES).map_err(|_| "Diagnostic fixture write failed")?;
            file.sync_all().map_err(|_| "Diagnostic fixture sync failed")
        })?;
        drop(file);
        Ok((path,id))
    }

    fn boundary_file_owner(path: &Path, id: FileIdentity) -> Result<CleanupAnchor> {
        let input = diag_step("FIXTURE_FILE_ADMIT", || HeldInput::admit(path, FIXTURE_PIN, deadline()))?;
        diag_step("FIXTURE_ADMITTED_ID", || require(input.id == id, "Diagnostic admitted identity differs"))?;
        diag_step("FIXTURE_OWNER", || CleanupAnchor::file(input, OwnerAcl::new()?))
    }

    fn boundary_install(owner: &mut CleanupAnchor, id: FileIdentity) -> Result<()> {
        diag_step("INSTALL_ANCHOR", || owner.install_anchor(deadline()))?;
        diag_step("LIVE_ID_PAIR", || {
            let hold = owner.hold.as_ref().ok_or("Diagnostic hold unavailable")?;
            let anchor = owner.anchor.as_ref().ok_or("Diagnostic anchor unavailable")?;
            require(file_identity(hold)? == id && file_identity(anchor)? == id,
                "Diagnostic live identity differs")
        })
    }

    fn boundary_release(owner: &mut CleanupAnchor, id: FileIdentity) -> Result<()> {
        diag_step("RELEASE_DATA_HOLD", || owner.release_data_hold())?;
        diag_step("ANCHOR_RETAINED", || {
            let anchor = owner.anchor.as_ref().ok_or("Diagnostic anchor unavailable")?;
            require(owner.hold.is_none() && file_identity(anchor)? == id,
                "Diagnostic retained identity differs")
        })
    }

    fn boundary_complete(owner: &mut CleanupAnchor, path: &Path) -> Result<()> {
        diag_step("PENDING_STATE_GUARDS", || {
            // These exact guards from the failed combined case have no
            // native dispatch while AcceptedAwaitingAbsence. Also reject
            // premature absence while marked+anchor handles remain live.
            require(owner.phase == Phase::AcceptedAwaitingAbsence &&
                owner.marked.is_some() && owner.anchor.is_some() &&
                owner.observe_absence().is_err() &&
                owner.mark_anchored(deadline()).is_err() &&
                owner.retry_mark_with_fresh_proof(deadline()).is_err(),
                "Diagnostic pending state guard differs")
        })?;
        diag_step("CLOSE_MARKED_HANDLES", || owner.close_marked_handles())?;
        diag_step("OBSERVE_EXACT_ABSENCE", || owner.observe_absence())?;
        diag_step("REMOVED_STATE", || require(owner.phase == Phase::Removed &&
            matches!(fs::symlink_metadata(path), Err(ref error) if error.raw_os_error() == Some(2)),
            "Diagnostic removed state differs"))
    }

    fn boundary_retained_state(owner: &CleanupAnchor, result: &Result<()>) {
        if result.is_err() {
            // Report only known exact phase while the owner remains live.
            // Hosted process exit closes handles; no durable quarantine.
            diag_stage(match owner.phase {
                Phase::Held => "HOLD_STATE_HELD",
                Phase::Anchored => "HOLD_STATE_ANCHORED",
                Phase::Quarantined => "HOLD_STATE_QUARANTINED",
                Phase::AcceptedAwaitingAbsence => "HOLD_STATE_ACCEPTED_AWAITING_ABSENCE",
                Phase::Removed => "HOLD_STATE_REMOVED",
            });
        }
    }

    fn boundary_refused_mark(owner: &mut CleanupAnchor, expected: &'static str) -> Result<()> {
        struct ResetForbid(bool);
        impl Drop for ResetForbid {
            fn drop(&mut self) { ANCHOR_DIAGNOSTIC_FORBID_DISPOSITION.with(|flag| flag.set(self.0)); }
        }
        let _reset = ResetForbid(ANCHOR_DIAGNOSTIC_FORBID_DISPOSITION.with(|flag| flag.replace(true)));
        require(owner.mark_anchored(deadline()).err() == Some(expected),
            "Diagnostic refusal boundary differs")
    }

    fn boundary_exact_file(path: &Path, id: FileIdentity, acl: &OwnerAcl) -> Result<()> {
        let held = open_held(path, false)?;
        require(file_identity(&held)? == id, "Diagnostic preserved file identity differs")?;
        require_single_link(&held)?;
        acl.verify(&held,false)?;
        check_file_bytes(&held,deadline())
    }

    fn boundary_run(entry: &'static str, success: &'static str,
        body: impl FnOnce() -> Result<()>) -> Result<()> {
        struct ResetDiagnostic;
        impl Drop for ResetDiagnostic {
            fn drop(&mut self) {
                ANCHOR_DIAGNOSTIC.with(|enabled| enabled.set(false));
                ANCHOR_DIAGNOSTIC_FORBID_DISPOSITION.with(|flag| flag.set(false));
            }
        }
        ANCHOR_DIAGNOSTIC.with(|enabled| enabled.set(true));
        ANCHOR_DIAGNOSTIC_FORBID_DISPOSITION.with(|flag| flag.set(false));
        let _reset = ResetDiagnostic;
        eprintln!("\nSILENTEXEC_ANCHOR_DIAG_STAGE {entry}");
        match body() {
            Ok(()) => { eprintln!("SILENTEXEC_ANCHOR_DIAG_OUTCOME {success}"); Ok(()) },
            Err(_) => { eprintln!("SILENTEXEC_ANCHOR_DIAG_OUTCOME HOLD"); Err("Native cleanup boundary diagnostic HOLD") },
        }
    }

    #[test]
    fn cleanup_anchor_empty_root_parent_chain_disposition_diagnostic() -> Result<()> {
        boundary_run("EMPTY_ROOT_DIAGNOSTIC_ENTRY","EMPTY_ROOT_ABSENCE_CONFIRMED",|| {
            // This exact root is newly created empty; no previously
            // successful file diagnostic or file disposition is repeated.
            // It isolates Fixture::finish's directory-only operation.
            let fixture = boundary_fixture()?;
            let path = fixture.root.path.clone();
            let id = fixture.root.id;
            diag_step("ROOT_EMPTY_INITIAL", || require(directory_names(&path)?.is_empty(),
                "Diagnostic fresh root not empty"))?;
            let Fixture { root, ancestors, acl } = fixture;
            let mut owner = diag_step("DIRECTORY_OWNER", || CleanupAnchor::directory(root,ancestors,acl))?;
            let result = (|| {
                diag_step("ROOT_PARENT_BEFORE", || owner.verify_parent())?;
                boundary_install(&mut owner,id)?;
                diag_step("DIRECTORY_HOLD_DELETE_REFUSAL", || {
                    let hold = owner.hold.as_ref().ok_or("Diagnostic hold unavailable")?;
                    require(reopen(hold, GENERIC_READ | DELETE, 0, TargetKind::Directory).is_err(),
                        "Diagnostic directory hold did not deny exclusive reopen")
                })?;
                boundary_release(&mut owner,id)?;
                // At most one accepted directory disposition, no retry.
                diag_step("MARK_EMPTY_ROOT_ONCE", || owner.mark_anchored(deadline()))?;
                boundary_complete(&mut owner,&path)?;
                diag_step("ROOT_PARENT_AFTER_ABSENCE", || owner.verify_parent())?;
                Ok(())
            })();
            boundary_retained_state(&owner,&result);
            result
        })
    }

    #[test]
    fn cleanup_anchor_actual_share_blocker_boundary_diagnostic() -> Result<()> {
        boundary_run("SHARE_BLOCKER_DIAGNOSTIC_ENTRY","SHARE_BLOCKER_RETRY_ABSENCE_CONFIRMED_ROOT_RETAINED", || {
            let fixture = boundary_fixture()?;
            let (path,id) = boundary_file(&fixture,&fixture.root.path)?;
            let mut owner = boundary_file_owner(&path,id)?;
            let result = (|| {
                boundary_install(&mut owner,id)?;
                let blocker = diag_step("BLOCKER_OPEN_EXACT", || {
                    let file = open_held(&path,false)?;
                    require(file_identity(&file)? == id, "Diagnostic blocker identity differs")?;
                    Ok(file)
                })?;
                boundary_release(&mut owner,id)?;
                // Concrete incompatible sharing failure only; no accepted
                // disposition from this attempt. Outer gate checks Win32 32.
                diag_step("BLOCKED_MARK_REFUSAL", || boundary_refused_mark(
                    &mut owner,"Native cleanup handle reopen failed"))?;
                diag_step("BLOCKED_ANCHOR_RETAINED", || {
                    let anchor = owner.anchor.as_ref().ok_or("Diagnostic blocked anchor unavailable")?;
                    require(owner.phase == Phase::Quarantined && owner.marked.is_none() &&
                        owner.hold.is_none() && file_identity(anchor)? == id &&
                        file_identity(&blocker)? == id, "Diagnostic blocked identity differs")?;
                    boundary_exact_file(&path,id,&fixture.acl)
                })?;
                diag_step("BLOCKED_IMPLICIT_RETRY_REFUSAL", || require(
                    owner.mark_anchored(deadline()).is_err(), "Diagnostic implicit retry accepted"))?;
                drop(blocker);
                diag_step("BLOCKER_RELEASED", || {
                    let anchor = owner.anchor.as_ref().ok_or("Diagnostic released anchor unavailable")?;
                    require(file_identity(anchor)? == id, "Diagnostic released identity differs")
                })?;
                // One explicit fresh proof distinct from the refused
                // attempt. At most one accepted file disposition.
                diag_step("BLOCKER_EXPLICIT_FRESH_MARK", || owner.retry_mark_with_fresh_proof(deadline()))?;
                boundary_complete(&mut owner,&path)?;
                diag_step("BLOCKER_ROOT_RETAINED", || fixture.root.verify())?;
                Ok(())
            })();
            boundary_retained_state(&owner,&result);
            // Root intentionally retained to isolate this distinct case.
            result
        })
    }

    #[test]
    fn cleanup_anchor_actual_rename_replacement_boundary_diagnostic() -> Result<()> {
        boundary_run("RENAME_REPLACEMENT_DIAGNOSTIC_ENTRY","RENAME_REPLACEMENT_REFUSED_BOTH_PRESERVED",|| {
            let fixture = boundary_fixture()?;
            let (path,id) = boundary_file(&fixture,&fixture.root.path)?;
            let mut owner = boundary_file_owner(&path,id)?;
            let result = (|| {
                boundary_install(&mut owner,id)?;
                boundary_release(&mut owner,id)?;
                let renamed = fixture.root.path.join("original-renamed.bin");
                diag_step("RENAME_TARGET_INITIAL_ABSENCE", || require(
                    matches!(fs::symlink_metadata(&renamed), Err(ref error) if error.raw_os_error() == Some(2)),
                    "Diagnostic rename target already present"))?;
                diag_step("RENAME_ORIGINAL_ACTUAL", || {
                    fs::rename(&path,&renamed).map_err(|error| {
                        if let Some(code) = error.raw_os_error() { diag_win32("RENAME_ORIGINAL_ACTUAL",code as u32); }
                        "Diagnostic rename failed"
                    })
                })?;
                let (replacement,replacement_id) = boundary_file(&fixture,&fixture.root.path)?;
                diag_step("REPLACEMENT_DISTINCT_ID", || {
                    let anchor = owner.anchor.as_ref().ok_or("Diagnostic renamed anchor unavailable")?;
                    require(replacement == path && replacement_id != id && file_identity(anchor)? == id,
                        "Diagnostic replacement identity differs")
                })?;
                // Same live original is now at the wrong exact path. The
                // refused attempt must never reach native disposition.
                diag_step("RENAMED_MARK_REFUSAL", || boundary_refused_mark(
                    &mut owner,"Native cleanup final handle path differs"))?;
                diag_step("RENAMED_BOTH_PRESERVED", || {
                    let anchor = owner.anchor.as_ref().ok_or("Diagnostic renamed anchor unavailable")?;
                    require(owner.phase == Phase::Quarantined && owner.marked.is_none() &&
                        owner.hold.is_none() && file_identity(anchor)? == id,
                        "Diagnostic renamed anchor state differs")?;
                    boundary_exact_file(&renamed,id,&fixture.acl)?;
                    boundary_exact_file(&replacement,replacement_id,&fixture.acl)?;
                    fixture.root.verify()
                })?;
                Ok(())
            })();
            boundary_retained_state(&owner,&result);
            // Both separately owned inert objects intentionally retained,
            // no path delete, no rename back, no second mark and no root
            // closure in this diagnostic.
            result
        })
    }

    #[test]
    fn cleanup_anchor_actual_nonempty_directory_boundary_diagnostic() -> Result<()> {
        boundary_run("NONEMPTY_DIRECTORY_DIAGNOSTIC_ENTRY","NONEMPTY_DIRECTORY_REFUSED_CHILD_PRESERVED",|| {
            let fixture = boundary_fixture()?;
            let directory = diag_step("NONEMPTY_DIRECTORY_CREATE", || create_private_dir(
                &fixture.root.path.join("nonempty"), &fixture.acl))?;
            let id = directory.id;
            let (child,child_id) = boundary_file(&fixture,&directory.path)?;
            let ancestors = diag_step("NONEMPTY_ANCESTORS", || hold_parent(&fixture.root.path))?;
            let mut owner = diag_step("DIRECTORY_OWNER", || CleanupAnchor::directory(directory,ancestors,OwnerAcl::new()?))?;
            let result = (|| {
                boundary_install(&mut owner,id)?;
                boundary_release(&mut owner,id)?;
                // The real same-handle directory enumeration must reject
                // the actual non-dot child before any disposition is sent.
                diag_step("NONEMPTY_MARK_REFUSAL", || boundary_refused_mark(
                    &mut owner,"Native cleanup directory contains entry"))?;
                diag_step("NONEMPTY_CHILD_PRESERVED", || {
                    let anchor = owner.anchor.as_ref().ok_or("Diagnostic nonempty anchor unavailable")?;
                    require(owner.phase == Phase::Quarantined && owner.marked.is_none() &&
                        owner.hold.is_none() && file_identity(anchor)? == id,
                        "Diagnostic nonempty retained state differs")?;
                    owner.verify_parent()?;
                    boundary_exact_file(&child,child_id,&fixture.acl)?;
                    fixture.root.verify()
                })?;
                Ok(())
            })();
            boundary_retained_state(&owner,&result);
            // No deletion of child or directory, retry, or root closure.
            result
        })
    }

}

#[path = "chat_native_auth_fixture.rs"]
mod auth_fixture;
