//! Synthetic qualification seam for a fixed protected auth-root journal.
//! The journal itself is the exclusive Windows file-share lock. No auth
//! credentials, runtime, model, IPC, production path or activation here.
//! Never delete or adopt a second root; stale/unknown state fails closed.
use super::*;

const JOURNAL_ROOT_NAME: &str = "silentexec-native-auth-journal-synthetic-v1";
const JOURNAL_NAME: &str = "ownership-v1.bin";
const RECORD_SIZE: usize = 104;
const MAGIC: &[u8; 8] = b"SEAJv1\0\0";

#[derive(Clone, Copy, PartialEq, Eq)]
enum DurableState { Idle, Preparing, Active, Reconciling }
impl DurableState {
    fn value(self) -> u8 {
        match self { Self::Idle => 1, Self::Preparing => 2, Self::Active => 3, Self::Reconciling => 4 }
    }
    fn from_value(value: u8) -> Result<Self> {
        match value { 1 => Ok(Self::Idle), 2 => Ok(Self::Preparing), 3 => Ok(Self::Active),
            4 => Ok(Self::Reconciling), _ => Err("Journal state invalid") }
    }
}
#[derive(Clone, Copy, PartialEq, Eq)]
struct Record { state: DurableState, generation: u64 }
#[derive(Clone, Copy)]
struct Identity { parent: FileIdentity, root: FileIdentity, journal: FileIdentity }
fn put_identity(output: &mut [u8], identity: FileIdentity) {
    output[..8].copy_from_slice(&identity.volume.to_le_bytes());
    output[8..24].copy_from_slice(&identity.id);
}
fn encode(record: Record, identity: Identity) -> [u8;RECORD_SIZE] {
    let mut bytes = [0u8;RECORD_SIZE];
    bytes[..8].copy_from_slice(MAGIC);
    put_identity(&mut bytes[8..32],identity.parent);
    put_identity(&mut bytes[32..56],identity.root);
    put_identity(&mut bytes[56..80],identity.journal);
    bytes[80] = record.state.value();
    bytes[81] = !bytes[80];
    bytes[82..90].copy_from_slice(&record.generation.to_le_bytes());
    bytes[90..98].copy_from_slice(&(!record.generation).to_le_bytes());
    bytes
}
fn decode(bytes: &[u8;RECORD_SIZE], identity: Identity) -> Result<Record> {
    let state = DurableState::from_value(bytes[80])?;
    let generation = u64::from_le_bytes(bytes[82..90].try_into().map_err(|_| "Journal generation invalid")?);
    let record = Record { state, generation };
    require(encode(record,identity) == *bytes, "Journal version, identity or record integrity differs")?;
    require(state == DurableState::Idle || generation != 0, "Journal nonidle generation invalid")?;
    Ok(record)
}
fn exact_read(file: &File, identity: Identity) -> Result<Record> {
    require(file.metadata().map_err(|_| "Journal metadata unavailable")?.len() == RECORD_SIZE as u64,
        "Journal size differs")?;
    let mut reader = file.try_clone().map_err(|_| "Journal read handle unavailable")?;
    reader.seek(SeekFrom::Start(0)).map_err(|_| "Journal seek failed")?;
    let mut bytes = [0u8;RECORD_SIZE];
    reader.read_exact(&mut bytes).map_err(|_| "Journal read failed")?;
    let mut beyond = [0u8;1];
    require(reader.read(&mut beyond).map_err(|_| "Journal EOF unavailable")? == 0,
        "Journal trailing bytes")?;
    decode(&bytes,identity)
}

struct JournalLease {
    ancestors: Vec<HeldDir>,
    root: HeldDir,
    acl: OwnerAcl,
    file: File,
    identity: Identity,
    current: Record,
    quarantined: bool,
}
impl JournalLease {
    fn fixture_parent() -> Result<PathBuf> {
        let parent = std::env::temp_dir().canonicalize().map_err(|_| "Journal fixture parent unavailable")?;
        Ok(PathBuf::from(parent.to_str().and_then(|s| s.strip_prefix(r"\\?\"))
            .ok_or("Journal fixture parent not DOS")?))
    }
    fn provision_new() -> Result<Self> { Self::admit_internal(true) }
    fn open_existing() -> Result<Self> { Self::admit_internal(false) }

    fn admit_internal(allow_first_creation: bool) -> Result<Self> {
        // The only path is this private synthetic fixture's fixed location.
        // Product app-data path selection and durable schema migration are
        // separate, not caller-controlled or enabled by this test.
        let parent = Self::fixture_parent()?;
        let ancestors = hold_parent(&parent)?;
        let parent_id = ancestors.last().ok_or("Journal parent unavailable")?.id;
        let acl = OwnerAcl::new()?;
        let root_path = parent.join(JOURNAL_ROOT_NAME);
        let new = match fs::symlink_metadata(&root_path) {
            Ok(metadata) => { require(regular(&metadata,true),"Journal root not a regular directory")?; false },
            Err(error) if error.raw_os_error() == Some(2) => {
                require(allow_first_creation, "Existing journal root unavailable")?;
                true
            }
            Err(_) => return Err("Journal root observation unavailable"),
        };
        require(!allow_first_creation || new, "Journal root already exists")?;
        // A concurrent creator may win; CreateDirectoryW then refuses.
        // Never choose a suffix or retry by silently adopting that root.
        let root = if new { create_private_dir(&root_path,&acl)? } else { HeldDir::new(root_path)? };
        root.verify()?;
        acl.verify(&root.file,true)?;
        if new { exact_namespace(&root.path,&[])?; }
        else { exact_namespace(&root.path,&[JOURNAL_NAME])?; }
        let path = root.path.join(JOURNAL_NAME);
        let file = if new {
            create_private_file(&path,&acl)?
        } else {
            // Windows sharing is enforced across file handles/processes.
            // No delete sharing, no writer/reader sharing, no truncation.
            let before = fs::symlink_metadata(&path).map_err(|_| "Journal file metadata unavailable")?;
            require(regular(&before,false),"Journal file not regular")?;
            match OpenOptions::new().read(true).write(true).share_mode(0)
                .custom_flags(0x0020_0000).open(&path) {
                Ok(file) => file,
                Err(error) if error.raw_os_error() == Some(32) => return Err("Journal exclusive sharing refusal 32"),
                Err(_) => return Err("Journal exclusive file open unavailable"),
            }
        };
        let identity = Identity { parent: parent_id, root: root.id, journal: file_identity(&file)? };
        let mut lease = Self { ancestors, root, acl, file, identity,
            current: Record { state: DurableState::Idle, generation: 0 }, quarantined: false };
        lease.verify_objects()?;
        if new {
            // Record the actual first-created identities. If the write or
            // verification fails, leave this fixed root and journal as-is.
            lease.persist(lease.current)?;
        } else {
            lease.current = exact_read(&lease.file,lease.identity)?;
        }
        lease.verify_objects()?;
        require(lease.current.state == DurableState::Idle, "Journal stale nonidle state")?;
        require(exact_read(&lease.file,lease.identity)? == lease.current, "Journal state changed")?;
        Ok(lease)
    }

    fn verify_objects(&self) -> Result<()> {
        require(self.root.path.file_name() == Some(OsStr::new(JOURNAL_ROOT_NAME)) &&
            self.identity.journal.volume == self.identity.root.volume &&
            self.identity.journal != self.identity.root && self.identity.journal != self.identity.parent,
            "Journal root/file identity differs")?;
        for (index, dir) in self.ancestors.iter().enumerate() {
            dir.verify()?;
            require(dir.id.volume == self.identity.root.volume && dir.id != self.identity.root &&
                self.ancestors[..index].iter().all(|prior| prior.id != dir.id), "Journal parent identity differs")?;
            if index > 0 {
                require(dir.path.parent() == Some(self.ancestors[index-1].path.as_path()),
                    "Journal parent chain differs")?;
            }
        }
        require(self.ancestors.last().is_some_and(|dir| dir.id == self.identity.parent &&
            self.root.path.parent() == Some(dir.path.as_path())) && self.root.id == self.identity.root,
            "Journal parent/root identity differs")?;
        self.root.verify()?;
        self.acl.verify(&self.root.file,true)?;
        exact_namespace(&self.root.path,&[JOURNAL_NAME])?;
        // Do not path-reopen share-zero journal. The original live handle,
        // its full FileID, single-link state, protected ACL and canonical
        // path prove the recorded journal object; sharing denies replacement.
        check_identity(&self.file,self.identity.journal,TargetKind::File,&self.root.path.join(JOURNAL_NAME))?;
        self.acl.verify(&self.file,false)
    }

    fn persist(&mut self, next: Record) -> Result<()> {
        require(!self.quarantined, "Journal lease quarantined")?;
        // A failed write/readback never leaves this live lease usable.
        // No new file, replace, truncate, unlink or alternate root.
        let result = (|| {
            self.verify_objects()?;
            let bytes = encode(next,self.identity);
            self.file.seek(SeekFrom::Start(0)).map_err(|_| "Journal write seek failed")?;
            self.file.write_all(&bytes).map_err(|_| "Journal write failed")?;
            self.file.sync_all().map_err(|_| "Journal sync failed")?;
            require(exact_read(&self.file,self.identity)? == next,"Journal readback differs")?;
            self.verify_objects()
        })();
        if result.is_ok() { self.current = next; }
        else { self.quarantined = true; }
        result
    }

    fn begin_preparing(&mut self) -> Result<u64> {
        require(!self.quarantined && self.current.state == DurableState::Idle,
            "Journal preparation not admitted")?;
        let next = (|| {
            self.verify_objects()?;
            require(exact_read(&self.file,self.identity)? == self.current,"Journal state changed")?;
            self.current.generation.checked_add(1).ok_or("Journal generation exhausted")
        })();
        let generation = match next { Ok(generation) => generation, Err(reason) => {
            self.quarantined = true;
            return Err(reason);
        } };
        self.persist(Record { state: DurableState::Preparing, generation })?;
        // Only a durable Preparing state permits subsequent work. Active,
        // Reconciling and return to Idle need the separate exact auth and
        // process/transfer proof consumer; they cannot be dispatched here.
        Ok(generation)
    }
}

fn exact_namespace(root: &Path, allowed: &[&str]) -> Result<()> {
    let expected: BTreeSet<String> = allowed.iter().map(|name| (*name).to_owned()).collect();
    let mut names = BTreeSet::new();
    for item in fs::read_dir(root).map_err(|_| "Journal namespace unavailable")? {
        require(names.len() < expected.len(),"Journal namespace differs")?;
        let name = item.map_err(|_| "Journal namespace unavailable")?.file_name();
        let name = name.into_string().map_err(|_| "Journal namespace differs")?;
        require(expected.contains(&name) && names.insert(name),"Journal namespace differs")?;
    }
    require(names == expected,"Journal namespace differs")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{process::{Command,Stdio},thread};

    const CHILD: &str = "local_chat::native_admission::stage::cleanup_anchor::auth_fixture::auth_journal::tests::journal_exclusive_child";

    #[test]
    #[ignore = "invoked only by exact journal fixture parent with live lease"]
    fn journal_exclusive_child() -> Result<()> {
        require(std::env::var("SILENTEXEC_JOURNAL_CHILD").as_deref() == Ok("1"), "Journal child not admitted")?;
        require(JournalLease::open_existing().err() == Some("Journal exclusive sharing refusal 32"),
            "Journal cross-process lock refusal differs")?;
        eprintln!("SILENTEXEC_JOURNAL_CHILD_EXCLUSIVE_REFUSED_32");
        Ok(())
    }

    fn cross_process_refusal() -> Result<()> {
        // Exact current compiled test image only, never a runtime or caller
        // command. The hosted parent workflow holds that image throughout.
        let image = std::env::current_exe().map_err(|_| "Journal child image unavailable")?;
        require(image.is_absolute() && regular(&fs::symlink_metadata(&image).map_err(|_| "Journal child image metadata unavailable")?,false),
            "Journal child image differs")?;
        let parent = JournalLease::fixture_parent()?;
        let system_root = std::env::var_os("SystemRoot").ok_or("Journal child system root unavailable")?;
        let mut child = Command::new(&image).args([CHILD,"--exact","--ignored","--test-threads=1","--show-output"])
            .env_clear().env("SystemRoot",system_root).env("TEMP",&parent).env("TMP",&parent)
            .env("SILENTEXEC_JOURNAL_CHILD","1").stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::null())
            .spawn().map_err(|_| "Journal child start failed")?;
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            match child.try_wait() {
                Ok(Some(_)) => break,
                Ok(None) if Instant::now() < deadline => thread::sleep(Duration::from_millis(20)),
                _ => {
                    // Only the exact child process handle acquired above,
                    // no PID search, no foreign termination or retry.
                    let _ = child.kill();
                    let reap_deadline = Instant::now() + Duration::from_secs(2);
                    while Instant::now() < reap_deadline {
                        if matches!(child.try_wait(),Ok(Some(_))) { break; }
                        thread::sleep(Duration::from_millis(20));
                    }
                    return Err("Journal child bounded wait failed");
                }
            }
        }
        let output = child.wait_with_output().map_err(|_| "Journal child output unavailable")?;
        require(output.status.success() && output.stdout.len() < 4*1024,
            "Journal child exit or output bound differs")?;
        let text = std::str::from_utf8(&output.stdout).map_err(|_| "Journal child output invalid")?;
        let child_row = format!("test {CHILD} ... ok");
        let summary_prefix = "test result: ok. 1 passed; 0 failed; 0 ignored; 0 measured;";
        require(text.lines().filter(|line| *line == "running 1 test").count() == 1 &&
            text.lines().filter(|line| *line == "SILENTEXEC_JOURNAL_CHILD_EXCLUSIVE_REFUSED_32").count() == 1 &&
            text.lines().filter(|line| *line == child_row.as_str()).count() == 1 &&
            text.lines().filter(|line| line.starts_with(summary_prefix)).count() == 1,
            "Journal child exact test evidence differs")?;
        let header = format!("---- {CHILD} stdout ----");
        let success_name = format!("    {CHILD}");
        for line in text.lines() {
            require(line.trim().is_empty() || line == "running 1 test" || line == child_row.as_str() ||
                line == "successes:" || line == header.as_str() || line == success_name.as_str() ||
                line == "SILENTEXEC_JOURNAL_CHILD_EXCLUSIVE_REFUSED_32" || line.starts_with(summary_prefix),
                "Journal child unexpected output")?;
        }
        eprintln!("SILENTEXEC_JOURNAL_INTERPROCESS_EXCLUSIVE_REFUSED_32");
        Ok(())
    }

    #[test]
    fn journal_fixed_root_exclusive_owner_and_stale_restart_refusal() -> Result<()> {
        let result = (|| {
            require(JournalLease::open_existing().err() == Some("Existing journal root unavailable"),
                "Journal absent root unexpectedly adopted")?;
            let lease = JournalLease::provision_new()?;
            require(lease.current.state == DurableState::Idle && lease.current.generation == 0,
                "Journal initial state differs")?;
            let identity = lease.identity;
            eprintln!("SILENTEXEC_JOURNAL_IDLE_EXACT_ROOT_AND_FILE");
            require(JournalLease::open_existing().err() == Some("Journal exclusive sharing refusal 32"),
                "Journal independent handle refusal differs")?;
            eprintln!("SILENTEXEC_JOURNAL_SECOND_HANDLE_REFUSED_32");
            cross_process_refusal()?;
            // Clean Idle close and actual reacquire of the same original
            // root + journal identities, without file/directory deletion.
            drop(lease);
            let mut reopened = JournalLease::open_existing()?;
            require(reopened.identity.parent == identity.parent && reopened.identity.root == identity.root &&
                reopened.identity.journal == identity.journal && reopened.current.state == DurableState::Idle,
                "Journal root or file changed across idle reopen")?;
            eprintln!("SILENTEXEC_JOURNAL_IDLE_REOPEN_SAME_IDENTITIES");
            // Strict deterministic record codec refuses torn and mismatched
            // state and identity. Other known nonidle states decode but are
            // never dispatchable from admission.
            let mut torn = encode(reopened.current,identity);
            torn[81] ^= 1;
            require(decode(&torn,identity).is_err(), "Journal torn record admitted")?;
            let mut wrong_id = encode(reopened.current,identity);
            wrong_id[56] ^= 1;
            require(decode(&wrong_id,identity).is_err(), "Journal wrong identity admitted")?;
            for state in [DurableState::Active,DurableState::Reconciling] {
                let record = Record { state, generation: 1 };
                require(decode(&encode(record,identity),identity)? == record &&
                    record.state != DurableState::Idle,"Journal nonidle record admission differs")?;
            }
            eprintln!("SILENTEXEC_JOURNAL_RECORD_TORN_IDENTITY_NONIDLE_CLASSIFIED");
            require(reopened.begin_preparing()? == 1 &&
                exact_read(&reopened.file,identity)? == (Record { state: DurableState::Preparing, generation: 1 }) &&
                reopened.begin_preparing().is_err(), "Journal durable preparation differs")?;
            eprintln!("SILENTEXEC_JOURNAL_PREPARING_SYNC_READBACK_RETRY_REFUSED");
            let path = reopened.root.path.clone();
            drop(reopened);
            require(JournalLease::open_existing().err() == Some("Journal stale nonidle state") &&
                JournalLease::provision_new().err() == Some("Journal root already exists"),
                "Journal stale restart admitted")?;
            eprintln!("SILENTEXEC_JOURNAL_STALE_RESTART_REFUSED");
            // Leave one unknown synthetic fixture object in the same root.
            // Reopening must reject its namespace before adopting journal.
            let acl = OwnerAcl::new()?;
            let root = HeldDir::new(path)?;
            require(root.id == identity.root,"Journal root identity changed")?;
            let mut extra = create_private_file(&root.path.join("unknown.bin"),&acl)?;
            let extra_id = file_identity(&extra)?;
            extra.write_all(b"retained fixture").map_err(|_| "Journal unknown fixture write failed")?;
            extra.sync_all().map_err(|_| "Journal unknown fixture sync failed")?;
            drop(extra);
            require(JournalLease::open_existing().err() == Some("Journal namespace differs"),
                "Journal unknown namespace admitted")?;
            let extra = open_held(&root.path.join("unknown.bin"),false)?;
            require(file_identity(&extra)? == extra_id &&
                fs::read(root.path.join("unknown.bin")).map_err(|_| "Journal unknown fixture unavailable")? == b"retained fixture",
                "Journal unknown fixture changed")?;
            // Verify original journal identity and exact stale record remain
            // without assuming access to a live previous process.
            let file = OpenOptions::new().read(true).write(true).share_mode(0)
                .custom_flags(0x0020_0000).open(root.path.join(JOURNAL_NAME))
                .map_err(|_| "Journal fixture final open failed")?;
            require(file_identity(&file)? == identity.journal &&
                exact_read(&file,identity)? == (Record { state: DurableState::Preparing, generation: 1 }),
                "Journal stale object changed")?;
            acl.verify(&root.file,true)?;
            acl.verify(&file,false)?;
            eprintln!("SILENTEXEC_JOURNAL_UNKNOWN_NAMESPACE_REFUSED_ORIGINALS_RETAINED");
            Ok(())
        })();
        if result.is_ok() { eprintln!("SILENTEXEC_JOURNAL_PASS_ROOT_RETAINED_NO_RECOVERY"); }
        else { eprintln!("SILENTEXEC_JOURNAL_HOLD"); }
        result
    }
}
