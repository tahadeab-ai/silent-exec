//! Test-only Windows ephemeral authentication material prerequisite.
//! No HTTP route, model process, provider registration, network call or
//! renderer access. Future real qualification must keep this owner alive
//! through the exact process and curl transfer cleanup. The private temp
//! root inherits the hosted worker's ACL: no same-user/hostile-host claim.
use super::{file_identity, FileIdentity, Result};
use std::{
    fs::{self, File, OpenOptions},
    io::{Read, Seek, SeekFrom, Write},
    os::windows::fs::{MetadataExt, OpenOptionsExt},
    path::{Path, PathBuf},
};

#[link(name = "bcrypt")]
extern "system" {
    fn BCryptGenRandom(algorithm: *mut std::ffi::c_void, buffer: *mut u8, bytes: u32, flags: u32) -> i32;
}

fn wipe(bytes: &mut [u8]) {
    // Best-effort wiping of owned buffers only; no claim about CRT/kernel
    // copies, file remnants or complete memory erasure.
    for byte in bytes { unsafe { std::ptr::write_volatile(byte,0); } }
    std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
}
fn random_hex<const N: usize>() -> Result<Vec<u8>> {
    if N != 16 && N != 32 { return Err("Invalid fixture random size"); }
    let mut raw = [0u8;N];
    // BCRYPT_USE_SYSTEM_PREFERRED_RNG: no supplied algorithm handle, no
    // fallback PRNG, exact requested byte count; NTSTATUS zero required.
    let status = unsafe { BCryptGenRandom(std::ptr::null_mut(),raw.as_mut_ptr(),N as u32,0x2) };
    if status != 0 { wipe(&mut raw); return Err("Fixture system CSPRNG failed"); }
    let mut hex = Vec::with_capacity(N*2);
    const DIGITS: &[u8;16] = b"0123456789abcdef";
    for byte in &raw {
        hex.push(DIGITS[(*byte>>4) as usize]);
        hex.push(DIGITS[(*byte&15) as usize]);
    }
    wipe(&mut raw);
    Ok(hex)
}
fn regular(meta: &fs::Metadata) -> bool {
    meta.is_file() && !meta.file_type().is_symlink() && meta.file_attributes() & 0x400 == 0
}
fn directory(meta: &fs::Metadata) -> bool {
    meta.is_dir() && !meta.file_type().is_symlink() && meta.file_attributes() & 0x400 == 0
}
fn open_dir(path: &Path) -> Result<File> {
    if !directory(&fs::symlink_metadata(path).map_err(|_| "Auth root unavailable")?) {
        return Err("Auth root is not a regular directory");
    }
    // BACKUP_SEMANTICS | OPEN_REPARSE_POINT, READ|WRITE sharing, no delete.
    let held = OpenOptions::new().read(true).share_mode(3).custom_flags(0x02000000|0x00200000)
        .open(path).map_err(|_| "Auth root handle unavailable")?;
    if !directory(&held.metadata().map_err(|_| "Auth root handle unavailable")?) {
        return Err("Auth root handle is not a regular directory");
    }
    Ok(held)
}
fn open_file(path: &Path) -> Result<File> {
    if !regular(&fs::symlink_metadata(path).map_err(|_| "Auth file unavailable")?) {
        return Err("Auth file is not regular");
    }
    // GENERIC_READ | FILE_SHARE_READ (no write/delete sharing), OPEN_REPARSE_POINT.
    let held = OpenOptions::new().read(true).share_mode(1).custom_flags(0x00200000)
        .open(path).map_err(|_| "Auth read handle unavailable")?;
    if !regular(&held.metadata().map_err(|_| "Auth read handle unavailable")?) {
        return Err("Auth read handle is not regular");
    }
    Ok(held)
}
fn identity(file: &File) -> Result<FileIdentity> {
    file_identity(file).map_err(|_| "Auth native file identity unavailable")
}
fn same_path_file(path: &Path, expected: FileIdentity) -> Result<()> {
    let reopened = open_file(path)?;
    if identity(&reopened)? != expected { return Err("Auth file identity changed"); }
    Ok(())
}
fn remove_exact_file(path: &Path, expected: FileIdentity) -> Result<()> {
    same_path_file(path,expected)?;
    // Reopened handle dropped before removal. No recursive deletion or
    // arbitrary target; own exclusive root, not a hostile namespace claim.
    fs::remove_file(path).map_err(|_| "Auth file cleanup failed")
}

struct AuthRoot {
    path: PathBuf,
    identity: FileIdentity,
    held: Option<File>,
}
impl AuthRoot {
    fn new_fixture() -> Result<Self> {
        // For this synthetic auth test only. Real hosted qualification later
        // supplies its independently validated exclusive RUNNER_TEMP root.
        let parent = std::env::temp_dir().canonicalize().map_err(|_| "Auth temp root unavailable")?;
        if !directory(&fs::symlink_metadata(&parent).map_err(|_| "Auth temp root unavailable")?) {
            return Err("Auth temp root is not a regular directory");
        }
        let suffix = String::from_utf8(random_hex::<16>()?).map_err(|_| "Auth root nonce failed")?;
        let path = parent.join(format!("silentexec-owned-auth-{suffix}"));
        // create_dir is exclusive: never accept or overwrite an existing root.
        fs::create_dir(&path).map_err(|_| "Exclusive auth root unavailable")?;
        let held = open_dir(&path)?;
        let id = identity(&held)?;
        let root = Self { path, identity:id, held:Some(held) };
        root.verify()?;
        Ok(root)
    }
    fn verify(&self) -> Result<()> {
        let held = self.held.as_ref().ok_or("Auth root already closed")?;
        if identity(held)? != self.identity || identity(&open_dir(&self.path)?)? != self.identity {
            return Err("Auth root identity changed");
        }
        Ok(())
    }
    fn close(&mut self) -> Result<()> {
        if self.held.is_none() { return Ok(()); }
        self.verify()?;
        drop(self.held.take());
        // remove_dir, NOT remove_dir_all: preserve unexpected contents.
        fs::remove_dir(&self.path).map_err(|_| "Auth root cleanup failed")
    }
}
impl Drop for AuthRoot {
    fn drop(&mut self) { let _ = self.close(); }
}

struct AuthFile {
    path: PathBuf,
    id: FileIdentity,
    held: Option<File>,
    expected: Vec<u8>,
}
impl AuthFile {
    fn create(root: &AuthRoot, name: &'static str, expected: Vec<u8>) -> Result<Self> {
        // These names are fixed, not supplied by renderer or task content.
        if !matches!(name,"llama-owned-key.txt"|"llama-owned-header.txt") ||
            expected.is_empty() || expected.len()>128 {
            return Err("Invalid fixed auth file");
        }
        root.verify()?;
        let path = root.path.join(name);
        let mut created = OpenOptions::new().read(true).write(true).create_new(true).share_mode(0)
            .open(&path).map_err(|_| "Exclusive auth file unavailable")?;
        let id = identity(&created)?;
        // Obtain exact identity while original creation handle is held;
        // on write failure remove only that exact owned file.
        let written = created.write_all(&expected).and_then(|_| created.sync_all());
        drop(created);
        if written.is_err() {
            let _ = remove_exact_file(&path,id);
            return Err("Auth file write failed");
        }
        let held = match open_file(&path) {
            Ok(file) => file,
            Err(error) => { let _ = remove_exact_file(&path,id); return Err(error); }
        };
        let auth = Self { path, id, held:Some(held), expected };
        // Exact read-only reopened identity and contents are both required.
        auth.verify(root)?;
        Ok(auth)
    }
    fn verify(&self, root: &AuthRoot) -> Result<()> {
        root.verify()?;
        if self.path.parent()!=Some(root.path.as_path()) {
            return Err("Auth file outside owned root");
        }
        let held = self.held.as_ref().ok_or("Auth file closed")?;
        let meta = held.metadata().map_err(|_| "Auth file metadata unavailable")?;
        if !regular(&meta) || meta.len()!=self.expected.len() as u64 || identity(held)?!=self.id {
            return Err("Auth file identity or size changed");
        }
        same_path_file(&self.path,self.id)?;
        let mut clone = held.try_clone().map_err(|_| "Auth file clone unavailable")?;
        clone.seek(SeekFrom::Start(0)).map_err(|_| "Auth file seek failed")?;
        let mut actual = Vec::new();
        let read = Read::take(clone,self.expected.len() as u64+1).read_to_end(&mut actual);
        let equal = actual==self.expected;
        wipe(&mut actual);
        if read.is_err() || !equal { return Err("Auth file content mismatch"); }
        if identity(held)? != self.id { return Err("Auth file identity changed"); }
        same_path_file(&self.path,self.id)?;
        root.verify()
    }
    fn close(&mut self) -> Result<()> {
        let Some(held) = self.held.as_ref() else { return Ok(()); };
        if identity(held)? != self.id { return Err("Auth file identity changed before cleanup"); }
        same_path_file(&self.path,self.id)?;
        drop(self.held.take());
        remove_exact_file(&self.path,self.id)
    }
}
impl Drop for AuthFile {
    fn drop(&mut self) { let _ = self.close(); wipe(&mut self.expected); }
}

pub(super) struct AuthMaterial {
    key: AuthFile,
    header: AuthFile,
    alias: String,
    root: AuthRoot,
}
impl AuthMaterial {
    pub(super) fn new_fixture() -> Result<Self> {
        let root = AuthRoot::new_fixture()?;
        let alias = format!("silentexec-ci-{}",String::from_utf8(random_hex::<16>()?)
            .map_err(|_| "Auth alias unavailable")?);
        let mut key = random_hex::<32>()?;
        let mut header = b"Authorization: Bearer ".to_vec();
        header.extend_from_slice(&key);
        header.push(b'\n');
        key.push(b'\n');
        let key = AuthFile::create(&root,"llama-owned-key.txt",key)?;
        let header = AuthFile::create(&root,"llama-owned-header.txt",header)?;
        let result = Self { key,header,alias,root };
        result.verify()?;
        Ok(result)
    }
    pub(super) fn verify(&self) -> Result<()> {
        self.key.verify(&self.root)?;
        self.header.verify(&self.root)?;
        if self.key.expected.len()!=65 || self.key.expected[64]!=b'\n' ||
            !self.key.expected[..64].iter().all(|b| b.is_ascii_hexdigit()) ||
            self.header.expected.len()!=22+65 ||
            &self.header.expected[..22]!=b"Authorization: Bearer " ||
            self.header.expected[22..]!=self.key.expected[..] {
            return Err("Auth key/header representation mismatch");
        }
        Ok(())
    }
    pub(super) fn alias(&self) -> &str { &self.alias }
    pub(super) fn root_path(&self) -> &Path { &self.root.path }
    pub(super) fn key_path(&self) -> Result<&Path> { self.verify()?; Ok(&self.key.path) }
    pub(super) fn header_path(&self) -> Result<&Path> { self.verify()?; Ok(&self.header.path) }
    pub(super) fn close(&mut self) -> Result<()> {
        self.root.verify()?;
        let a = self.key.close();
        let b = self.header.close();
        a?;
        b?;
        self.root.close()
    }
}
impl Drop for AuthMaterial {
    fn drop(&mut self) { if self.root.held.is_some() { let _ = self.close(); } }
}

#[test]
fn native_ephemeral_auth_files_owned_bounded_and_cleanup() {
    let mut a = AuthMaterial::new_fixture().unwrap();
    let mut b = AuthMaterial::new_fixture().unwrap();
    a.verify().unwrap();
    b.verify().unwrap();
    assert!(a.alias.len()==46 && b.alias.len()==46,"Invalid synthetic alias length");
    assert!(a.alias!=b.alias,"Fixture aliases unexpectedly equal");
    assert!(a.key.expected!=b.key.expected,"Fixture random keys unexpectedly equal");
    // Equality checks never format secret bytes. Opening write access and
    // deletion must be refused while the exact read handles remain held.
    for auth in [&a,&b] {
        for file in [&auth.key,&auth.header] {
            assert!(OpenOptions::new().write(true).open(&file.path).is_err());
            assert!(fs::remove_file(&file.path).is_err());
        }
        auth.verify().unwrap();
    }
    let a_root = a.root.path.clone();
    let b_root = b.root.path.clone();
    a.close().unwrap();
    b.close().unwrap();
    assert!(!a_root.exists() && !b_root.exists());

    // Do not recursively delete unknown content: remove our exact two files,
    // retain an unexpected marker and report directory cleanup failure.
    let mut c = AuthMaterial::new_fixture().unwrap();
    let root = c.root.path.clone();
    let marker = root.join("unrelated-fixture.txt");
    fs::write(&marker,b"synthetic retained content").unwrap();
    assert!(c.close().is_err());
    assert!(fs::read(&marker).unwrap()==b"synthetic retained content");
    assert!(!c.key.path.exists() && !c.header.path.exists());
    // Only the test itself owns the separately planted marker.
    fs::remove_file(marker).unwrap();
    fs::remove_dir(root).unwrap();
    println!("SILENTEXEC_NATIVE_EPHEMERAL_AUTH_FIXTURE_PASS");
}
