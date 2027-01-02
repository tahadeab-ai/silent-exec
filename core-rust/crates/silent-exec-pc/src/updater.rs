//! Self-Updater for SilentExec PC Agent
//! Queries GitHub Releases for newer `v*-pc` releases,
//! exposes release metadata; executable installation is held pending qualification.

use crate::model_manager::DownloadProgress;
use crate::process_helper::hidden_command;
use sha2::{Digest, Sha256};
use std::fs::File;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::AtomicBool;
use std::sync::Arc;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UpdateInfo {
    pub current_version: String,
    pub latest_version: String,
    pub tag_name: String,
    pub download_url: String,
    pub sha256_url: String,
    pub update_available: bool,
}

pub struct SelfUpdater {
    repo: String,
}

impl Default for SelfUpdater {
    fn default() -> Self {
        Self::new("tahadeab-ai/silent-exec")
    }
}

impl SelfUpdater {
    pub fn new(repo: &str) -> Self {
        Self {
            repo: repo.to_string(),
        }
    }

    /// Extracts (major, minor, patch) from a tag or semver string like "v0.3.0-pc" or "0.3.0".
    #[must_use]
    pub fn parse_version(s: &str) -> (u32, u32, u32) {
        let trimmed = s.trim().trim_start_matches('v');
        let semver_part = trimmed.split('-').next().unwrap_or(trimmed);
        let parts: Vec<&str> = semver_part.split('.').collect();

        let major = parts.first().and_then(|p| p.parse().ok()).unwrap_or(0);
        let minor = parts.get(1).and_then(|p| p.parse().ok()).unwrap_or(0);
        let patch = parts.get(2).and_then(|p| p.parse().ok()).unwrap_or(0);

        (major, minor, patch)
    }

    /// Returns true if `target` is strictly newer than `current`.
    #[must_use]
    pub fn is_newer(current: &str, target: &str) -> bool {
        let (c_maj, c_min, c_pat) = Self::parse_version(current);
        let (t_maj, t_min, t_pat) = Self::parse_version(target);

        (t_maj, t_min, t_pat) > (c_maj, c_min, c_pat)
    }

    /// Checks GitHub Releases API for the latest `v*-pc` release targeting the CLI binary.
    pub fn check_for_update(&self) -> Result<UpdateInfo, String> {
        let preferred = if cfg!(target_os = "windows") {
            "silent-exec-pc.exe"
        } else {
            "silent-exec-pc"
        };
        self.check_for_asset_update(preferred, None)
    }

    /// Checks GitHub Releases API for the latest `v*-pc` release targeting the Desktop app binary.
    pub fn check_for_desktop_update(&self) -> Result<UpdateInfo, String> {
        self.check_for_asset_update("SilentExec-Desktop-x64.exe", None)
    }

    /// Checks GitHub Releases API for a `v*-pc` release (latest or matching `target_tag`) containing `asset_name`.
    pub fn check_for_asset_update(
        &self,
        asset_name: &str,
        target_tag: Option<&str>,
    ) -> Result<UpdateInfo, String> {
        let current_version = env!("CARGO_PKG_VERSION").to_string();
        let api_url = format!("https://api.github.com/repos/{}/releases", self.repo);

        let output = hidden_command("curl")
            .args([
                "-sSfL",
                "-H",
                "User-Agent: silent-exec-pc-updater",
                "-H",
                "Accept: application/vnd.github.v3+json",
                &api_url,
            ])
            .output()
            .map_err(|e| format!("Failed to invoke curl: {}", e))?;

        if !output.status.success() {
            return Err(format!(
                "Failed to fetch releases from GitHub: {}",
                String::from_utf8_lossy(&output.stderr)
            ));
        }

        let releases_json: serde_json::Value = serde_json::from_slice(&output.stdout)
            .map_err(|e| format!("Failed to parse releases JSON: {}", e))?;

        let releases = releases_json
            .as_array()
            .ok_or_else(|| "Releases response is not an array".to_string())?;

        // Find the matching release tagged like `v*-pc`
        for release in releases {
            let tag = match release.get("tag_name").and_then(|t| t.as_str()) {
                Some(t) => t,
                None => continue,
            };

            if let Some(wanted) = target_tag {
                if tag != wanted {
                    continue;
                }
            }

            if tag.starts_with('v') && tag.ends_with("-pc") {
                let assets = release.get("assets").and_then(|a| a.as_array());
                let mut exe_url = None;
                let mut sha_url = None;

                if let Some(asset_list) = assets {
                    for asset in asset_list {
                        let name = asset.get("name").and_then(|n| n.as_str()).unwrap_or("");
                        let d_url = asset
                            .get("browser_download_url")
                            .and_then(|u| u.as_str())
                            .unwrap_or("");

                        if name == asset_name
                            || (asset_name == "silent-exec-pc.exe" && name == "silent-exec-pc")
                        {
                            exe_url = Some(d_url.to_string());
                        } else if name == "SHA256SUMS.txt" {
                            sha_url = Some(d_url.to_string());
                        }
                    }
                }

                if let (Some(download_url), Some(sha256_url)) = (exe_url, sha_url) {
                    let update_available = Self::is_newer(&current_version, tag);
                    return Ok(UpdateInfo {
                        current_version,
                        latest_version: tag.to_string(),
                        tag_name: tag.to_string(),
                        download_url,
                        sha256_url,
                        update_available,
                    });
                }
            }
        }

        Ok(UpdateInfo {
            current_version: current_version.clone(),
            latest_version: current_version,
            tag_name: String::new(),
            download_url: String::new(),
            sha256_url: String::new(),
            update_available: false,
        })
    }

    /// Returns `%LOCALAPPDATA%\silent-exec\updates` on Windows or `$HOME/.local/share/silent-exec/updates` on Unix.
    pub fn default_updates_dir() -> PathBuf {
        if cfg!(target_os = "windows") {
            if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
                return PathBuf::from(local_app_data)
                    .join("silent-exec")
                    .join("updates");
            }
        }
        if let Ok(home) = std::env::var("HOME") {
            return PathBuf::from(home)
                .join(".local")
                .join("share")
                .join("silent-exec")
                .join("updates");
        }
        std::env::temp_dir().join("silent_exec_updates")
    }

    /// Release discovery is supported, but executable installation is not qualified.
    pub const APPLY_UNAVAILABLE: &'static str =
        "Application update installation is unavailable pending signed update and safe replacement qualification.";

    /// Fail closed before any download, file mutation or process launch.
    pub fn download_and_schedule_desktop_update<F>(
        &self,
        _tag: &str,
        _cancel_flag: Arc<AtomicBool>,
        _progress_cb: F,
    ) -> Result<PathBuf, String>
    where
        F: FnMut(DownloadProgress),
    {
        Err(Self::APPLY_UNAVAILABLE.to_string())
    }

    /// Computes the SHA256 checksum of a file.
    pub fn compute_sha256(path: &Path) -> Result<String, String> {
        let mut file =
            File::open(path).map_err(|e| format!("Failed to open {}: {}", path.display(), e))?;
        let mut hasher = Sha256::new();
        let mut buffer = [0u8; 65536];

        loop {
            let n = file
                .read(&mut buffer)
                .map_err(|e| format!("Read error: {}", e))?;
            if n == 0 {
                break;
            }
            hasher.update(&buffer[..n]);
        }

        Ok(format!("{:x}", hasher.finalize()))
    }

    /// Compatibility apply entrypoint; installation is unavailable.
    pub fn download_and_apply(&self, info: &UpdateInfo) -> Result<PathBuf, String> {
        let cancel_flag = Arc::new(AtomicBool::new(false));
        self.download_and_apply_with_progress(info, cancel_flag, |_| {})
    }

    /// Fail closed; application-update transport and replacement are not qualified.
    pub fn download_and_apply_with_progress<F>(
        &self,
        _info: &UpdateInfo,
        _cancel_flag: Arc<AtomicBool>,
        _progress_cb: F,
    ) -> Result<PathBuf, String>
    where
        F: FnMut(DownloadProgress),
    {
        Err(Self::APPLY_UNAVAILABLE.to_string())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn application_update_install_is_unavailable_before_transport_or_progress() {
        let updater = SelfUpdater::new("invalid fixture repository");
        let info = UpdateInfo {
            current_version: "0.0.0".into(),
            latest_version: "99.0.0".into(),
            tag_name: "fixture".into(),
            download_url: "http://127.0.0.1:0/unreachable".into(),
            sha256_url: "http://127.0.0.1:0/unreachable".into(),
            update_available: true,
        };
        let cancel = Arc::new(AtomicBool::new(false));
        assert_eq!(
            updater.download_and_apply(&info).unwrap_err(),
            SelfUpdater::APPLY_UNAVAILABLE
        );
        assert_eq!(
            updater
                .download_and_apply_with_progress(&info, cancel.clone(), |_| {
                    panic!("unexpected progress")
                })
                .unwrap_err(),
            SelfUpdater::APPLY_UNAVAILABLE
        );
        assert_eq!(
            updater
                .download_and_schedule_desktop_update("fixture", cancel, |_| {
                    panic!("unexpected progress")
                })
                .unwrap_err(),
            SelfUpdater::APPLY_UNAVAILABLE
        );
    }
}
