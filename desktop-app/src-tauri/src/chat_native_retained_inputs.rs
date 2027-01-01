//! Retained-input Native Chat admission seam. No file copy, directory
//! creation/deletion, runtime invocation, auth, IPC, picker or activation in
//! the implementation. Only the isolated tests create inert input fixtures.
//! A trusted input proof is not a DLL-loader or process-readiness proof.
use super::*;
use super::super::model_lease::AdmittedModel;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Selection { Official, Synthetic }
impl Selection {
    fn inventory(self) -> Inventory {
        match self { Self::Official => Inventory::Official, Self::Synthetic => Inventory::Synthetic }
    }
    fn server(self) -> &'static str {
        match self { Self::Official => "llama-server.exe", Self::Synthetic => "fixture-server.exe" }
    }
}

struct RetainedInputs {
    selection: Selection,
    model: AdmittedModel,
    runtime: AdmittedFolder,
    acl: OwnerAcl,
    server_index: usize,
}
impl RetainedInputs {
    // Selection is private; there is no caller-defined pin, inventory,
    // executable, path for a member, or alternate role.
    fn admit(model_path: &Path, runtime_path: &Path, selection: Selection, deadline: Instant,
        checkpoint: &mut impl FnMut() -> Result<()>) -> Result<Self> {
        checkpoint()?;
        require(Instant::now() < deadline, "Retained input deadline exceeded")?;
        // Before hashing any runtime bytes, require actual protected
        // current-owner/SYSTEM DACL on the exact selected directory.
        // HeldDir denies rename/delete, not addition of new names. This
        // explicit ACL check is required; a namespace snapshot alone is
        // not a bound on cross-account DLL insertion.
        let gate = hold_parent(runtime_path)?;
        let selected = gate.last().ok_or("Retained runtime root unavailable")?;
        let acl = OwnerAcl::new()?;
        acl.verify(&selected.file,true)?;
        checkpoint()?;
        let runtime = AdmittedFolder::admit(runtime_path,selection.inventory(),deadline,&mut *checkpoint)?;
        require(runtime.root.last().is_some_and(|root| root.id == selected.id &&
            root.path == selected.path), "Retained runtime root identity differs")?;
        // Keep all 52 original files in Official, including ignored
        // executables/notices; never use or create the old 31-file stage.
        let server_index = unique_server(&runtime,selection)?;
        for file in &runtime.files {
            checkpoint()?;
            require(Instant::now() < deadline, "Retained input deadline exceeded")?;
            acl.verify(&file.file,false)?;
        }
        selected.verify()?;
        acl.verify(&selected.file,true)?;
        let model = match selection {
            Selection::Official => AdmittedModel::from_selected_path(model_path,deadline,&mut *checkpoint)?,
            Selection::Synthetic => AdmittedModel::admit_tiny_fixture(model_path,deadline,&mut *checkpoint)?,
        };
        let result = Self { selection, model, runtime, acl, server_index };
        result.verify_checked(deadline,checkpoint)?;
        // The root remains held by the verified aggregate throughout.
        drop(gate);
        checkpoint()?;
        require(Instant::now() < deadline, "Retained input deadline exceeded")?;
        Ok(result)
    }
    fn verify_checked(&self, deadline: Instant, checkpoint: &mut impl FnMut() -> Result<()>) -> Result<()> {
        checkpoint()?;
        require(Instant::now() < deadline, "Retained input deadline exceeded")?;
        let root = self.runtime.root.last().ok_or("Retained runtime root unavailable")?;
        self.acl.verify(&root.file,true)?;
        self.runtime.verify()?;
        require(self.server_index == unique_server(&self.runtime,self.selection)?,
            "Retained runtime server identity differs")?;
        let model = self.model.held_input();
        self.model.verify()?;
        // The model lives outside the flat runtime folder. No alias with
        // its root or one of its held files, and no nested runtime model.
        require(model.ancestors.iter().all(|dir| dir.id != root.id) &&
            self.runtime.files.iter().all(|file| file.id != model.id),
            "Retained model aliases runtime")?;
        for file in &self.runtime.files {
            checkpoint()?;
            require(Instant::now() < deadline, "Retained input deadline exceeded")?;
            self.acl.verify(&file.file,false)?;
        }
        root.verify()?;
        self.acl.verify(&root.file,true)?;
        require(folder_names(&root.path,self.selection.inventory())? ==
            expected_names(self.selection.inventory(),true), "Retained runtime namespace differs")?;
        checkpoint()?;
        require(Instant::now() < deadline, "Retained input deadline exceeded")
    }
}
fn unique_server(runtime: &AdmittedFolder, selection: Selection) -> Result<usize> {
    let inventory = selection.inventory();
    require(runtime.inventory == inventory &&
        runtime.files.len() == inventory.entries().len(), "Retained runtime inventory differs")?;
    let mut found = None;
    for (index, entry) in inventory.entries().iter().enumerate() {
        if entry.role == Role::Server {
            require(found.is_none() && entry.pin.name == selection.server() &&
                pin_matches(runtime.files[index].pin,entry.pin), "Retained server role differs")?;
            found = Some(index);
        }
    }
    found.ok_or("Retained server role unavailable")
}

// Separate approved capability from the inert synthetic fixture. No
// conversion from a test-selected aggregate, no renderer path/port/secret.
// Later sealed process owner will need its own reviewed consumer and a
// native picker; this slice intentionally offers no launch constructor.
pub(super) struct ApprovedRetainedInputs { inner: RetainedInputs }
impl ApprovedRetainedInputs {
    pub(super) fn admit_selected(model_path: &Path, runtime_path: &Path, deadline: Instant,
        checkpoint: &mut impl FnMut() -> Result<()>) -> Result<Self> {
        Ok(Self { inner: RetainedInputs::admit(model_path,runtime_path,Selection::Official,deadline,checkpoint)? })
    }
    pub(super) fn verify_checked(&self, deadline: Instant, checkpoint: &mut impl FnMut() -> Result<()>) -> Result<()> {
        require(self.inner.selection == Selection::Official, "Approved retained input selection differs")?;
        self.inner.verify_checked(deadline,checkpoint)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use super::super::super::model_lease::TINY_BYTES;

    fn deadline() -> Instant { Instant::now() + Duration::from_secs(30) }
    fn fixture_parent() -> Result<PathBuf> {
        let parent = std::env::temp_dir().canonicalize().map_err(|_| "Retained fixture parent unavailable")?;
        Ok(PathBuf::from(parent.to_str().and_then(|s| s.strip_prefix(r"\\?\"))
            .ok_or("Retained fixture parent not DOS")?))
    }
    fn file_bytes(index: usize) -> &'static [u8] {
        match index { 0 => &SERVER_BYTES, 1 => &DLL_BYTES, 2 => NOTICE_BYTES, 3 => IGNORE_BYTES, _ => unreachable!() }
    }
    fn write_fixture(path: &Path, acl: &OwnerAcl, bytes: &[u8]) -> Result<FileIdentity> {
        let mut file = create_private_file(path,acl)?;
        let id = file_identity(&file)?;
        acl.verify(&file,false)?;
        file.write_all(bytes).map_err(|_| "Retained fixture write failed")?;
        file.sync_all().map_err(|_| "Retained fixture sync failed")?;
        Ok(id)
    }
    // The only nonmatching ACL used below is more restrictive: current
    // owner only, never a grant to a foreign account.
    fn owner_only(directory: bool) -> Result<OwnerAcl> {
        let sid = process_user_sid()?;
        let flags = if directory { "OICI" } else { "" };
        let sddl = wide(OsStr::new(&format!("O:{sid}D:P(A;{flags};FA;;;{sid})")))?;
        let mut raw = null_mut();
        let mut size = 0u32;
        let ok = unsafe { ConvertStringSecurityDescriptorToSecurityDescriptorW(sddl.as_ptr(),1,&mut raw,&mut size) };
        let descriptor = LocalMemory(raw);
        require(ok != 0 && !raw.is_null(), "Retained fixture ACL unavailable")?;
        let expected = OwnerAcl::new()?;
        let actual = normalized_security(descriptor.0)?;
        Ok(if directory {
            OwnerAcl { directory: descriptor, directory_text: actual, file: expected.file, file_text: expected.file_text }
        } else {
            OwnerAcl { directory: expected.directory, directory_text: expected.directory_text, file: descriptor, file_text: actual }
        })
    }
    fn all_runtime_files(root: &HeldDir, acl: &OwnerAcl, different_file: Option<&OwnerAcl>) -> Result<Vec<FileIdentity>> {
        let mut ids = vec![];
        for (index, entry) in SYNTHETIC_ENTRIES.iter().enumerate() {
            let file_acl = if index == 3 { different_file.unwrap_or(acl) } else { acl };
            ids.push(write_fixture(&root.path.join(entry.pin.name),file_acl,file_bytes(index))?);
        }
        Ok(ids)
    }
    fn original_holds(owner: &RetainedInputs, model_id: FileIdentity, runtime_ids: &[FileIdentity]) -> Result<()> {
        require(owner.model.held_input().id == model_id &&
            owner.runtime.files.iter().map(|file| file.id).eq(runtime_ids.iter().copied()),
            "Retained fixture original identities changed")?;
        // Every actual original file stays read-held; opening a write/delete
        // access handle is refused, with no attempted write or deletion.
        eprintln!("SILENTEXEC_RETAINED_INPUTS_ORIGINAL_HOLDS_BEGIN");
        for (index,file) in std::iter::once(owner.model.held_input()).chain(owner.runtime.files.iter()).enumerate() {
            for access in [0x4000_0000u32,0x0001_0000] {
                let result = OpenOptions::new().access_mode(access).share_mode(7)
                    .custom_flags(0x0020_0000).open(&file.path);
                require(matches!(result,Err(ref error) if error.raw_os_error() == Some(32)),
                    "Retained fixture original file write/delete refusal differs")?;
                let access_stage = if access == 0x4000_0000 { "WRITE" } else { "DELETE" };
                eprintln!("SILENTEXEC_RETAINED_INPUTS_FILE_HOLD_{access_stage}_32 {index}");
            }
            require(hash_file_checked(&file.file,file.pin.size,deadline(),&mut || Ok(()))? == file.pin.sha,
                "Retained fixture original hash differs")?;
            eprintln!("SILENTEXEC_RETAINED_INPUTS_FILE_HASH_VERIFIED {index}");
        }
        eprintln!("SILENTEXEC_RETAINED_INPUTS_ORIGINAL_HOLDS_END");
        Ok(())
    }

    #[test]
    fn retained_inputs_direct_originals_protected_acl_and_namespace() -> Result<()> {
        let result = (|| {
            let parent = fixture_parent()?;
            let _ancestors = hold_parent(&parent)?;
            let acl = OwnerAcl::new()?;
            // One disposable fixture root only; none of the retained-input
            // implementation creates any file or directory. No root cleanup.
            let root = create_private_dir(&parent.join(format!("silentexec-retained-inputs-{}",nonce()?)),&acl)?;
            let runtime = create_private_dir(&root.path.join("runtime"),&acl)?;
            let model = create_private_dir(&root.path.join("model"),&acl)?;
            let model_path = model.path.join(MODEL.name);
            let runtime_ids = all_runtime_files(&runtime,&acl,None)?;
            let model_id = write_fixture(&model_path,&acl,TINY_BYTES)?;
            let before = directory_names(&root.path)?;
            let runtime_before = folder_names(&runtime.path,Inventory::Synthetic)?;
            let model_before = directory_names(&model.path)?;
            eprintln!("SILENTEXEC_RETAINED_INPUTS_FIXTURE_INVENTORY_SNAPSHOT_READ");

            // The user-selected approved route cannot accept the inert
            // synthetic runtime even if its ACL and model path are valid.
            require(ApprovedRetainedInputs::admit_selected(&model_path,&runtime.path,deadline(),&mut || Ok(())).is_err(),
                "Retained fixture synthetic input admitted as Official")?;
            eprintln!("SILENTEXEC_RETAINED_INPUTS_OFFICIAL_SYNTHETIC_REFUSED");
            let owner = RetainedInputs::admit(&model_path,&runtime.path,Selection::Synthetic,deadline(),&mut || Ok(()))?;
            owner.verify_checked(deadline(),&mut || Ok(()))?;
            require(owner.runtime.root.last().is_some_and(|r| r.id == runtime.id) &&
                owner.runtime.files.len() == 4 && owner.server_index == 0 &&
                owner.runtime.files[owner.server_index].pin.name == "fixture-server.exe" &&
                directory_names(&root.path)? == before &&
                folder_names(&runtime.path,Inventory::Synthetic)? == runtime_before &&
                directory_names(&model.path)? == model_before,
                "Retained fixture copy-free original namespace differs")?;
            original_holds(&owner,model_id,&runtime_ids)?;
            eprintln!("SILENTEXEC_RETAINED_INPUTS_DIRECT_ORIGINAL_HOLDS_VERIFIED");

            // Actual nonmatching runtime root is refused before inventory
            // hashes, and a matching root with one different file DACL
            // is refused despite exact file bytes.
            let other_dir = owner_only(true)?;
            let wrong_root = create_private_dir(&root.path.join("wrong-root-acl"),&other_dir)?;
            other_dir.verify(&wrong_root.file,true)?;
            require(RetainedInputs::admit(&model_path,&wrong_root.path,Selection::Synthetic,deadline(),&mut || Ok(())).err() ==
                Some("Native stage actual owner/DACL differs"), "Retained fixture wrong root ACL refusal differs")?;
            eprintln!("SILENTEXEC_RETAINED_INPUTS_WRONG_ROOT_ACL_REFUSED");
            let other_file = owner_only(false)?;
            let wrong_file_root = create_private_dir(&root.path.join("wrong-file-acl"),&acl)?;
            let wrong_ids = all_runtime_files(&wrong_file_root,&acl,Some(&other_file))?;
            require(RetainedInputs::admit(&model_path,&wrong_file_root.path,Selection::Synthetic,deadline(),&mut || Ok(())).err() ==
                Some("Native stage actual owner/DACL differs"), "Retained fixture wrong file ACL refusal differs")?;
            let wrong = HeldInput::admit(&wrong_file_root.path.join(SYNTHETIC_ENTRIES[3].pin.name),SYNTHETIC_ENTRIES[3].pin,deadline())?;
            require(wrong.id == wrong_ids[3], "Retained fixture wrong ACL input changed")?;
            other_file.verify(&wrong.file,false)?;
            eprintln!("SILENTEXEC_RETAINED_INPUTS_WRONG_FILE_ACL_REFUSED_UNCHANGED");

            // An insertion by the same account is outside the protection
            // claim, but must fail revalidation, hold existing originals,
            // and never remove the unknown entry or choose another root.
            let extra = runtime.path.join("unexpected.bin");
            let extra_id = write_fixture(&extra,&acl,b"retained unknown")?;
            let rejection = owner.verify_checked(deadline(),&mut || Ok(())).err();
            require(rejection.is_some(), "Retained fixture changed namespace admitted")?;
            if rejection == Some("Runtime fixture namespace exceeds bound") {
                eprintln!("SILENTEXEC_RETAINED_INPUTS_NAMESPACE_BOUND_REFUSED");
            }
            original_holds(&owner,model_id,&runtime_ids)?;
            let extra_file = open_held(&extra,false)?;
            require(file_identity(&extra_file)? == extra_id && fs::read(&extra).map_err(|_| "Retained fixture extra unavailable")? == b"retained unknown",
                "Retained fixture unknown entry changed")?;
            eprintln!("SILENTEXEC_RETAINED_INPUTS_INSERTION_REFUSED_ALL_ORIGINALS_RETAINED");
            Ok(())
        })();
        if result.is_ok() { eprintln!("SILENTEXEC_RETAINED_INPUTS_PASS_NO_STAGE_OR_DELETION"); }
        else { eprintln!("SILENTEXEC_RETAINED_INPUTS_HOLD"); }
        result
    }
}
