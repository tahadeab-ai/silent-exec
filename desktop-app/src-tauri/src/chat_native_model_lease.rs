//! Test-only owned, prelaunch staging for one exact GGUF input.
//! No archive, downloader, executable, renderer path or activation. Synthetic
//! inputs are fixed fixtures, not caller-defined pins or runnable models.
use super::*;

const MODEL_STAGE_RESERVE_BYTES: u64 = 16 * 1024 * 1024;
pub(super) const TINY_BYTES: &[u8] = b"GGUFsmall-test-body";
const TINY_PIN: Pin = Pin {
    name: MODEL.name,
    size: TINY_BYTES.len() as u64,
    magic: MODEL.magic,
    sha: "3362ad49608d8a999aceafb4e6453e08c3279e311ec3bb36647d56faf6146740",
};

#[derive(Clone, Copy)]
enum ModelSelection {
    Approved,
    TinyFixture,
}
impl ModelSelection {
    fn pin(self) -> Pin {
        match self {
            Self::Approved => MODEL,
            Self::TinyFixture => TINY_PIN,
        }
    }
    fn matches(self, pin: Pin) -> bool {
        let expected = self.pin();
        pin.name == expected.name && pin.size == expected.size &&
            pin.magic == expected.magic && pin.sha == expected.sha
    }
}

// This is a read-only native selection proof, not a runtime path capability.
// Neither admission route accepts a caller-supplied pin.
pub(super) struct AdmittedModel {
    selection: ModelSelection,
    input: HeldInput,
}
impl AdmittedModel {
    pub(super) fn from_selected_path(path: &Path, deadline: Instant,
        checkpoint: &mut impl FnMut() -> Result<()>) -> Result<Self> {
        Self::admit(path, ModelSelection::Approved, deadline, checkpoint)
    }
    pub(super) fn admit_tiny_fixture(path: &Path, deadline: Instant,
        checkpoint: &mut impl FnMut() -> Result<()>) -> Result<Self> {
        Self::admit(path, ModelSelection::TinyFixture, deadline, checkpoint)
    }
    fn admit(path: &Path, selection: ModelSelection, deadline: Instant,
        checkpoint: &mut impl FnMut() -> Result<()>) -> Result<Self> {
        let input = HeldInput::admit_checked(path, selection.pin(), deadline, checkpoint)?;
        let model = Self { selection, input };
        model.verify()?;
        checkpoint()?;
        require(Instant::now() < deadline, "Native model selection deadline exceeded")?;
        Ok(model)
    }
    pub(super) fn held_input(&self) -> &HeldInput { &self.input }
    pub(super) fn verify(&self) -> Result<()> {
        require(self.selection.matches(self.input.pin), "Native model selection pin differs")?;
        self.input.verify()
    }
}

#[link(name = "kernel32")]
extern "system" {
    // Same Windows signature as the separate manual-folder capacity query.
    fn GetDiskFreeSpaceExW(path: *const u16, caller_available: *mut u64,
        total: *mut u64, total_free: *mut u64) -> i32;
}
fn require_model_capacity(available: u64, bytes: u64) -> Result<()> {
    let required = bytes.checked_add(MODEL_STAGE_RESERVE_BYTES)
        .ok_or("Native model stage capacity count overflow")?;
    require(available >= required, "Native model stage capacity insufficient")
}
fn check_model_capacity(child: &HeldDir, bytes: u64) -> Result<()> {
    // Caller-available quota, not total volume free space; a preflight,
    // not a reservation. Keep the verified directory held throughout.
    child.verify()?;
    let encoded = wide(child.path.as_os_str())?;
    let mut available = 0u64;
    require(unsafe { GetDiskFreeSpaceExW(encoded.as_ptr(), &mut available, null_mut(), null_mut()) } != 0,
        "Native model stage capacity unavailable")?;
    child.verify()?;
    require_model_capacity(available, bytes)
}

// The existing protected Workspace owns exactly one model or no files.
// No dummy archive and no access to copy_pair through this wrapper.
struct ModelWorkspace {
    workspace: Workspace,
}
struct StageFailure {
    reason: &'static str,
    owner: ModelWorkspace,
}
enum CleanupFailure {
    Retained(StageFailure),
    Uncertain(&'static str),
}
impl ModelWorkspace {
    fn create_at(parent: &Path) -> Result<Self> {
        Ok(Self { workspace: Workspace::create_at(parent)? })
    }
    fn verify(&self) -> Result<()> {
        self.workspace.verify()?;
        require(self.workspace.archive_id.is_none(), "Native model stage archive state invalid")
    }
    fn prepare_model(&mut self, source: &AdmittedModel, deadline: Instant,
        stop: &mut impl FnMut(u64) -> bool) -> Result<(HeldInput, u64)> {
        require(!self.workspace.attempted, "Native model stage already attempted")?;
        self.workspace.attempted = true;
        fence(deadline, 0, stop)?;
        self.verify()?;
        require(self.workspace.model_id.is_none() &&
            directory_names(&self.workspace.child.path)?.is_empty(), "Native model stage child not empty")?;
        source.verify()?;
        check_model_capacity(&self.workspace.child, source.selection.pin().size)?;
        fence(deadline, 0, stop)?;
        let mut copied = 0u64;
        let staged = copy_input(&source.input, &self.workspace.child.path, &self.workspace.acl,
            &mut self.workspace.model_id, &mut copied, deadline, stop)?;
        source.verify()?;
        self.verify_prepared(source.selection, &staged)?;
        fence(deadline, copied, stop)?;
        Ok((staged, copied))
    }
    fn verify_prepared(&self, selection: ModelSelection, staged: &HeldInput) -> Result<()> {
        self.verify()?;
        require(self.workspace.attempted && selection.matches(staged.pin) &&
            self.workspace.model_id == Some(staged.id) &&
            staged.path == self.workspace.child.path.join(MODEL.name) &&
            staged.ancestors.last().is_some_and(|dir| dir.id == self.workspace.child.id),
            "Native model stage identity differs")?;
        require(directory_names(&self.workspace.child.path)? == BTreeSet::from([MODEL.name.to_owned()]),
            "Native model stage namespace changed")?;
        staged.verify()?;
        self.workspace.acl.verify(&staged.file, false)
    }
    fn stage_owned(mut self, source: &AdmittedModel, deadline: Instant,
        mut stop: impl FnMut(u64) -> bool) -> std::result::Result<OwnedModelLease, StageFailure> {
        match self.prepare_model(source, deadline, &mut stop) {
            Ok((staged, copied)) => self.finish_owned(source.selection, staged, copied, deadline, &mut stop),
            Err(reason) => Err(StageFailure { reason, owner: self }),
        }
    }
    fn finish_owned(self, selection: ModelSelection, staged: HeldInput, copied: u64,
        deadline: Instant, stop: &mut impl FnMut(u64) -> bool)
        -> std::result::Result<OwnedModelLease, StageFailure> {
        // Move the owner and held file together, without a self-reference.
        let lease = OwnedModelLease { owner: self, selection, staged };
        if let Err(reason) = lease.verify().and_then(|()| fence(deadline, copied, stop)) {
            let OwnedModelLease { owner, staged, .. } = lease;
            drop(staged);
            return Err(StageFailure { reason, owner });
        }
        Ok(lease)
    }
    fn cleanup_prelaunch(self) -> std::result::Result<(), CleanupFailure> {
        // Unknown/changed namespace, ACL or identity retains exact owner
        // for inspection. No cleanup is attempted on an uncertain object.
        if let Err(reason) = self.verify().and_then(|()| self.workspace.cleanup_entries_verified()) {
            return Err(CleanupFailure::Retained(StageFailure { reason, owner: self }));
        }
        // Existing exact known cleanup is consuming. A later removal or
        // revalidation failure is explicitly uncertain, not retry/success.
        // A future runtime owner must retain reconciliation state before
        // adopting cleanup for postlaunch product use; this is prelaunch only.
        self.workspace.cleanup_owned().map_err(CleanupFailure::Uncertain)
    }
}

// Nonclone, nonserializable prelaunch proof. No launch or path accessor.
// Both stage directory and single read-only model file stay held even
// after the independent selected input proof has been dropped.
struct OwnedModelLease {
    owner: ModelWorkspace,
    selection: ModelSelection,
    staged: HeldInput,
}
impl OwnedModelLease {
    fn verify(&self) -> Result<()> {
        self.owner.verify_prepared(self.selection, &self.staged)
    }
    fn release_before_launch(self) -> ModelWorkspace {
        let Self { owner, staged, .. } = self;
        drop(staged);
        owner
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture_parent() -> PathBuf {
        let path = std::env::temp_dir().canonicalize().unwrap();
        PathBuf::from(path.to_str().unwrap().strip_prefix(r"\\?\").unwrap())
    }
    fn deadline() -> Instant { Instant::now() + Duration::from_secs(10) }
    fn make_source(bytes: &[u8]) -> Workspace {
        let mut owner = Workspace::create_at(&fixture_parent()).unwrap();
        let mut file = create_private_file(&owner.child.path.join(MODEL.name), &owner.acl).unwrap();
        owner.model_id = Some(file_identity(&file).unwrap());
        owner.acl.verify(&file, false).unwrap();
        file.write_all(bytes).unwrap();
        file.sync_all().unwrap();
        owner
    }
    fn admit_source(owner: &Workspace) -> AdmittedModel {
        AdmittedModel::admit_tiny_fixture(&owner.child.path.join(MODEL.name), deadline(), &mut || Ok(())).unwrap()
    }

    #[test]
    fn owned_model_lease_holds_exact_stage_without_archive_or_source_dependency() {
        let source = make_source(TINY_BYTES);
        let model = admit_source(&source);
        let original_path = model.input.path.clone();
        let original_id = model.input.id;
        let owner = ModelWorkspace::create_at(&fixture_parent()).unwrap();
        let stage_root = owner.workspace.root.path.clone();
        let lease = owner.stage_owned(&model, deadline(), |_| false).ok().unwrap();
        assert!(lease.staged.id != original_id);
        drop(model);
        lease.verify().unwrap();
        let path = lease.staged.path.clone();
        let directory = lease.owner.workspace.child.path.clone();
        assert_eq!(directory_names(&directory).unwrap(), BTreeSet::from([MODEL.name.to_owned()]));
        assert!(lease.owner.workspace.archive_id.is_none());
        assert!(OpenOptions::new().write(true).open(&path).is_err());
        assert!(fs::remove_file(&path).is_err());
        assert!(fs::rename(&path, directory.join("model-renamed")).is_err());
        assert!(fs::rename(&directory, stage_root.join("dir-renamed")).is_err());
        assert_eq!(hash_file_checked(&lease.staged.file, TINY_PIN.size, deadline(), &mut || Ok(())).unwrap(), TINY_PIN.sha);
        assert_eq!(fs::read(&path).unwrap(), TINY_BYTES);
        assert!(lease.release_before_launch().cleanup_prelaunch().is_ok());
        assert!(!stage_root.exists());
        // The selected file is independent user-side data; stage cleanup
        // does not delete or modify it. Only this synthetic fixture owner
        // subsequently performs its own separate exact cleanup.
        let original = open_held(&original_path, false).unwrap();
        assert!(file_identity(&original).unwrap() == original_id);
        assert_eq!(fs::read(&original_path).unwrap(), TINY_BYTES);
        drop(original);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn model_only_admission_uses_sealed_pins_and_fails_closed() {
        let source = make_source(TINY_BYTES);
        let path = source.child.path.join(MODEL.name);
        assert!(AdmittedModel::from_selected_path(&path, deadline(), &mut || Ok(())).is_err());
        assert!(AdmittedModel::admit_tiny_fixture(&path, deadline(), &mut || Err("Synthetic cancellation")).is_err());
        assert!(AdmittedModel::admit_tiny_fixture(&path, Instant::now(), &mut || Ok(())).is_err());
        assert!(AdmittedModel::admit_tiny_fixture(&source.child.path.join("other.gguf"),
            deadline(), &mut || Ok(())).is_err());
        let alias = source.child.path.join("synthetic-hardlink");
        fs::hard_link(&path, &alias).unwrap();
        assert!(AdmittedModel::admit_tiny_fixture(&path, deadline(), &mut || Ok(())).is_err());
        let known = File::open(&alias).unwrap();
        assert!(Some(file_identity(&known).unwrap()) == source.model_id);
        drop(known);
        fs::remove_file(alias).unwrap();
        drop(admit_source(&source));
        source.cleanup_owned().unwrap();

        let wrong_magic = make_source(b"FAILsmall-test-body");
        assert_eq!(AdmittedModel::admit_tiny_fixture(&wrong_magic.child.path.join(MODEL.name),
            deadline(), &mut || Ok(())).err(), Some("Native selected magic mismatch"));
        wrong_magic.cleanup_owned().unwrap();
        let wrong_hash = make_source(b"GGUFsmall-test-bodx");
        assert_eq!(AdmittedModel::admit_tiny_fixture(&wrong_hash.child.path.join(MODEL.name),
            deadline(), &mut || Ok(())).err(), Some("Native selected digest mismatch"));
        wrong_hash.cleanup_owned().unwrap();
    }

    #[test]
    fn owned_model_lease_returns_exact_owner_on_actual_copy_and_moved_proof_stop() {
        let source = make_source(TINY_BYTES);
        let model = admit_source(&source);
        let owner = ModelWorkspace::create_at(&fixture_parent()).unwrap();
        let root = owner.workspace.root.id;
        let child = owner.workspace.child.id;
        let failure = owner.stage_owned(&model, deadline(), |copied| copied > 0).err().unwrap();
        assert_eq!(failure.reason, "Native stage cancelled");
        assert!(failure.owner.workspace.root.id == root && failure.owner.workspace.child.id == child);
        assert!(failure.owner.workspace.model_id.is_some() && failure.owner.workspace.archive_id.is_none());
        let failure = failure.owner.stage_owned(&model, deadline(), |_| false).err().unwrap();
        assert_eq!(failure.reason, "Native model stage already attempted");
        assert!(failure.owner.cleanup_prelaunch().is_ok());

        let mut owner = ModelWorkspace::create_at(&fixture_parent()).unwrap();
        let root = owner.workspace.root.id;
        let (staged, copied) = owner.prepare_model(&model, deadline(), &mut |_| false).unwrap();
        assert_eq!(copied, TINY_PIN.size);
        let failure = owner.finish_owned(ModelSelection::TinyFixture, staged, copied, deadline(),
            &mut |_| true).err().unwrap();
        assert_eq!(failure.reason, "Native stage cancelled");
        assert!(failure.owner.workspace.root.id == root && failure.owner.workspace.model_id.is_some());
        assert!(failure.owner.cleanup_prelaunch().is_ok());

        let owner = ModelWorkspace::create_at(&fixture_parent()).unwrap();
        let failure = owner.stage_owned(&model, Instant::now(), |_| false).err().unwrap();
        assert_eq!(failure.reason, "Native stage deadline exceeded");
        assert!(failure.owner.workspace.model_id.is_none());
        assert!(failure.owner.cleanup_prelaunch().is_ok());
        assert_eq!(fs::read(&model.input.path).unwrap(), TINY_BYTES);
        drop(model);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn owned_model_lease_capacity_and_collision_refuse_unknown_cleanup() {
        assert_eq!(require_model_capacity(MODEL_STAGE_RESERVE_BYTES + TINY_PIN.size - 1, TINY_PIN.size).err(),
            Some("Native model stage capacity insufficient"));
        assert!(require_model_capacity(MODEL_STAGE_RESERVE_BYTES + TINY_PIN.size, TINY_PIN.size).is_ok());
        assert_eq!(require_model_capacity(u64::MAX, u64::MAX).err(),
            Some("Native model stage capacity count overflow"));

        let source = make_source(TINY_BYTES);
        let model = admit_source(&source);
        let owner = ModelWorkspace::create_at(&fixture_parent()).unwrap();
        check_model_capacity(&owner.workspace.child, TINY_PIN.size).unwrap();
        let root = owner.workspace.root.id;
        let child = owner.workspace.child.id;
        let path = owner.workspace.child.path.join(MODEL.name);
        let mut unknown = create_private_file(&path, &owner.workspace.acl).unwrap();
        let unknown_id = file_identity(&unknown).unwrap();
        unknown.write_all(TINY_BYTES).unwrap();
        unknown.sync_all().unwrap();
        drop(unknown);
        let failure = owner.stage_owned(&model, deadline(), |_| false).err().unwrap();
        assert_eq!(failure.reason, "Native model stage child not empty");
        assert!(failure.owner.workspace.model_id.is_none());
        let refusal = failure.owner.cleanup_prelaunch().err().unwrap();
        let retained = match refusal {
            CleanupFailure::Retained(failure) => failure,
            CleanupFailure::Uncertain(reason) => panic!("Unexpected uncertain cleanup: {reason}"),
        };
        assert_eq!(retained.reason, "Native fixture cleanup namespace differs");
        assert!(retained.owner.workspace.root.id == root && retained.owner.workspace.child.id == child);
        // The fixture owns this intentionally untracked collision. Normal
        // cleanup did not delete it, even though bytes/name match the pin.
        let actual = open_held(&path, false).unwrap();
        assert!(file_identity(&actual).unwrap() == unknown_id);
        retained.owner.workspace.acl.verify(&actual, false).unwrap();
        assert_eq!(fs::read(&path).unwrap(), TINY_BYTES);
        drop(actual);
        fs::remove_file(path).unwrap();
        assert!(retained.owner.cleanup_prelaunch().is_ok());
        assert_eq!(fs::read(&model.input.path).unwrap(), TINY_BYTES);
        drop(model);
        source.cleanup_owned().unwrap();
    }
}
