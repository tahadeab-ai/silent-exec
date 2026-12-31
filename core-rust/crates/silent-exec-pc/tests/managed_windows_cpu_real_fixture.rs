//! Opt-in Windows Actions fixture; actual read-only admission and staging.
//! No downloads or process activation are permitted by this Rust test.
#![cfg(all(target_os = "windows", target_arch = "x86_64"))]

use silent_exec_pc::managed_admission::stage_approved_windows_cpu_pair;
use silent_exec_pc::ModelManager;
use std::path::PathBuf;

#[test]
#[ignore = "Opt-in hosted CI only; requires the pinned public fixture pair"]
fn ci_stage_exact_approved_pair() {
    assert_eq!(std::env::var("GITHUB_ACTIONS").as_deref(), Ok("true"));
    let runner = PathBuf::from(std::env::var_os("RUNNER_TEMP").expect("Hosted runner temp"))
        .canonicalize()
        .expect("Runner temp exists");
    let input = PathBuf::from(
        std::env::var_os("SILENTEXEC_CI_MANAGED_ROOT").expect("Explicit isolated fixture root"),
    );
    let root = input.canonicalize().expect("Fixture root exists");
    assert_eq!(root.parent(), Some(runner.as_path()));
    assert!(root
        .file_name()
        .and_then(|name| name.to_str())
        .is_some_and(|name| name.starts_with("silentexec-real-model-ci-")));
    let source = root.join("selected");
    let cache = root.join("stage");
    assert!(!cache.exists(), "Exclusively created cache required");
    let manager = ModelManager::new(Some(cache)).expect("Isolated model cache");
    let result = stage_approved_windows_cpu_pair(
        &manager,
        &source,
        &source.join("qwen2.5-0.5b-instruct-q4_k_m.gguf"),
        &source.join("llama-b13368-bin-win-cpu-x64.zip"),
    )
    .expect("Exact approved pair must stage without activation");
    assert!(result
        .directory()
        .starts_with(manager.cache_dir().canonicalize().unwrap()));
    assert!(result.model_path().is_file());
    assert!(result.runtime_archive_path().is_file());
    assert!(source.join("qwen2.5-0.5b-instruct-q4_k_m.gguf").is_file());
    assert!(source.join("llama-b13368-bin-win-cpu-x64.zip").is_file());
    println!("SILENTEXEC_REAL_ARTIFACT_STAGING_OK");
}
