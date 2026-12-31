//! Test-only stage capability for the exact reviewed artifact holder.
//! Same-run private CI provenance, not a hostile same-account sandbox.
use super::*;
use std::{io::{Read, Seek, SeekFrom}, collections::BTreeSet};
use serde_json::Value;

const ROOT_PREFIX: &str = "silentexec-native-owned-gguf-";
const ROOT_ENV: &str = "SILENTEXEC_NATIVE_OWNED_STAGE_ROOT";
const MODEL: &str = "Qwen3.5-2B-Q4_K_M.gguf";
const MODEL_SHA: &str = "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223";
const MODEL_SIZE: u64 = 1_280_835_840;
const ARCHIVE: &str = "llama-b13368-bin-win-cpu-x64.zip";
const ARCHIVE_SHA: &str = "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f";
const ARCHIVE_SIZE: u64 = 27_446_602;
const MAX_MANIFEST: usize = 64 * 1024;
const MAX_EXTRACTED: u64 = 256 * 1024 * 1024;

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

fn hash_file(file: &File, size: u64, deadline: Instant) -> Result<String> {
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
    let mut reader = file.try_clone().map_err(|_| "Native staged file clone failed")?;
    reader.seek(SeekFrom::Start(0)).map_err(|_| "Native staged file seek failed")?;
    let mut bytes = vec![0u8;1024*1024];
    let mut total = 0u64;
    loop {
        require(Instant::now() < deadline, "Native staged hash deadline exceeded")?;
        let cap = bytes.len().min((size-total+1) as usize);
        let n = reader.read(&mut bytes[..cap]).map_err(|_| "Native staged file read failed")?;
        if n == 0 { break; }
        total += n as u64;
        require(total <= size, "Native staged file size mismatch")?;
        require(unsafe { BCryptHashData(hash.0,bytes.as_mut_ptr(),n as u32,0) } == 0,
            "Native SHA256 update failed")?;
    }
    require(total == size && Instant::now() < deadline, "Native staged hash size/deadline mismatch")?;
    let mut digest = [0u8;32];
    require(unsafe { BCryptFinishHash(hash.0,digest.as_mut_ptr(),32,0) } == 0,
        "Native SHA256 completion failed")?;
    drop(hash);
    std::hint::black_box(&object);
    require(Instant::now() < deadline, "Native staged hash deadline exceeded")?;
    Ok(digest.iter().map(|b| format!("{b:02x}")).collect())
}
fn open_dir(path: &Path) -> Result<File> {
    let regular = |m: &fs::Metadata| m.is_dir() && !m.file_type().is_symlink() && m.file_attributes() & 0x400 == 0;
    require(regular(&fs::symlink_metadata(path).map_err(|_| "Native staged directory missing")?),
        "Native staged directory is reparse/nonregular")?;
    // Read/write sharing allows exact fixture creation, but parent stays
    // pinned against rename/delete through the full owner lifetime.
    let held = OpenOptions::new().read(true).share_mode(3).custom_flags(0x02000000|0x00200000)
        .open(path).map_err(|_| "Native staged directory handle unavailable")?;
    require(regular(&held.metadata().map_err(|_| "Native staged directory metadata unavailable")?),
        "Native staged directory handle mismatch")?;
    Ok(held)
}
struct HeldDir { path: PathBuf, file: File, id: FileIdentity }
impl HeldDir {
    fn new(path: PathBuf) -> Result<Self> {
        let file = open_dir(&path)?;
        let id = file_identity(&file)?;
        let held = Self {path,file,id};
        held.verify()?;
        Ok(held)
    }
    fn verify(&self) -> Result<()> {
        require(file_identity(&self.file)? == self.id && file_identity(&open_dir(&self.path)?)? == self.id,
            "Native staged directory identity changed")
    }
}
struct HeldFile { path: PathBuf, file: File, id: FileIdentity, size: u64 }
impl HeldFile {
    fn new(path: PathBuf, size: u64, sha: &str, magic: &[u8], deadline: Instant) -> Result<Self> {
        let file = open_image(&path)?;
        let id = file_identity(&file)?;
        let result = Self { path, file, id, size };
        result.verify()?;
        let mut cloned = result.file.try_clone().map_err(|_| "Native staged file clone failed")?;
        cloned.seek(SeekFrom::Start(0)).map_err(|_| "Native staged file seek failed")?;
        let mut head = vec![0;magic.len()];
        cloned.read_exact(&mut head).map_err(|_| "Native staged magic read failed")?;
        require(head == magic, "Native staged file magic mismatch")?;
        require(hash_file(&result.file,size,deadline)? == sha, "Native staged file digest mismatch")?;
        result.verify()?;
        Ok(result)
    }
    fn verify(&self) -> Result<()> {
        require(file_identity(&self.file)? == self.id &&
            self.file.metadata().map_err(|_| "Native staged file metadata unavailable")?.len() == self.size,
            "Native staged held file identity/size changed")?;
        verify_image_path(&self.path,self.id)
    }
}
fn exact_name(name: &str) -> bool {
    !name.is_empty() && name.len() <= 100 && name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b,b'.'|b'_'|b'-')) &&
        (name == "llama-server.exe" || name.to_ascii_lowercase().ends_with(".dll"))
}
fn exact_hex(s: &str,n: usize) -> bool { s.len() == n && s.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)) }
fn names(path: &Path) -> Result<BTreeSet<String>> {
    let mut result = BTreeSet::new();
    for entry in fs::read_dir(path).map_err(|_| "Native stage directory listing failed")? {
        require(result.len() < 256,"Native stage directory entry limit exceeded")?;
        let entry = entry.map_err(|_| "Native stage directory entry unavailable")?;
        let name = entry.file_name().into_string().map_err(|_| "Native stage name invalid")?;
        require(result.insert(name),"Duplicate native stage entry")?;
    }
    Ok(result)
}
fn verify_root() -> Result<PathBuf> {
    require(std::env::var("GITHUB_ACTIONS").ok().as_deref()==Some("true") &&
        std::env::var("RUNNER_OS").ok().as_deref()==Some("Windows") &&
        std::env::var("SILENTEXEC_NATIVE_REAL_QUALIFICATION").ok().as_deref()==Some("1"),
        "Native real fixture admission unavailable")?;
    let parent = PathBuf::from(std::env::var_os("RUNNER_TEMP").ok_or("Native hosted temp root unavailable")?);
    let root = PathBuf::from(std::env::var_os(ROOT_ENV).ok_or("Native real stage root unavailable")?);
    require(parent.is_absolute() && root.is_absolute(), "Native hosted paths must be absolute")?;
    let p = HeldDir::new(parent)?;
    let r = HeldDir::new(root.clone())?;
    let nonce = root.file_name().and_then(OsStr::to_str).and_then(|s|s.strip_prefix(ROOT_PREFIX)).ok_or("Native stage root name invalid")?;
    let parent_canonical = p.path.canonicalize().map_err(|_| "Native hosted temp canonicalization failed")?;
    require(exact_hex(nonce,32) && root.canonicalize().map_err(|_| "Native stage canonicalization failed")?.parent() == Some(parent_canonical.as_path()),
        "Native stage root outside hosted temp")?;
    p.verify()?; r.verify()?;
    Ok(root)
}
struct RuntimeFile { name: String, size: u64, sha: String }
fn read_manifest(root: &Path) -> Result<Vec<RuntimeFile>> {
    let path = root.join("native-held-manifest.json");
    let file = open_image(&path)?;
    let id = file_identity(&file)?;
    let size = file.metadata().map_err(|_| "Native stage manifest metadata unavailable")?.len();
    require((1..=MAX_MANIFEST as u64).contains(&size),"Native stage manifest size invalid")?;
    let mut bytes = Vec::new();
    file.try_clone().map_err(|_| "Native stage manifest clone failed")?.take(size+1).read_to_end(&mut bytes)
        .map_err(|_| "Native stage manifest read failed")?;
    require(bytes.len() as u64 == size,"Native stage manifest size changed")?;
    verify_image_path(&path,id)?;
    let value = super::super::unique_json_object(&bytes).map_err(|_| "Native stage manifest shape invalid")?;
    let entries = value.get("files").and_then(Value::as_array).ok_or("Native stage manifest files missing")?;
    require(value.as_object().is_some_and(|v|v.len()==1) && (2..=256).contains(&entries.len()),
        "Native stage manifest file count invalid")?;
    let mut seen = BTreeSet::new();
    let mut total = 0u64;
    let mut result = Vec::new();
    for item in entries {
        let name=item.get("name").and_then(Value::as_str).ok_or("Native stage manifest name invalid")?;
        let size=item.get("size").and_then(Value::as_u64).ok_or("Native stage manifest size invalid")?;
        let sha=item.get("sha256").and_then(Value::as_str).ok_or("Native stage manifest hash invalid")?;
        require(item.as_object().is_some_and(|v|v.len()==3) && exact_name(name) && exact_hex(sha,64) &&
            (2..=128*1024*1024).contains(&size) && seen.insert(name.to_ascii_lowercase()),
            "Native stage manifest entry invalid")?;
        total=total.checked_add(size).ok_or("Native stage manifest total overflow")?;
        require(total<=MAX_EXTRACTED,"Native stage manifest extraction bound exceeded")?;
        result.push(RuntimeFile { name:name.into(),size,sha:sha.into() });
    }
    require(result.iter().filter(|f|f.name=="llama-server.exe").count()==1,
        "Native stage manifest exact server missing")?;
    Ok(result)
}
pub(super) struct VerifiedStage {
    root: HeldDir, stage_parent: HeldDir, stage: HeldDir, runtime: HeldDir,
    model: HeldFile, archive: HeldFile, extracted: Vec<HeldFile>,
}
impl VerifiedStage {
    pub(super) fn from_hosted_holder() -> Result<Self> {
        let root = HeldDir::new(verify_root()?)?;
        let stage_parent = HeldDir::new(root.path.join("stage"))?;
        let stage = HeldDir::new(stage_parent.path.join(format!("stage-v1-{MODEL_SHA}-{ARCHIVE_SHA}")))?;
        let runtime = HeldDir::new(root.path.join("runtime"))?;
        require(names(&stage.path)? == BTreeSet::from([MODEL.into(),ARCHIVE.into()]),
            "Native staged pair contains unexpected entries")?;
        let manifest = read_manifest(&root.path)?;
        require(names(&runtime.path)? == manifest.iter().map(|f|f.name.clone()).collect(),
            "Native extracted runtime entries mismatch")?;
        let deadline = Instant::now()+Duration::from_secs(120);
        let model = HeldFile::new(stage.path.join(MODEL),MODEL_SIZE,MODEL_SHA,b"GGUF",deadline)?;
        let archive = HeldFile::new(stage.path.join(ARCHIVE),ARCHIVE_SIZE,ARCHIVE_SHA,b"PK\x03\x04",deadline)?;
        let extracted = manifest.iter().map(|f|HeldFile::new(runtime.path.join(&f.name),f.size,&f.sha,b"MZ",deadline)).collect::<Result<Vec<_>>>()?;
        let result = Self {root,stage_parent,stage,runtime,model,archive,extracted};
        result.verify()?;
        Ok(result)
    }
    pub(super) fn verify(&self) -> Result<()> {
        self.root.verify()?; self.stage_parent.verify()?; self.stage.verify()?; self.runtime.verify()?;
        self.model.verify()?; self.archive.verify()?;
        for file in &self.extracted { file.verify()?; }
        require(names(&self.runtime.path)? == self.extracted.iter().filter_map(|f|f.path.file_name().and_then(OsStr::to_str).map(str::to_owned)).collect(),
            "Native runtime namespace changed")
    }
    pub(super) fn root(&self) -> &Path { &self.root.path }
    pub(super) fn runtime(&self) -> &Path { &self.runtime.path }
    pub(super) fn model(&self) -> &Path { &self.model.path }
    pub(super) fn image(&self) -> Result<(&Path,&File,FileIdentity)> {
        let image=self.extracted.iter().find(|f|f.path.file_name()==Some(OsStr::new("llama-server.exe"))).ok_or("Native exact server missing")?;
        Ok((&image.path,&image.file,image.id))
    }
}
