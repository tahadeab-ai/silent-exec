//! Windows x64 test-only private staging of retained exact input bytes.
//! No picker, runtime extraction/launch, downloaded weights, or product IPC.
//! DACL verified on actual created objects; not a hostile same-user/admin sandbox.
use super::*;
use std::{
    collections::BTreeSet,
    io::Write,
    os::windows::io::{FromRawHandle, OwnedHandle},
};

#[repr(C)]
struct SecurityAttributes {
    length: u32,
    descriptor: *mut c_void,
    inherit_handle: i32,
}
#[repr(C)]
struct TokenUser {
    sid: *mut c_void,
    attributes: u32,
}

#[link(name = "kernel32")]
extern "system" {
    fn GetCurrentProcess() -> Handle;
    fn GetLastError() -> u32;
    fn LocalFree(memory: Handle) -> Handle;
    fn LocalSize(memory: Handle) -> usize;
    fn CreateDirectoryW(path: *const u16, attributes: *mut SecurityAttributes) -> i32;
    fn CreateFileW(path: *const u16, access: u32, share: u32, attributes: *mut SecurityAttributes,
        disposition: u32, flags: u32, template: Handle) -> Handle;
}
#[link(name = "advapi32")]
extern "system" {
    fn OpenProcessToken(process: Handle, access: u32, token: *mut Handle) -> i32;
    fn GetTokenInformation(token: Handle, class: i32, data: *mut c_void, size: u32, needed: *mut u32) -> i32;
    fn IsValidSid(sid: *mut c_void) -> i32;
    fn ConvertSidToStringSidW(sid: *mut c_void, text: *mut *mut u16) -> i32;
    fn ConvertStringSecurityDescriptorToSecurityDescriptorW(text: *const u16, revision: u32,
        descriptor: *mut Handle, size: *mut u32) -> i32;
    fn ConvertSecurityDescriptorToStringSecurityDescriptorW(descriptor: Handle, revision: u32,
        information: u32, text: *mut *mut u16, length: *mut u32) -> i32;
    fn GetSecurityDescriptorControl(descriptor: Handle, control: *mut u16, revision: *mut u32) -> i32;
    fn GetSecurityInfo(handle: Handle, object_type: i32, information: u32,
        owner: *mut Handle, group: *mut Handle, dacl: *mut Handle, sacl: *mut Handle,
        descriptor: *mut Handle) -> u32;
}
#[link(name = "bcrypt")]
extern "system" {
    fn BCryptGenRandom(algorithm: Handle, data: *mut u8, len: u32, flags: u32) -> i32;
}

struct LocalMemory(Handle);
impl Drop for LocalMemory {
    fn drop(&mut self) {
        if !self.0.is_null() { unsafe { LocalFree(self.0); } }
    }
}
impl LocalMemory {
    fn wide_text(&self) -> Result<String> {
        require(!self.0.is_null(), "Native stage security text unavailable")?;
        let bytes = unsafe { LocalSize(self.0) };
        require((2..=8192).contains(&bytes), "Native stage security text size invalid")?;
        // Successful Windows conversion APIs promise an initialized,
        // NUL-terminated UTF-16 string. LocalSize bounds the allocation,
        // not the initialized string length; never form a slice over its
        // possibly uninitialized allocator padding. Read one unit at a time
        // and stop immediately at the first NUL.
        let mut units = Vec::new();
        for offset in 0..bytes / 2 {
            let unit = unsafe { std::ptr::read(self.0.cast::<u16>().add(offset)) };
            if unit == 0 {
                require(!units.is_empty(), "Native stage security text empty")?;
                return String::from_utf16(&units).map_err(|_| "Native stage security text invalid");
            }
            units.push(unit);
        }
        Err("Native stage security text not terminated")
    }
}

fn process_user_sid() -> Result<String> {
    let mut token = null_mut();
    let opened = unsafe { OpenProcessToken(GetCurrentProcess(), 0x0008, &mut token) }; // TOKEN_QUERY
    require(opened != 0 && !token.is_null() && token as isize != -1, "Native stage process token unavailable")?;
    let token = unsafe { OwnedHandle::from_raw_handle(token) };
    let mut needed = 0u32;
    let probe = unsafe { GetTokenInformation(token.as_raw_handle(), 1, null_mut(), 0, &mut needed) };
    require(probe == 0 && unsafe { GetLastError() } == 122 &&
        (size_of::<TokenUser>() as u32..=65536).contains(&needed),
        "Native stage token sizing failed")?;
    // TokenUser contains a native-aligned SID pointer into this same buffer.
    let mut storage = vec![0usize; (needed as usize).div_ceil(size_of::<usize>())];
    let mut actual = needed;
    require(unsafe { GetTokenInformation(token.as_raw_handle(), 1, storage.as_mut_ptr().cast(),
        needed, &mut actual) } != 0 && actual <= needed &&
        actual as usize >= size_of::<TokenUser>(),
        "Native stage token query failed")?;
    let user = unsafe { &*storage.as_ptr().cast::<TokenUser>() };
    let base = storage.as_ptr() as usize;
    let offset = (user.sid as usize).checked_sub(base).ok_or("Native stage token SID invalid")?;
    require(offset >= size_of::<TokenUser>() && offset.checked_add(8).is_some_and(|end| end <= actual as usize),
        "Native stage token SID invalid")?;
    let subauthorities = unsafe { *user.sid.cast::<u8>().add(1) } as usize;
    require(subauthorities <= 15 && offset.checked_add(8 + subauthorities * 4)
        .is_some_and(|end| end <= actual as usize) && unsafe { IsValidSid(user.sid) } != 0,
        "Native stage token SID invalid")?;
    let mut text = null_mut();
    let converted = unsafe { ConvertSidToStringSidW(user.sid, &mut text) };
    let text = LocalMemory(text.cast());
    require(converted != 0, "Native stage user identity unavailable")?;
    let sid = text.wide_text()?;
    require(sid.starts_with("S-1-") && sid.len() <= 184 &&
        sid[2..].split('-').all(|part| !part.is_empty() && part.bytes().all(|b| b.is_ascii_digit())) &&
        sid != "S-1-5-18",
        "Native stage current-user identity unsupported")?;
    // Do not log or serialize the SID.
    Ok(sid)
}

const OWNER_AND_DACL: u32 = 1 | 4;
fn normalized_security(descriptor: Handle) -> Result<String> {
    let mut control = 0u16;
    let mut revision = 0u32;
    // DACL present + protected; defaulted DACL is not accepted.
    require(unsafe { GetSecurityDescriptorControl(descriptor, &mut control, &mut revision) } != 0 &&
        revision == 1 && control & 0x1004 == 0x1004 && control & 8 == 0,
        "Native stage protected DACL unavailable")?;
    let mut raw = null_mut();
    let mut length = 0u32;
    let converted = unsafe { ConvertSecurityDescriptorToStringSecurityDescriptorW(descriptor, 1,
        OWNER_AND_DACL, &mut raw, &mut length) };
    let text = LocalMemory(raw.cast());
    require(converted != 0 && (1..=4096).contains(&length),
        "Native stage security descriptor conversion failed")?;
    let actual = text.wide_text()?;
    let (owner, dacl) = actual.split_once("D:").ok_or("Native stage DACL missing")?;
    let (flags, aces) = dacl.split_once('(').ok_or("Native stage DACL entries missing")?;
    // Windows may record the automatic-inheritance control bit while the
    // explicit DACL remains protected. It does not authorize extra ACEs.
    // Compare the complete canonical owner and ACE sequence, permitting
    // only P or P+AI marking, and no inherited/extra entries.
    require(owner.starts_with("O:") && matches!(flags, "P" | "PAI"),
        "Native stage DACL control flags invalid")?;
    Ok(format!("{owner}D:P({aces}"))
}

struct OwnerAcl {
    directory: LocalMemory,
    file: LocalMemory,
    directory_text: String,
    file_text: String,
}
impl OwnerAcl {
    fn descriptor(sid: &str, directory: bool) -> Result<LocalMemory> {
        let inheritance = if directory { "OICI" } else { "" };
        let sddl = format!("O:{sid}D:P(A;{inheritance};FA;;;{sid})(A;{inheritance};FA;;;SY)");
        let input = wide(OsStr::new(&sddl))?;
        let mut raw = null_mut();
        let mut size = 0u32;
        let converted = unsafe { ConvertStringSecurityDescriptorToSecurityDescriptorW(input.as_ptr(), 1, &mut raw, &mut size) };
        let descriptor = LocalMemory(raw);
        require(converted != 0 && !raw.is_null() && (1..=8192).contains(&size),
            "Native stage private security descriptor unavailable")?;
        Ok(descriptor)
    }
    fn new() -> Result<Self> {
        let sid = process_user_sid()?;
        let directory = Self::descriptor(&sid, true)?;
        let file = Self::descriptor(&sid, false)?;
        let directory_text = normalized_security(directory.0)?;
        let file_text = normalized_security(file.0)?;
        Ok(Self { directory, file, directory_text, file_text })
    }
    fn attributes(&self, directory: bool) -> SecurityAttributes {
        SecurityAttributes {
            length: size_of::<SecurityAttributes>() as u32,
            descriptor: if directory { self.directory.0 } else { self.file.0 },
            inherit_handle: 0,
        }
    }
    fn verify(&self, handle: &File, directory: bool) -> Result<()> {
        let mut owner = null_mut();
        let mut dacl = null_mut();
        let mut raw = null_mut();
        let code = unsafe { GetSecurityInfo(handle.as_raw_handle(), 1, OWNER_AND_DACL,
            &mut owner, null_mut(), &mut dacl, null_mut(), &mut raw) };
        let descriptor = LocalMemory(raw);
        require(code == 0 && !owner.is_null() && !dacl.is_null() && !descriptor.0.is_null(),
            "Native stage actual owner/DACL unavailable")?;
        let actual = normalized_security(descriptor.0)?;
        let expected = if directory { &self.directory_text } else { &self.file_text };
        require(actual == *expected, "Native stage actual owner/DACL differs")
    }
}

fn nonce() -> Result<String> {
    let mut bytes = [0u8; 16];
    require(unsafe { BCryptGenRandom(null_mut(), bytes.as_mut_ptr(), 16, 2) } == 0,
        "Native stage OS randomness unavailable")?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}
fn hold_parent(path: &Path) -> Result<Vec<HeldDir>> {
    // The trusted native caller supplies the app's chosen parent. The test
    // invokes this only for its own local hosted temporary root. No renderer
    // path or existing arbitrary ACL is accepted as an owned stage.
    let dirs = selected_components(&path.join("scope"), "scope")?;
    fixed_drive(&dirs[0])?;
    let mut held = Vec::new();
    for dir in dirs {
        let dir = HeldDir::new(dir)?;
        require(held.first().is_none_or(|first: &HeldDir| first.id.volume == dir.id.volume),
            "Native stage parent volume changed")?;
        held.push(dir);
    }
    Ok(held)
}
fn create_private_dir(path: &Path, acl: &OwnerAcl) -> Result<HeldDir> {
    let encoded = wide(path.as_os_str())?;
    let mut attrs = acl.attributes(true);
    // CreateDirectoryW fails on any existing entry, no reuse or ACL mutation.
    require(unsafe { CreateDirectoryW(encoded.as_ptr(), &mut attrs) } != 0,
        "Native stage exclusive directory create failed")?;
    let dir = HeldDir::new(path.to_owned())?;
    acl.verify(&dir.file, true)?;
    Ok(dir)
}
fn create_private_file(path: &Path, acl: &OwnerAcl) -> Result<File> {
    let encoded = wide(path.as_os_str())?;
    let mut attrs = acl.attributes(false);
    // GENERIC_READ|GENERIC_WRITE, share=0, CREATE_NEW (1), and
    // OPEN_REPARSE_POINT|FILE_ATTRIBUTE_NORMAL. No overwrite or inheritance
    // of this handle into any other process.
    let raw = unsafe { CreateFileW(encoded.as_ptr(), 0xc0000000, 0, &mut attrs,
        1, 0x00200080, null_mut()) };
    require(!raw.is_null() && raw as isize != -1,
        "Native stage exclusive file create failed")?;
    let file = unsafe { File::from_raw_handle(raw) };
    Ok(file)
}
fn directory_names(path: &Path) -> Result<BTreeSet<String>> {
    let mut names = BTreeSet::new();
    for entry in fs::read_dir(path).map_err(|_| "Native stage directory read failed")? {
        require(names.len() < 3, "Native stage unexpected entries")?;
        let name = entry.map_err(|_| "Native stage directory entry unavailable")?
            .file_name().into_string().map_err(|_| "Native stage directory entry invalid")?;
        require(names.insert(name), "Native stage duplicate entry")?;
    }
    Ok(names)
}
fn fence(deadline: Instant, copied: u64, stop: &mut impl FnMut(u64) -> bool) -> Result<()> {
    require(!stop(copied), "Native stage cancelled")?;
    require(Instant::now() < deadline, "Native stage deadline exceeded")
}

// Retain every ancestor and both unique protected directories. No automatic
// cleanup on Drop: an unverified creation or unexpected entry is preserved.
struct Workspace {
    parent: Vec<HeldDir>,
    root: HeldDir,
    child: HeldDir,
    acl: OwnerAcl,
    model_id: Option<FileIdentity>,
    archive_id: Option<FileIdentity>,
    attempted: bool,
}
impl Workspace {
    fn create_at(parent_path: &Path) -> Result<Self> {
        let parent = hold_parent(parent_path)?;
        let acl = OwnerAcl::new()?;
        let root = create_private_dir(&parent_path.join(format!("silentexec-stage-{}", nonce()?)), &acl)?;
        let child = create_private_dir(&root.path.join(format!("pair-{}", nonce()?)), &acl)?;
        let workspace = Self { parent, root, child, acl, model_id: None, archive_id: None, attempted: false };
        workspace.verify()?;
        require(directory_names(&workspace.child.path)?.is_empty(), "Native stage child not empty")?;
        Ok(workspace)
    }
    fn verify(&self) -> Result<()> {
        for ancestor in &self.parent { ancestor.verify()?; }
        self.root.verify()?;
        self.child.verify()?;
        self.acl.verify(&self.root.file, true)?;
        self.acl.verify(&self.child.file, true)?;
        require(self.parent.last().is_some_and(|p| self.root.path.parent() == Some(p.path.as_path())) &&
            self.child.path.parent() == Some(self.root.path.as_path()) &&
            self.root.id.volume == self.parent[0].id.volume && self.child.id.volume == self.root.id.volume,
            "Native stage directory ownership mismatch")?;
        let expected = self.child.path.file_name().and_then(OsStr::to_str).ok_or("Native stage child name invalid")?;
        require(directory_names(&self.root.path)? == BTreeSet::from([expected.to_owned()]),
            "Native stage root namespace changed")
    }
    fn copy_pair<'a>(&'a mut self, inputs: &AdmittedInputs, deadline: Instant,
        mut stop: impl FnMut(u64) -> bool) -> Result<StagedPair<'a>> {
        require(!self.attempted, "Native stage workspace already attempted")?;
        self.attempted = true;
        fence(deadline, 0, &mut stop)?;
        self.verify()?;
        require(directory_names(&self.child.path)?.is_empty(), "Native stage child not empty")?;
        inputs.verify()?;
        let mut copied = 0u64;
        let model = copy_input(&inputs.model, &self.child.path, &self.acl,
            &mut self.model_id, &mut copied, deadline, &mut stop)?;
        self.verify()?;
        require(directory_names(&self.child.path)? == BTreeSet::from([inputs.model.pin.name.to_owned()]),
            "Native stage namespace changed between copies")?;
        fence(deadline, copied, &mut stop)?;
        let archive = copy_input(&inputs.archive, &self.child.path, &self.acl,
            &mut self.archive_id, &mut copied, deadline, &mut stop)?;
        inputs.verify()?;
        fence(deadline, copied, &mut stop)?;
        let stage = StagedPair { workspace: self, pair: AdmittedInputs { model, archive } };
        stage.verify()?;
        fence(deadline, copied, &mut stop)?;
        Ok(stage)
    }
}

fn copy_input(source: &HeldInput, directory: &Path, acl: &OwnerAcl, created: &mut Option<FileIdentity>,
    copied: &mut u64, deadline: Instant, stop: &mut impl FnMut(u64) -> bool) -> Result<HeldInput> {
    fence(deadline, *copied, stop)?;
    source.verify()?;
    let path = directory.join(source.pin.name);
    let mut output = create_private_file(&path, acl)?;
    // Track the actual created object before any copy. If identity itself
    // cannot be established, leave the private file untouched for review.
    let id = file_identity(&output)?;
    *created = Some(id);
    require(regular(&output.metadata().map_err(|_| "Native stage output metadata unavailable")?, false),
        "Native stage output is not regular")?;
    require_single_link(&output)?;
    acl.verify(&output, false)?;
    require(id != source.id, "Native stage output aliases selected source")?;
    let mut reader = source.file.try_clone().map_err(|_| "Native stage selected handle clone failed")?;
    reader.seek(SeekFrom::Start(0)).map_err(|_| "Native stage selected handle seek failed")?;
    let mut buffer = vec![0u8; 1024 * 1024];
    let mut total = 0u64;
    loop {
        fence(deadline, *copied, stop)?;
        let cap = buffer.len().min((source.pin.size - total + 1) as usize);
        let n = reader.read(&mut buffer[..cap]).map_err(|_| "Native stage selected read failed")?;
        fence(deadline, *copied, stop)?;
        if n == 0 { break; }
        total += n as u64;
        require(total <= source.pin.size, "Native stage selected size exceeded")?;
        output.write_all(&buffer[..n]).map_err(|_| "Native stage output write failed")?;
        *copied = copied.checked_add(n as u64).ok_or("Native stage copy count overflow")?;
        fence(deadline, *copied, stop)?;
    }
    require(total == source.pin.size, "Native stage selected size mismatch")?;
    source.verify()?;
    fence(deadline, *copied, stop)?;
    output.sync_all().map_err(|_| "Native stage output sync failed")?;
    fence(deadline, *copied, stop)?;
    // First verify *the exact creation handle*, before releasing write access.
    require(file_identity(&output)? == id && output.metadata().map_err(|_| "Native stage output metadata unavailable")?.len() == source.pin.size,
        "Native stage created output identity/size changed")?;
    require_single_link(&output)?;
    acl.verify(&output, false)?;
    output.seek(SeekFrom::Start(0)).map_err(|_| "Native stage output seek failed")?;
    let mut magic = vec![0; source.pin.magic.len()];
    output.read_exact(&mut magic).map_err(|_| "Native stage output magic read failed")?;
    require(magic == source.pin.magic, "Native stage output magic mismatch")?;
    require(hash_file_checked(&output, source.pin.size, deadline, &mut || fence(deadline, *copied, stop))? == source.pin.sha,
        "Native stage same-handle output digest mismatch")?;
    require(file_identity(&output)? == id, "Native stage output identity changed")?;
    require_single_link(&output)?;
    acl.verify(&output, false)?;
    drop(output);
    fence(deadline, *copied, stop)?;
    // Independently reopen read-only, recheck all ancestors, exact byte
    // size/magic/hash and FileID, compare to the creation handle's identity.
    let admitted = HeldInput::admit_checked(&path, source.pin, deadline, &mut || fence(deadline, *copied, stop))?;
    require(admitted.id == id, "Native stage reopened output identity differs")?;
    acl.verify(&admitted.file, false)?;
    source.verify()?;
    fence(deadline, *copied, stop)?;
    Ok(admitted)
}

// Nonclone, nonserializable proof of staged input bytes only. The lifetime
// prevents removing the workspace while staged read handles remain alive.
struct StagedPair<'a> {
    workspace: &'a Workspace,
    pair: AdmittedInputs,
}
impl StagedPair<'_> {
    fn verify(&self) -> Result<()> {
        self.workspace.verify()?;
        self.pair.verify()?;
        require(self.workspace.model_id == Some(self.pair.model.id) &&
            self.workspace.archive_id == Some(self.pair.archive.id) &&
            self.pair.model.path.parent() == Some(self.workspace.child.path.as_path()) &&
            self.pair.archive.path.parent() == Some(self.workspace.child.path.as_path()),
            "Native stage admitted identity mismatch")?;
        require(directory_names(&self.workspace.child.path)? ==
            BTreeSet::from([self.pair.model.pin.name.into(), self.pair.archive.pin.name.into()]),
            "Native stage admitted namespace changed")?;
        self.workspace.acl.verify(&self.pair.model.file, false)?;
        self.workspace.acl.verify(&self.pair.archive.file, false)
    }
}

#[path = "chat_native_manual_folder.rs"]
mod manual_folder;

#[cfg(test)]
mod tests {
    use super::*;

    const MODEL_BYTES: &[u8] = b"GGUFsmall-test-body";
    const ARCHIVE_BYTES: &[u8] = b"PK\x03\x04tiny-test-body";
    const TINY_MODEL: Pin = Pin { name: MODEL.name, size: MODEL_BYTES.len() as u64, magic: MODEL.magic,
        sha: "3362ad49608d8a999aceafb4e6453e08c3279e311ec3bb36647d56faf6146740" };
    const TINY_ARCHIVE: Pin = Pin { name: ARCHIVE.name, size: ARCHIVE_BYTES.len() as u64, magic: ARCHIVE.magic,
        sha: "e541cffc719ecaaf708cb78fb684d63c15efabb6048234bb5d352030385119e2" };
    fn fixture_parent() -> PathBuf {
        let path = std::env::temp_dir().canonicalize().unwrap();
        PathBuf::from(path.to_str().unwrap().strip_prefix(r"\\?\").unwrap())
    }
    fn deadline() -> Instant { Instant::now() + Duration::from_secs(10) }

    // Explicit test-only cleanup, only exact known file identities.
    // Retain if any unexpected entry/identity/ACL cannot be verified. No
    // recursive deletion and no cleanup on failed partial admission Drop.
    impl Workspace {
        fn cleanup_entries_verified(&self) -> Result<()> {
            self.verify()?;
            let expected: BTreeSet<String> = [(MODEL.name, self.model_id), (ARCHIVE.name, self.archive_id)]
                .iter().filter_map(|(name, id)| id.map(|_| (*name).to_owned())).collect();
            require(directory_names(&self.child.path)? == expected, "Native fixture cleanup namespace differs")?;
            // First verify all existing known candidates before deleting any.
            for (name, id) in [(MODEL.name, self.model_id), (ARCHIVE.name, self.archive_id)] {
                if let Some(id) = id {
                    let file = open_held(&self.child.path.join(name), false)?;
                    require(file_identity(&file)? == id, "Native fixture cleanup identity differs")?;
                    self.acl.verify(&file, false)?;
                }
            }
            Ok(())
        }
        fn cleanup_owned(self) -> Result<()> {
            self.cleanup_entries_verified()?;
            for (name, id) in [(MODEL.name, self.model_id), (ARCHIVE.name, self.archive_id)] {
                if let Some(id) = id {
                    self.verify()?;
                    let path = self.child.path.join(name);
                    let file = open_held(&path, false)?;
                    require(file_identity(&file)? == id, "Native fixture cleanup identity differs")?;
                    self.acl.verify(&file, false)?;
                    drop(file);
                    fs::remove_file(&path).map_err(|_| "Native fixture cleanup file remove failed")?;
                }
            }
            require(directory_names(&self.child.path)?.is_empty(), "Native fixture cleanup directory not empty")?;
            self.verify()?;
            let Self { parent, root, child, acl, .. } = self;
            let child_path = child.path.clone();
            let root_path = root.path.clone();
            // Drop only the child's retained directory handle before removal;
            // keep root and all outer ancestors pinned throughout child cleanup.
            child.verify()?;
            acl.verify(&child.file, true)?;
            drop(child);
            fs::remove_dir(&child_path).map_err(|_| "Native fixture cleanup child remove failed")?;
            root.verify()?;
            acl.verify(&root.file, true)?;
            require(directory_names(&root_path)?.is_empty(), "Native fixture cleanup root not empty")?;
            drop(root);
            fs::remove_dir(&root_path).map_err(|_| "Native fixture cleanup root remove failed")?;
            drop(parent);
            require(matches!(fs::symlink_metadata(&root_path),
                Err(ref e) if e.kind() == std::io::ErrorKind::NotFound),
                "Native fixture cleanup root still present")
        }
    }

    fn make_source() -> (Workspace, AdmittedInputs) {
        let mut source = Workspace::create_at(&fixture_parent()).unwrap();
        for (pin, bytes, target_id) in [(TINY_MODEL, MODEL_BYTES, &mut source.model_id),
            (TINY_ARCHIVE, ARCHIVE_BYTES, &mut source.archive_id)] {
            let mut file = create_private_file(&source.child.path.join(pin.name), &source.acl).unwrap();
            *target_id = Some(file_identity(&file).unwrap());
            source.acl.verify(&file, false).unwrap();
            file.write_all(bytes).unwrap();
            file.sync_all().unwrap();
        }
        let pair = AdmittedInputs::admit_pair(&source.child.path.join(MODEL.name),
            &source.child.path.join(ARCHIVE.name), TINY_MODEL, TINY_ARCHIVE, deadline()).unwrap();
        (source, pair)
    }

    #[test]
    fn private_stage_copies_exact_pair_and_proves_actual_acl_identity() {
        let (source, pair) = make_source();
        let mut workspace = Workspace::create_at(&fixture_parent()).unwrap();
        // Existing directory creation fails, without attempting to alter
        // the existing DACL. Both fresh roots and children independently
        // verified before copying.
        assert_eq!(create_private_dir(&workspace.child.path, &workspace.acl).err(),
            Some("Native stage exclusive directory create failed"));
        let stage = workspace.copy_pair(&pair, deadline(), |_| false).unwrap();
        stage.verify().unwrap();
        assert!(stage.pair.model.id != pair.model.id && stage.pair.archive.id != pair.archive.id);
        assert_eq!(fs::read(&stage.pair.model.path).unwrap(), MODEL_BYTES);
        assert_eq!(fs::read(&stage.pair.archive.path).unwrap(), ARCHIVE_BYTES);
        assert_eq!(fs::read(&pair.model.path).unwrap(), MODEL_BYTES);
        assert_eq!(fs::read(&pair.archive.path).unwrap(), ARCHIVE_BYTES);
        // Independently read actual DACL on files and dirs again.
        stage.workspace.acl.verify(&stage.workspace.root.file, true).unwrap();
        stage.workspace.acl.verify(&stage.workspace.child.file, true).unwrap();
        stage.workspace.acl.verify(&stage.pair.model.file, false).unwrap();
        stage.workspace.acl.verify(&stage.pair.archive.file, false).unwrap();
        eprintln!("NATIVE_PRIVATE_STAGE_EXACT_OWNER_DACL_VERIFIED");
        let original_model = stage.pair.model.id;
        drop(stage);
        // Existing file with no live file handle still cannot be overwritten.
        assert_eq!(create_private_file(&workspace.child.path.join(MODEL.name), &workspace.acl).err(),
            Some("Native stage exclusive file create failed"));
        let unchanged = open_held(&workspace.child.path.join(MODEL.name), false).unwrap();
        assert!(file_identity(&unchanged).unwrap() == original_model);
        assert_eq!(fs::read(&workspace.child.path.join(MODEL.name)).unwrap(), MODEL_BYTES);
        drop(unchanged);
        assert_eq!(workspace.copy_pair(&pair, deadline(), |_| false).err(),
            Some("Native stage workspace already attempted"));
        workspace.cleanup_owned().unwrap();
        drop(pair);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn private_stage_stop_deadline_and_digest_failure_never_admit_pair() {
        let (source, mut pair) = make_source();
        let mut stopped = Workspace::create_at(&fixture_parent()).unwrap();
        // Stop deterministically after a real copied chunk, before any
        // final sync/hash/admission. The file remains owned and tracked,
        // no archive is created and no verified pair is returned.
        assert_eq!(stopped.copy_pair(&pair, deadline(), |copied| copied > 0).err(), Some("Native stage cancelled"));
        assert!(stopped.model_id.is_some() && stopped.archive_id.is_none());
        assert_eq!(directory_names(&stopped.child.path).unwrap(), BTreeSet::from([MODEL.name.to_owned()]));
        assert_eq!(stopped.copy_pair(&pair, deadline(), |_| false).err(), Some("Native stage workspace already attempted"));
        stopped.cleanup_owned().unwrap();

        let mut expired = Workspace::create_at(&fixture_parent()).unwrap();
        assert_eq!(expired.copy_pair(&pair, Instant::now(), |_| false).err(), Some("Native stage deadline exceeded"));
        assert!(expired.model_id.is_none() && expired.archive_id.is_none());
        assert!(directory_names(&expired.child.path).unwrap().is_empty());
        expired.cleanup_owned().unwrap();

        // Test-only corruption of the expected pin after actual source
        // admission. Exact output digest must fail on the creation handle;
        // neither filename nor successful copy grants staged capability.
        pair.model.pin.sha = "0000000000000000000000000000000000000000000000000000000000000000";
        let mut forged = Workspace::create_at(&fixture_parent()).unwrap();
        assert_eq!(forged.copy_pair(&pair, deadline(), |_| false).err(),
            Some("Native stage same-handle output digest mismatch"));
        assert!(forged.model_id.is_some() && forged.archive_id.is_none());
        forged.cleanup_owned().unwrap();
        assert_eq!(fs::read(&pair.model.path).unwrap(), MODEL_BYTES);
        assert_eq!(fs::read(&pair.archive.path).unwrap(), ARCHIVE_BYTES);
        drop(pair);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn private_stage_rejects_actual_different_protected_dacl_and_unknown_cleanup() {
        let workspace = Workspace::create_at(&fixture_parent()).unwrap();
        // A more restrictive current-user-only ACL (no SYSTEM ACE) is a
        // deliberate synthetic mismatch, not a grant to other accounts.
        let sid = process_user_sid().unwrap();
        let text = wide(OsStr::new(&format!("O:{sid}D:P(A;;FA;;;{sid})"))).unwrap();
        let mut raw = null_mut();
        let mut size = 0u32;
        let converted = unsafe { ConvertStringSecurityDescriptorToSecurityDescriptorW(text.as_ptr(), 1, &mut raw, &mut size) };
        let descriptor = LocalMemory(raw);
        assert!(converted != 0 && !raw.is_null());
        let other = OwnerAcl {
            directory: OwnerAcl::descriptor(&sid, true).unwrap(),
            directory_text: workspace.acl.directory_text.clone(),
            file_text: normalized_security(descriptor.0).unwrap(),
            file: descriptor,
        };
        let path = workspace.child.path.join(MODEL.name);
        let mut file = create_private_file(&path, &other).unwrap();
        let id = file_identity(&file).unwrap();
        file.write_all(MODEL_BYTES).unwrap();
        file.sync_all().unwrap();
        other.verify(&file, false).unwrap();
        assert_eq!(workspace.acl.verify(&file, false).err(), Some("Native stage actual owner/DACL differs"));
        drop(file);
        // No production cleanup of unknown entries: this did not go
        // through the stage copy's tracked identity path.
        assert!(workspace.model_id.is_none() && workspace.archive_id.is_none());
        assert!(!directory_names(&workspace.child.path).unwrap().is_empty());
        assert_eq!(workspace.cleanup_entries_verified().err(), Some("Native fixture cleanup namespace differs"));
        assert_eq!(fs::read(&path).unwrap(), MODEL_BYTES);
        // Test owns this exact intentionally different file; remove only
        // after verifying its independently reopened identity and exact
        // deliberately restrictive ACL. Never relax normal cleanup checks.
        let reopened = open_held(&path, false).unwrap();
        assert!(file_identity(&reopened).unwrap() == id);
        other.verify(&reopened, false).unwrap();
        drop(reopened);
        fs::remove_file(&path).unwrap();
        workspace.cleanup_owned().unwrap();
    }
}
