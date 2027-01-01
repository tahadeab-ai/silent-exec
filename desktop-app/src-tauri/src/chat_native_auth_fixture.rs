//! Test-only Windows synthetic credentials. No runtime, chat, IPC, user
//! credentials, durable journal, process settlement permit or directory
//! deletion. The root is deterministic and never silently adopted.
use super::*;

const ROOT_NAME: &str = "silentexec-native-auth-synthetic-v1";
const KEY_NAME: &str = "llama-owned-key.txt";
const HEADER_NAME: &str = "llama-owned-header.txt";
const HEX: &[u8; 16] = b"0123456789abcdef";
const HEADER_PREFIX: &[u8; 22] = b"Authorization: Bearer ";
const KEY_SIZE: usize = 65;
const HEADER_SIZE: usize = 87;

struct Secret<const N: usize>(Box<[u8; N]>);
impl<const N: usize> Secret<N> {
    fn zero() -> Self { Self(Box::new([0; N])) }
}
impl<const N: usize> Drop for Secret<N> {
    fn drop(&mut self) {
        for byte in self.0.iter_mut() {
            // Best effort: do not claim elimination of all compiler,
            // filesystem or OS copies.
            unsafe { std::ptr::write_volatile(byte, 0) };
        }
        std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
    }
}
#[derive(Clone, Copy)]
enum Role { Key, Header }
impl Role {
    fn name(self) -> &'static str {
        match self { Self::Key => KEY_NAME, Self::Header => HEADER_NAME }
    }
    fn len(self) -> usize {
        match self { Self::Key => KEY_SIZE, Self::Header => HEADER_SIZE }
    }
}
pub(super) struct AuthEvidence {
    role: Role,
    bytes: Secret<HEADER_SIZE>,
}
impl AuthEvidence {
    fn actual(&self) -> &[u8] { &self.bytes.0[..self.role.len()] }
    pub(super) fn verify(&self, path: &Path, file: &File, deadline: Instant) -> Result<()> {
        require(path.file_name() == Some(OsStr::new(self.role.name())),
            "Synthetic auth name differs")?;
        require(Instant::now() < deadline, "Synthetic auth deadline exceeded")?;
        require(file.metadata().map_err(|_| "Synthetic auth metadata unavailable")?.len() == self.role.len() as u64,
            "Synthetic auth size differs")?;
        let mut observed = Secret::<HEADER_SIZE>::zero();
        let mut reader = file.try_clone().map_err(|_| "Synthetic auth read handle unavailable")?;
        reader.seek(SeekFrom::Start(0)).map_err(|_| "Synthetic auth seek failed")?;
        reader.read_exact(&mut observed.0[..self.role.len()]).map_err(|_| "Synthetic auth read failed")?;
        let mut extra = Secret::<1>::zero();
        require(reader.read(&mut extra.0[..]).map_err(|_| "Synthetic auth EOF unavailable")? == 0,
            "Synthetic auth trailing bytes")?;
        require(self.actual() == &observed.0[..self.role.len()], "Synthetic auth bytes differ")?;
        require(Instant::now() < deadline, "Synthetic auth deadline exceeded")
    }
}
fn evidence_pair() -> Result<[AuthEvidence; 2]> {
    let mut random = Secret::<32>::zero();
    require(unsafe { BCryptGenRandom(null_mut(), random.0.as_mut_ptr(), 32, 2) } == 0,
        "Synthetic auth randomness unavailable")?;
    let mut key = AuthEvidence { role: Role::Key, bytes: Secret::zero() };
    for (i, b) in random.0.iter().copied().enumerate() {
        key.bytes.0[2*i] = HEX[(b >> 4) as usize];
        key.bytes.0[2*i+1] = HEX[(b & 15) as usize];
    }
    key.bytes.0[64] = b'\n';
    let mut header = AuthEvidence { role: Role::Header, bytes: Secret::zero() };
    header.bytes.0[..HEADER_PREFIX.len()].copy_from_slice(HEADER_PREFIX);
    header.bytes.0[HEADER_PREFIX.len()..].copy_from_slice(key.actual());
    Ok([key, header])
}

struct Pending {
    // Every successful CREATE_NEW is recorded before any other fallible
    // operation. A failed proof retains every acquired handle in this slot.
    file: Option<File>,
    bridge: Option<File>,
    id: Option<FileIdentity>,
    evidence: AuthEvidence,
}
enum Entry { Pending(Pending), Ready(CleanupAnchor) }
#[derive(Clone, Copy, PartialEq, Eq)]
enum State { Idle, Preparing, Ready, Reconciling, Quarantined }
struct AuthWorkspace {
    root: HeldDir,
    ancestors: Vec<HeldDir>,
    acl: OwnerAcl,
    slots: [Option<Entry>; 2],
    state: State,
}
impl AuthWorkspace {
    fn create() -> Result<Self> {
        // Fixed fixture path, no caller input, no fallback to another root.
        let value = std::env::temp_dir().canonicalize().map_err(|_| "Synthetic auth parent unavailable")?;
        let parent = PathBuf::from(value.to_str().and_then(|s| s.strip_prefix(r"\\?\"))
            .ok_or("Synthetic auth parent not DOS")?);
        let ancestors = hold_parent(&parent)?;
        let acl = OwnerAcl::new()?;
        // Existing root (even an empty one) is refused. No durable root
        // identity exists in this fixture; no restart or crash recovery.
        let root = create_private_dir(&parent.join(ROOT_NAME), &acl)?;
        let owner = Self { root, ancestors, acl, slots: [None, None], state: State::Idle };
        owner.verify_names(&[])?;
        Ok(owner)
    }
    fn verify_root(&self) -> Result<()> {
        for (index, ancestor) in self.ancestors.iter().enumerate() {
            ancestor.verify()?;
            require(ancestor.id.volume == self.root.id.volume && ancestor.id != self.root.id &&
                self.ancestors[..index].iter().all(|p| p.id != ancestor.id),
                "Synthetic auth ancestor identity differs")?;
            if index > 0 {
                require(ancestor.path.parent() == Some(self.ancestors[index-1].path.as_path()),
                    "Synthetic auth ancestor path differs")?;
            }
        }
        require(self.root.path.file_name() == Some(OsStr::new(ROOT_NAME)) &&
            self.ancestors.last().is_some_and(|dir| self.root.path.parent() == Some(dir.path.as_path())),
            "Synthetic auth root relationship differs")?;
        self.root.verify()?;
        self.acl.verify(&self.root.file, true)
    }
    fn verify_names(&self, names: &[&str]) -> Result<()> {
        self.verify_root()?;
        // At most two names are admitted. Bound enumeration even on a
        // foreign namespace; never collect arbitrary names.
        let expected: BTreeSet<String> = names.iter().map(|name| (*name).to_owned()).collect();
        let mut seen = BTreeSet::new();
        for item in fs::read_dir(&self.root.path).map_err(|_| "Synthetic auth namespace unavailable")? {
            require(seen.len() < expected.len(), "Synthetic auth namespace differs")?;
            let name = item.map_err(|_| "Synthetic auth namespace unavailable")?.file_name();
            let name = name.into_string().map_err(|_| "Synthetic auth namespace differs")?;
            require(expected.contains(&name) && seen.insert(name), "Synthetic auth namespace differs")?;
        }
        require(seen == expected, "Synthetic auth namespace differs")
    }
    fn install(&mut self, slot: usize, evidence: AuthEvidence, deadline: Instant, stop_after_create: bool) -> Result<()> {
        let path = self.root.path.join(evidence.role.name());
        require(self.slots[slot].is_none() && Instant::now() < deadline, "Synthetic auth slot unavailable")?;
        self.verify_names(if slot == 0 { &[] } else { &[KEY_NAME] })?;
        let file = create_private_file(&path, &self.acl)?;
        self.slots[slot] = Some(Entry::Pending(Pending { file: Some(file), bridge: None, id: None, evidence }));
        let pending = match self.slots[slot].as_mut() {
            Some(Entry::Pending(pending)) => pending, _ => return Err("Synthetic auth pending owner unavailable")
        };
        let writer = pending.file.as_mut().ok_or("Synthetic auth write hold unavailable")?;
        let id = file_identity(writer)?;
        pending.id = Some(id);
        self.acl.verify(writer, false)?;
        check_identity(writer,id,TargetKind::File,&path)?;
        if stop_after_create { return Err("Synthetic auth injected Stop after create"); }
        require(Instant::now() < deadline, "Synthetic auth deadline exceeded")?;
        writer.write_all(pending.evidence.actual()).map_err(|_| "Synthetic auth write failed")?;
        writer.sync_all().map_err(|_| "Synthetic auth sync failed")?;
        pending.evidence.verify(&path,writer,deadline)?;
        self.acl.verify(writer,false)?;
        check_identity(writer,id,TargetKind::File,&path)?;
        // Maintain continuous exact identity during write→read transition.
        // Metadata anchor must coexist with the original CREATE_NEW writer.
        // If native sharing rejects it, retain all acquired handles and HOLD.
        let bridge = reopen(writer,FILE_READ_ATTRIBUTES,SHARE_ALL,TargetKind::File)?;
        pending.bridge = Some(bridge);
        let bridge = pending.bridge.as_ref().ok_or("Synthetic auth bridge unavailable")?;
        check_identity(bridge,id,TargetKind::File,&path)?;
        require(file_identity(writer)? == file_identity(bridge)?, "Synthetic auth bridge identity differs")?;
        require(Instant::now() < deadline, "Synthetic auth deadline exceeded")?;
        drop(pending.file.take());
        let reader = reopen(bridge,GENERIC_READ,1,TargetKind::File)?;
        pending.file = Some(reader);
        let reader = pending.file.as_ref().ok_or("Synthetic auth read hold unavailable")?;
        check_identity(reader,id,TargetKind::File,&path)?;
        require(file_identity(reader)? == file_identity(bridge)?, "Synthetic auth read identity differs")?;
        self.acl.verify(reader,false)?;
        pending.evidence.verify(&path,reader,deadline)?;
        // All fallible final proof is before moving the pending owner.
        let ancestors = hold_parent(&self.root.path)?;
        require(ancestors.last().is_some_and(|dir| dir.id == self.root.id),
            "Synthetic auth file parent differs")?;
        let acl = OwnerAcl::new()?;
        acl.verify(reader,false)?;
        require(Instant::now() < deadline, "Synthetic auth deadline exceeded")?;
        // This private transition is infallible after checked slot shape.
        // Keep the read handle when the metadata bridge is dropped.
        match self.slots[slot].take() {
            Some(Entry::Pending(Pending { file: Some(file), bridge, id: Some(id), evidence })) => {
                drop(bridge);
                self.slots[slot] = Some(Entry::Ready(CleanupAnchor { path, id, kind: TargetKind::File,
                    ancestors, acl, hold: Some(file), anchor: None, marked: None,
                    phase: Phase::Held, file_proof: Some(FileProof::Auth(evidence)) }));
                Ok(())
            }
            other => { self.slots[slot] = other; Err("Synthetic auth move invariant differs") }
        }
    }
    fn prepare(&mut self, deadline: Instant, stop_after_first_create: bool) -> Result<()> {
        require(self.state == State::Idle && self.slots.iter().all(Option::is_none),
            "Synthetic auth workspace unavailable")?;
        self.state = State::Preparing;
        let result = (|| {
            self.verify_names(&[])?;
            let [key, header] = evidence_pair()?;
            self.install(0,key,deadline,stop_after_first_create)?;
            self.install(1,header,deadline,false)?;
            self.verify_ready(deadline)
        })();
        self.state = if result.is_ok() { State::Ready } else { State::Quarantined };
        result
    }
    fn verify_ready(&self, deadline: Instant) -> Result<()> {
        self.verify_names(&[KEY_NAME,HEADER_NAME])?;
        let mut ids = [None,None];
        for (index, slot) in self.slots.iter().enumerate() {
            let owner = match slot { Some(Entry::Ready(owner)) => owner, _ => return Err("Synthetic auth ready owner unavailable") };
            require(owner.phase == Phase::Held && owner.anchor.is_none() && owner.marked.is_none(),
                "Synthetic auth ready phase differs")?;
            owner.verify_parent()?;
            require(owner.ancestors.last().is_some_and(|dir| dir.id == self.root.id),
                "Synthetic auth root identity differs")?;
            let file = owner.hold.as_ref().ok_or("Synthetic auth read hold unavailable")?;
            check_identity(file,owner.id,TargetKind::File,&owner.path)?;
            owner.acl.verify(file,false)?;
            owner.verify_file_bytes(file,deadline)?;
            ids[index] = Some(owner.id);
        }
        require(ids[0].is_some() && ids[0] != ids[1], "Synthetic auth file identities differ")
    }
    // No process/runtime exists in this fixture. This is not a production
    // cleanup permit. Future callers need both exact runtime/transfer reap.
    fn cleanup_no_process_fixture(&mut self, deadline: Instant) -> Result<()> {
        require(self.state == State::Ready, "Synthetic auth cleanup state differs")?;
        self.state = State::Reconciling;
        let result = (|| {
            self.verify_ready(deadline)?;
            for index in 0..2 {
                self.verify_names(if index == 0 { &[KEY_NAME,HEADER_NAME] } else { &[HEADER_NAME] })?;
                let owner = match self.slots[index].as_mut() {
                    Some(Entry::Ready(owner)) => owner, _ => return Err("Synthetic auth cleanup owner unavailable")
                };
                owner.install_anchor(deadline)?;
                owner.release_data_hold()?;
                owner.mark_anchored(deadline)?;
                owner.close_marked_handles()?;
                owner.observe_absence()?;
                require(owner.phase == Phase::Removed, "Synthetic auth absence state differs")?;
            }
            self.verify_names(&[])?;
            Ok(())
        })();
        if result.is_ok() {
            // Both exact absences verified; zero remaining file evidence.
            self.slots = [None,None];
            self.state = State::Idle;
        } else { self.state = State::Quarantined; }
        result
    }
}

fn deadline() -> Instant { Instant::now() + Duration::from_secs(20) }
fn read_holds_refuse_write_delete(owner: &AuthWorkspace) -> Result<()> {
    for slot in &owner.slots {
        let Some(Entry::Ready(entry)) = slot else { return Err("Synthetic auth ready owner unavailable"); };
        let file = entry.hold.as_ref().ok_or("Synthetic auth ready hold unavailable")?;
        for (access,stage) in [(0x4000_0000,"AUTH_WRITE_REFUSAL"),(DELETE,"AUTH_DELETE_REFUSAL")] {
            diag_stage(stage);
            let raw = unsafe { ReOpenFile(file.as_raw_handle(),access,SHARE_ALL,OPEN_REPARSE_POINT) };
            if raw.is_null() || raw as isize == -1 {
                let code = unsafe { GetLastError() };
                diag_win32(stage,code);
                require(code == 32, "Synthetic auth read hold refusal differs")?;
            } else {
                // Acquiring an unexpected handle is HOLD. Never write,
                // mark, delete or rename with that handle.
                drop(unsafe { File::from_raw_handle(raw) });
                return Err("Synthetic auth read hold did not refuse access");
            }
        }
    }
    Ok(())
}

fn exact_secret_pair(owner: &AuthWorkspace) -> Result<Secret<KEY_SIZE>> {
    let [Some(Entry::Ready(key)),Some(Entry::Ready(header))] = &owner.slots else {
        return Err("Synthetic auth pair unavailable");
    };
    let (Some(FileProof::Auth(key)),Some(FileProof::Auth(header))) = (&key.file_proof,&header.file_proof) else {
        return Err("Synthetic auth pair proof unavailable");
    };
    require(matches!(key.role,Role::Key) && matches!(header.role,Role::Header) &&
        key.actual().len() == KEY_SIZE && key.actual()[64] == b'\n' &&
        key.actual()[..64].iter().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(b)) &&
        header.actual().len() == HEADER_SIZE && &header.actual()[..22] == HEADER_PREFIX &&
        &header.actual()[22..] == key.actual(), "Synthetic auth pair format differs")?;
    let mut saved = Secret::<KEY_SIZE>::zero();
    saved.0.copy_from_slice(key.actual());
    Ok(saved)
}

#[test]
fn synthetic_auth_fixed_root_two_generations_and_partial_quarantine() -> Result<()> {
    struct Reset;
    impl Drop for Reset {
        fn drop(&mut self) { ANCHOR_DIAGNOSTIC.with(|enabled| enabled.set(false)); }
    }
    ANCHOR_DIAGNOSTIC.with(|enabled| enabled.set(true));
    let _reset = Reset;
    eprintln!("SILENTEXEC_SYNTHETIC_AUTH_ENTRY");
    let mut owner = diag_step("AUTH_FIXED_CREATE", AuthWorkspace::create)?;
    let root_id = owner.root.id;
    let result = (|| {
        diag_step("AUTH_FIRST_PREPARE", || owner.prepare(deadline(),false))?;
        let first = diag_step("AUTH_FIRST_EXACT_PAIR", || exact_secret_pair(&owner))?;
        diag_step("AUTH_FIRST_READ_HOLDS", || read_holds_refuse_write_delete(&owner))?;
        diag_step("AUTH_FIRST_CLEANUP", || owner.cleanup_no_process_fixture(deadline()))?;
        diag_step("AUTH_FIRST_ROOT_RETAINED", || {
            owner.verify_names(&[])?;
            require(owner.root.id == root_id && owner.state == State::Idle,
                "Synthetic auth root changed")
        })?;
        diag_step("AUTH_SECOND_PREPARE", || owner.prepare(deadline(),false))?;
        let second = diag_step("AUTH_SECOND_EXACT_PAIR", || exact_secret_pair(&owner))?;
        diag_step("AUTH_SECOND_READ_HOLDS", || read_holds_refuse_write_delete(&owner))?;
        diag_step("AUTH_DISTINCT_GENERATIONS", || require(first.0[..] != second.0[..],
            "Synthetic auth generation repeated"))?;
        drop(first);
        drop(second);
        diag_step("AUTH_SECOND_CLEANUP", || owner.cleanup_no_process_fixture(deadline()))?;
        diag_step("AUTH_SECOND_ROOT_RETAINED", || {
            owner.verify_names(&[])?;
            require(owner.root.id == root_id && owner.state == State::Idle,
                "Synthetic auth root changed")
        })?;
        diag_step("AUTH_PARTIAL_STOP", || require(owner.prepare(deadline(),true).err() ==
            Some("Synthetic auth injected Stop after create"), "Synthetic auth partial boundary differs"))?;
        diag_step("AUTH_PARTIAL_RETAINED", || {
            owner.verify_names(&[KEY_NAME])?;
            let Some(Entry::Pending(pending)) = &owner.slots[0] else {
                return Err("Synthetic auth partial owner unavailable");
            };
            let file = pending.file.as_ref().ok_or("Synthetic auth partial hold unavailable")?;
            require(pending.id == Some(file_identity(file)?) && pending.bridge.is_none() &&
                file.metadata().map_err(|_| "Synthetic auth partial metadata unavailable")?.len() == 0 &&
                owner.slots[1].is_none() && owner.state == State::Quarantined &&
                owner.root.id == root_id, "Synthetic auth partial owner differs")?;
            owner.acl.verify(file,false)
        })?;
        diag_step("AUTH_RETRY_BLOCKED", || require(owner.prepare(deadline(),false).is_err() &&
            owner.cleanup_no_process_fixture(deadline()).is_err(), "Synthetic auth retry not blocked"))?;
        diag_step("AUTH_EXISTING_ROOT_REFUSED", || require(AuthWorkspace::create().is_err(),
            "Synthetic auth existing root adopted"))?;
        diag_step("AUTH_FINAL_ROOT_RETAINED", || owner.verify_names(&[KEY_NAME]))?;
        Ok(())
    })();
    if result.is_ok() { eprintln!("SILENTEXEC_SYNTHETIC_AUTH_PASS_ROOT_RETAINED_PARTIAL_QUARANTINED"); }
    else { eprintln!("SILENTEXEC_SYNTHETIC_AUTH_HOLD"); }
    // No Drop cleanup. The hosted process exit closes handles, but the
    // deterministic root/partial file remain; this is not durable recovery.
    result
}

#[path = "chat_native_auth_journal.rs"]
mod auth_journal;
