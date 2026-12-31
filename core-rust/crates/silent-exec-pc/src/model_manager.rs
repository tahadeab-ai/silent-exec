//! GitHub Release Model Manager
//! Catalog discovery and read-only GGUF verification; legacy unpinned downloads are disabled.
//! Strictly enforces that model weights are stored outside the Git repository.

use crate::process_helper::hidden_command;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use std::fs::{self, File};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub enum DownloadStatus {
    Downloading,
    Paused,
    Verifying,
    Completed,
    Cancelled,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct DownloadProgress {
    pub downloaded_bytes: u64,
    pub total_bytes: u64,
    pub speed_mbps: f64,
    pub eta_seconds: u64,
    pub status: DownloadStatus,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ModelDownloadInfo {
    pub tag: String,
    pub filename: String,
    pub path: PathBuf,
    pub sha256: String,
    pub size_bytes: u64,
    pub already_cached: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ModelReleaseInfo {
    pub tag: String,
    pub name: String,
    pub filename: String,
    pub size_bytes: u64,
    pub is_cached: bool,
    pub is_active: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub download_url: Option<String>,
    #[serde(default)]
    pub params: String,
    #[serde(default)]
    pub context_window: String,
    #[serde(default)]
    pub ram_required_gb: String,
    #[serde(default)]
    pub speed_tier: String,
    #[serde(default)]
    pub recommended_for: String,
    #[serde(default)]
    pub is_recommended: bool,
}

#[derive(Debug, Clone)]
pub struct ModelManager {
    cache_dir: PathBuf,
    repo: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DesktopOllamaPreset {
    pub id: String,
    pub model: String,
    pub display_name: String,
    pub hardware_tier: String,
    pub notes: String,
    pub is_default: bool,
}

impl ModelManager {
    /// Returns the 2026 Desktop recommended Ollama / hybrid MCP+GUI presets.
    #[must_use]
    pub fn desktop_recommended_presets() -> Vec<DesktopOllamaPreset> {
        vec![
            DesktopOllamaPreset {
                id: "qwen3.5-4b".to_string(),
                model: "qwen3.5:4b".to_string(),
                display_name: "Qwen3.5-4B (Default 16 GB RAM PC)".to_string(),
                hardware_tier: "16 GB RAM".to_string(),
                notes: "Recommended default for 16 GB RAM PCs; non-thinking fast JSON".to_string(),
                is_default: true,
            },
            DesktopOllamaPreset {
                id: "qwen3.5-9b-q4km".to_string(),
                model: "qwen3.5:9b-q4_K_M".to_string(),
                display_name: "Qwen3.5-9B-Q4_K_M (12 GB+ GPU)".to_string(),
                hardware_tier: "12 GB+ GPU".to_string(),
                notes: "High-accuracy multi-step reasoning for 12 GB+ VRAM GPUs".to_string(),
                is_default: false,
            },
            DesktopOllamaPreset {
                id: "gui-owl-1.5".to_string(),
                model: "GUI-Owl-1.5-2B/4B-Instruct".to_string(),
                display_name: "GUI-Owl-1.5-2B/4B-Instruct (MIT Hybrid MCP+GUI)".to_string(),
                hardware_tier: "8-16 GB RAM / GPU".to_string(),
                notes: "MIT-licensed hybrid MCP + GUI grounding agent".to_string(),
                is_default: false,
            },
        ]
    }

    pub fn new(custom_cache: Option<PathBuf>) -> Result<Self, String> {
        let cache_dir = match custom_cache {
            Some(p) => p,
            None => Self::default_cache_dir(),
        };

        // Guard against storing models inside a git repository
        Self::assert_not_in_git_repo(&cache_dir)?;

        fs::create_dir_all(&cache_dir).map_err(|e| {
            format!(
                "Failed to create model cache directory at {}: {}",
                cache_dir.display(),
                e
            )
        })?;

        Ok(Self {
            cache_dir,
            repo: "tahadeab-ai/silent-exec".to_string(),
        })
    }

    pub fn with_repo(mut self, repo: String) -> Self {
        self.repo = repo;
        self
    }

    pub fn cache_dir(&self) -> &Path {
        &self.cache_dir
    }

    /// Finds an existing cached .gguf model file in the cache directory.
    pub fn find_cached_model(&self) -> Option<PathBuf> {
        let preferred = self.cache_dir.join("Qwen2.5-1.5B-Instruct.Q4_K_M.gguf");
        if preferred.is_file() {
            return Some(preferred);
        }

        if let Ok(entries) = fs::read_dir(&self.cache_dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_file() && path.extension().and_then(|e| e.to_str()) == Some("gguf") {
                    return Some(path);
                }
            }
        }

        None
    }

    /// Determines standard OS cache path outside git.
    pub fn default_cache_dir() -> PathBuf {
        if let Ok(env_val) = std::env::var("SILENT_EXEC_CACHE_DIR") {
            return PathBuf::from(env_val);
        }

        if cfg!(target_os = "windows") {
            if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
                return PathBuf::from(local_app_data)
                    .join("silent-exec")
                    .join("models");
            }
        }

        if let Ok(home) = std::env::var("HOME") {
            return PathBuf::from(home)
                .join(".cache")
                .join("silent-exec")
                .join("models");
        }

        PathBuf::from(".silent_exec_cache")
    }

    /// Verifies that a path does not reside within the silent-exec source repository.
    /// Only rejects if an ancestor contains BOTH `.git` AND either `schemas/action_schema.json` or `core-rust/Cargo.toml`.
    /// Never blocks %LOCALAPPDATA% or ~/.cache.
    pub fn assert_not_in_git_repo(path: &Path) -> Result<(), String> {
        let abs_path = path.canonicalize().unwrap_or_else(|_| path.to_path_buf());
        let mut cur = abs_path.as_path();
        while let Some(parent) = cur.parent() {
            if cur.join(".git").exists()
                && (cur.join("schemas").join("action_schema.json").exists()
                    || cur.join("core-rust").join("Cargo.toml").exists())
            {
                return Err(format!(
                    "Cache directory '{}' is located inside the SilentExec source repository ('{}'). Models must be cached outside git history.",
                    path.display(),
                    cur.display()
                ));
            }
            cur = parent;
        }
        Ok(())
    }

    /// Computes the SHA256 checksum of a file.
    pub fn compute_file_sha256(path: &Path) -> Result<String, std::io::Error> {
        let mut file = File::open(path)?;
        let mut hasher = Sha256::new();
        let mut buffer = [0u8; 65536];

        loop {
            let bytes_read = file.read(&mut buffer)?;
            if bytes_read == 0 {
                break;
            }
            hasher.update(&buffer[..bytes_read]);
        }

        Ok(format!("{:x}", hasher.finalize()))
    }

    /// Verifies whether an existing cached file matches the expected SHA256.
    pub fn verify_checksum(path: &Path, expected_sha256: &str) -> bool {
        match Self::compute_file_sha256(path) {
            Ok(actual) => actual.eq_ignore_ascii_case(expected_sha256.trim()),
            Err(_) => false,
        }
    }

    /// Read-only integrity check; does not activate, copy, or parse a model.
    /// The caller must provide an approved immutable artifact manifest and
    /// revalidate on activation. Header integrity alone is not parser safety.
    pub fn validate_gguf_file(
        path: &Path,
        allowed_root: &Path,
        expected_size: u64,
        expected_sha256: &str,
    ) -> Result<PathBuf, String> {
        if expected_size < 4
            || expected_sha256.len() != 64
            || !expected_sha256.bytes().all(|b| b.is_ascii_hexdigit())
        {
            return Err("Exact GGUF size and SHA-256 are required".into());
        }
        let root = allowed_root.canonicalize().map_err(|e| e.to_string())?;
        if !root.is_dir() {
            return Err("Approved model root is not a directory".into());
        }
        let meta = fs::symlink_metadata(path).map_err(|e| e.to_string())?;
        if !meta.file_type().is_file() || meta.len() != expected_size {
            return Err("GGUF must be a regular file with the expected size".into());
        }
        let canonical = path.canonicalize().map_err(|e| e.to_string())?;
        if !canonical.starts_with(&root) {
            return Err("GGUF is outside the approved model root".into());
        }
        let mut file = File::open(&canonical).map_err(|e| e.to_string())?;
        if !file.metadata().map_err(|e| e.to_string())?.is_file() {
            return Err("GGUF is not a regular file".into());
        }
        let mut magic = [0u8; 4];
        file.read_exact(&mut magic).map_err(|e| e.to_string())?;
        if &magic != b"GGUF" {
            return Err("Invalid GGUF header".into());
        }
        let mut hash = Sha256::new();
        hash.update(magic);
        let mut count = 4u64;
        let mut buffer = [0u8; 65536];
        loop {
            let read = file.read(&mut buffer).map_err(|e| e.to_string())?;
            if read == 0 {
                break;
            }
            count = count.checked_add(read as u64).ok_or("GGUF size overflow")?;
            if count > expected_size {
                return Err("GGUF changed during validation".into());
            }
            hash.update(&buffer[..read]);
        }
        if count != expected_size
            || file.metadata().map_err(|e| e.to_string())?.len() != expected_size
            || !format!("{:x}", hash.finalize()).eq_ignore_ascii_case(expected_sha256)
        {
            return Err("GGUF size or SHA-256 mismatch".into());
        }
        Ok(canonical)
    }

    /// Legacy catalogs cannot bind a trusted immutable artifact manifest.
    /// Preserve cached models and fail without making a network request.
    pub fn download_model(
        &self,
        _tag: &str,
    ) -> Result<ModelDownloadInfo, Box<dyn std::error::Error>> {
        Err("Managed model download unavailable: a trusted pinned artifact manifest is required. Existing files are unchanged; configure an explicit local endpoint.".into())
    }

    /// This legacy URL/checksum API lacks an immutable revision and expected
    /// byte count. Reject before any network, progress, or filesystem action.
    pub fn download_resumable_file<F>(
        _download_url: &str,
        _part_path: &Path,
        _final_path: &Path,
        _expected_sha256: &str,
        _cancel_flag: Arc<AtomicBool>,
        _progress_cb: F,
    ) -> Result<(), String>
    where
        F: FnMut(DownloadProgress),
    {
        Err("Model download blocked: no trusted immutable artifact manifest (revision, size and SHA-256)".into())
    }

    /// Parses Hugging Face `/api/models/<repo_id>/tree/main` JSON to find the exact `*Q4_K_M*.gguf` file and byte size.
    pub fn parse_huggingface_tree_q4km(
        repo_id: &str,
        json_text: &str,
        tag: &str,
        display_name: &str,
        cache_dir: &Path,
        active_tag: Option<&str>,
    ) -> Result<ModelReleaseInfo, String> {
        let entries: serde_json::Value = serde_json::from_str(json_text)
            .map_err(|e| format!("Failed to parse Hugging Face tree JSON: {}", e))?;
        let arr = entries
            .as_array()
            .ok_or_else(|| "Hugging Face tree response is not a JSON array".to_string())?;

        for entry in arr {
            let entry_type = entry.get("type").and_then(|v| v.as_str()).unwrap_or("");
            if entry_type != "file" {
                continue;
            }
            let path = entry.get("path").and_then(|v| v.as_str()).unwrap_or("");
            let lower = path.to_lowercase();
            if lower.ends_with(".gguf") && lower.contains("q4_k_m") {
                let size_bytes = entry.get("size").and_then(|v| v.as_u64()).unwrap_or(0);
                let filename = path.rsplit('/').next().unwrap_or(path).to_string();
                let download_url = format!(
                    "https://huggingface.co/{}/resolve/main/{}?download=true",
                    repo_id, path
                );
                let is_cached = cache_dir.join(&filename).exists();
                let is_active = active_tag == Some(tag);
                let (
                    params,
                    context_window,
                    ram_required_gb,
                    speed_tier,
                    recommended_for,
                    is_recommended,
                ) = Self::specs_for_model(tag, &filename);
                return Ok(ModelReleaseInfo {
                    tag: tag.to_string(),
                    name: display_name.to_string(),
                    filename,
                    size_bytes,
                    is_cached,
                    is_active,
                    download_url: Some(download_url),
                    params,
                    context_window,
                    ram_required_gb,
                    speed_tier,
                    recommended_for,
                    is_recommended,
                });
            }
        }

        Err(format!("No *Q4_K_M*.gguf file found in {}", repo_id))
    }

    /// Queries Hugging Face tree API for the exact `*Q4_K_M*.gguf` path and byte size.
    pub fn fetch_huggingface_q4km(
        repo_id: &str,
        tag: &str,
        display_name: &str,
        cache_dir: &Path,
        active_tag: Option<&str>,
    ) -> Result<ModelReleaseInfo, String> {
        let api_url = format!("https://huggingface.co/api/models/{}/tree/main", repo_id);
        let output = hidden_command("curl")
            .args(["-sSfL", "-H", "User-Agent: silent-exec-pc", &api_url])
            .output()
            .map_err(|e| format!("Failed to invoke curl for Hugging Face API: {}", e))?;

        if !output.status.success() {
            return Err(format!("Hugging Face API request failed for {}", repo_id));
        }

        let json_text = String::from_utf8_lossy(&output.stdout);
        Self::parse_huggingface_tree_q4km(
            repo_id,
            &json_text,
            tag,
            display_name,
            cache_dir,
            active_tag,
        )
    }

    /// Returns structured hardware & capability specs for a known model tag or filename.
    pub fn specs_for_model(
        tag: &str,
        filename: &str,
    ) -> (String, String, String, String, String, bool) {
        let lower_tag = tag.to_lowercase();
        let lower_file = filename.to_lowercase();
        if lower_tag.contains("qwen3.5-2b") || lower_file.contains("qwen3.5-2b") {
            (
                "2B".to_string(),
                "32K".to_string(),
                "1.6 GB".to_string(),
                "Fast".to_string(),
                "الموصى به — Qwen3.5-2B Non-Thinking (201 Languages incl. Arabic)".to_string(),
                true,
            )
        } else if lower_tag.contains("qwen3.5") || lower_file.contains("qwen3.5") {
            (
                "4B".to_string(),
                "32K".to_string(),
                "3.2 GB".to_string(),
                "Fast".to_string(),
                "الموصى به للكمبيوتر — Qwen3.5-4B (16 GB RAM PC)".to_string(),
                true,
            )
        } else if lower_tag.contains("gui-owl") || lower_file.contains("gui-owl") {
            (
                "2B/4B".to_string(),
                "32K".to_string(),
                "2.5 GB".to_string(),
                "Fast".to_string(),
                "MIT Hybrid MCP+GUI — GUI-Owl-1.5".to_string(),
                true,
            )
        } else if lower_tag.contains("lfm3") || lower_file.contains("lfm3") {
            (
                "1.7B".to_string(),
                "32K".to_string(),
                "1.4 GB".to_string(),
                "Experimental".to_string(),
                "تجريبي (Thinking / XML) — LFM3-1.7B".to_string(),
                false,
            )
        } else if lower_tag.contains("qwen3") || lower_file.contains("qwen3") {
            (
                "1.7B".to_string(),
                "32K".to_string(),
                "1.4 GB".to_string(),
                "Fast".to_string(),
                "أقوى عربية وتفكير — Qwen3 / Strong Arabic & Reasoning".to_string(),
                true,
            )
        } else if lower_file.contains("0.5b") {
            (
                "0.5B".to_string(),
                "32K".to_string(),
                "0.6 GB".to_string(),
                "Ultra Fast".to_string(),
                "خفيف للأجهزة الضعيفة — Ultra-Light".to_string(),
                false,
            )
        } else {
            (
                "1.5B".to_string(),
                "32K".to_string(),
                "1.2 GB".to_string(),
                "Balanced".to_string(),
                "متوازن للأجهزة المتوسطة — Balanced Arabic Edge".to_string(),
                false,
            )
        }
    }

    /// Curated Community Edge Models direct GGUF entries
    pub fn curated_community_models(
        cache_dir: &Path,
        active_tag: Option<&str>,
    ) -> Vec<ModelReleaseInfo> {
        let items = [
            (
                "qwen3.5-2b-gguf",
                "unsloth/Qwen3.5-2B (Recommended Default • Non-Thinking • 201 Languages)",
                "Qwen3.5-2B-Q4_K_M.gguf",
                1_374_389_534u64,
                Some("https://huggingface.co/unsloth/Qwen3.5-2B-GGUF/resolve/main/Qwen3.5-2B-Q4_K_M.gguf".to_string()),
            ),
            (
                "liquidai-lfm3-1.7b",
                "LiquidAI/LFM3-1.7B (Experimental / Thinking • XML Tool-Call)",
                "LFM3-1.7B-Q4_K_M.gguf",
                1_099_627_808u64,
                Some("https://huggingface.co/LiquidAI/LFM3-1.7B-GGUF/resolve/main/LFM3-1.7B-Q4_K_M.gguf?download=true".to_string()),
            ),
            (
                "qwen3-1.7b-gguf",
                "unsloth/Qwen3-1.7B-GGUF (Strong Arabic & Multi-Step Reasoning)",
                "Qwen3-1.7B-Q4_K_M.gguf",
                1_107_409_472u64,
                Some("https://huggingface.co/unsloth/Qwen3-1.7B-GGUF/resolve/main/Qwen3-1.7B-Q4_K_M.gguf?download=true".to_string()),
            ),
            (
                "v0.2.0-model",
                "SilentExec v0.2.0 (Fine-Tuned Arabic Edge)",
                "Qwen2.5-1.5B-Instruct.Q4_K_M.gguf",
                986_000_000u64,
                Some("https://github.com/tahadeab-ai/silent-exec/releases/download/v0.2.0-model/Qwen2.5-1.5B-Instruct.Q4_K_M.gguf".to_string()),
            ),
            (
                "v0.1.0-model",
                "SilentExec v0.1.0 (Initial Fine-Tuned Model)",
                "Qwen2.5-1.5B-Instruct.Q4_K_M.gguf",
                986_000_000u64,
                Some("https://github.com/tahadeab-ai/silent-exec/releases/download/v0.1.0-model/Qwen2.5-1.5B-Instruct.Q4_K_M.gguf".to_string()),
            ),
        ];

        items
            .into_iter()
            .map(|(tag, name, filename, size_bytes, download_url)| {
                let is_cached = cache_dir.join(filename).exists();
                let is_active = active_tag == Some(tag);
                let (
                    params,
                    context_window,
                    ram_required_gb,
                    speed_tier,
                    recommended_for,
                    is_recommended,
                ) = Self::specs_for_model(tag, filename);
                ModelReleaseInfo {
                    tag: tag.to_string(),
                    name: name.to_string(),
                    filename: filename.to_string(),
                    size_bytes,
                    is_cached,
                    is_active,
                    download_url,
                    params,
                    context_window,
                    ram_required_gb,
                    speed_tier,
                    recommended_for,
                    is_recommended,
                }
            })
            .collect()
    }

    /// Lists all available models: curated community edge models (with live HF tree resolution) + GitHub releases.
    pub fn list_available_models(
        &self,
        active_tag: Option<&str>,
    ) -> Result<Vec<ModelReleaseInfo>, String> {
        let mut models = Self::curated_community_models(&self.cache_dir, active_tag);

        if let Ok(live_lfm3) = Self::fetch_huggingface_q4km(
            "LiquidAI/LFM3-1.7B-GGUF",
            "liquidai-lfm3-1.7b",
            "LiquidAI/LFM3-1.7B (Fast Edge Agent)",
            &self.cache_dir,
            active_tag,
        ) {
            if let Some(slot) = models.iter_mut().find(|m| m.tag == "liquidai-lfm3-1.7b") {
                *slot = live_lfm3;
            }
        }

        let api_url = format!("https://api.github.com/repos/{}/releases", self.repo);

        let output = hidden_command("curl")
            .args([
                "-sSfL",
                "-H",
                "User-Agent: silent-exec-pc",
                "-H",
                "Accept: application/vnd.github.v3+json",
                &api_url,
            ])
            .output();

        let output = match output {
            Ok(o) if o.status.success() => o,
            _ => return Ok(models), // Graceful fallback: return curated models even if offline/rate-limited
        };

        let releases_json: serde_json::Value = match serde_json::from_slice(&output.stdout) {
            Ok(v) => v,
            Err(_) => return Ok(models),
        };

        if let Some(releases) = releases_json.as_array() {
            for release in releases {
                let tag = match release.get("tag_name").and_then(|t| t.as_str()) {
                    Some(t) => t,
                    None => continue,
                };

                if tag.contains("-model") && !models.iter().any(|m| m.tag == tag) {
                    let release_name = release
                        .get("name")
                        .and_then(|n| n.as_str())
                        .unwrap_or(tag)
                        .to_string();

                    let mut gguf_filename = String::new();
                    let mut size_bytes = 0u64;

                    if let Some(assets) = release.get("assets").and_then(|a| a.as_array()) {
                        for asset in assets {
                            let name = asset.get("name").and_then(|n| n.as_str()).unwrap_or("");
                            if name.ends_with(".gguf") {
                                gguf_filename = name.to_string();
                                size_bytes =
                                    asset.get("size").and_then(|s| s.as_u64()).unwrap_or(0);
                                break;
                            }
                        }
                    }

                    if !gguf_filename.is_empty() {
                        let is_cached = self.cache_dir.join(&gguf_filename).exists();
                        let is_active = active_tag == Some(tag);
                        let (
                            params,
                            context_window,
                            ram_required_gb,
                            speed_tier,
                            recommended_for,
                            is_recommended,
                        ) = Self::specs_for_model(tag, &gguf_filename);

                        models.push(ModelReleaseInfo {
                            tag: tag.to_string(),
                            name: release_name,
                            filename: gguf_filename,
                            size_bytes,
                            is_cached,
                            is_active,
                            download_url: None,
                            params,
                            context_window,
                            ram_required_gb,
                            speed_tier,
                            recommended_for,
                            is_recommended,
                        });
                    }
                }
            }
        }

        Ok(models)
    }
}

#[cfg(test)]
mod artifact_admission_tests {
    use super::*;

    fn temp_root(name: &str) -> PathBuf {
        let dir = std::env::temp_dir().join(format!(
            "silentexec-{}-{}-{}",
            name,
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        fs::create_dir(&dir).unwrap();
        dir
    }

    #[test]
    fn unpinned_download_never_connects_and_preserves_files() {
        let root = temp_root("download");
        let partial = root.join("model.gguf.part");
        let model = root.join("model.gguf");
        fs::write(&partial, b"existing partial").unwrap();
        fs::write(&model, b"existing model").unwrap();
        let listener = std::net::TcpListener::bind("127.0.0.1:0").unwrap();
        listener.set_nonblocking(true).unwrap();
        let valid_shape = "a".repeat(64);
        for hash in ["", "SKIP", valid_shape.as_str()] {
            assert!(ModelManager::download_resumable_file(
                &format!("http://{}", listener.local_addr().unwrap()),
                &partial,
                &model,
                hash,
                Arc::new(AtomicBool::new(false)),
                |_| panic!("Rejected downloads must not report progress"),
            )
            .is_err());
        }
        assert_eq!(
            listener.accept().unwrap_err().kind(),
            std::io::ErrorKind::WouldBlock
        );
        let manager = ModelManager::new(Some(root.clone())).unwrap();
        assert!(manager.download_model("unpinned").is_err());
        assert_eq!(fs::read(&partial).unwrap(), b"existing partial");
        assert_eq!(fs::read(&model).unwrap(), b"existing model");
        fs::remove_file(partial).unwrap();
        fs::remove_file(model).unwrap();
        fs::remove_dir(root).unwrap();
    }

    #[test]
    fn gguf_admission_requires_exact_integrity_and_root() {
        let root = temp_root("gguf");
        let allowed = root.join("approved");
        fs::create_dir(&allowed).unwrap();
        let model = allowed.join("fixture.gguf");
        let outside = root.join("outside.gguf");
        let data = b"GGUFfixture";
        fs::write(&model, data).unwrap();
        fs::write(&outside, data).unwrap();
        let hash = format!("{:x}", Sha256::digest(data));
        let size = data.len() as u64;
        assert_eq!(
            ModelManager::validate_gguf_file(&model, &allowed, size, &hash).unwrap(),
            model.canonicalize().unwrap()
        );
        for (len, digest) in [
            (0, hash.as_str()),
            (100, hash.as_str()),
            (size, "SKIP"),
            (size, ""),
        ] {
            assert!(ModelManager::validate_gguf_file(&model, &allowed, len, digest).is_err());
        }
        assert!(ModelManager::validate_gguf_file(&outside, &allowed, size, &hash).is_err());
        assert!(ModelManager::validate_gguf_file(&model, &allowed, size, &"0".repeat(64)).is_err());
        #[cfg(unix)]
        {
            let link = allowed.join("linked.gguf");
            std::os::unix::fs::symlink(&model, &link).unwrap();
            assert!(ModelManager::validate_gguf_file(&link, &allowed, size, &hash).is_err());
            fs::remove_file(link).unwrap();
        }
        fs::write(&model, b"NOPE").unwrap();
        let wrong_hash = format!("{:x}", Sha256::digest(b"NOPE"));
        assert!(ModelManager::validate_gguf_file(&model, &allowed, 4, &wrong_hash).is_err());
        fs::remove_file(model).unwrap();
        fs::remove_file(outside).unwrap();
        fs::remove_dir(allowed).unwrap();
        fs::remove_dir(root).unwrap();
    }
}
