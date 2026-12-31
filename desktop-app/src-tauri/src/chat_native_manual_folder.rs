//! Test-only manual runtime-folder admission and private staging.
//! Tiny compile-time synthetic inventory ONLY: no real binaries, picker,
//! user files, ZIP parser, download, launch, production state or IPC.
use super::*;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Role { Server, Dll, Notice, Ignore }

#[derive(Clone, Copy)]
struct Entry {
    pin: Pin,
    role: Role,
}
const fn fake_pe(dll: bool) -> [u8; 96] {
    // Inert header-only test bytes, not a runnable executable.
    let mut bytes = [0u8; 96];
    bytes[0] = b'M'; bytes[1] = b'Z'; bytes[60] = 64;
    bytes[64] = b'P'; bytes[65] = b'E';
    bytes[68] = 0x64; bytes[69] = 0x86; bytes[70] = 1;
    bytes[84] = 2; bytes[86] = 2;
    bytes[87] = if dll { 0x20 } else { 0 };
    bytes[88] = 0x0b; bytes[89] = 2;
    bytes
}
const SERVER_BYTES: [u8; 96] = fake_pe(false);
const DLL_BYTES: [u8; 96] = fake_pe(true);
const NOTICE_BYTES: &[u8] = b"Synthetic license notice only.\n";
const IGNORE_BYTES: &[u8] = b"Inert ignored data.\n";
const ENTRIES: [Entry; 4] = [
    Entry { pin: Pin { name: "fixture-server.exe", size: 96, magic: b"MZ",
        sha: "79f35a6308413b1c1bd58ed9e1f21369d7f6cce9d360bd1e00195a40e841cf53" }, role: Role::Server },
    Entry { pin: Pin { name: "fixture-core.dll", size: 96, magic: b"MZ",
        sha: "8a79365313164af52c18447c86069a6fa037ece45db079e6b8c25a5ac3df7056" }, role: Role::Dll },
    Entry { pin: Pin { name: "LICENSE-fixture", size: 31, magic: b"Synthetic",
        sha: "8d96d7018954b11123c3ae075206d50b8ebce403218579b8f222f4293b1e9bd9" }, role: Role::Notice },
    Entry { pin: Pin { name: "ignored-fixture.exe", size: 20, magic: b"Inert",
        sha: "36bf81ba6a5dfd9ab06f735358578ce81f1343e789fd073991aefec3a1c9915e" }, role: Role::Ignore },
];

fn folder_names(path: &Path) -> Result<BTreeSet<String>> {
    // Bound full flat namespace, no recursion or path supplied by a member.
    let mut names = BTreeSet::new();
    for item in fs::read_dir(path).map_err(|_| "Runtime fixture directory unavailable")? {
        require(names.len() < ENTRIES.len(), "Runtime fixture namespace exceeds bound")?;
        let item = item.map_err(|_| "Runtime fixture entry unavailable")?;
        let name = item.file_name().into_string().map_err(|_| "Runtime fixture entry invalid")?;
        require(safe_part(&name) && names.insert(name), "Runtime fixture entry invalid")?;
    }
    Ok(names)
}
fn pin_matches(actual: Pin, expected: Pin) -> bool {
    actual.name == expected.name && actual.size == expected.size &&
        actual.sha == expected.sha && actual.magic == expected.magic
}
fn expected_names(all: bool) -> BTreeSet<String> {
    ENTRIES.iter().filter(|entry| all || entry.role != Role::Ignore)
        .map(|entry| entry.pin.name.to_owned()).collect()
}
fn check_pe(input: &HeldInput, role: Role) -> Result<()> {
    if !matches!(role, Role::Server | Role::Dll) { return Ok(()); }
    // Header-only sanity check on already exact-pinned held synthetic bytes;
    // no loader, executable test or native runtime capability.
    let mut reader = input.file.try_clone().map_err(|_| "Runtime fixture handle clone failed")?;
    reader.seek(SeekFrom::Start(0)).map_err(|_| "Runtime fixture PE seek failed")?;
    let mut prefix = [0u8; 96];
    reader.read_exact(&mut prefix).map_err(|_| "Runtime fixture PE header unavailable")?;
    require(&prefix[..2] == b"MZ", "Runtime fixture PE magic invalid")?;
    let offset = u32::from_le_bytes(prefix[60..64].try_into().map_err(|_| "Runtime fixture PE offset invalid")?) as usize;
    require((64..=prefix.len()-26).contains(&offset), "Runtime fixture PE offset invalid")?;
    require(&prefix[offset..offset+4] == b"PE\0\0", "Runtime fixture PE signature invalid")?;
    let word = |start: usize| u16::from_le_bytes([prefix[start], prefix[start+1]]);
    let optional = word(offset+20) as usize;
    let characteristics = word(offset+22);
    require(word(offset+4) == 0x8664 && word(offset+6) > 0 &&
        optional >= 2 && offset+24+optional <= prefix.len() &&
        word(offset+24) == 0x020b && characteristics & 2 != 0 &&
        (characteristics & 0x2000 != 0) == (role == Role::Dll),
        "Runtime fixture PE kind invalid")
}

struct AdmittedFolder {
    root: Vec<HeldDir>,
    files: Vec<HeldInput>,
}
impl AdmittedFolder {
    fn path(&self) -> Result<&Path> {
        self.root.last().map(|dir| dir.path.as_path()).ok_or("Runtime fixture root unavailable")
    }
    fn admit(path: &Path, deadline: Instant, mut checkpoint: impl FnMut() -> Result<()>) -> Result<Self> {
        checkpoint()?;
        require(Instant::now() < deadline, "Runtime fixture deadline exceeded")?;
        let root = hold_parent(path)?;
        let selected = root.last().ok_or("Runtime fixture root unavailable")?;
        require(folder_names(&selected.path)? == expected_names(true), "Runtime fixture namespace differs")?;
        let mut files: Vec<HeldInput> = Vec::with_capacity(ENTRIES.len());
        for entry in ENTRIES {
            checkpoint()?;
            require(Instant::now() < deadline, "Runtime fixture deadline exceeded")?;
            require(folder_names(&selected.path)? == expected_names(true), "Runtime fixture namespace differs")?;
            let file = HeldInput::admit_checked(&selected.path.join(entry.pin.name), entry.pin, deadline, &mut checkpoint)?;
            require(file.ancestors.last().is_some_and(|dir| dir.id == selected.id) &&
                files.iter().all(|prior| prior.id != file.id), "Runtime fixture file identity differs")?;
            check_pe(&file, entry.role)?;
            files.push(file);
        }
        let source = Self { root, files };
        source.verify()?;
        checkpoint()?;
        require(Instant::now() < deadline, "Runtime fixture deadline exceeded")?;
        Ok(source)
    }
    fn verify(&self) -> Result<()> {
        require(self.files.len() == ENTRIES.len(), "Runtime fixture file count differs")?;
        for dir in &self.root { dir.verify()?; }
        let path = self.path()?;
        let root = self.root.last().ok_or("Runtime fixture root unavailable")?;
        require(folder_names(path)? == expected_names(true), "Runtime fixture namespace differs")?;
        for (index, (file, entry)) in self.files.iter().zip(ENTRIES).enumerate() {
            file.verify()?;
            require(pin_matches(file.pin, entry.pin) && file.path == path.join(entry.pin.name) &&
                file.ancestors.last().is_some_and(|dir| dir.id == root.id) &&
                self.files[..index].iter().all(|prior| prior.id != file.id),
                "Runtime fixture file identity differs")?;
        }
        Ok(())
    }
}

struct FolderStage {
    parent: Vec<HeldDir>,
    root: HeldDir,
    child: HeldDir,
    acl: OwnerAcl,
    created: [Option<FileIdentity>; ENTRIES.len()],
    attempted: bool,
}
impl FolderStage {
    fn create(parent_path: &Path) -> Result<Self> {
        let parent = hold_parent(parent_path)?;
        let acl = OwnerAcl::new()?;
        let root = create_private_dir(&parent_path.join(format!("silentexec-folder-{}", nonce()?)), &acl)?;
        let child = create_private_dir(&root.path.join(format!("fixture-{}", nonce()?)), &acl)?;
        let stage = Self { parent, root, child, acl, created: [None; ENTRIES.len()], attempted: false };
        stage.verify_root()?;
        require(folder_names(&stage.child.path)?.is_empty(), "Runtime fixture stage not empty")?;
        Ok(stage)
    }
    fn verify_root(&self) -> Result<()> {
        for dir in &self.parent { dir.verify()?; }
        self.root.verify()?;
        self.child.verify()?;
        self.acl.verify(&self.root.file, true)?;
        self.acl.verify(&self.child.file, true)?;
        require(self.parent.last().is_some_and(|dir| self.root.path.parent() == Some(dir.path.as_path())) &&
            self.child.path.parent() == Some(self.root.path.as_path()) &&
            self.root.id.volume == self.parent[0].id.volume && self.child.id.volume == self.root.id.volume,
            "Runtime fixture stage ownership differs")?;
        // The existing archive stage uses a small bound; one child only.
        let name = self.child.path.file_name().and_then(OsStr::to_str).ok_or("Runtime fixture child name invalid")?;
        require(directory_names(&self.root.path)? == BTreeSet::from([name.to_owned()]),
            "Runtime fixture stage root namespace differs")
    }
    fn tracked_names(&self) -> BTreeSet<String> {
        ENTRIES.iter().zip(self.created.iter()).filter_map(|(entry, id)| id.map(|_| entry.pin.name.to_owned())).collect()
    }
    fn stage<'a>(&'a mut self, source: &AdmittedFolder, deadline: Instant,
        mut stop: impl FnMut(u64) -> bool) -> Result<StagedFolder<'a>> {
        require(!self.attempted, "Runtime fixture stage already attempted")?;
        self.attempted = true;
        fence(deadline, 0, &mut stop)?;
        source.verify()?;
        self.verify_root()?;
        require(folder_names(&self.child.path)?.is_empty(), "Runtime fixture stage not empty")?;
        let mut copied = 0u64;
        let mut files: Vec<(usize, HeldInput)> = Vec::new();
        for (index, entry) in ENTRIES.iter().enumerate() {
            if entry.role == Role::Ignore { continue; }
            fence(deadline, copied, &mut stop)?;
            source.verify()?;
            self.verify_root()?;
            require(folder_names(&self.child.path)? == self.tracked_names(), "Runtime fixture stage namespace differs")?;
            let file = copy_input(&source.files[index], &self.child.path, &self.acl,
                &mut self.created[index], &mut copied, deadline, &mut stop)?;
            require(source.files.iter().all(|original| file.id != original.id) &&
                files.iter().all(|(_, prior)| file.id != prior.id), "Runtime fixture stage identity aliases source")?;
            check_pe(&file, entry.role)?;
            files.push((index, file));
        }
        source.verify()?;
        let stage = StagedFolder { owner: self, files };
        stage.verify()?;
        fence(deadline, copied, &mut stop)?;
        Ok(stage)
    }
    // Test-only cleanup: verify all exact identities, ACL and namespace
    // before deleting anything. No recursion, no automatic Drop deletion,
    // no unknown objects. Current-user/admin adversarial races not claimed.
    fn cleanup_entries_verified(&self) -> Result<()> {
        self.verify_root()?;
        require(folder_names(&self.child.path)? == self.tracked_names(), "Runtime fixture cleanup namespace differs")?;
        for (entry, id) in ENTRIES.iter().zip(self.created.iter()) {
            if let Some(id) = id {
                let file = open_held(&self.child.path.join(entry.pin.name), false)?;
                require(file_identity(&file)? == *id, "Runtime fixture cleanup identity differs")?;
                self.acl.verify(&file, false)?;
            }
        }
        Ok(())
    }
    fn cleanup_owned(mut self) -> Result<()> {
        self.cleanup_entries_verified()?;
        for (index, entry) in ENTRIES.iter().enumerate() {
            if let Some(id) = self.created[index] {
                self.cleanup_entries_verified()?;
                let path = self.child.path.join(entry.pin.name);
                let file = open_held(&path, false)?;
                require(file_identity(&file)? == id, "Runtime fixture cleanup identity differs")?;
                self.acl.verify(&file, false)?;
                drop(file);
                fs::remove_file(&path).map_err(|_| "Runtime fixture cleanup file failed")?;
                self.created[index] = None;
            }
        }
        self.cleanup_entries_verified()?;
        let Self { parent, root, child, acl, .. } = self;
        let child_path = child.path.clone();
        let root_path = root.path.clone();
        child.verify()?;
        acl.verify(&child.file, true)?;
        drop(child);
        fs::remove_dir(&child_path).map_err(|_| "Runtime fixture cleanup child failed")?;
        root.verify()?;
        acl.verify(&root.file, true)?;
        require(directory_names(&root_path)?.is_empty(), "Runtime fixture cleanup root not empty")?;
        drop(root);
        fs::remove_dir(&root_path).map_err(|_| "Runtime fixture cleanup root failed")?;
        drop(parent);
        require(matches!(fs::symlink_metadata(&root_path), Err(ref error) if error.kind() == std::io::ErrorKind::NotFound),
            "Runtime fixture cleanup root still present")
    }
}

struct StagedFolder<'a> {
    owner: &'a FolderStage,
    files: Vec<(usize, HeldInput)>,
}
impl StagedFolder<'_> {
    fn verify(&self) -> Result<()> {
        self.owner.verify_root()?;
        require(folder_names(&self.owner.child.path)? == expected_names(false) &&
            self.owner.tracked_names() == expected_names(false) &&
            self.files.len() == ENTRIES.iter().filter(|entry| entry.role != Role::Ignore).count(),
            "Runtime fixture stage namespace differs")?;
        let expected = ENTRIES.iter().enumerate().filter(|(_, entry)| entry.role != Role::Ignore).map(|(i, _)| i);
        for ((index, file), expected_index) in self.files.iter().zip(expected) {
            require(*index == expected_index, "Runtime fixture stage index differs")?;
            file.verify()?;
            require(pin_matches(file.pin, ENTRIES[*index].pin) && self.owner.created[*index] == Some(file.id) &&
                file.path == self.owner.child.path.join(ENTRIES[*index].pin.name) &&
                file.ancestors.last().is_some_and(|dir| dir.id == self.owner.child.id),
                "Runtime fixture stage identity differs")?;
            self.owner.acl.verify(&file.file, false)?;
            check_pe(file, ENTRIES[*index].role)?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture_parent() -> PathBuf {
        let canonical = std::env::temp_dir().canonicalize().unwrap();
        PathBuf::from(canonical.to_str().unwrap().strip_prefix(r"\\?\").unwrap())
    }
    fn deadline() -> Instant { Instant::now() + Duration::from_secs(30) }
    fn bytes(index: usize) -> &'static [u8] {
        match index { 0 => &SERVER_BYTES, 1 => &DLL_BYTES, 2 => NOTICE_BYTES, 3 => IGNORE_BYTES, _ => unreachable!() }
    }
    fn source_fixture() -> FolderStage {
        let mut source = FolderStage::create(&fixture_parent()).unwrap();
        for (index, entry) in ENTRIES.iter().enumerate() {
            let mut file = create_private_file(&source.child.path.join(entry.pin.name), &source.acl).unwrap();
            source.created[index] = Some(file_identity(&file).unwrap());
            source.acl.verify(&file, false).unwrap();
            file.write_all(bytes(index)).unwrap();
            file.sync_all().unwrap();
        }
        source
    }
    fn admit(source: &FolderStage) -> Result<AdmittedFolder> {
        AdmittedFolder::admit(&source.child.path, deadline(), || Ok(()))
    }
    fn known_extra(owner: &FolderStage, path: &Path) -> FileIdentity {
        let mut file = create_private_file(path, &owner.acl).unwrap();
        file.write_all(b"owned extra").unwrap();
        file.sync_all().unwrap();
        file_identity(&file).unwrap()
    }
    fn remove_extra(owner: &FolderStage, path: &Path, identity: FileIdentity) {
        let file = open_held(path, false).unwrap();
        assert!(file_identity(&file).unwrap() == identity);
        owner.acl.verify(&file, false).unwrap();
        drop(file);
        fs::remove_file(path).unwrap();
    }

    #[test]
    fn manual_folder_exact_admission_and_private_stage() {
        let source = source_fixture();
        let input = admit(&source).unwrap();
        assert_eq!(input.files.len(), 4);
        assert_eq!(check_pe(&input.files[0], Role::Dll).err(), Some("Runtime fixture PE kind invalid"));
        assert!(check_pe(&input.files[3], Role::Server).is_err());
        let mut stage = FolderStage::create(&fixture_parent()).unwrap();
        let proof = stage.stage(&input, deadline(), |_| false).unwrap();
        proof.verify().unwrap();
        assert_eq!(proof.files.len(), 3);
        assert!(!proof.owner.child.path.join(ENTRIES[3].pin.name).exists());
        for (index, file) in &proof.files {
            assert_eq!(fs::read(&file.path).unwrap(), bytes(*index));
            assert_eq!(hash_file_checked(&file.file, file.pin.size, deadline(), &mut || Ok(())).unwrap(), file.pin.sha);
            assert!(input.files.iter().all(|original| original.id != file.id));
            assert_eq!(create_private_file(&file.path, &proof.owner.acl).err(), Some("Native stage exclusive file create failed"));
        }
        for (index, original) in input.files.iter().enumerate() {
            assert_eq!(fs::read(&original.path).unwrap(), bytes(index));
            assert_eq!(hash_file_checked(&original.file, original.pin.size, deadline(), &mut || Ok(())).unwrap(), original.pin.sha);
        }
        eprintln!("NATIVE_MANUAL_FOLDER_EXACT_PRIVATE_STAGE_VERIFIED");
        drop(proof);
        assert_eq!(stage.stage(&input, deadline(), |_| false).err(), Some("Runtime fixture stage already attempted"));
        stage.cleanup_owned().unwrap();
        drop(input);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn manual_folder_rejects_missing_extra_alias_digest_and_hardlink() {
        let source = source_fixture();
        let target = source.child.path.join(ENTRIES[3].pin.name);
        let parked = source.root.path.join("owned-parked-fixture");
        fs::rename(&target, &parked).unwrap();
        assert!(admit(&source).is_err());
        fs::rename(&parked, &target).unwrap();
        let extra = source.child.path.join("unexpected-fixture");
        let extra_id = known_extra(&source, &extra);
        assert!(admit(&source).is_err());
        assert!(source.cleanup_entries_verified().is_err());
        remove_extra(&source, &extra, extra_id);
        // Case-only rename through a uniquely owned intermediate path:
        // exact namespace admission must reject even on casefolding NTFS.
        fs::rename(&target, &parked).unwrap();
        let uppercase = source.child.path.join("IGNORED-FIXTURE.EXE");
        fs::rename(&parked, &uppercase).unwrap();
        assert!(admit(&source).is_err());
        fs::rename(&uppercase, &parked).unwrap();
        fs::rename(&parked, &target).unwrap();
        fs::hard_link(&target, &parked).unwrap();
        assert_eq!(admit(&source).err(), Some("Native selected file is aliased or pending deletion"));
        fs::remove_file(&parked).unwrap();
        // Same-length corruption with correct magic on our own fixture:
        // require actual digest mismatch, not a filename or size rejection.
        let mut altered = IGNORE_BYTES.to_vec();
        let last_content = altered.len()-2;
        altered[last_content] ^= 1;
        let mut file = OpenOptions::new().write(true).truncate(true).open(&target).unwrap();
        assert!(file_identity(&file).unwrap() == source.created[3].unwrap());
        file.write_all(&altered).unwrap();
        file.sync_all().unwrap();
        drop(file);
        assert_eq!(admit(&source).err(), Some("Native selected digest mismatch"));
        let mut file = OpenOptions::new().write(true).truncate(true).open(&target).unwrap();
        assert!(file_identity(&file).unwrap() == source.created[3].unwrap());
        file.write_all(IGNORE_BYTES).unwrap();
        file.sync_all().unwrap();
        drop(file);
        let admitted = admit(&source).unwrap();
        assert!(admitted.files[3].id == source.created[3].unwrap());
        drop(admitted);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn manual_folder_rejects_actual_reparse_when_available() {
        let source = source_fixture();
        let target = source.child.path.join(ENTRIES[3].pin.name);
        let parked = source.root.path.join("owned-parked-fixture");
        fs::rename(&target, &parked).unwrap();
        match std::os::windows::fs::symlink_file(&parked, &target) {
            Ok(()) => {
                assert!(fs::symlink_metadata(&target).unwrap().file_type().is_symlink());
                assert_eq!(admit(&source).err(), Some("Native selected path is reparse/nonregular"));
                fs::remove_file(&target).unwrap();
                eprintln!("NATIVE_MANUAL_FOLDER_REPARSE_REJECTED");
            }
            Err(error) if error.raw_os_error() == Some(1314) => {
                assert!(matches!(fs::symlink_metadata(&target), Err(ref e) if e.kind() == std::io::ErrorKind::NotFound));
                eprintln!("NATIVE_MANUAL_FOLDER_REPARSE_SKIPPED_PRIVILEGE_1314");
            }
            Err(error) => panic!("Unexpected synthetic symlink error: {:?}", error.kind()),
        }
        fs::rename(&parked, &target).unwrap();
        let admitted = admit(&source).unwrap();
        drop(admitted);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn manual_folder_stop_deadline_collision_and_unknown_cleanup() {
        let source = source_fixture();
        assert_eq!(AdmittedFolder::admit(&source.child.path, Instant::now(), || Ok(())).err(),
            Some("Runtime fixture deadline exceeded"));
        let mut checks = 0u32;
        assert_eq!(AdmittedFolder::admit(&source.child.path, deadline(), || {
            checks += 1;
            if checks == 2 { Err("Runtime fixture admission cancelled") } else { Ok(()) }
        }).err(), Some("Runtime fixture admission cancelled"));
        assert_eq!(checks, 2);
        let input = admit(&source).unwrap();
        // Exact hash checkpoint count: entry, before read, after real read.
        let mut calls = 0u32;
        assert_eq!(hash_file_checked(&input.files[0].file, input.files[0].pin.size, deadline(), &mut || {
            calls += 1;
            if calls == 3 { Err("Runtime fixture hash cancelled") } else { Ok(()) }
        }).err(), Some("Runtime fixture hash cancelled"));
        assert_eq!(calls, 3);
        let mut stopped = FolderStage::create(&fixture_parent()).unwrap();
        assert_eq!(stopped.stage(&input, deadline(), |copied| copied > 0).err(), Some("Native stage cancelled"));
        assert!(stopped.created[0].is_some() && stopped.created[1..].iter().all(Option::is_none));
        assert_eq!(folder_names(&stopped.child.path).unwrap(), BTreeSet::from([ENTRIES[0].pin.name.to_owned()]));
        stopped.cleanup_owned().unwrap();
        let mut expired = FolderStage::create(&fixture_parent()).unwrap();
        assert_eq!(expired.stage(&input, Instant::now(), |_| false).err(), Some("Native stage deadline exceeded"));
        assert!(expired.created.iter().all(Option::is_none));
        expired.cleanup_owned().unwrap();
        let mut collision = FolderStage::create(&fixture_parent()).unwrap();
        let unknown = collision.child.path.join(ENTRIES[0].pin.name);
        let id = known_extra(&collision, &unknown);
        assert_eq!(collision.stage(&input, deadline(), |_| false).err(), Some("Runtime fixture stage not empty"));
        assert!(collision.created.iter().all(Option::is_none));
        assert!(collision.cleanup_entries_verified().is_err());
        assert_eq!(fs::read(&unknown).unwrap(), b"owned extra");
        remove_extra(&collision, &unknown, id);
        collision.cleanup_owned().unwrap();
        input.verify().unwrap();
        drop(input);
        source.cleanup_owned().unwrap();
    }
}
