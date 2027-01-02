//! llama.cpp Runtime Manager for SilentExec PC
//! Runtime discovery and external endpoint health utilities. Unqualified managed setup is disabled.

use crate::process_helper::hidden_command;
use serde::{Deserialize, Serialize};
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::TcpStream;
use std::path::{Path, PathBuf};
use std::time::Duration;

/// GitHub Release Asset representation for llama.cpp releases.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ReleaseAsset {
    pub name: String,
    pub browser_download_url: String,
}

/// Minimal GitHub Release metadata representation.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct GithubRelease {
    pub tag_name: Option<String>,
    pub assets: Vec<ReleaseAsset>,
}

/// Result of running the full auto-setup workflow.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct SetupResult {
    pub model_path: PathBuf,
    pub server_path: PathBuf,
    pub model_tag: String,
    pub model_size_bytes: u64,
    pub already_cached: bool,
}

/// Selects the most appropriate llama.cpp release asset for the target platform.
/// For Windows x64: prioritizes `win-avx2-x64` or `win-cpu-x64` zip, excluding heavy GPU builds (CUDA/Vulkan).
/// For Linux: selects `ubuntu-x64` or `linux-x64` CPU archives.
pub fn select_llama_asset_for_platform<'a>(
    assets: &'a [ReleaseAsset],
    target_os: &str,
    target_arch: &str,
) -> Option<&'a ReleaseAsset> {
    let is_gpu = |name: &str| {
        let lower = name.to_lowercase();
        lower.contains("cuda")
            || lower.contains("cu11")
            || lower.contains("cu12")
            || lower.contains("cudart")
            || lower.contains("vulkan")
            || lower.contains("hip")
            || lower.contains("kompute")
            || lower.contains("sycl")
            || lower.contains("opencl")
    };

    if target_os == "windows" {
        let mut candidates: Vec<&'a ReleaseAsset> = assets
            .iter()
            .filter(|a| {
                let lower = a.name.to_lowercase();
                lower.ends_with(".zip")
                    && (lower.contains("win") || lower.contains("windows"))
                    && (lower.contains("x64")
                        || lower.contains("x86_64")
                        || target_arch == "x86_64")
                    && !lower.contains("arm64")
                    && !is_gpu(&lower)
            })
            .collect();

        if candidates.is_empty() {
            return None;
        }

        // Rank candidates:
        // Rank 0: contains "avx2" (e.g. win-avx2-x64)
        // Rank 1: contains "cpu" (e.g. win-cpu-x64)
        // Rank 2: generic win-x64
        candidates.sort_by_key(|a| {
            let lower = a.name.to_lowercase();
            if lower.contains("avx2") {
                0
            } else if lower.contains("cpu") {
                1
            } else {
                2
            }
        });

        Some(candidates[0])
    } else {
        let mut candidates: Vec<&'a ReleaseAsset> = assets
            .iter()
            .filter(|a| {
                let lower = a.name.to_lowercase();
                (lower.ends_with(".tar.gz") || lower.ends_with(".zip"))
                    && (lower.contains("ubuntu") || lower.contains("linux"))
                    && (lower.contains("x64") || lower.contains("x86_64"))
                    && !lower.contains("arm64")
                    && !is_gpu(&lower)
            })
            .collect();

        if candidates.is_empty() {
            return None;
        }

        candidates.sort_by_key(|a| {
            let lower = a.name.to_lowercase();
            if lower.contains("cpu") {
                0
            } else {
                1
            }
        });

        Some(candidates[0])
    }
}

/// Convenience helper selecting the asset matching the current operating system.
pub fn select_llama_asset(assets: &[ReleaseAsset]) -> Option<&ReleaseAsset> {
    let os = if cfg!(target_os = "windows") {
        "windows"
    } else {
        "linux"
    };
    select_llama_asset_for_platform(assets, os, "x86_64")
}

/// Normalizes and parses any server/health endpoint URL into a valid `/health` check URL.
pub fn parse_health_url(input: &str, default_port: u16) -> String {
    let trimmed = input.trim();
    let without_scheme = if let Some(stripped) = trimmed.strip_prefix("http://") {
        stripped
    } else if let Some(stripped) = trimmed.strip_prefix("https://") {
        stripped
    } else {
        trimmed
    };

    let (host_port, _path) = match without_scheme.split_once('/') {
        Some((hp, p)) => (hp, p),
        None => (without_scheme, ""),
    };

    let full_host_port = if host_port.contains(':') {
        host_port.to_string()
    } else {
        format!("{}:{}", host_port, default_port)
    };

    let scheme = if trimmed.starts_with("https://") {
        "https://"
    } else {
        "http://"
    };

    format!("{}{}/health", scheme, full_host_port)
}

/// Checks if an HTTP `/health` endpoint is responding with HTTP 200 OK.
pub fn check_health_http(health_url: &str, timeout: Duration) -> bool {
    // Attempt fast zero-dependency TCP stream check
    let without_scheme = health_url
        .strip_prefix("http://")
        .or_else(|| health_url.strip_prefix("https://"))
        .unwrap_or(health_url);

    let (host_port, path) = match without_scheme.split_once('/') {
        Some((hp, p)) => (hp, format!("/{}", p)),
        None => (without_scheme, "/health".to_string()),
    };

    let (host, port) = match host_port.split_once(':') {
        Some((h, p)) => (h.to_string(), p.parse::<u16>().unwrap_or(80)),
        None => (host_port.to_string(), 80),
    };

    let addr_str = format!("{}:{}", host, port);
    if let Ok(addrs) = std::net::ToSocketAddrs::to_socket_addrs(&addr_str) {
        for addr in addrs {
            if let Ok(stream) = TcpStream::connect_timeout(&addr, timeout) {
                let _ = stream.set_read_timeout(Some(timeout));
                let _ = stream.set_write_timeout(Some(timeout));
                let mut stream_writer = match stream.try_clone() {
                    Ok(s) => s,
                    Err(_) => continue,
                };
                let req = format!(
                    "GET {} HTTP/1.1\r\nHost: {}\r\nConnection: close\r\n\r\n",
                    path, host
                );
                if stream_writer.write_all(req.as_bytes()).is_ok() {
                    let mut reader = BufReader::new(stream);
                    let mut status_line = String::new();
                    if reader.read_line(&mut status_line).is_ok() && status_line.contains("200") {
                        return true;
                    }
                }
            }
        }
    }

    // Fallback to curl
    let res = hidden_command("curl")
        .args(["-sSf", "--max-time", "1", health_url])
        .output();
    res.map(|o| o.status.success()).unwrap_or(false)
}

/// Runtime Manager for locating, installing, and supervising `llama-server`.
#[derive(Debug, Clone)]
pub struct RuntimeManager {
    runtime_dir: PathBuf,
    llama_repo: String,
}

impl RuntimeManager {
    pub fn new(custom_runtime: Option<PathBuf>) -> Result<Self, String> {
        let runtime_dir = match custom_runtime {
            Some(p) => p,
            None => Self::default_runtime_dir(),
        };

        Self::assert_not_in_git_repo(&runtime_dir)?;

        fs::create_dir_all(&runtime_dir).map_err(|e| {
            format!(
                "Failed to create runtime directory at {}: {}",
                runtime_dir.display(),
                e
            )
        })?;

        Ok(Self {
            runtime_dir,
            llama_repo: "ggml-org/llama.cpp".to_string(),
        })
    }

    pub fn with_llama_repo(mut self, repo: String) -> Self {
        self.llama_repo = repo;
        self
    }

    pub fn runtime_dir(&self) -> &Path {
        &self.runtime_dir
    }

    /// Determines standard OS runtime path outside git.
    pub fn default_runtime_dir() -> PathBuf {
        if let Ok(env_val) = std::env::var("SILENT_EXEC_RUNTIME_DIR") {
            return PathBuf::from(env_val);
        }

        if cfg!(target_os = "windows") {
            if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
                return PathBuf::from(local_app_data)
                    .join("silent-exec")
                    .join("runtime");
            }
        }

        if let Ok(home) = std::env::var("HOME") {
            return PathBuf::from(home)
                .join(".cache")
                .join("silent-exec")
                .join("runtime");
        }

        PathBuf::from(".silent_exec_runtime")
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
                    "Runtime directory '{}' is located inside the SilentExec source repository ('{}'). Binaries must be stored outside git history.",
                    path.display(),
                    cur.display()
                ));
            }
            cur = parent;
        }
        Ok(())
    }

    pub fn server_binary_name() -> &'static str {
        if cfg!(target_os = "windows") {
            "llama-server.exe"
        } else {
            "llama-server"
        }
    }

    /// Finds the `llama-server` binary in the managed runtime directory or subdirectories.
    pub fn find_llama_server_binary(&self) -> Option<PathBuf> {
        Self::find_server_in_dir(&self.runtime_dir)
    }

    /// Searches a directory (and up to 2 levels of subdirectories) for the server binary.
    pub fn find_server_in_dir(dir: &Path) -> Option<PathBuf> {
        let bin_name = Self::server_binary_name();
        let direct = dir.join(bin_name);
        if direct.is_file() {
            return Some(direct);
        }

        if let Ok(entries) = fs::read_dir(dir) {
            for entry in entries.flatten() {
                let path = entry.path();
                if path.is_dir() {
                    let sub_bin = path.join(bin_name);
                    if sub_bin.is_file() {
                        return Some(sub_bin);
                    }
                    if let Ok(sub_entries) = fs::read_dir(&path) {
                        for sub_entry in sub_entries.flatten() {
                            let sub_path = sub_entry.path();
                            if sub_path.is_dir() {
                                let deep_bin = sub_path.join(bin_name);
                                if deep_bin.is_file() {
                                    return Some(deep_bin);
                                }
                            }
                        }
                    }
                }
            }
        }
        None
    }

    /// Extracts an archive (`.zip` or `.tar.gz`) into the target destination directory.
    pub fn extract_archive(
        archive_path: &Path,
        destination_dir: &Path,
    ) -> Result<(), Box<dyn std::error::Error>> {
        fs::create_dir_all(destination_dir)?;

        // Try tar first (handles both zip and tar.gz on Windows 10+ and Linux)
        let tar_status = hidden_command("tar")
            .args([
                "-xf",
                archive_path.to_str().unwrap(),
                "-C",
                destination_dir.to_str().unwrap(),
            ])
            .status();

        if let Ok(status) = tar_status {
            if status.success() {
                return Ok(());
            }
        }

        #[cfg(target_os = "windows")]
        {
            let ps_cmd = format!(
                "Expand-Archive -Path '{}' -DestinationPath '{}' -Force",
                archive_path.display(),
                destination_dir.display()
            );
            let ps_status = hidden_command("powershell")
                .args(["-NoProfile", "-Command", &ps_cmd])
                .status();

            if let Ok(status) = ps_status {
                if status.success() {
                    return Ok(());
                }
            }
        }

        #[cfg(not(target_os = "windows"))]
        {
            let unzip_status = hidden_command("unzip")
                .args([
                    "-o",
                    archive_path.to_str().unwrap(),
                    "-d",
                    destination_dir.to_str().unwrap(),
                ])
                .status();

            if let Ok(status) = unzip_status {
                if status.success() {
                    return Ok(());
                }
            }
        }

        Err(format!(
            "Failed to extract archive {} into {}",
            archive_path.display(),
            destination_dir.display()
        )
        .into())
    }

    /// This legacy installer cannot verify a pinned runtime asset digest,
    /// exact size or executable provenance. Preserve installed files and
    /// reject before starting a download or archive extraction.
    pub fn download_and_extract_runtime(&self) -> Result<PathBuf, Box<dyn std::error::Error>> {
        Err(format!("Managed runtime installation blocked for {}: no trusted pinned artifact manifest. Existing files are unchanged.", self.llama_repo).into())
    }
}

/// Do not connect to, stop, spawn, or reuse an unowned listener. Managed
/// runtime execution requires an authenticated model identity and owned child
/// lifecycle. Explicit external endpoint configurations are separate.
pub fn ensure_llama_server_running(
    _model_path: &Path,
    _runtime_dir: &Path,
    _port: u16,
) -> Result<String, String> {
    Err("Managed llama-server unavailable: verified model/runtime artifacts and owned process lifecycle are required. Configure an explicit local endpoint instead.".into())
}

/// Legacy setup lacks trusted immutable model and runtime manifests.
pub fn run_setup(
    _model_tag: Option<&str>,
    _custom_model_cache: Option<PathBuf>,
    _custom_runtime_dir: Option<PathBuf>,
) -> Result<SetupResult, Box<dyn std::error::Error>> {
    Err("Managed setup blocked: verified model/runtime artifact manifests are required. Existing files are unchanged.".into())
}

#[cfg(test)]
mod managed_admission_tests {
    use super::*;

    #[test]
    fn setup_rejects_before_creating_paths() {
        let root = std::env::temp_dir().join(format!(
            "silentexec-setup-admission-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        assert!(!root.exists());
        assert!(run_setup(
            Some("unpinned"),
            Some(root.join("models")),
            Some(root.join("runtime"))
        )
        .is_err());
        assert!(!root.exists());
    }
}
