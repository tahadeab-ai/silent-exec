//! Read-only manifest qualification and explicit staging of one pinned
//! local GGUF/runtime pair. Staging is not model activation, installation,
//! parser qualification, or permission to spawn an executable.
use crate::model_manager::ModelManager;
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::fs::{self, File, Metadata, OpenOptions};
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
struct ModelPin {
    repo: String,
    revision: String,
    path: String,
    size_bytes: u64,
    sha256: String,
    license: String,
    quantization: String,
    declared_context: u32,
    text_chat_candidate: bool,
    tools_qualified: bool,
    vision_qualified: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
struct RuntimePin {
    repo: String,
    revision: String,
    stable_release: String,
    release_tag: String,
    asset_id: u64,
    asset_name: String,
    target: String,
    size_bytes: u64,
    sha256: String,
    license: String,
}

/// Publicly inspectable but not deserializable or caller-constructible. External
/// manifests cannot authorize new model/runtime artifacts.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct ManagedAdmissionManifest {
    schema_version: u32,
    model: ModelPin,
    runtime: RuntimePin,
}

/// Only the exact reviewed bytes are eligible for this staging lane.
/// Evidence:
/// HF immutable tree: https://huggingface.co/api/models/Qwen/Qwen2.5-0.5B-Instruct-GGUF/tree/9217f5db79a29953eb74d5343926648285ec7e67
/// HF LICENSE: https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/blob/9217f5db79a29953eb74d5343926648285ec7e67/LICENSE
/// Stable release v1.2.0 identifies build b13368 via nightly-tag.txt.
/// Runtime metadata: https://api.github.com/repos/ggml-org/llama.cpp/releases/assets/890029202
/// Runtime source LICENSE: https://github.com/ggml-org/llama.cpp/blob/7b923e60af99239b876f33c192b736623ab573cf/LICENSE
///
/// Text chat is a candidate capability, not a qualified inference claim.
/// No weights or runtime binaries are embedded or fetched by this module.
pub fn approved_windows_cpu_manifest() -> ManagedAdmissionManifest {
    ManagedAdmissionManifest {
        schema_version: 1,
        model: ModelPin {
            repo: "Qwen/Qwen2.5-0.5B-Instruct-GGUF".into(),
            revision: "9217f5db79a29953eb74d5343926648285ec7e67".into(),
            path: "qwen2.5-0.5b-instruct-q4_k_m.gguf".into(),
            size_bytes: 491_400_032,
            sha256: "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db".into(),
            license: "Apache-2.0".into(),
            quantization: "Q4_K_M".into(),
            declared_context: 8192,
            text_chat_candidate: true,
            tools_qualified: false,
            vision_qualified: false,
        },
        runtime: RuntimePin {
            repo: "ggml-org/llama.cpp".into(),
            revision: "7b923e60af99239b876f33c192b736623ab573cf".into(),
            stable_release: "v1.2.0".into(),
            release_tag: "b13368".into(),
            asset_id: 890029202,
            asset_name: "llama-b13368-bin-win-cpu-x64.zip".into(),
            target: "x86_64-pc-windows-msvc".into(),
            size_bytes: 27_446_602,
            sha256: "6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f".into(),
            license: "MIT".into(),
        },
    }
}

fn exact_hex(value: &str, len: usize) -> bool {
    value.len() == len && value.bytes().all(|b| b.is_ascii_hexdigit())
}

fn safe_name(s: &str) -> bool {
    !s.is_empty()
        && s != "."
        && s != ".."
        && s.bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-'))
}

fn safe_repo(s: &str) -> bool {
    let parts: Vec<_> = s.split('/').collect();
    parts.len() == 2 && parts.iter().all(|part| safe_name(part))
}

fn validate_manifest(manifest: &ManagedAdmissionManifest) -> Result<(), String> {
    let m = &manifest.model;
    let r = &manifest.runtime;
    if manifest.schema_version != 1
        || !safe_repo(&m.repo)
        || !exact_hex(&m.revision, 40)
        || !safe_name(&m.path)
        || !m.path.ends_with(".gguf")
        || m.size_bytes < 4
        || !exact_hex(&m.sha256, 64)
        || m.license != "Apache-2.0"
        || m.quantization != "Q4_K_M"
        || m.declared_context == 0
        || !m.text_chat_candidate
        || m.tools_qualified
        || m.vision_qualified
        || !safe_repo(&r.repo)
        || !exact_hex(&r.revision, 40)
        || !safe_name(&r.stable_release)
        || !safe_name(&r.release_tag)
        || !safe_name(&r.asset_name)
        || !r.asset_name.ends_with(".zip")
        || r.asset_id == 0
        || r.target != "x86_64-pc-windows-msvc"
        || r.size_bytes < 4
        || !exact_hex(&r.sha256, 64)
        || r.license != "MIT"
    {
        return Err("Invalid managed artifact manifest".into());
    }
    Ok(())
}

fn link_or_reparse(meta: &Metadata) -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        const FILE_ATTRIBUTE_REPARSE_POINT: u32 = 0x400;
        meta.file_type().is_symlink() || meta.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0
    }
    #[cfg(not(windows))]
    {
        meta.file_type().is_symlink()
    }
}

fn checked_root(path: &Path) -> Result<PathBuf, String> {
    if !path.is_absolute() {
        return Err("Artifact root must be an absolute path".into());
    }
    let meta = fs::symlink_metadata(path).map_err(|e| e.to_string())?;
    if link_or_reparse(&meta) || !meta.is_dir() {
        return Err("Artifact root must be a real directory, not a link".into());
    }
    path.canonicalize().map_err(|e| e.to_string())
}

/// Roots are explicitly user-approved, existing, private directories. Reject
/// links/reparse points at their boundary and in every relative path component.
/// This is not a defense against a separate process concurrently replacing
/// directory namespaces: activation still requires secure owned storage/handles.
fn checked_existing_file(root_input: &Path, root: &Path, file: &Path) -> Result<PathBuf, String> {
    let relative = file
        .strip_prefix(root_input)
        .map_err(|_| "Selected artifact lies outside its approved root".to_string())?;
    let mut current = root.to_path_buf();
    let mut components = relative.components().peekable();
    if components.peek().is_none() {
        return Err("Select an artifact file, not its root".into());
    }
    while let Some(component) = components.next() {
        let Component::Normal(name) = component else {
            return Err("Artifact path contains an invalid component".into());
        };
        if name.to_string_lossy().contains(':') {
            return Err("Artifact path includes an alternate stream".into());
        }
        current.push(name);
        let meta = fs::symlink_metadata(&current).map_err(|e| e.to_string())?;
        if link_or_reparse(&meta)
            || (components.peek().is_some() && !meta.is_dir())
            || (components.peek().is_none() && !meta.is_file())
        {
            return Err("Artifact path includes a link or an unexpected file type".into());
        }
    }
    let resolved = current.canonicalize().map_err(|e| e.to_string())?;
    if !resolved.starts_with(root) {
        return Err("Artifact path escapes its approved root".into());
    }
    Ok(resolved)
}

fn validate_runtime_archive(path: &Path, pin: &RuntimePin) -> Result<(), String> {
    let meta = fs::symlink_metadata(path).map_err(|e| e.to_string())?;
    if link_or_reparse(&meta) || !meta.is_file() || meta.len() != pin.size_bytes {
        return Err("Runtime archive must be a regular file of the exact pinned size".into());
    }
    let mut file = File::open(path).map_err(|e| e.to_string())?;
    let mut magic = [0u8; 4];
    file.read_exact(&mut magic).map_err(|e| e.to_string())?;
    if &magic != b"PK\x03\x04" {
        return Err("Runtime archive does not have a ZIP file header".into());
    }
    let mut digest = Sha256::new();
    digest.update(magic);
    let mut count = 4u64;
    let mut buf = [0u8; 65536];
    loop {
        let n = file.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 {
            break;
        }
        count = count.checked_add(n as u64).ok_or("Runtime size overflow")?;
        if count > pin.size_bytes {
            return Err("Runtime archive changed during validation".into());
        }
        digest.update(&buf[..n]);
    }
    if count != pin.size_bytes
        || file.metadata().map_err(|e| e.to_string())?.len() != pin.size_bytes
        || !format!("{:x}", digest.finalize()).eq_ignore_ascii_case(&pin.sha256)
    {
        return Err("Runtime archive size or SHA-256 mismatch".into());
    }
    Ok(())
}

fn copy_exclusive(source: &Path, destination: &Path, size: u64) -> Result<(), String> {
    let mut input = File::open(source).map_err(|e| e.to_string())?;
    let mut output = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(destination)
        .map_err(|e| e.to_string())?;
    let copied = std::io::copy(&mut (&mut input).take(size.saturating_add(1)), &mut output)
        .map_err(|e| e.to_string())?;
    if copied != size {
        return Err("Artifact changed during staging; no activation occurred".into());
    }
    output.flush().map_err(|e| e.to_string())?;
    output.sync_all().map_err(|e| e.to_string())?;
    Ok(())
}

/// Result means both staged byte streams were verified; it does not certify
/// runtime extraction, executable provenance, GGUF parser safety or inference.
/// It is not an activation permit: a later loader must rehash both staged
/// artifacts immediately before use and retain verified, securely owned handles.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StagedManagedPair {
    directory: PathBuf,
    model_path: PathBuf,
    runtime_archive_path: PathBuf,
}

impl StagedManagedPair {
    pub fn directory(&self) -> &Path {
        &self.directory
    }

    pub fn model_path(&self) -> &Path {
        &self.model_path
    }

    pub fn runtime_archive_path(&self) -> &Path {
        &self.runtime_archive_path
    }
}

/// Stages the approved Windows CPU artifact pair from existing files only.
/// No auto-download, execution, extraction, activation, replacement or deletion.
/// A failed copy remains isolated in its stage directory and never returns
/// an admitted pair. An existing stage is rejected rather than overwritten.
pub fn stage_approved_windows_cpu_pair(
    manager: &ModelManager,
    source_root: &Path,
    selected_model: &Path,
    selected_runtime_archive: &Path,
) -> Result<StagedManagedPair, String> {
    stage_existing_pair(
        &approved_windows_cpu_manifest(),
        manager,
        source_root,
        selected_model,
        selected_runtime_archive,
    )
}

fn stage_existing_pair(
    manifest: &ManagedAdmissionManifest,
    manager: &ModelManager,
    source_root: &Path,
    selected_model: &Path,
    selected_runtime_archive: &Path,
) -> Result<StagedManagedPair, String> {
    validate_manifest(manifest)?;
    let root = checked_root(source_root)?;
    let cache = checked_root(manager.cache_dir())?;
    ModelManager::assert_not_in_git_repo(&cache)?;
    let model = checked_existing_file(source_root, &root, selected_model)?;
    let archive = checked_existing_file(source_root, &root, selected_runtime_archive)?;
    ModelManager::validate_gguf_file(
        &model,
        &root,
        manifest.model.size_bytes,
        &manifest.model.sha256,
    )?;
    validate_runtime_archive(&archive, &manifest.runtime)?;

    // An exclusive directory prevents a stale or attacker-supplied stage from
    // being reused. Neither existing files nor failed drafts are deleted.
    let directory = cache.join(format!(
        "stage-v1-{}-{}",
        manifest.model.sha256, manifest.runtime.sha256
    ));
    fs::create_dir(&directory).map_err(|e| format!("Cannot create exclusive stage: {}", e))?;
    let canonical_stage = checked_root(&directory)?;
    if !canonical_stage.starts_with(&cache) {
        return Err("Stage escaped its approved cache root".into());
    }
    let model_path = canonical_stage.join(&manifest.model.path);
    let runtime_archive_path = canonical_stage.join(&manifest.runtime.asset_name);
    copy_exclusive(&model, &model_path, manifest.model.size_bytes)?;
    copy_exclusive(&archive, &runtime_archive_path, manifest.runtime.size_bytes)?;
    let checked_model = checked_existing_file(&canonical_stage, &canonical_stage, &model_path)?;
    let checked_archive =
        checked_existing_file(&canonical_stage, &canonical_stage, &runtime_archive_path)?;
    ModelManager::validate_gguf_file(
        &checked_model,
        &canonical_stage,
        manifest.model.size_bytes,
        &manifest.model.sha256,
    )?;
    validate_runtime_archive(&checked_archive, &manifest.runtime)?;
    Ok(StagedManagedPair {
        directory: canonical_stage,
        model_path: checked_model,
        runtime_archive_path: checked_archive,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static NEXT_FIXTURE_NONCE: AtomicU64 = AtomicU64::new(0);

    // Windows clock ticks can repeat across parallel tests. Reserve each
    // directory exclusively with a process-wide nonce; a stale or occupied
    // path must never be reused or removed by a different fixture.
    fn create_unique_fixture_root(base: &Path, prefix: &str, counter: &AtomicU64) -> PathBuf {
        for _ in 0..128 {
            let nonce = counter.fetch_add(1, Ordering::Relaxed);
            let root = base.join(format!("{prefix}-{nonce}"));
            match fs::create_dir(&root) {
                Ok(()) => return root,
                Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(error) => {
                    panic!("Could not create managed-admission fixture directory: {error}");
                }
            }
        }
        panic!("Could not reserve a unique managed-admission fixture directory");
    }

    const MODEL: &[u8] = b"GGUFfixture-not-a-real-model";
    const ZIP: &[u8] = b"PK\x03\x04fixture-not-a-real-archive";

    // Separate hosted qualification pin, not the production admission
    // manifest. The exact model was previously verified in Android local
    // text inference; this does not qualify desktop inference or redistribute
    // converted weights. Immutable HF metadata declares Apache-2.0 and
    // Qwen/Qwen3.5-2B base; conversion provenance is not independently reproduced.
    fn native_qwen35_qualification_manifest() -> ManagedAdmissionManifest {
        let mut manifest = approved_windows_cpu_manifest();
        manifest.model = ModelPin {
            repo: "unsloth/Qwen3.5-2B-GGUF".into(),
            revision: "f6d5376be1edb4d416d56da11e5397a961aca8ae".into(),
            path: "Qwen3.5-2B-Q4_K_M.gguf".into(),
            size_bytes: 1_280_835_840,
            sha256: "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223".into(),
            license: "Apache-2.0".into(),
            quantization: "Q4_K_M".into(),
            declared_context: 262_144,
            text_chat_candidate: true,
            tools_qualified: false,
            vision_qualified: false,
        };
        manifest
    }

    #[test]
    fn native_qwen35_qualification_pin_rejects_nonpinned_bytes_without_staging() {
        let pin = native_qwen35_qualification_manifest();
        validate_manifest(&pin).unwrap();
        assert_eq!(pin.model.repo, "unsloth/Qwen3.5-2B-GGUF");
        assert_eq!(pin.model.revision, "f6d5376be1edb4d416d56da11e5397a961aca8ae");
        assert_eq!(pin.model.path, "Qwen3.5-2B-Q4_K_M.gguf");
        assert_eq!(pin.model.size_bytes, 1_280_835_840);
        assert_eq!(pin.runtime, approved_windows_cpu_manifest().runtime);
        assert_eq!(approved_windows_cpu_manifest().model.size_bytes, 491_400_032);
        let fixture = Fixture::new();
        // This is actual existing staging code with tiny unqualified inputs.
        assert!(fixture.stage(&pin).is_err());
        assert_eq!(fs::read_dir(fixture.manager.cache_dir()).unwrap().count(), 0);
        assert_eq!(fs::read(&fixture.model).unwrap(), MODEL);
        assert_eq!(fs::read(&fixture.archive).unwrap(), ZIP);
    }

    // Not compiled on other targets, not run by normal CI. Future dedicated
    // owner-gated workflow supplies an exclusive staging root that already
    // contains verified downloads. This test never downloads or launches.
    #[cfg(all(windows, target_arch = "x86_64"))]
    #[test]
    #[ignore = "Requires exact dedicated hosted Windows GGUF stage inputs"]
    fn ci_stage_exact_native_qwen35_pair() {
        use std::os::windows::ffi::OsStrExt;
        use std::os::windows::fs::MetadataExt;
        #[link(name = "kernel32")]
        extern "system" {
            fn GetDiskFreeSpaceExW(
                root: *const u16, available: *mut u64, total: *mut u64, free: *mut u64
            ) -> i32;
        }
        assert_eq!(std::env::var("GITHUB_ACTIONS").unwrap_or_default(), "true");
        assert_eq!(std::env::var("RUNNER_OS").unwrap_or_default(), "Windows");
        let runner_temp = PathBuf::from(std::env::var_os("RUNNER_TEMP")
            .expect("Dedicated hosted runner root is required"));
        let root = PathBuf::from(std::env::var_os("SILENTEXEC_NATIVE_OWNED_STAGE_ROOT")
            .expect("Dedicated hosted stage root is required"));
        let name = root.file_name().and_then(|n| n.to_str()).expect("Stage directory name");
        let suffix = name.strip_prefix("silentexec-native-owned-gguf-")
            .expect("Dedicated stage directory prefix");
        assert_eq!(suffix.len(), 32);
        assert!(suffix.bytes().all(|b| b.is_ascii_hexdigit()));
        assert!(root.is_absolute() && runner_temp.is_absolute());
        let meta = fs::symlink_metadata(&root).expect("Dedicated stage directory");
        assert!(meta.is_dir() && !meta.file_type().is_symlink() && meta.file_attributes() & 0x400 == 0);
        let temp_meta = fs::symlink_metadata(&runner_temp).expect("Hosted runner temp directory");
        assert!(temp_meta.is_dir() && !temp_meta.file_type().is_symlink() && temp_meta.file_attributes() & 0x400 == 0);
        let canonical_temp = checked_root(&runner_temp).expect("Hosted runner temp identity");
        let canonical_root = checked_root(&root).expect("Dedicated stage root identity");
        assert_eq!(canonical_root.parent(), Some(canonical_temp.as_path()));
        ModelManager::assert_not_in_git_repo(&canonical_root).expect("Stage must be outside Git");
        let source = canonical_root.join("downloads");
        assert_eq!(checked_root(&source).expect("Dedicated selected root"), source);
        let pin = native_qwen35_qualification_manifest();
        let selected = source.join(&pin.model.path);
        let archive = source.join(&pin.runtime.asset_name);
        let mut names: Vec<_> = fs::read_dir(&source).expect("Selected artifact directory")
            .map(|entry| entry.expect("Selected artifact entry").file_name()).collect();
        names.sort();
        let mut expected = vec![std::ffi::OsString::from(pin.model.path.as_str()),
            std::ffi::OsString::from(pin.runtime.asset_name.as_str())];
        expected.sort();
        assert_eq!(names, expected);
        // Downloads already present. Retain the conservative pre-approved
        // 4 GiB free-space lower bound before making the staged copy.
        let mut root_wide: Vec<u16> = canonical_root.as_os_str().encode_wide().collect();
        assert!(!root_wide.contains(&0));
        root_wide.push(0);
        let mut available = 0u64;
        assert!(unsafe { GetDiskFreeSpaceExW(root_wide.as_ptr(),&mut available,
            std::ptr::null_mut(),std::ptr::null_mut()) } != 0 && available >= 4*1024*1024*1024,
            "Insufficient dedicated stage free space");
        let cache = canonical_root.join("stage");
        fs::create_dir(&cache).expect("Exclusive stage cache required");
        let manager = ModelManager::new(Some(cache.clone())).expect("Dedicated stage manager");
        // Reuse production exact pin validation/copy-exclusive/re-hash logic,
        // without making this alternative pin available to production callers.
        let staged = stage_existing_pair(&pin,&manager,&source,&selected,&archive)
            .expect("Exact native Qwen stage verification failed");
        assert_eq!(staged.model_path().file_name(),selected.file_name());
        assert_eq!(staged.runtime_archive_path().file_name(),archive.file_name());
        assert_eq!(staged.directory().parent(),Some(cache.as_path()));
        assert!(selected.is_file() && archive.is_file());
        // No artifact paths, prompts, keys, raw contents or model output.
        println!("SILENTEXEC_NATIVE_QWEN35_EXACT_MANAGED_STAGE_PASS");
    }



    fn fixture_manifest() -> ManagedAdmissionManifest {
        let mut m = approved_windows_cpu_manifest();
        m.model.size_bytes = MODEL.len() as u64;
        m.model.sha256 = format!("{:x}", Sha256::digest(MODEL));
        m.runtime.size_bytes = ZIP.len() as u64;
        m.runtime.sha256 = format!("{:x}", Sha256::digest(ZIP));
        m
    }

    struct Fixture {
        root: PathBuf,
        source: PathBuf,
        model: PathBuf,
        archive: PathBuf,
        manager: ModelManager,
    }

    impl Fixture {
        fn new() -> Self {
            let base = std::env::temp_dir().canonicalize().unwrap();
            let prefix = format!(
                "silentexec-managed-admission-{}-{}",
                std::process::id(),
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap()
                    .as_nanos()
            );
            let root = create_unique_fixture_root(&base, &prefix, &NEXT_FIXTURE_NONCE);
            let source = root.join("selected");
            fs::create_dir(&source).unwrap();
            let model = source.join("local.gguf");
            let archive = source.join("runtime.zip");
            fs::write(&model, MODEL).unwrap();
            fs::write(&archive, ZIP).unwrap();
            let manager = ModelManager::new(Some(root.join("cache"))).unwrap();
            Self {
                root,
                source,
                model,
                archive,
                manager,
            }
        }

        fn stage(&self, pin: &ManagedAdmissionManifest) -> Result<StagedManagedPair, String> {
            stage_existing_pair(pin, &self.manager, &self.source, &self.model, &self.archive)
        }
    }

    impl Drop for Fixture {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.root);
        }
    }

    #[test]
    fn parallel_fixture_roots_skip_occupied_name_without_reuse() {
        let fixture = Fixture::new();
        let base = &fixture.root;
        let occupied = base.join("collision-0");
        fs::create_dir(&occupied).unwrap();
        let sentinel = occupied.join("sentinel.txt");
        fs::write(&sentinel, b"keep").unwrap();
        let counter = AtomicU64::new(0);
        let start = std::sync::Barrier::new(2);

        let (first, second) = std::thread::scope(|scope| {
            let a = scope.spawn(|| {
                start.wait();
                create_unique_fixture_root(base, "collision", &counter)
            });
            let b = scope.spawn(|| {
                start.wait();
                create_unique_fixture_root(base, "collision", &counter)
            });
            (a.join().unwrap(), b.join().unwrap())
        });

        assert_ne!(first, second);
        assert_ne!(first, occupied);
        assert_ne!(second, occupied);
        assert!(first.is_dir() && second.is_dir());
        assert_eq!(first.parent(), Some(base.as_path()));
        assert_eq!(second.parent(), Some(base.as_path()));
        assert_eq!(fs::read_dir(&first).unwrap().count(), 0);
        assert_eq!(fs::read_dir(&second).unwrap().count(), 0);
        assert_eq!(fs::read(&sentinel).unwrap(), b"keep".as_slice());
        assert_eq!(counter.load(Ordering::Relaxed), 3);
    }

    #[test]
    fn pinned_provenance_and_capability_admission() {
        let m = approved_windows_cpu_manifest();
        validate_manifest(&m).unwrap();
        assert_eq!(m.model.size_bytes, 491_400_032);
        assert_eq!(m.runtime.asset_id, 890029202);
        assert_eq!(m.runtime.size_bytes, 27_446_602);
        assert!(m.model.text_chat_candidate);
        assert!(!m.model.tools_qualified);
        assert!(!m.model.vision_qualified);
    }

    #[test]
    fn stages_exact_fixture_pair_without_replacing_or_deleting_sources() {
        let f = Fixture::new();
        let manifest = fixture_manifest();
        let staged = f.stage(&manifest).unwrap();
        assert_eq!(fs::read(staged.model_path()).unwrap(), MODEL);
        assert_eq!(fs::read(staged.runtime_archive_path()).unwrap(), ZIP);
        assert_eq!(fs::read(&f.model).unwrap(), MODEL);
        assert_eq!(fs::read(&f.archive).unwrap(), ZIP);
        assert!(staged.directory().starts_with(f.manager.cache_dir()));
        // Cannot overwrite or silently reuse a stage.
        assert!(f.stage(&manifest).is_err());
        assert_eq!(fs::read(staged.model_path()).unwrap(), MODEL);
        assert_eq!(fs::read(staged.runtime_archive_path()).unwrap(), ZIP);
    }

    #[test]
    fn invalid_manifest_hash_size_and_paths_rejected_before_staging() {
        let f = Fixture::new();
        let good = fixture_manifest();
        let mut bad = good.clone();
        bad.model.revision = "main".into();
        assert!(f.stage(&bad).is_err());
        bad = good.clone();
        bad.model.sha256 = "SKIP".into();
        assert!(f.stage(&bad).is_err());
        bad = good.clone();
        bad.runtime.asset_name = "../escape.zip".into();
        assert!(f.stage(&bad).is_err());
        bad = good.clone();
        bad.runtime.size_bytes += 1;
        assert!(f.stage(&bad).is_err());
        bad = good.clone();
        bad.model.sha256 = "0".repeat(64);
        assert!(f.stage(&bad).is_err());
        let outside = f.root.join("other.gguf");
        fs::write(&outside, MODEL).unwrap();
        assert!(stage_existing_pair(&good, &f.manager, &f.source, &outside, &f.archive).is_err());
        let invalid_zip = f.source.join("invalid.zip");
        let non_zip = b"NOPEfixture";
        fs::write(&invalid_zip, non_zip).unwrap();
        bad = good.clone();
        bad.runtime.size_bytes = non_zip.len() as u64;
        bad.runtime.sha256 = format!("{:x}", Sha256::digest(non_zip));
        assert!(stage_existing_pair(&bad, &f.manager, &f.source, &f.model, &invalid_zip).is_err());
        let invalid_model = f.source.join("invalid.gguf");
        fs::write(&invalid_model, non_zip).unwrap();
        bad = good.clone();
        bad.model.size_bytes = non_zip.len() as u64;
        bad.model.sha256 = format!("{:x}", Sha256::digest(non_zip));
        assert!(
            stage_existing_pair(&bad, &f.manager, &f.source, &invalid_model, &f.archive).is_err()
        );
        assert_eq!(fs::read_dir(f.manager.cache_dir()).unwrap().count(), 0);
        assert_eq!(fs::read(&f.model).unwrap(), MODEL);
        assert_eq!(fs::read(&f.archive).unwrap(), ZIP);
    }

    #[cfg(unix)]
    #[test]
    fn rejects_links_and_existing_stage_directory() {
        use std::os::unix::fs::symlink;
        let f = Fixture::new();
        let good = fixture_manifest();
        let linked = f.source.join("link.gguf");
        symlink(&f.model, &linked).unwrap();
        assert!(stage_existing_pair(&good, &f.manager, &f.source, &linked, &f.archive).is_err());
        let linked_dir = f.source.join("linked-dir");
        symlink(&f.source, &linked_dir).unwrap();
        assert!(stage_existing_pair(
            &good,
            &f.manager,
            &f.source,
            &linked_dir.join("local.gguf"),
            &f.archive
        )
        .is_err());
        let dest = f.manager.cache_dir().join(format!(
            "stage-v1-{}-{}",
            good.model.sha256, good.runtime.sha256
        ));
        symlink(&f.source, &dest).unwrap();
        assert!(f.stage(&good).is_err());
        assert_eq!(fs::read(&f.model).unwrap(), MODEL);
        assert_eq!(fs::read(&f.archive).unwrap(), ZIP);
    }
}
