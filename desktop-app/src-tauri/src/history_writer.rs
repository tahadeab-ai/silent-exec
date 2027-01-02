//! Process-lifetime single writer for Desktop Chat and settings on Windows.
//! A persistent zero-length lock file is never removed by production code.
//! This prevents normal cooperating instances from racing history commits;
//! it is not a sandbox against a hostile same-account filesystem rewrite.
#[cfg(windows)]
use std::fs::{self, File, OpenOptions};
use std::path::Path;

pub(crate) struct HistoryWriter {
    #[cfg(windows)]
    _directory: File,
    #[cfg(windows)]
    _lock: File,
}

#[cfg(windows)]
fn plain_directory(path: &Path) -> bool {
    use std::os::windows::fs::MetadataExt;
    fs::symlink_metadata(path).is_ok_and(|m| m.is_dir()
        && !m.file_type().is_symlink() && m.file_attributes() & 0x400 == 0)
}

// Check all existing ancestors before creating either a fallback parent or
// the writer root. No path alias, junction, or recursive directory creation.
#[cfg(windows)]
fn plain_ancestry(path: &Path) -> bool {
    path.is_absolute()
        && !path.components().any(|part| matches!(part, std::path::Component::ParentDir | std::path::Component::CurDir))
        && path.ancestors().all(plain_directory)
}

#[cfg(windows)]
fn drive_root(path: &Path) -> Option<[u16; 4]> {
    use std::path::{Component, Prefix};
    if !path.is_absolute() { return None; }
    let Some(Component::Prefix(prefix)) = path.components().next() else {
        return None;
    };
    let letter = match prefix.kind() {
        Prefix::Disk(letter) | Prefix::VerbatimDisk(letter) if letter.is_ascii_alphabetic() => letter,
        _ => return None,
    };
    // Both DOS and canonical verbatim-disk forms identify the same drive
    // letter. GetDriveTypeW requires its root including the trailing slash.
    Some([u16::from(letter.to_ascii_uppercase()), b':' as u16, b'\\' as u16, 0])
}

#[cfg(windows)]
fn fixed_drive_type(value: u32) -> bool {
    // Only DRIVE_FIXED. Unknown, missing, removable, mapped/remote, CD-ROM,
    // RAM disk and any unrecognized value must not admit fallback creation.
    value == 3
}

#[cfg(windows)]
fn fixed_drive(path: &Path) -> bool {
    #[link(name = "kernel32")]
    extern "system" {
        fn GetDriveTypeW(root: *const u16) -> u32;
    }
    let Some(root) = drive_root(path) else { return false; };
    // Fixed-size, NUL-terminated DOS drive root; never NULL, UNC or a network
    // mapping request. A disk-letter prefix alone does not prove local media.
    fixed_drive_type(unsafe { GetDriveTypeW(root.as_ptr()) })
}

#[cfg(windows)]
fn local_drive_home(path: &Path) -> bool {
    path.file_name().is_some() && fixed_drive(path) && plain_ancestry(path)
}

#[cfg(windows)]
fn fixed_held_home(path: &Path, canonical: &Path, held: &File) -> bool {
    fixed_drive(path) && fixed_drive(canonical) && parent_current(path, canonical, held)
}

// Hold an existing exact plain directory without delete sharing while
// creating its one allowed child. Revalidate the pathname and retained
// handle before and after mutation. This is the same cooperating-process
// scope as the writer, not protection against a hostile same-account rewrite.
#[cfg(windows)]
fn hold_plain_parent(path: &Path, require_fixed: bool) -> Result<(File, std::path::PathBuf), &'static str> {
    use std::os::windows::fs::OpenOptionsExt;
    if (require_fixed && !fixed_drive(path)) || !plain_ancestry(path) {
        return Err("Desktop history directory is not admitted.");
    }
    let canonical = path.canonicalize().map_err(|_| "Desktop history directory unavailable.")?;
    if !canonical.is_absolute() || (require_fixed && !fixed_drive(&canonical))
        || !plain_ancestry(&canonical) {
        return Err("Desktop history directory is not admitted.");
    }
    let held = OpenOptions::new().read(true).share_mode(3)
        .custom_flags(0x02000000 | 0x00200000).open(&canonical)
        .map_err(|_| "Desktop history directory unavailable.")?;
    if !parent_current(path, &canonical, &held) {
        return Err("Desktop history directory changed.");
    }
    Ok((held, canonical))
}

#[cfg(windows)]
fn parent_current(path: &Path, canonical: &Path, held: &File) -> bool {
    use std::os::windows::fs::MetadataExt;
    plain_ancestry(path) && plain_ancestry(canonical)
        && path.canonicalize().ok().as_deref() == Some(canonical)
        && held.metadata().is_ok_and(|meta| meta.is_dir() && meta.file_attributes() & 0x400 == 0)
}

#[cfg(windows)]
fn prepare_fallback_parent(root: &Path, fallback_home: Option<&Path>) -> Result<(), &'static str> {
    let parent = root.parent().ok_or("Desktop history directory is not admitted.")?;
    // Reject an exact redirected fallback before probing its parent path.
    // The already-established LOCALAPPDATA path (None) keeps its old behavior.
    if let Some(home) = fallback_home {
        if root == home.join(".config").join("silent-exec").as_path() && !fixed_drive(home) {
            return Err("Desktop history directory is not admitted.");
        }
    }
    match fs::symlink_metadata(parent) {
        Ok(_) => return Ok(()), // acquire independently proves the existing ancestry.
        Err(error) if error.kind() == std::io::ErrorKind::NotFound => {}
        Err(_) => return Err("Desktop history directory unavailable."),
    }
    // Only the exact AppConfig fallback, never an arbitrary missing ancestor
    // or a redirected/network home. The existing home must already be plain.
    let home = fallback_home.ok_or("Desktop history directory is not admitted.")?;
    let expected_parent = home.join(".config");
    let expected_root = expected_parent.join("silent-exec");
    if !local_drive_home(home) || root != expected_root.as_path()
        || parent != expected_parent.as_path() {
        return Err("Desktop history directory is not admitted.");
    }
    let (held, canonical) = hold_plain_parent(home, true)?;
    if !fixed_held_home(home, &canonical, &held) {
        return Err("Desktop history directory changed.");
    }
    match fs::create_dir(parent) {
        Ok(()) => {}
        Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => {}
        Err(_) => return Err("Desktop history directory unavailable."),
    }
    if !fixed_held_home(home, &canonical, &held) || !plain_ancestry(parent)
        || parent.canonicalize().ok().as_ref() != Some(&canonical.join(".config")) {
        return Err("Desktop history directory changed.");
    }
    Ok(())
}

impl HistoryWriter {
    // AppConfig uses successful Unicode LOCALAPPDATA first, then HOME, then
    // USERPROFILE. The fallback is admitted only if the already resolved
    // root exactly matches that same selected home; no arbitrary path input.
    pub(crate) fn acquire_default(root: &Path) -> Result<Self, &'static str> {
        #[cfg(windows)]
        {
            let fallback_home = if std::env::var("LOCALAPPDATA").is_err() {
                std::env::var("HOME").or_else(|_| std::env::var("USERPROFILE"))
                    .ok().map(std::path::PathBuf::from)
            } else { None };
            return Self::acquire_with_fallback(root, fallback_home.as_deref());
        }
        #[cfg(not(windows))]
        Self::acquire(root)
    }

    #[cfg(windows)]
    fn acquire_with_fallback(root: &Path, fallback_home: Option<&Path>) -> Result<Self, &'static str> {
        prepare_fallback_parent(root, fallback_home)?;
        Self::acquire(root)
    }

    #[cfg(windows)]
    pub(crate) fn acquire(root: &Path) -> Result<Self, &'static str> {
        use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
        if !root.is_absolute() || root.file_name().is_none()
            || root.components().any(|part| matches!(part, std::path::Component::ParentDir | std::path::Component::CurDir)) {
            return Err("Desktop history directory is not admitted.");
        }
        let parent = root.parent().ok_or("Desktop history directory is not admitted.")?;
        let (parent_held, parent_canonical) = hold_plain_parent(parent, false)?;
        // Do not create arbitrary ancestor trees, follow junctions, overwrite
        // an existing lock, or delete an old lock file.
        match fs::symlink_metadata(root) {
            Ok(_) => {}
            Err(error) if error.kind() == std::io::ErrorKind::NotFound => {
                if !parent_current(parent, &parent_canonical, &parent_held) {
                    return Err("Desktop history directory changed.");
                }
                match fs::create_dir(root) {
                    Ok(()) => {}
                    Err(error) if error.kind()==std::io::ErrorKind::AlreadyExists => {}
                    Err(_) => return Err("Desktop history directory unavailable."),
                }
            }
            Err(_) => return Err("Desktop history directory unavailable."),
        }
        if !plain_directory(root) { return Err("Desktop history directory is not admitted."); }
        let canonical=root.canonicalize().map_err(|_| "Desktop history directory unavailable.")?;
        if !canonical.is_absolute() || !plain_ancestry(&canonical) || !plain_ancestry(root)
            || canonical.parent() != Some(parent_canonical.as_path())
            || !parent_current(parent, &parent_canonical, &parent_held) {
            return Err("Desktop history directory is not admitted.");
        }
        // Hold the exact directory without delete sharing; document scope as
        // cooperating applications, not arbitrary same-account mutation.
        let directory=OpenOptions::new().read(true).share_mode(3)
            .custom_flags(0x02000000|0x00200000).open(&canonical)
            .map_err(|_| "Desktop history directory unavailable.")?;
        let dir_meta=directory.metadata().map_err(|_| "Desktop history directory unavailable.")?;
        if !dir_meta.is_dir() || dir_meta.file_attributes()&0x400!=0
            || root.canonicalize().ok().as_ref()!=Some(&canonical) {
            return Err("Desktop history directory changed.");
        }
        let path=canonical.join("local-chat-writer.lock");
        // FILE_SHARE_NONE: a second cooperating process cannot acquire
        // read/write access to this fixed lock while the first is alive.
        let lock=OpenOptions::new().read(true).write(true).create(true).truncate(false)
            .share_mode(0).custom_flags(0x00200000).open(&path)
            .map_err(|_| "Another Desktop instance may own the history. No data was changed.")?;
        let meta=lock.metadata().map_err(|_| "Desktop history lock unavailable.")?;
        if !meta.is_file() || meta.file_type().is_symlink() || meta.file_attributes()&0x400!=0
            || meta.len()!=0 || root.canonicalize().ok().as_ref()!=Some(&canonical)
            || !parent_current(parent, &parent_canonical, &parent_held) {
            return Err("Desktop history lock is not admitted.");
        }
        Ok(Self{_directory:directory,_lock:lock})
    }
    #[cfg(not(windows))]
    pub(crate) fn acquire(_: &Path) -> Result<Self, &'static str> {
        Err("Desktop history single-writer qualification currently supports Windows only.")
    }
}

// Startup precedes Tauri/WebView initialization. Show only a fixed local
// warning (never a path, native error or another process's window).
const STARTUP_REFUSAL_MESSAGE: &str = "SilentExec could not open its history safely. Another instance may be running, or local storage is unavailable. Close any existing SilentExec window and retry. If the problem remains, check local storage access.\n\nتعذّر فتح سجل SilentExec بأمان. قد يكون التطبيق مفتوحًا بالفعل أو التخزين المحلي غير متاح. أغلق النسخة الموجودة وأعد المحاولة. إن استمرت المشكلة، تحقق من صلاحية الوصول إلى التخزين المحلي.";

pub(crate) fn show_startup_refusal() {
    #[cfg(windows)]
    {
        #[link(name = "user32")]
        extern "system" {
            fn MessageBoxW(window: *mut std::ffi::c_void, text: *const u16,
                          caption: *const u16, kind: u32) -> i32;
        }
        let message: Vec<u16> = STARTUP_REFUSAL_MESSAGE.encode_utf16().chain(Some(0)).collect();
        let caption: Vec<u16> = "SilentExec".encode_utf16().chain(Some(0)).collect();
        // MB_OK | MB_ICONWARNING; own standalone dialog, no existing-window
        // lookup, focus/foreground request, or external process activation.
        unsafe { MessageBoxW(std::ptr::null_mut(), message.as_ptr(), caption.as_ptr(), 0x30); }
    }
    #[cfg(not(windows))]
    eprintln!("{STARTUP_REFUSAL_MESSAGE}");
}

#[cfg(all(test,windows))]
mod tests {
    use super::*;
    use std::time::{Duration,Instant};
    const CHILD:&str="history_writer::tests::exact_history_writer_child";
    const ROOT_ENV:&str="SILENTEXEC_CHAT_LOCK_FIXTURE_DIR";
    const EXPECT_ENV:&str="SILENTEXEC_CHAT_LOCK_FIXTURE_EXPECT";
    #[test]
    #[ignore="Only the exact owned synthetic parent launches this child"]
    fn exact_history_writer_child() {
        let root=std::path::PathBuf::from(std::env::var_os(ROOT_ENV).expect("fixture root"));
        let temp=std::env::temp_dir().canonicalize().unwrap();
        let name=root.file_name().and_then(|x|x.to_str()).unwrap();
        let suffix=name.strip_prefix("silentexec-chat-writer-").expect("fixed fixture root");
        let fields:Vec<_>=suffix.split('-').collect();
        assert!(fields.len()==2 && fields.iter().all(|x|!x.is_empty()&&x.bytes().all(|b|b.is_ascii_digit())));
        assert!(root.parent()==Some(temp.as_path()) && plain_directory(&root)
            && root.join("local-chat-writer.lock").is_file());
        let result=HistoryWriter::acquire(&root);
        let (receipt_name, receipt_value) = match std::env::var(EXPECT_ENV).as_deref() {
            Ok("DENIED") => {
                assert_eq!(result.err(), Some("Another Desktop instance may own the history. No data was changed."));
                ("child-denied.receipt", b"DENIED".as_slice())
            }
            Ok("ADMITTED") => {
                let writer = result.expect("Exact child admission");
                drop(writer);
                ("child-admitted.receipt", b"ADMITTED".as_slice())
            }
            _ => panic!("Invalid fixture expectation"),
        };
        // A successful libtest filter alone can mean zero tests. Create a fixed
        // one-use receipt only after the actual child lock assertion executes.
        use std::io::Write;
        let mut receipt = OpenOptions::new().write(true).create_new(true).open(root.join(receipt_name)).unwrap();
        receipt.write_all(receipt_value).unwrap();
        receipt.sync_all().unwrap();
    }

    // Exact direct child only: no process-name/PID lookup or broad kill. Failed
    // retirement retains the handle, leaves the private fixture untouched, and
    // cannot be accepted as a successful test. Drop is one best-effort bounded
    // guard for unexpected control flow; explicit retirement never retries it.
    static CHILD_SLOT: std::sync::Mutex<Option<std::process::Child>> = std::sync::Mutex::new(None);
    struct OwnedChild {
        // The static slot outlives this fixture guard. A retained Child can
        // never be silently replaced or dropped by an uncertain retirement.
        slot: std::sync::MutexGuard<'static, Option<std::process::Child>>,
        retirement_attempted: bool,
    }
    impl OwnedChild {
        fn launch(command: &mut std::process::Command) -> Self {
            let mut slot = match CHILD_SLOT.try_lock() {
                Ok(slot) => slot,
                Err(_) => panic!("Exact writer child ownership unavailable; no child launched"),
            };
            if slot.is_some() { panic!("Prior exact writer child retained; no child launched"); }
            let child = match command.spawn() {
                Ok(child) => child,
                Err(_) => panic!("Exact writer child launch failed"),
            };
            *slot = Some(child);
            Self { slot, retirement_attempted: false }
        }
        fn observe_until(&mut self, deadline: Instant) -> Option<std::process::ExitStatus> {
            loop {
                if Instant::now() >= deadline { return None; }
                match self.slot.as_mut()?.try_wait() {
                    Ok(Some(status)) => {
                        let _ = self.slot.take();
                        return (Instant::now() < deadline).then_some(status);
                    }
                    Ok(None) => {}
                    Err(_) => return None,
                }
                std::thread::sleep(Duration::from_millis(10));
            }
        }
        fn retire_failed(&mut self) -> bool {
            if self.retirement_attempted { return self.slot.is_none(); }
            self.retirement_attempted = true;
            let Some(child) = self.slot.as_mut() else { return true; };
            // A kill error is not exit evidence (e.g. exit raced the call).
            // Require observed retirement even if kill reported success.
            let _ = child.kill();
            let _ = self.observe_until(Instant::now() + Duration::from_secs(2));
            // On uncertainty preserve the exact handle in the process-lifetime
            // static slot. No retry, replacement, receipt or fixture deletion.
            self.slot.is_none()
        }
    }
    impl Drop for OwnedChild {
        fn drop(&mut self) {
            if self.slot.is_some() && !self.retirement_attempted { let _ = self.retire_failed(); }
        }
    }

    fn child(root:&Path,expected:&str) {
        use std::os::windows::fs::MetadataExt;
        use std::process::{Command,Stdio};
        let temp=std::env::temp_dir().canonicalize().unwrap();
        let image=std::env::current_exe().unwrap();
        let (receipt_name, receipt_value) = match expected {
            "DENIED" => ("child-denied.receipt", b"DENIED".as_slice()),
            "ADMITTED" => ("child-admitted.receipt", b"ADMITTED".as_slice()),
            _ => panic!("Invalid fixture expectation"),
        };
        let receipt = root.join(receipt_name);
        assert!(matches!(fs::symlink_metadata(&receipt), Err(e) if e.kind()==std::io::ErrorKind::NotFound));
        let mut command=Command::new(image);
        command.args(["--ignored","--exact",CHILD,"--test-threads=1"])
            .env_clear().env("TEMP",&temp).env("TMP",&temp)
            .env(ROOT_ENV,root).env(EXPECT_ENV,expected)
            .stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::null());
        if let Some(system)=std::env::var_os("SystemRoot"){command.env("SystemRoot",system);}
        let mut owned = OwnedChild::launch(&mut command);
        match owned.observe_until(Instant::now() + Duration::from_secs(10)) {
            Some(status) if status.success() => {}
            Some(_) => panic!("Exact writer child failed"),
            None => {
                if !owned.retire_failed() { panic!("Exact writer child retirement unconfirmed; fixture retained"); }
                panic!("Exact writer child deadline or observation failed; child retired");
            }
        }
        let meta = fs::symlink_metadata(&receipt).expect("Exact child receipt absent");
        assert!(meta.is_file() && !meta.file_type().is_symlink() && meta.file_attributes() & 0x400 == 0
            && meta.len() == receipt_value.len() as u64);
        assert_eq!(fs::read(&receipt).unwrap(), receipt_value);
        // Only the exact receipt created by our observed, retired child.
        fs::remove_file(receipt).unwrap();
    }
    fn fixture_home() -> std::path::PathBuf {
        static NONCE: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let temp = std::env::temp_dir().canonicalize().unwrap();
        (0..128).find_map(|_| {
            let n = NONCE.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
            let path = temp.join(format!("silentexec-fallback-fixture-{}-{n}", std::process::id()));
            match fs::create_dir(&path) {
                Ok(()) => Some(path),
                Err(error) if error.kind() == std::io::ErrorKind::AlreadyExists => None,
                Err(_) => panic!("Could not allocate exact fallback fixture"),
            }
        }).expect("Could not allocate exact fallback fixture")
    }

    #[test]
    fn fallback_drive_classification_requires_fixed_and_rejects_unc_without_os_probe() {
        assert_eq!(drive_root(Path::new(r"c:\home")), Some([67, 58, 92, 0]));
        assert_eq!(drive_root(Path::new(r"\\?\c:\home")), Some([67, 58, 92, 0]));
        for path in [r"\\server\share\home", r"\\?\UNC\server\share\home",
                     r"C:relative", r"\relative", r"relative"] {
            assert_eq!(drive_root(Path::new(path)), None);
        }
        for drive_type in [0, 1, 2, 3, 4, 5, 6, 7, u32::MAX] {
            assert_eq!(fixed_drive_type(drive_type), drive_type == 3);
        }
    }

    #[test]
    fn missing_exact_fallback_parent_creates_only_fixed_directory_and_exclusive_writer() {
        let home = fixture_home();
        let parent = home.join(".config");
        let root = parent.join("silent-exec");
        assert!(!parent.exists());
        let first = HistoryWriter::acquire_with_fallback(&root, Some(&home)).unwrap();
        assert!(plain_directory(&parent) && plain_directory(&root));
        assert_eq!(fs::read_dir(&home).unwrap().count(), 1);
        assert_eq!(fs::read_dir(&parent).unwrap().count(), 1);
        assert_eq!(fs::read_dir(&root).unwrap().count(), 1);
        assert!(HistoryWriter::acquire_with_fallback(&root, Some(&home)).is_err());
        drop(first);
        drop(HistoryWriter::acquire_with_fallback(&root, Some(&home)).unwrap());
        let lock = root.join("local-chat-writer.lock");
        assert_eq!(fs::read(&lock).unwrap(), Vec::<u8>::new());
        fs::remove_file(lock).unwrap();
        fs::remove_dir(root).unwrap();
        fs::remove_dir(parent).unwrap();
        fs::remove_dir(home).unwrap();
    }

    #[test]
    fn existing_plain_fallback_parent_preserves_unrelated_file() {
        use std::io::Write;
        let home = fixture_home();
        let parent = home.join(".config");
        fs::create_dir(&parent).unwrap();
        let unrelated = parent.join("unrelated.fixture");
        let mut file = OpenOptions::new().write(true).create_new(true).open(&unrelated).unwrap();
        file.write_all(b"preserve").unwrap();
        drop(file);
        let root = parent.join("silent-exec");
        drop(HistoryWriter::acquire_with_fallback(&root, Some(&home)).unwrap());
        assert_eq!(fs::read(&unrelated).unwrap(), b"preserve");
        fs::remove_file(root.join("local-chat-writer.lock")).unwrap();
        fs::remove_dir(root).unwrap();
        fs::remove_file(unrelated).unwrap();
        fs::remove_dir(parent).unwrap();
        fs::remove_dir(home).unwrap();
    }

    #[test]
    fn missing_unapproved_ancestor_and_nonplain_parent_are_not_created_or_removed() {
        let home = fixture_home();
        let target = home.join(".config").join("silent-exec");
        assert!(HistoryWriter::acquire_with_fallback(&target, None).is_err());
        let arbitrary = home.join("other").join("silent-exec");
        assert!(HistoryWriter::acquire_with_fallback(&arbitrary, Some(&home)).is_err());
        let absent_home = home.join("missing");
        let absent_root = absent_home.join(".config").join("silent-exec");
        assert!(HistoryWriter::acquire_with_fallback(&absent_root, Some(&absent_home)).is_err());
        assert_eq!(fs::read_dir(&home).unwrap().count(), 0);
        let child = home.join("child");
        fs::create_dir(&child).unwrap();
        // canonicalize() produces a Windows verbatim prefix. PathBuf::join
        // normalizes parent components on that prefix, so construct literal
        // paths as OS strings and prove the alias survives into admission.
        let mut alias_os = child.as_os_str().to_os_string();
        alias_os.push(r"\..");
        let alias = std::path::PathBuf::from(alias_os.clone());
        alias_os.push(r"\.config\silent-exec");
        let alias_root = std::path::PathBuf::from(alias_os);
        assert!(alias.components().any(|part| part == std::path::Component::ParentDir));
        assert!(alias_root.components().any(|part| part == std::path::Component::ParentDir));
        assert!(HistoryWriter::acquire_with_fallback(&alias_root, Some(&alias)).is_err());
        assert!(!home.join(".config").exists());
        fs::remove_dir(child).unwrap();
        let parent = home.join(".config");
        use std::io::Write;
        let mut file = OpenOptions::new().write(true).create_new(true).open(&parent).unwrap();
        file.write_all(b"not a directory").unwrap();
        drop(file);
        assert!(HistoryWriter::acquire_with_fallback(&target, Some(&home)).is_err());
        assert_eq!(fs::read(&parent).unwrap(), b"not a directory");
        fs::remove_file(parent).unwrap();
        fs::remove_dir(home).unwrap();
    }

    #[test]
    fn startup_refusal_copy_is_fixed_bilingual_and_non_sensitive() {
        assert!(STARTUP_REFUSAL_MESSAGE.contains("Another instance may be running, or local storage is unavailable."));
        assert!(STARTUP_REFUSAL_MESSAGE.contains("قد يكون التطبيق مفتوحًا بالفعل أو التخزين المحلي غير متاح"));
        assert!(!STARTUP_REFUSAL_MESSAGE.contains('\0'));
    }

    #[test]
    fn independent_process_writer_is_denied_then_reopens_without_deleting_lock() {
        static NONCE:std::sync::atomic::AtomicU64=std::sync::atomic::AtomicU64::new(0);
        let temp=std::env::temp_dir().canonicalize().unwrap();
        let root=(0..128).find_map(|_|{
            let n=NONCE.fetch_add(1,std::sync::atomic::Ordering::Relaxed);
            let p=temp.join(format!("silentexec-chat-writer-{}-{n}",std::process::id()));
            match fs::create_dir(&p){
                Ok(())=>Some(p),
                Err(e) if e.kind()==std::io::ErrorKind::AlreadyExists=>None,
                Err(_)=>panic!("Could not allocate exact writer fixture"),
            }
        }).expect("Could not allocate exact writer fixture");
        let first=HistoryWriter::acquire(&root).unwrap();
        assert!(HistoryWriter::acquire(&root).is_err());
        child(&root,"DENIED");
        drop(first);
        child(&root,"ADMITTED");
        let next=HistoryWriter::acquire(&root).unwrap();
        drop(next);
        assert_eq!(fs::read(root.join("local-chat-writer.lock")).unwrap(),Vec::<u8>::new());
        // Only exact own synthetic fixture, after observed child exit.
        fs::remove_file(root.join("local-chat-writer.lock")).unwrap();
        fs::remove_dir(root).unwrap();
    }
}
