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

impl HistoryWriter {
    #[cfg(windows)]
    pub(crate) fn acquire(root: &Path) -> Result<Self, &'static str> {
        use std::os::windows::fs::{MetadataExt, OpenOptionsExt};
        if !root.is_absolute() || root.file_name().is_none()
            || !root.parent().is_some_and(plain_directory) {
            return Err("Desktop history directory is not admitted.");
        }
        // Do not create arbitrary ancestor trees, follow junctions, overwrite
        // an existing lock, or delete an old lock file.
        if !root.try_exists().map_err(|_| "Desktop history directory unavailable.")? {
            match fs::create_dir(root) {
                Ok(()) => {}
                Err(error) if error.kind()==std::io::ErrorKind::AlreadyExists => {}
                Err(_) => return Err("Desktop history directory unavailable."),
            }
        }
        if !plain_directory(root) { return Err("Desktop history directory is not admitted."); }
        let canonical=root.canonicalize().map_err(|_| "Desktop history directory unavailable.")?;
        if !canonical.is_absolute() || !plain_directory(&canonical)
            || !root.ancestors().all(plain_directory) {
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
            || meta.len()!=0 || root.canonicalize().ok().as_ref()!=Some(&canonical) {
            return Err("Desktop history lock is not admitted.");
        }
        Ok(Self{_directory:directory,_lock:lock})
    }
    #[cfg(not(windows))]
    pub(crate) fn acquire(_: &Path) -> Result<Self, &'static str> {
        Err("Desktop history single-writer qualification currently supports Windows only.")
    }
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
