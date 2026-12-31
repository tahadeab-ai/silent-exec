//! Read-only Windows admission of the exact reviewed native Chat input pair.
//! No download, copy, extraction, executable launch, runtime readiness or IPC.
//! The module is compiled by Windows tests only until a native picker/stage
//! consumer is independently reviewed. All paths are native user selections,
//! not renderer-provided commands. Not a hostile same-account sandbox.
use std::{
    ffi::{c_void, OsStr},
    fs::{self, File, OpenOptions},
    io::{Read, Seek, SeekFrom},
    mem::{size_of, zeroed},
    os::windows::{ffi::OsStrExt, fs::{MetadataExt, OpenOptionsExt}, io::AsRawHandle},
    path::{Path, PathBuf},
    ptr::{null, null_mut},
    time::{Duration, Instant},
};

type Handle = *mut c_void;
type Result<T> = std::result::Result<T, &'static str>;

const MODEL: Pin = Pin {
    name: "Qwen3.5-2B-Q4_K_M.gguf",
    sha: "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223",
    size: 1_280_835_840,
    magic: b"GGUF",
};
const ARCHIVE: Pin = Pin {
    name: "llama-b13368-bin-win-cpu-x64.zip",
    sha: "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f",
    size: 27_446_602,
    magic: b"PK\x03\x04",
};
const HASH_BUDGET: Duration = Duration::from_secs(120);
const MAX_PATH_UNITS: usize = 1024;
const MAX_COMPONENTS: usize = 64;

#[derive(Clone, Copy)]
struct Pin {
    name: &'static str,
    sha: &'static str,
    size: u64,
    magic: &'static [u8],
}

#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq)]
struct FileIdentity {
    volume: u64,
    id: [u8; 16],
}
// Win32 FILE_STANDARD_INFO, FileStandardInfo = 1. Full FileID remains
// queried separately; the standard info reports hard-link/delete state.
#[repr(C)]
struct FileStandardInfo {
    allocation_size: i64,
    end_of_file: i64,
    number_of_links: u32,
    delete_pending: u8,
    directory: u8,
}
const _: () = assert!(size_of::<FileStandardInfo>() == 24);
#[link(name = "kernel32")]
extern "system" {
    fn GetFileInformationByHandleEx(file: Handle, class: i32, data: *mut c_void, size: u32) -> i32;
    fn GetDriveTypeW(root: *const u16) -> u32;
}
fn require(ok: bool, message: &'static str) -> Result<()> {
    if ok { Ok(()) } else { Err(message) }
}
fn wide(s: &OsStr) -> Result<Vec<u16>> {
    let mut v: Vec<u16> = s.encode_wide().collect();
    require(!v.contains(&0), "Invalid native selected string")?;
    v.push(0);
    Ok(v)
}
fn file_identity(file: &File) -> Result<FileIdentity> {
    let mut identity: FileIdentity = unsafe { zeroed() };
    // FileIdInfo = 18; compare full volume + 128-bit ID.
    require(unsafe { GetFileInformationByHandleEx(file.as_raw_handle(), 18,
        (&mut identity as *mut FileIdentity).cast(), size_of::<FileIdentity>() as u32) } != 0,
        "Native selected file identity unavailable")?;
    require(identity.id != [0; 16], "Native selected file identity unavailable")?;
    Ok(identity)
}
#[link(name = "bcrypt")]
extern "system" {
    fn BCryptOpenAlgorithmProvider(algorithm: *mut Handle, id: *const u16, implementation: *const u16, flags: u32) -> i32;
    fn BCryptCloseAlgorithmProvider(algorithm: Handle, flags: u32) -> i32;
    fn BCryptGetProperty(object: Handle, property: *const u16, output: *mut u8, size: u32, returned: *mut u32, flags: u32) -> i32;
    fn BCryptCreateHash(algorithm: Handle, hash: *mut Handle, object: *mut u8, object_len: u32,
        secret: *mut u8, secret_len: u32, flags: u32) -> i32;
    fn BCryptHashData(hash: Handle, input: *mut u8, size: u32, flags: u32) -> i32;
    fn BCryptFinishHash(hash: Handle, output: *mut u8, size: u32, flags: u32) -> i32;
    fn BCryptDestroyHash(hash: Handle) -> i32;
}
struct Algorithm(Handle);
impl Drop for Algorithm { fn drop(&mut self) { unsafe { BCryptCloseAlgorithmProvider(self.0,0); } } }
struct ShaHash(Handle);
impl Drop for ShaHash { fn drop(&mut self) { unsafe { BCryptDestroyHash(self.0); } } }

fn hash_file_checked(file: &File, size: u64, deadline: Instant,
    checkpoint: &mut impl FnMut() -> Result<()>) -> Result<String> {
    checkpoint()?;
    let mut raw = null_mut();
    let algo_id = wide(OsStr::new("SHA256"))?;
    require(unsafe { BCryptOpenAlgorithmProvider(&mut raw,algo_id.as_ptr(),null(),0) } == 0 && !raw.is_null(),
        "Native SHA256 algorithm unavailable")?;
    let algo = Algorithm(raw);
    let mut object_len = 0u32;
    let mut returned = 0u32;
    let property = wide(OsStr::new("ObjectLength"))?;
    require(unsafe { BCryptGetProperty(algo.0,property.as_ptr(),(&mut object_len as *mut u32).cast(),4,&mut returned,0) } == 0 &&
        returned == 4 && (1..=65536).contains(&object_len), "Native SHA256 object sizing failed")?;
    let mut object = vec![0u8;object_len as usize];
    let mut raw_hash = null_mut();
    require(unsafe { BCryptCreateHash(algo.0,&mut raw_hash,object.as_mut_ptr(),object_len,null_mut(),0,0) } == 0 &&
        !raw_hash.is_null(), "Native SHA256 initialization failed")?;
    // Backing object outlives the hash handle.
    let hash = ShaHash(raw_hash);
    let mut reader = file.try_clone().map_err(|_| "Native selected file clone failed")?;
    reader.seek(SeekFrom::Start(0)).map_err(|_| "Native selected file seek failed")?;
    let mut bytes = vec![0u8;1024*1024];
    let mut total = 0u64;
    loop {
        checkpoint()?;
        require(Instant::now() < deadline, "Native selected hash deadline exceeded")?;
        let cap = bytes.len().min((size-total+1) as usize);
        let n = reader.read(&mut bytes[..cap]).map_err(|_| "Native selected file read failed")?;
        checkpoint()?;
        if n == 0 { break; }
        total += n as u64;
        require(total <= size, "Native selected file size mismatch")?;
        require(unsafe { BCryptHashData(hash.0,bytes.as_mut_ptr(),n as u32,0) } == 0,
            "Native SHA256 update failed")?;
    }
    require(total == size && Instant::now() < deadline, "Native selected hash size/deadline mismatch")?;
    let mut digest = [0u8;32];
    require(unsafe { BCryptFinishHash(hash.0,digest.as_mut_ptr(),32,0) } == 0,
        "Native SHA256 completion failed")?;
    drop(hash);
    std::hint::black_box(&object);
    checkpoint()?;
    require(Instant::now() < deadline, "Native selected hash deadline exceeded")?;
    Ok(digest.iter().map(|b| format!("{b:02x}")).collect())
}

fn safe_part(part: &str) -> bool {
    if part.is_empty() || part == "." || part == ".." || part.ends_with(['.', ' ']) ||
        part.chars().any(|c| c.is_control() || matches!(c, ':' | '*' | '?' | '"' | '<' | '>' | '|' | '/' | '\\' | '~'))
    { return false; }
    let stem = part.split('.').next().unwrap_or("").trim_end_matches(' ').to_ascii_uppercase();
    !matches!(stem.as_str(), "CON" | "PRN" | "AUX" | "NUL" | "CONIN$" | "CONOUT$") &&
        !["COM", "LPT"].iter().any(|prefix| {
            stem.strip_prefix(*prefix).is_some_and(|suffix| matches!(suffix,
                "0" | "1" | "2" | "3" | "4" | "5" | "6" | "7" | "8" | "9" | "¹" | "²" | "³"))
        })
}
fn selected_components(path: &Path, expected_name: &str) -> Result<Vec<PathBuf>> {
    // Reject aliases/normalization before any filesystem operation. In
    // particular Path::components alone can erase interior "." and repeated
    // separators; UNC/device/ADS and embedded drive selectors are inadmissible.
    let raw = path.to_str().ok_or("Native selection must use Unicode paths")?;
    let bytes = raw.as_bytes();
    require(path.is_absolute() && raw.encode_utf16().count() <= MAX_PATH_UNITS &&
        bytes.len() > 3 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':' &&
        bytes[2] == b'\\', "Native selection must be an absolute local-drive path")?;
    let parts: Vec<&str> = raw[3..].split('\\').collect();
    require((1..=MAX_COMPONENTS).contains(&parts.len()) &&
        parts.iter().all(|p| safe_part(p)) && parts.last() == Some(&expected_name),
        "Native selection path or exact filename is invalid")?;
    let root = PathBuf::from(&raw[..3]);
    let mut current = root.clone();
    let mut directories = vec![root];
    for part in &parts[..parts.len()-1] {
        current.push(part);
        directories.push(current.clone());
    }
    Ok(directories)
}
fn fixed_drive(root: &Path) -> Result<()> {
    // DRIVE_FIXED = 3; mapped network/removable volumes are not admitted.
    let root = wide(root.as_os_str())?;
    require(unsafe { GetDriveTypeW(root.as_ptr()) } == 3,
        "Native selected drive is not a local fixed drive")
}
fn regular(metadata: &fs::Metadata, directory: bool) -> bool {
    let kind = if directory { metadata.is_dir() } else { metadata.is_file() };
    kind && !metadata.file_type().is_symlink() &&
        metadata.file_attributes() & 0x400 == 0
}
fn require_single_link(file: &File) -> Result<()> {
    let mut standard: FileStandardInfo = unsafe { zeroed() };
    require(unsafe { GetFileInformationByHandleEx(file.as_raw_handle(), 1,
        (&mut standard as *mut FileStandardInfo).cast(), size_of::<FileStandardInfo>() as u32) } != 0,
        "Native selected file link state unavailable")?;
    require(standard.number_of_links == 1 && standard.delete_pending == 0 &&
        standard.directory == 0 && standard.end_of_file >= 0,
        "Native selected file is aliased or pending deletion")
}
fn open_held(path: &Path, directory: bool) -> Result<File> {
    let before = fs::symlink_metadata(path).map_err(|_| "Native selected metadata unavailable")?;
    require(regular(&before, directory), "Native selected path is reparse/nonregular")?;
    // OPEN_REPARSE_POINT. Directories use BACKUP_SEMANTICS and permit
    // read/write sharing, but deny rename/delete. Files permit READ sharing
    // only: a normal concurrent writer/delete handle cannot coexist.
    let flags = 0x00200000 | if directory { 0x02000000 } else { 0 };
    let file = OpenOptions::new().read(true).share_mode(if directory { 3 } else { 1 })
        .custom_flags(flags).open(path).map_err(|_| "Native selected read handle unavailable")?;
    let meta = file.metadata().map_err(|_| "Native selected held metadata unavailable")?;
    require(regular(&meta, directory) && (directory || before.len() == meta.len()),
        "Native selected held metadata mismatch")?;
    if !directory { require_single_link(&file)?; }
    Ok(file)
}
fn canonical_matches(path: &Path) -> Result<()> {
    // Require the actual canonical DOS path to equal the admitted lexical
    // path; reject mapped aliases, volume mounts, short names and redirects.
    // Non-ASCII case aliases may be conservatively refused.
    let canonical = path.canonicalize().map_err(|_| "Native selected canonical path unavailable")?;
    let actual = canonical.to_str().and_then(|s| s.strip_prefix(r"\\?\"))
        .ok_or("Native selected path is not a canonical local drive")?;
    let expected = path.to_str().ok_or("Native selected path is invalid")?;
    require(actual.eq_ignore_ascii_case(expected), "Native selected path alias or redirect")
}
struct HeldDir {
    path: PathBuf,
    file: File,
    id: FileIdentity,
}
impl HeldDir {
    fn new(path: PathBuf) -> Result<Self> {
        let file = open_held(&path, true)?;
        let id = file_identity(&file)?;
        let held = Self { path, file, id };
        held.verify()?;
        Ok(held)
    }
    fn verify(&self) -> Result<()> {
        require(file_identity(&self.file)? == self.id &&
            regular(&self.file.metadata().map_err(|_| "Native directory metadata unavailable")?, true) &&
            file_identity(&open_held(&self.path, true)?)? == self.id,
            "Native selected ancestor identity changed")?;
        canonical_matches(&self.path)
    }
}

struct HeldInput {
    path: PathBuf,
    ancestors: Vec<HeldDir>,
    file: File,
    id: FileIdentity,
    pin: Pin,
}
impl HeldInput {
    fn admit(path: &Path, pin: Pin, deadline: Instant) -> Result<Self> {
        Self::admit_checked(path, pin, deadline, &mut || Ok(()))
    }
    fn admit_checked(path: &Path, pin: Pin, deadline: Instant,
        checkpoint: &mut impl FnMut() -> Result<()>) -> Result<Self> {
        checkpoint()?;
        require(Instant::now() < deadline, "Native selection deadline exceeded")?;
        let directories = selected_components(path, pin.name)?;
        fixed_drive(&directories[0])?;
        let mut ancestors = Vec::new();
        // Retain each ancestor before opening its child. Never canonicalize
        // a whole unknown path and trust an already-followed reparse point.
        for directory in directories {
            checkpoint()?;
            require(Instant::now() < deadline, "Native selection deadline exceeded")?;
            let dir = HeldDir::new(directory)?;
            require(ancestors.first().is_none_or(|first: &HeldDir| first.id.volume == dir.id.volume),
                "Native selected drive boundary changed")?;
            ancestors.push(dir);
        }
        checkpoint()?;
        let file = open_held(path, false)?;
        let id = file_identity(&file)?;
        require(id.volume == ancestors[0].id.volume, "Native selected file volume changed")?;
        let held = Self { path: path.to_owned(), ancestors, file, id, pin };
        held.verify()?;
        // Exact size checked before reading magic or hashing.
        let mut reader = held.file.try_clone().map_err(|_| "Native selected file clone failed")?;
        reader.seek(SeekFrom::Start(0)).map_err(|_| "Native selected file seek failed")?;
        let mut head = vec![0; pin.magic.len()];
        reader.read_exact(&mut head).map_err(|_| "Native selected magic read failed")?;
        require(head == pin.magic, "Native selected magic mismatch")?;
        require(hash_file_checked(&held.file, pin.size, deadline, checkpoint)? == pin.sha,
            "Native selected digest mismatch")?;
        held.verify()?;
        checkpoint()?;
        require(Instant::now() < deadline, "Native selection deadline exceeded")?;
        Ok(held)
    }
    fn verify(&self) -> Result<()> {
        for ancestor in &self.ancestors { ancestor.verify()?; }
        let meta = self.file.metadata().map_err(|_| "Native selected held metadata unavailable")?;
        require_single_link(&self.file)?;
        require(regular(&meta, false) && meta.len() == self.pin.size &&
            file_identity(&self.file)? == self.id,
            "Native selected held size or identity mismatch")?;
        let reopened = open_held(&self.path, false)?;
        require(file_identity(&reopened)? == self.id &&
            reopened.metadata().map_err(|_| "Native selected reopened metadata unavailable")?.len() == self.pin.size,
            "Native selected file identity changed")?;
        canonical_matches(&self.path)
    }
}

// No Clone, Serialize, public paths or caller-provided pins. This is proof
// of admitted held *input bytes*, not staged files, executable or readiness.
// Later staging must consume these held handles rather than reopen a path.
struct AdmittedInputs {
    model: HeldInput,
    archive: HeldInput,
}
impl AdmittedInputs {
    fn from_selected_paths(model: &Path, archive: &Path) -> Result<Self> {
        Self::admit_pair(model, archive, MODEL, ARCHIVE, Instant::now() + HASH_BUDGET)
    }
    fn admit_pair(model: &Path, archive: &Path, model_pin: Pin, archive_pin: Pin, deadline: Instant) -> Result<Self> {
        // Check both lexical inputs before either is read.
        selected_components(model, model_pin.name)?;
        selected_components(archive, archive_pin.name)?;
        let model = HeldInput::admit(model, model_pin, deadline)?;
        let archive = HeldInput::admit(archive, archive_pin, deadline)?;
        let pair = Self { model, archive };
        pair.verify()?;
        require(Instant::now() < deadline, "Native selection deadline exceeded")?;
        Ok(pair)
    }
    fn verify(&self) -> Result<()> {
        require(self.model.id != self.archive.id, "Native selected files alias one another")?;
        self.model.verify()?;
        self.archive.verify()
    }
}

#[path = "chat_native_stage.rs"]
mod stage;

#[cfg(test)]
mod tests {
    use super::*;
    use std::{io::Write, sync::atomic::{AtomicU64, Ordering}};

    const SIM_MODEL: &[u8] = b"GGUFsmall-test-body";
    const SIM_ARCHIVE: &[u8] = b"PK\x03\x04tiny-test-body";
    const SIM_MODEL_PIN: Pin = Pin {
        name: MODEL.name, size: SIM_MODEL.len() as u64, magic: MODEL.magic,
        sha: "3362ad49608d8a999aceafb4e6453e08c3279e311ec3bb36647d56faf6146740",
    };
    const SIM_ARCHIVE_PIN: Pin = Pin {
        name: ARCHIVE.name, size: SIM_ARCHIVE.len() as u64, magic: ARCHIVE.magic,
        sha: "e541cffc719ecaaf708cb78fb684d63c15efabb6048234bb5d352030385119e2",
    };
    static SEQUENCE: AtomicU64 = AtomicU64::new(0);

    struct Fixture { root: PathBuf, cleanup_on_drop: bool }
    impl Fixture {
        fn new() -> Self {
            // Test temp root only; canonicalize for fixed-drive spelling
            // (the harness itself may supply a short Windows temp alias).
            let temp = std::env::temp_dir().canonicalize().unwrap();
            let dos = temp.to_str().unwrap().strip_prefix(r"\\?\").unwrap();
            let root = Path::new(dos).join(format!("silentexec-native-inputs-{}-{}",
                std::process::id(), SEQUENCE.fetch_add(1, Ordering::Relaxed)));
            fs::create_dir(&root).unwrap();
            let fixture = Self { root, cleanup_on_drop: true };
            fixture.create(MODEL.name, SIM_MODEL);
            fixture.create(ARCHIVE.name, SIM_ARCHIVE);
            fixture
        }
        fn create(&self, name: &str, bytes: &[u8]) {
            let mut file = OpenOptions::new().create_new(true).write(true).open(self.root.join(name)).unwrap();
            file.write_all(bytes).unwrap();
            file.sync_all().unwrap();
        }
        fn pair(&self) -> Result<AdmittedInputs> {
            AdmittedInputs::admit_pair(&self.root.join(MODEL.name), &self.root.join(ARCHIVE.name),
                SIM_MODEL_PIN, SIM_ARCHIVE_PIN, Instant::now() + Duration::from_secs(10))
        }
        fn finish(mut self) {
            // All held input handles must already be dropped. On success
            // demand exact cleanup instead of relying on best-effort Drop.
            for name in ["linked", "model-renamed", "archive-renamed", "extra-hardlink"] {
                assert!(matches!(fs::symlink_metadata(self.root.join(name)),
                    Err(ref e) if e.kind() == std::io::ErrorKind::NotFound));
            }
            fs::remove_file(self.root.join(MODEL.name)).unwrap();
            fs::remove_file(self.root.join(ARCHIVE.name)).unwrap();
            assert!(fs::read_dir(&self.root).unwrap().next().is_none());
            fs::remove_dir(&self.root).unwrap();
            self.cleanup_on_drop = false;
            assert!(matches!(fs::symlink_metadata(&self.root),
                Err(ref e) if e.kind() == std::io::ErrorKind::NotFound));
        }
    }
    impl Drop for Fixture {
        fn drop(&mut self) {
            if !self.cleanup_on_drop { return; }
            // Only individual known fixture entries, never recursive.
            let _ = fs::remove_dir(self.root.join("linked"));
            let _ = fs::remove_file(self.root.join(MODEL.name));
            let _ = fs::remove_file(self.root.join(ARCHIVE.name));
            let _ = fs::remove_file(self.root.join("model-renamed"));
            let _ = fs::remove_file(self.root.join("archive-renamed"));
            let _ = fs::remove_file(self.root.join("extra-hardlink"));
            let _ = fs::remove_dir(&self.root);
        }
    }

    #[test]
    fn selected_inputs_admit_only_exact_pair_and_hold_identity() {
        let mut fixture = Fixture::new();
        let mut pair = fixture.pair().unwrap();
        pair.verify().unwrap();
        // Actual ordinary write, delete and rename attempts on both
        // synthetic owned files must fail while their handles are held.
        for (name, renamed, expected_bytes) in [
            (MODEL.name, "model-renamed", SIM_MODEL),
            (ARCHIVE.name, "archive-renamed", SIM_ARCHIVE),
        ] {
            let original = fixture.root.join(name);
            let target = fixture.root.join(renamed);
            assert!(!target.exists());
            assert!(OpenOptions::new().write(true).open(&original).is_err());
            assert!(fs::remove_file(&original).is_err());
            assert!(fs::rename(&original, &target).is_err());
            assert!(!target.exists());
            assert_eq!(fs::read(&original).unwrap(), expected_bytes);
            pair.verify().unwrap();
        }
        // This is the owned synthetic directory, not the runner temp
        // parent or any user directory. If the deny-delete fence fails,
        // track the actual renamed location for exact fixture cleanup.
        let renamed_root = fixture.root.with_extension("renamed");
        assert!(!renamed_root.exists());
        let rename = fs::rename(&fixture.root, &renamed_root);
        if rename.is_ok() { fixture.root = renamed_root; }
        assert!(rename.is_err());
        pair.verify().unwrap();
        let expected = pair.model.id;
        // Force a stale identity in the test only; never alter the files.
        pair.model.id = pair.archive.id;
        assert!(pair.verify().is_err());
        pair.model.id = expected;
        pair.verify().unwrap();
        // Independent reopen of a different actual file must fail even
        // when the original held handle and identity remain intact.
        let expected_path = pair.model.path.clone();
        pair.model.path = pair.archive.path.clone();
        assert_eq!(pair.verify().err(), Some("Native selected file identity changed"));
        pair.model.path = expected_path;
        pair.verify().unwrap();
        let expected_parent = pair.model.ancestors.last().unwrap().id;
        pair.model.ancestors.last_mut().unwrap().id = pair.archive.id;
        assert!(pair.verify().is_err());
        pair.model.ancestors.last_mut().unwrap().id = expected_parent;
        pair.verify().unwrap();
        let final_model_id = pair.model.id;
        let final_archive_id = pair.archive.id;
        assert_eq!(fs::read(fixture.root.join(MODEL.name)).unwrap(), SIM_MODEL);
        assert_eq!(fs::read(fixture.root.join(ARCHIVE.name)).unwrap(), SIM_ARCHIVE);
        pair.verify().unwrap();
        drop(pair);
        for name in [MODEL.name, ARCHIVE.name] {
            assert!(OpenOptions::new().write(true).open(fixture.root.join(name)).is_ok());
        }
        let reopened = fixture.pair().unwrap();
        assert!(reopened.model.id == final_model_id && reopened.archive.id == final_archive_id);
        reopened.verify().unwrap();
        drop(reopened);
        fixture.finish();
    }

    #[test]
    fn selected_inputs_reject_real_hardlinks_and_same_file_pair() {
        let fixture = Fixture::new();
        let model = fixture.root.join(MODEL.name);
        let archive = fixture.root.join(ARCHIVE.name);
        let extra = fixture.root.join("extra-hardlink");
        // Real hardlinks on test-owned files; this is not optional on the
        // qualified Windows runner. Refuse each input independently.
        for input in [&model, &archive] {
            fs::hard_link(input, &extra).unwrap();
            assert!(file_identity(&File::open(input).unwrap()).unwrap() ==
                file_identity(&File::open(&extra).unwrap()).unwrap());
            assert_eq!(fixture.pair().err(), Some("Native selected file is aliased or pending deletion"));
            fs::remove_file(&extra).unwrap();
            fixture.pair().unwrap().verify().unwrap();
        }
        // Two expected input names actually refer to the same file. Even
        // supplying matching synthetic byte pins cannot admit that pairing.
        fs::remove_file(&archive).unwrap();
        fs::hard_link(&model, &archive).unwrap();
        assert!(file_identity(&File::open(&model).unwrap()).unwrap() ==
            file_identity(&File::open(&archive).unwrap()).unwrap());
        let identical_archive_pin = Pin { name: ARCHIVE.name, ..SIM_MODEL_PIN };
        assert_eq!(AdmittedInputs::admit_pair(&model, &archive, SIM_MODEL_PIN, identical_archive_pin,
            Instant::now() + Duration::from_secs(10)).err(),
            Some("Native selected file is aliased or pending deletion"));
        fs::remove_file(&archive).unwrap();
        fixture.create(ARCHIVE.name, SIM_ARCHIVE);
        assert_eq!(fs::read(&model).unwrap(), SIM_MODEL);
        assert_eq!(fs::read(&archive).unwrap(), SIM_ARCHIVE);
        fixture.pair().unwrap().verify().unwrap();
        fixture.finish();
    }

    #[test]
    fn selected_inputs_reject_forged_production_pin_and_tiny_hash_magic_size() {
        let fixture = Fixture::new();
        let model = fixture.root.join(MODEL.name);
        let archive = fixture.root.join(ARCHIVE.name);
        let err = AdmittedInputs::from_selected_paths(&model, &archive).err();
        assert_eq!(err, Some("Native selected held size or identity mismatch"));
        // Replace only the created test file; exact size and magic but bad hash.
        fs::write(&model, b"GGUFwrong-test-body").unwrap();
        assert_eq!(fixture.pair().err(), Some("Native selected digest mismatch"));
        fs::write(&model, b"XXXXsmall-test-body").unwrap();
        assert_eq!(fixture.pair().err(), Some("Native selected magic mismatch"));
        fs::write(&model, b"GGUF").unwrap();
        assert_eq!(fixture.pair().err(), Some("Native selected held size or identity mismatch"));
        fs::write(&model, SIM_MODEL).unwrap();
        fs::write(&archive, b"PK\x03\x04bad!-test-body").unwrap();
        assert_eq!(fixture.pair().err(), Some("Native selected digest mismatch"));
        fs::write(&archive, SIM_ARCHIVE).unwrap();
        fixture.pair().unwrap().verify().unwrap();
        assert_eq!(AdmittedInputs::admit_pair(&model, &archive, SIM_MODEL_PIN, SIM_ARCHIVE_PIN,
            Instant::now()).err(), Some("Native selection deadline exceeded"));
        fixture.finish();
    }

    #[test]
    fn selected_inputs_reject_alias_path_forms_and_actual_reparse_when_available() {
        let name = MODEL.name;
        for prefix in [
            r"relative\", r"C:relative\", r"\\server\share\", r"\\?\C:\",
            r"\\.\C:\", r"C:\safe\..\other\", r"C:\safe\.\",
            r"C:\safe\\", r"C:\safe:stream\", r"C:\safe.\\",
            r"C:\safe \", r"C:\CON\", r"C:\LPT²\", r"C:\SHORT~1\", r"C:/safe/",
        ] {
            assert!(selected_components(Path::new(&format!("{prefix}{name}")), name).is_err());
        }
        let fixture = Fixture::new();
        assert!(selected_components(&fixture.root.join(format!("{name}:stream")), name).is_err());
        assert!(selected_components(&fixture.root.join("wrong.gguf"), name).is_err());

        // An actual directory symlink points only to our own fixture. Windows
        // may refuse symlink creation without privilege. Explicitly report
        // the skip in that case rather than claim that reparse rejection ran.
        let linked = fixture.root.join("linked");
        match std::os::windows::fs::symlink_dir(&fixture.root, &linked) {
            Ok(()) => {
                let err = AdmittedInputs::admit_pair(&linked.join(MODEL.name),
                    &fixture.root.join(ARCHIVE.name), SIM_MODEL_PIN, SIM_ARCHIVE_PIN,
                    Instant::now()+Duration::from_secs(10)).err();
                assert_eq!(err, Some("Native selected path is reparse/nonregular"));
                fs::remove_dir(&linked).unwrap();
                eprintln!("NATIVE_SELECTED_REPARSE_REJECTED");
            }
            Err(error) if error.raw_os_error() == Some(1314) => {
                eprintln!("NATIVE_SELECTED_REPARSE_SKIPPED_PRIVILEGE_1314");
            }
            Err(_) => panic!("Native selected reparse fixture creation failed"),
        }
        fixture.finish();
    }
}
