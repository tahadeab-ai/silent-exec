//! Test-only manual runtime-folder admission and private staging.
//! Sealed synthetic and exact official b13368 inventories, test-only.
//! No picker, user files, ZIP parser, download, launch, production state or IPC.
//! The ignored official test admits only a separately qualified hosted folder.
use super::*;

#[derive(Clone, Copy, PartialEq, Eq)]
enum Role { Server, Dll, Notice, Ignore }

#[derive(Clone, Copy)]
struct Entry {
    pin: Pin,
    role: Role,
}
const fn fake_pe(dll: bool) -> [u8; 96] {
    // Inert header-only test bytes, not a runnable executable.
    let mut bytes = [0u8; 96];
    bytes[0] = b'M'; bytes[1] = b'Z'; bytes[60] = 64;
    bytes[64] = b'P'; bytes[65] = b'E';
    bytes[68] = 0x64; bytes[69] = 0x86; bytes[70] = 1;
    bytes[84] = 2; bytes[86] = 2;
    bytes[87] = if dll { 0x20 } else { 0 };
    bytes[88] = 0x0b; bytes[89] = 2;
    bytes
}
const SERVER_BYTES: [u8; 96] = fake_pe(false);
const DLL_BYTES: [u8; 96] = fake_pe(true);
const NOTICE_BYTES: &[u8] = b"Synthetic license notice only.\n";
const IGNORE_BYTES: &[u8] = b"Inert ignored data.\n";
const SYNTHETIC_ENTRIES: [Entry; 4] = [
    Entry { pin: Pin { name: "fixture-server.exe", size: 96, magic: b"MZ",
        sha: "79f35a6308413b1c1bd58ed9e1f21369d7f6cce9d360bd1e00195a40e841cf53" }, role: Role::Server },
    Entry { pin: Pin { name: "fixture-core.dll", size: 96, magic: b"MZ",
        sha: "8a79365313164af52c18447c86069a6fa037ece45db079e6b8c25a5ac3df7056" }, role: Role::Dll },
    Entry { pin: Pin { name: "LICENSE-fixture", size: 31, magic: b"Synthetic",
        sha: "8d96d7018954b11123c3ae075206d50b8ebce403218579b8f222f4293b1e9bd9" }, role: Role::Notice },
    Entry { pin: Pin { name: "ignored-fixture.exe", size: 20, magic: b"Inert",
        sha: "36bf81ba6a5dfd9ab06f735358578ce81f1343e789fd073991aefec3a1c9915e" }, role: Role::Ignore },
];

// Exact canonical report SHA256 6054d055a223afd2c1064bf88148ec548f34b61f632a40285a9caebe9767035a.
// Official b13368 inventory is a sealed test-only choice; no external pin input.
const OFFICIAL_ENTRIES: [Entry; 52] = [
    Entry { pin: Pin { name: "LICENSE-LLVM-OpenMP", size: 19741, magic: b"",
        sha: "fdad1758a9e1f9d5a81e18879b3406772115edc92c24bfa36b70c654f325e8e4" }, role: Role::Notice },
    Entry { pin: Pin { name: "ggml-base.dll", size: 889344, magic: b"MZ",
        sha: "71ece3f497486a5cd3c08893039b0ae44a8eae3833c157b7ef55e475ba3892c1" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-alderlake.dll", size: 1544192, magic: b"MZ",
        sha: "3bcf7f7d7f01101e189cbb5758fc33ac9e0f3241d6f9134c1ee792b47077cf90" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-cannonlake.dll", size: 1781760, magic: b"MZ",
        sha: "f9fb5c4033e0655cf11586cba2d3d0100592260e96fcb7351b20ac14fa837537" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-cascadelake.dll", size: 1751552, magic: b"MZ",
        sha: "cbf18d2dd1f2a394c1351ae9ecaeb2b0ccf62592c7120d94b697acd9104b5c64" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-cooperlake.dll", size: 1760256, magic: b"MZ",
        sha: "f8e5d7440010aa6ebe6d0d0fcee4e3c0b53d6c395ce1c6c25227fff769a893fd" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-haswell.dll", size: 1551872, magic: b"MZ",
        sha: "f172cffa8600ade4d46d8c0ea403c5f3159b48d589202cfb058a6befd2355c77" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-icelake.dll", size: 1760256, magic: b"MZ",
        sha: "cdad66b5ed5ad8ad16e63f5a77eda192029dac2b1e9808e0810aba174531aadb" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-ivybridge.dll", size: 1418240, magic: b"MZ",
        sha: "2192762a2ddf644c67635d2916422be1488a19d84e6de20bc9b142e59d3aeb90" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-piledriver.dll", size: 1413120, magic: b"MZ",
        sha: "10c72c810179201b4a6f801a37593f724580f833cde7be6c827bd50df1edb479" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-sandybridge.dll", size: 1390080, magic: b"MZ",
        sha: "7fd77da17d81509ede9978177f95d8590e3157bb9d2fb00ae7f71b38a3614ec0" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-sapphirerapids.dll", size: 2038784, magic: b"MZ",
        sha: "0c736ece3cd7d1c9b53d41a0caa2d8beee5d6ab927582585e3439f1a5caa6c3c" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-skylakex.dll", size: 1773056, magic: b"MZ",
        sha: "d71160cdb034b017c238b352cbbbbe6750d7a9358245183e608ff55df2c843e5" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-sse42.dll", size: 1012736, magic: b"MZ",
        sha: "4b80a936290ef3a493569c122ae7b0751cb56fd721640c9d70592a9f83a771d8" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-x64.dll", size: 1000448, magic: b"MZ",
        sha: "d23cd00a3fe8eed14f99b91a73187f2d1e900d0ddfb8673780159d14e223d416" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-cpu-zen4.dll", size: 1769472, magic: b"MZ",
        sha: "e72f464e72aa0f2ceb876bbc33efab741e7de67a62c02fb94160cac5653f5eaf" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml-rpc-server.exe", size: 121344, magic: b"",
        sha: "1c074104e9146e2ce79d3bfd946d6c947c07a1c63a6964681269cb4d232cb3da" }, role: Role::Ignore },
    Entry { pin: Pin { name: "ggml-rpc.dll", size: 253952, magic: b"MZ",
        sha: "34ab7d24aaa15eadd571c1568052a1dce35f35bab84b8faece53d17361bdb75c" }, role: Role::Dll },
    Entry { pin: Pin { name: "ggml.dll", size: 78848, magic: b"MZ",
        sha: "7e929a23a5c800668d81862aad853286cf23c828651bf8adfef38567c85fd3d7" }, role: Role::Dll },
    Entry { pin: Pin { name: "libomp.dll", size: 856064, magic: b"MZ",
        sha: "1e4222f195d84e7355109d778e751dfe3c085e42c947f7fe3d7853181329dd40" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-batched-bench-impl.dll", size: 62976, magic: b"MZ",
        sha: "70da2a1f7b4ad6a07039c85d7fa347bd78e7ef3f0949a7fbdad12782d6d17d39" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-batched-bench.exe", size: 10240, magic: b"",
        sha: "f4b54f236ecdf1f804044bea39697b6d3a2cf795109633ae38aeff87c1e6ca8a" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-bench-impl.dll", size: 408576, magic: b"MZ",
        sha: "89d63eff051ffeab7096ce463caa8159d8f0e458648de0ce674744bd03d31786" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-bench.exe", size: 9728, magic: b"",
        sha: "e6c2565b4a9e207f1c61e9250c02e446ef1a77cf8981ad2b75f6e0ecde610ee1" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-cli-impl.dll", size: 3448320, magic: b"MZ",
        sha: "fc92ce7540251a53e5090a2199ed5c93ef5dd07ca31e0b15793a78a5e174678d" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-cli.exe", size: 9728, magic: b"",
        sha: "56a50c65c050fb02f264f119fe9cd4ed6657624136c68ba8da573efa58410d68" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-common.dll", size: 8876032, magic: b"MZ",
        sha: "953a9c36db72f4edc162a728ef9cb9b02da7d85bbb0d1b0eaeb031a552361ebb" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-completion-impl.dll", size: 142848, magic: b"MZ",
        sha: "b10e3ca0050fa1b18ba0d8f5f4710c85af2aa19563c1fa562353d39fd71f54b7" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-completion.exe", size: 10240, magic: b"",
        sha: "3bea3a2ed9a75a57daeb5148886d4811fe62d45f4d12d851750e0a0fcfcc995d" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-connect.exe", size: 11804160, magic: b"",
        sha: "b3d08d4e2fdc4e27722903bf7716c47b2caad6fa9790d211f172acaf0055a82b" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-fit-params-impl.dll", size: 48640, magic: b"MZ",
        sha: "c42479e8a453682fb8e7c9fc66af8227d5a44d7bcf0cdc92249cb48f9b86f32a" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-fit-params.exe", size: 10240, magic: b"",
        sha: "e8965bcf3c3727f966df9204f637fa44e2a7e02acf4cd05370a9ce4d6f72f37d" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-gemma3-cli.exe", size: 27648, magic: b"",
        sha: "ff0aeee767796fa76a8446189124bc3be4d597946a558fe0c9d52fd9c060b25f" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-gguf-split.exe", size: 61952, magic: b"",
        sha: "326739396d5b5e36e9b034493c802aea179696b7893de4b4346fc1f260fd6ee5" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-imatrix.exe", size: 257024, magic: b"",
        sha: "f4001bfb149fee8226cd62a36c59f0845b6f5cbbb55e7e6e68a3df34a228b58e" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-llava-cli.exe", size: 27648, magic: b"",
        sha: "ff0aeee767796fa76a8446189124bc3be4d597946a558fe0c9d52fd9c060b25f" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-minicpmv-cli.exe", size: 27648, magic: b"",
        sha: "ff0aeee767796fa76a8446189124bc3be4d597946a558fe0c9d52fd9c060b25f" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-mtmd-cli.exe", size: 99840, magic: b"",
        sha: "9b932455e88babf823062a760b0dea209598b59b53b7166b93a11653812734ae" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-mtmd-debug.exe", size: 57856, magic: b"",
        sha: "adb6e961393e04a9d353d545297e896b5cd1da0a314c7e11b59f97d850d5c8c1" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-perplexity-impl.dll", size: 199168, magic: b"MZ",
        sha: "034afa3d80df7b5fab85223e415fdf5fa140f9023a345b2b2f9284ae14b48bf0" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-perplexity.exe", size: 10240, magic: b"",
        sha: "4ba182acedd8748c0d7d1fdcde44622a973a134d787b8494ee67c1435e40b12b" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-quantize-impl.dll", size: 167424, magic: b"MZ",
        sha: "b40c970c0f5b92f8505eb836323b24a56586097d41326ad547d8a6e780b79827" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-quantize.exe", size: 10240, magic: b"",
        sha: "0b70b898e1ec6da9f2b86de6c90826d5979e788d2d696f43e07954abd664b2bc" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-qwen2vl-cli.exe", size: 27648, magic: b"",
        sha: "ff0aeee767796fa76a8446189124bc3be4d597946a558fe0c9d52fd9c060b25f" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-results.exe", size: 48128, magic: b"",
        sha: "774c04a429d903f4c0187f682584415ff4f60be0e8e28363029b44ae7a1ec116" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-server-impl.dll", size: 10365440, magic: b"MZ",
        sha: "31923b72b5b436294df62dc2804ece4bbffc30228166bc0cad6b9e3f63b6703c" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama-server.exe", size: 10240, magic: b"MZ",
        sha: "489ac235aecb3e3778bc2d42dec27d9eb06079cffbd9471a3d20dc97dd68fae2" }, role: Role::Server },
    Entry { pin: Pin { name: "llama-tokenize.exe", size: 60416, magic: b"",
        sha: "4d8e648e98dd17b6db74534026830a3a522d98902e6952e6e9bd7c98cc3a1fa6" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama-tts.exe", size: 49664, magic: b"",
        sha: "b133bcccfa2de50ba095c43466693e37e3eec93d69a2e3f788d2e7cd76ffa3ce" }, role: Role::Ignore },
    Entry { pin: Pin { name: "llama.dll", size: 4456960, magic: b"MZ",
        sha: "626c7a7d36af55e49eafafa7027006d3acce3514330be559d9c49376d7251d8e" }, role: Role::Dll },
    Entry { pin: Pin { name: "llama.exe", size: 3477504, magic: b"",
        sha: "4c00d05b7775785bdebc93e7fb2a399f06cd1200d65225d3cf5f9ca647cd473d" }, role: Role::Ignore },
    Entry { pin: Pin { name: "mtmd.dll", size: 3492352, magic: b"MZ",
        sha: "987ae9aba8773228d4c0043a60f0ffff833693fc9e2c0fd6268f4f2058119ca2" }, role: Role::Dll },
];
#[derive(Clone, Copy, PartialEq, Eq)]
enum Inventory { Synthetic, Official }
impl Inventory {
    fn entries(self) -> &'static [Entry] {
        match self { Self::Synthetic => &SYNTHETIC_ENTRIES, Self::Official => &OFFICIAL_ENTRIES }
    }
}

fn folder_names(path: &Path, inventory: Inventory) -> Result<BTreeSet<String>> {
    // Bound full flat namespace, no recursion or path supplied by a member.
    let mut names = BTreeSet::new();
    for item in fs::read_dir(path).map_err(|_| "Runtime fixture directory unavailable")? {
        require(names.len() < inventory.entries().len(), "Runtime fixture namespace exceeds bound")?;
        let item = item.map_err(|_| "Runtime fixture entry unavailable")?;
        let name = item.file_name().into_string().map_err(|_| "Runtime fixture entry invalid")?;
        require(safe_part(&name) && names.insert(name), "Runtime fixture entry invalid")?;
    }
    Ok(names)
}
fn pin_matches(actual: Pin, expected: Pin) -> bool {
    actual.name == expected.name && actual.size == expected.size &&
        actual.sha == expected.sha && actual.magic == expected.magic
}
fn expected_names(inventory: Inventory, all: bool) -> BTreeSet<String> {
    inventory.entries().iter().filter(|entry| all || entry.role != Role::Ignore)
        .map(|entry| entry.pin.name.to_owned()).collect()
}
fn check_pe(input: &HeldInput, role: Role) -> Result<()> {
    if !matches!(role, Role::Server | Role::Dll) { return Ok(()); }
    // Header-only sanity check on already exact-pinned held synthetic bytes;
    // no loader, executable test or native runtime capability.
    let mut reader = input.file.try_clone().map_err(|_| "Runtime fixture handle clone failed")?;
    reader.seek(SeekFrom::Start(0)).map_err(|_| "Runtime fixture PE seek failed")?;
    let mut prefix = vec![0u8; input.pin.size.min(1024 * 1024) as usize];
    require(prefix.len() >= 64, "Runtime fixture PE header unavailable")?;
    reader.read_exact(&mut prefix).map_err(|_| "Runtime fixture PE header unavailable")?;
    require(&prefix[..2] == b"MZ", "Runtime fixture PE magic invalid")?;
    let offset = u32::from_le_bytes(prefix[60..64].try_into().map_err(|_| "Runtime fixture PE offset invalid")?) as usize;
    require(prefix.len() >= 26 && (64..=prefix.len()-26).contains(&offset), "Runtime fixture PE offset invalid")?;
    require(&prefix[offset..offset+4] == b"PE\0\0", "Runtime fixture PE signature invalid")?;
    let word = |start: usize| u16::from_le_bytes([prefix[start], prefix[start+1]]);
    let optional = word(offset+20) as usize;
    let characteristics = word(offset+22);
    require(word(offset+4) == 0x8664 && word(offset+6) > 0 &&
        optional >= 2 && offset+24+optional <= prefix.len() &&
        word(offset+24) == 0x020b && characteristics & 2 != 0 &&
        (characteristics & 0x2000 != 0) == (role == Role::Dll),
        "Runtime fixture PE kind invalid")
}

struct AdmittedFolder {
    inventory: Inventory,
    root: Vec<HeldDir>,
    files: Vec<HeldInput>,
}
impl AdmittedFolder {
    fn path(&self) -> Result<&Path> {
        self.root.last().map(|dir| dir.path.as_path()).ok_or("Runtime fixture root unavailable")
    }
    fn admit(path: &Path, inventory: Inventory, deadline: Instant, mut checkpoint: impl FnMut() -> Result<()>) -> Result<Self> {
        checkpoint()?;
        require(Instant::now() < deadline, "Runtime fixture deadline exceeded")?;
        let root = hold_parent(path)?;
        let selected = root.last().ok_or("Runtime fixture root unavailable")?;
        require(folder_names(&selected.path, inventory)? == expected_names(inventory, true), "Runtime fixture namespace differs")?;
        let mut files: Vec<HeldInput> = Vec::with_capacity(inventory.entries().len());
        for entry in inventory.entries() {
            checkpoint()?;
            require(Instant::now() < deadline, "Runtime fixture deadline exceeded")?;
            require(folder_names(&selected.path, inventory)? == expected_names(inventory, true), "Runtime fixture namespace differs")?;
            let file = HeldInput::admit_checked(&selected.path.join(entry.pin.name), entry.pin, deadline, &mut checkpoint)?;
            require(file.ancestors.last().is_some_and(|dir| dir.id == selected.id) &&
                files.iter().all(|prior| prior.id != file.id), "Runtime fixture file identity differs")?;
            check_pe(&file, entry.role)?;
            files.push(file);
        }
        let source = Self { inventory, root, files };
        source.verify()?;
        checkpoint()?;
        require(Instant::now() < deadline, "Runtime fixture deadline exceeded")?;
        Ok(source)
    }
    fn verify(&self) -> Result<()> {
        require(self.files.len() == self.inventory.entries().len(), "Runtime fixture file count differs")?;
        for dir in &self.root { dir.verify()?; }
        let path = self.path()?;
        let root = self.root.last().ok_or("Runtime fixture root unavailable")?;
        require(folder_names(path, self.inventory)? == expected_names(self.inventory, true), "Runtime fixture namespace differs")?;
        for (index, (file, entry)) in self.files.iter().zip(self.inventory.entries()).enumerate() {
            file.verify()?;
            require(pin_matches(file.pin, entry.pin) && file.path == path.join(entry.pin.name) &&
                file.ancestors.last().is_some_and(|dir| dir.id == root.id) &&
                self.files[..index].iter().all(|prior| prior.id != file.id),
                "Runtime fixture file identity differs")?;
        }
        Ok(())
    }
}

struct FolderStage {
    inventory: Inventory,
    parent: Vec<HeldDir>,
    root: HeldDir,
    child: HeldDir,
    acl: OwnerAcl,
    created: Vec<Option<FileIdentity>>,
    attempted: bool,
}
impl FolderStage {
    fn create(parent_path: &Path, inventory: Inventory) -> Result<Self> {
        let parent = hold_parent(parent_path)?;
        let acl = OwnerAcl::new()?;
        let root = create_private_dir(&parent_path.join(format!("silentexec-folder-{}", nonce()?)), &acl)?;
        let child = create_private_dir(&root.path.join(format!("fixture-{}", nonce()?)), &acl)?;
        let stage = Self { inventory, parent, root, child, acl, created: vec![None; inventory.entries().len()], attempted: false };
        stage.verify_root()?;
        require(folder_names(&stage.child.path, inventory)?.is_empty(), "Runtime fixture stage not empty")?;
        Ok(stage)
    }
    fn verify_root(&self) -> Result<()> {
        for dir in &self.parent { dir.verify()?; }
        self.root.verify()?;
        self.child.verify()?;
        self.acl.verify(&self.root.file, true)?;
        self.acl.verify(&self.child.file, true)?;
        require(self.parent.last().is_some_and(|dir| self.root.path.parent() == Some(dir.path.as_path())) &&
            self.child.path.parent() == Some(self.root.path.as_path()) &&
            self.root.id.volume == self.parent[0].id.volume && self.child.id.volume == self.root.id.volume,
            "Runtime fixture stage ownership differs")?;
        // The existing archive stage uses a small bound; one child only.
        let name = self.child.path.file_name().and_then(OsStr::to_str).ok_or("Runtime fixture child name invalid")?;
        require(directory_names(&self.root.path)? == BTreeSet::from([name.to_owned()]),
            "Runtime fixture stage root namespace differs")
    }
    fn tracked_names(&self) -> BTreeSet<String> {
        self.inventory.entries().iter().zip(self.created.iter()).filter_map(|(entry, id)| id.map(|_| entry.pin.name.to_owned())).collect()
    }
    fn stage<'a>(&'a mut self, source: &AdmittedFolder, deadline: Instant,
        mut stop: impl FnMut(u64) -> bool) -> Result<StagedFolder<'a>> {
        require(!self.attempted, "Runtime fixture stage already attempted")?;
        self.attempted = true;
        require(source.inventory == self.inventory, "Runtime fixture inventory differs")?;
        fence(deadline, 0, &mut stop)?;
        source.verify()?;
        self.verify_root()?;
        require(folder_names(&self.child.path, self.inventory)?.is_empty(), "Runtime fixture stage not empty")?;
        let mut copied = 0u64;
        let mut files: Vec<(usize, HeldInput)> = Vec::new();
        for (index, entry) in self.inventory.entries().iter().enumerate() {
            if entry.role == Role::Ignore { continue; }
            fence(deadline, copied, &mut stop)?;
            source.verify()?;
            self.verify_root()?;
            require(folder_names(&self.child.path, self.inventory)? == self.tracked_names(), "Runtime fixture stage namespace differs")?;
            let file = copy_input(&source.files[index], &self.child.path, &self.acl,
                &mut self.created[index], &mut copied, deadline, &mut stop)?;
            require(source.files.iter().all(|original| file.id != original.id) &&
                files.iter().all(|(_, prior)| file.id != prior.id), "Runtime fixture stage identity aliases source")?;
            check_pe(&file, entry.role)?;
            files.push((index, file));
        }
        source.verify()?;
        let stage = StagedFolder { owner: self, files };
        stage.verify()?;
        fence(deadline, copied, &mut stop)?;
        Ok(stage)
    }
    // The borrowed proof owns retained file handles, but borrows this stage.
    // Move just those handles out after verification; no self-reference and
    // no directory copy or reopening gap is needed to create an owned lease.
    fn stage_files(&mut self, source: &AdmittedFolder, deadline: Instant,
        stop: &mut impl FnMut(u64) -> bool) -> Result<Vec<(usize, HeldInput)>> {
        let proof = self.stage(source, deadline, stop)?;
        Ok(proof.files)
    }

    fn stage_owned(mut self, source: &AdmittedFolder, deadline: Instant,
        mut stop: impl FnMut(u64) -> bool)
        -> std::result::Result<OwnedFolderLease, (Self, &'static str)> {
        // A failed preparation gives the caller the exact pre-launch owner
        // back. Known files can be inspected/cleaned explicitly; foreign or
        // untracked entries stay untouched. There is no process capability.
        let preparation = (|| {
            require(!self.attempted, "Runtime fixture stage already attempted")?;
            require(source.inventory == self.inventory, "Runtime fixture inventory differs")?;
            fence(deadline, 0, &mut stop)?;
            self.verify_root()?;
            source.verify()?;
            require(folder_names(&self.child.path, self.inventory)?.is_empty(), "Runtime fixture stage not empty")?;
            check_folder_capacity(&self.child, self.inventory)?;
            fence(deadline, 0, &mut stop)?;
            self.stage_files(source, deadline, &mut stop)
        })();
        let files = match preparation {
            Ok(files) => files,
            Err(error) => return Err((self, error)),
        };
        self.finish_owned(files, deadline, &mut stop)
    }

    fn finish_owned(self, files: Vec<(usize, HeldInput)>, deadline: Instant,
        stop: &mut impl FnMut(u64) -> bool)
        -> std::result::Result<OwnedFolderLease, (Self, &'static str)> {
        let lease = OwnedFolderLease { owner: self, files };
        // Revalidate the moved ownership proof, with the same absolute
        // deadline and total selected byte count. If this fails, transfer
        // the exact owner back without deleting any path.
        let copied = selected_bytes(lease.owner.inventory);
        let confirmed = copied.and_then(|bytes| {
            lease.verify()?;
            fence(deadline, bytes, stop)
        });
        if let Err(error) = confirmed {
            let OwnedFolderLease { owner, files } = lease;
            drop(files);
            return Err((owner, error));
        }
        Ok(lease)
    }

    // Test-only cleanup: verify all exact identities, ACL and namespace
    // before deleting anything. No recursion, no automatic Drop deletion,
    // no unknown objects. Current-user/admin adversarial races not claimed.
    fn cleanup_entries_verified(&self) -> Result<()> {
        self.verify_root()?;
        require(self.created.len() == self.inventory.entries().len(), "Runtime fixture tracked count differs")?;
        require(folder_names(&self.child.path, self.inventory)? == self.tracked_names(), "Runtime fixture cleanup namespace differs")?;
        for (entry, id) in self.inventory.entries().iter().zip(self.created.iter()) {
            if let Some(id) = id {
                let file = open_held(&self.child.path.join(entry.pin.name), false)?;
                require(file_identity(&file)? == *id, "Runtime fixture cleanup identity differs")?;
                self.acl.verify(&file, false)?;
            }
        }
        Ok(())
    }
    fn cleanup_owned(mut self) -> Result<()> {
        self.cleanup_entries_verified()?;
        for (index, entry) in self.inventory.entries().iter().enumerate() {
            if let Some(id) = self.created[index] {
                self.cleanup_entries_verified()?;
                let path = self.child.path.join(entry.pin.name);
                let file = open_held(&path, false)?;
                require(file_identity(&file)? == id, "Runtime fixture cleanup identity differs")?;
                self.acl.verify(&file, false)?;
                drop(file);
                fs::remove_file(&path).map_err(|_| "Runtime fixture cleanup file failed")?;
                self.created[index] = None;
            }
        }
        self.cleanup_entries_verified()?;
        let Self { parent, root, child, acl, .. } = self;
        let child_path = child.path.clone();
        let root_path = root.path.clone();
        child.verify()?;
        acl.verify(&child.file, true)?;
        drop(child);
        fs::remove_dir(&child_path).map_err(|_| "Runtime fixture cleanup child failed")?;
        root.verify()?;
        acl.verify(&root.file, true)?;
        require(directory_names(&root_path)?.is_empty(), "Runtime fixture cleanup root not empty")?;
        drop(root);
        fs::remove_dir(&root_path).map_err(|_| "Runtime fixture cleanup root failed")?;
        drop(parent);
        require(matches!(fs::symlink_metadata(&root_path), Err(ref error) if error.kind() == std::io::ErrorKind::NotFound),
            "Runtime fixture cleanup root still present")
    }
}

struct StagedFolder<'a> {
    owner: &'a FolderStage,
    files: Vec<(usize, HeldInput)>,
}
impl StagedFolder<'_> {
    fn verify(&self) -> Result<()> {
        verify_staged_folder(self.owner, &self.files)
    }
}

// Nonclone owned pre-launch lease. No renderer, model process, Job, or
// executor accessor exists in this slice. Explicit cleanup is valid only
// before launch; future process ownership must consume it into a different
// lifecycle state that does not expose this pre-launch cleanup method.
struct OwnedFolderLease {
    owner: FolderStage,
    files: Vec<(usize, HeldInput)>,
}
impl OwnedFolderLease {
    fn verify(&self) -> Result<()> {
        verify_staged_folder(&self.owner, &self.files)
    }
    fn cleanup_before_launch(self) -> Result<()> {
        self.verify()?;
        let Self { owner, files } = self;
        drop(files);
        owner.cleanup_owned()
    }
}
fn verify_staged_folder(owner: &FolderStage, files: &[(usize, HeldInput)]) -> Result<()> {
    owner.verify_root()?;
    require(folder_names(&owner.child.path, owner.inventory)? == expected_names(owner.inventory, false) &&
        owner.tracked_names() == expected_names(owner.inventory, false) &&
        files.len() == owner.inventory.entries().iter().filter(|entry| entry.role != Role::Ignore).count(),
        "Runtime fixture stage namespace differs")?;
    let expected = owner.inventory.entries().iter().enumerate().filter(|(_, entry)| entry.role != Role::Ignore).map(|(i, _)| i);
    for ((index, file), expected_index) in files.iter().zip(expected) {
        require(*index == expected_index, "Runtime fixture stage index differs")?;
        file.verify()?;
        require(pin_matches(file.pin, owner.inventory.entries()[*index].pin) && owner.created[*index] == Some(file.id) &&
            file.path == owner.child.path.join(owner.inventory.entries()[*index].pin.name) &&
            file.ancestors.last().is_some_and(|dir| dir.id == owner.child.id),
            "Runtime fixture stage identity differs")?;
        owner.acl.verify(&file.file, false)?;
        check_pe(file, owner.inventory.entries()[*index].role)?;
    }
    Ok(())
}

const FOLDER_STAGE_RESERVE_BYTES: u64 = 16 * 1024 * 1024;
#[link(name = "kernel32")]
extern "system" {
    fn GetDiskFreeSpaceExW(path: *const u16, caller_available: *mut u64,
        total: *mut u64, total_free: *mut u64) -> i32;
}
fn selected_bytes(inventory: Inventory) -> Result<u64> {
    inventory.entries().iter().filter(|entry| entry.role != Role::Ignore)
        .try_fold(0u64, |total, entry| total.checked_add(entry.pin.size))
        .ok_or("Runtime fixture capacity count overflow")
}
fn require_folder_capacity(available: u64, bytes: u64) -> Result<()> {
    let required = bytes.checked_add(FOLDER_STAGE_RESERVE_BYTES)
        .ok_or("Runtime fixture capacity count overflow")?;
    require(available >= required, "Runtime fixture stage capacity insufficient")
}
fn check_folder_capacity(child: &HeldDir, inventory: Inventory) -> Result<()> {
    // Query caller-available quota, not total volume free space. Existing
    // retained canonical directory must match before and after query. This
    // is a preflight, not reserved space or an I/O interruption guarantee.
    child.verify()?;
    let encoded = wide(child.path.as_os_str())?;
    let mut available = 0u64;
    require(unsafe { GetDiskFreeSpaceExW(encoded.as_ptr(), &mut available, null_mut(), null_mut()) } != 0,
        "Runtime fixture stage capacity unavailable")?;
    child.verify()?;
    require_folder_capacity(available, selected_bytes(inventory)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixture_parent() -> PathBuf {
        let canonical = std::env::temp_dir().canonicalize().unwrap();
        PathBuf::from(canonical.to_str().unwrap().strip_prefix(r"\\?\").unwrap())
    }
    fn deadline() -> Instant { Instant::now() + Duration::from_secs(30) }
    fn bytes(index: usize) -> &'static [u8] {
        match index { 0 => &SERVER_BYTES, 1 => &DLL_BYTES, 2 => NOTICE_BYTES, 3 => IGNORE_BYTES, _ => unreachable!() }
    }
    fn source_fixture() -> FolderStage {
        let mut source = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        for (index, entry) in SYNTHETIC_ENTRIES.iter().enumerate() {
            let mut file = create_private_file(&source.child.path.join(entry.pin.name), &source.acl).unwrap();
            source.created[index] = Some(file_identity(&file).unwrap());
            source.acl.verify(&file, false).unwrap();
            file.write_all(bytes(index)).unwrap();
            file.sync_all().unwrap();
        }
        source
    }
    fn admit(source: &FolderStage) -> Result<AdmittedFolder> {
        AdmittedFolder::admit(&source.child.path, Inventory::Synthetic, deadline(), || Ok(()))
    }
    fn known_extra(owner: &FolderStage, path: &Path) -> FileIdentity {
        let mut file = create_private_file(path, &owner.acl).unwrap();
        file.write_all(b"owned extra").unwrap();
        file.sync_all().unwrap();
        file_identity(&file).unwrap()
    }
    fn remove_extra(owner: &FolderStage, path: &Path, identity: FileIdentity) {
        let file = open_held(path, false).unwrap();
        assert!(file_identity(&file).unwrap() == identity);
        owner.acl.verify(&file, false).unwrap();
        drop(file);
        fs::remove_file(path).unwrap();
    }

    #[test]
    fn manual_folder_exact_admission_and_private_stage() {
        let source = source_fixture();
        let input = admit(&source).unwrap();
        assert_eq!(input.files.len(), 4);
        assert_eq!(check_pe(&input.files[0], Role::Dll).err(), Some("Runtime fixture PE kind invalid"));
        assert!(check_pe(&input.files[3], Role::Server).is_err());
        let mut stage = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        let proof = stage.stage(&input, deadline(), |_| false).unwrap();
        proof.verify().unwrap();
        assert_eq!(proof.files.len(), 3);
        assert!(!proof.owner.child.path.join(SYNTHETIC_ENTRIES[3].pin.name).exists());
        for (index, file) in &proof.files {
            assert_eq!(fs::read(&file.path).unwrap(), bytes(*index));
            assert_eq!(hash_file_checked(&file.file, file.pin.size, deadline(), &mut || Ok(())).unwrap(), file.pin.sha);
            assert!(input.files.iter().all(|original| original.id != file.id));
            assert_eq!(create_private_file(&file.path, &proof.owner.acl).err(), Some("Native stage exclusive file create failed"));
        }
        for (index, original) in input.files.iter().enumerate() {
            assert_eq!(fs::read(&original.path).unwrap(), bytes(index));
            assert_eq!(hash_file_checked(&original.file, original.pin.size, deadline(), &mut || Ok(())).unwrap(), original.pin.sha);
        }
        eprintln!("NATIVE_MANUAL_FOLDER_EXACT_PRIVATE_STAGE_VERIFIED");
        drop(proof);
        assert_eq!(stage.stage(&input, deadline(), |_| false).err(), Some("Runtime fixture stage already attempted"));
        stage.cleanup_owned().unwrap();
        drop(input);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn manual_folder_rejects_missing_extra_alias_digest_and_hardlink() {
        let source = source_fixture();
        let target = source.child.path.join(SYNTHETIC_ENTRIES[3].pin.name);
        let parked = source.root.path.join("owned-parked-fixture");
        fs::rename(&target, &parked).unwrap();
        assert!(admit(&source).is_err());
        fs::rename(&parked, &target).unwrap();
        let extra = source.child.path.join("unexpected-fixture");
        let extra_id = known_extra(&source, &extra);
        assert!(admit(&source).is_err());
        assert!(source.cleanup_entries_verified().is_err());
        remove_extra(&source, &extra, extra_id);
        // Case-only rename through a uniquely owned intermediate path:
        // exact namespace admission must reject even on casefolding NTFS.
        fs::rename(&target, &parked).unwrap();
        let uppercase = source.child.path.join("IGNORED-FIXTURE.EXE");
        fs::rename(&parked, &uppercase).unwrap();
        assert!(admit(&source).is_err());
        fs::rename(&uppercase, &parked).unwrap();
        fs::rename(&parked, &target).unwrap();
        fs::hard_link(&target, &parked).unwrap();
        assert_eq!(admit(&source).err(), Some("Native selected file is aliased or pending deletion"));
        fs::remove_file(&parked).unwrap();
        // Same-length corruption with correct magic on our own fixture:
        // require actual digest mismatch, not a filename or size rejection.
        let mut altered = IGNORE_BYTES.to_vec();
        let last_content = altered.len()-2;
        altered[last_content] ^= 1;
        let mut file = OpenOptions::new().write(true).truncate(true).open(&target).unwrap();
        assert!(file_identity(&file).unwrap() == source.created[3].unwrap());
        file.write_all(&altered).unwrap();
        file.sync_all().unwrap();
        drop(file);
        assert_eq!(admit(&source).err(), Some("Native selected digest mismatch"));
        let mut file = OpenOptions::new().write(true).truncate(true).open(&target).unwrap();
        assert!(file_identity(&file).unwrap() == source.created[3].unwrap());
        file.write_all(IGNORE_BYTES).unwrap();
        file.sync_all().unwrap();
        drop(file);
        let admitted = admit(&source).unwrap();
        assert!(admitted.files[3].id == source.created[3].unwrap());
        drop(admitted);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn manual_folder_rejects_actual_reparse_when_available() {
        let source = source_fixture();
        let target = source.child.path.join(SYNTHETIC_ENTRIES[3].pin.name);
        let parked = source.root.path.join("owned-parked-fixture");
        fs::rename(&target, &parked).unwrap();
        match std::os::windows::fs::symlink_file(&parked, &target) {
            Ok(()) => {
                assert!(fs::symlink_metadata(&target).unwrap().file_type().is_symlink());
                assert_eq!(admit(&source).err(), Some("Native selected path is reparse/nonregular"));
                fs::remove_file(&target).unwrap();
                eprintln!("NATIVE_MANUAL_FOLDER_REPARSE_REJECTED");
            }
            Err(error) if error.raw_os_error() == Some(1314) => {
                assert!(matches!(fs::symlink_metadata(&target), Err(ref e) if e.kind() == std::io::ErrorKind::NotFound));
                eprintln!("NATIVE_MANUAL_FOLDER_REPARSE_SKIPPED_PRIVILEGE_1314");
            }
            Err(error) => panic!("Unexpected synthetic symlink error: {:?}", error.kind()),
        }
        fs::rename(&parked, &target).unwrap();
        let admitted = admit(&source).unwrap();
        drop(admitted);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn manual_folder_stop_deadline_collision_and_unknown_cleanup() {
        let source = source_fixture();
        assert_eq!(AdmittedFolder::admit(&source.child.path, Inventory::Synthetic, Instant::now(), || Ok(())).err(),
            Some("Runtime fixture deadline exceeded"));
        let mut checks = 0u32;
        assert_eq!(AdmittedFolder::admit(&source.child.path, Inventory::Synthetic, deadline(), || {
            checks += 1;
            if checks == 2 { Err("Runtime fixture admission cancelled") } else { Ok(()) }
        }).err(), Some("Runtime fixture admission cancelled"));
        assert_eq!(checks, 2);
        let input = admit(&source).unwrap();
        // Exact hash checkpoint count: entry, before read, after real read.
        let mut calls = 0u32;
        assert_eq!(hash_file_checked(&input.files[0].file, input.files[0].pin.size, deadline(), &mut || {
            calls += 1;
            if calls == 3 { Err("Runtime fixture hash cancelled") } else { Ok(()) }
        }).err(), Some("Runtime fixture hash cancelled"));
        assert_eq!(calls, 3);
        let mut stopped = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        assert_eq!(stopped.stage(&input, deadline(), |copied| copied > 0).err(), Some("Native stage cancelled"));
        assert!(stopped.created[0].is_some() && stopped.created[1..].iter().all(Option::is_none));
        assert_eq!(folder_names(&stopped.child.path, Inventory::Synthetic).unwrap(), BTreeSet::from([SYNTHETIC_ENTRIES[0].pin.name.to_owned()]));
        stopped.cleanup_owned().unwrap();
        let mut expired = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        assert_eq!(expired.stage(&input, Instant::now(), |_| false).err(), Some("Native stage deadline exceeded"));
        assert!(expired.created.iter().all(Option::is_none));
        expired.cleanup_owned().unwrap();
        let mut collision = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        let unknown = collision.child.path.join(SYNTHETIC_ENTRIES[0].pin.name);
        let id = known_extra(&collision, &unknown);
        assert_eq!(collision.stage(&input, deadline(), |_| false).err(), Some("Runtime fixture stage not empty"));
        assert!(collision.created.iter().all(Option::is_none));
        assert!(collision.cleanup_entries_verified().is_err());
        assert_eq!(fs::read(&unknown).unwrap(), b"owned extra");
        remove_extra(&collision, &unknown, id);
        collision.cleanup_owned().unwrap();
        input.verify().unwrap();
        drop(input);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn owned_folder_lease_retains_exact_stage_after_source_release() {
        let source = source_fixture();
        let input = admit(&source).unwrap();
        let source_ids: Vec<_> = input.files.iter().map(|file| file.id).collect();
        let source_path = source.child.path.clone();
        let stage = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        let stage_path = stage.child.path.clone();
        let lease = stage.stage_owned(&input, deadline(), |_| false)
            .unwrap_or_else(|(_, error)| panic!("Owned folder preparation failed: {error}"));
        assert_eq!(lease.files.len(), 3);
        assert_eq!(selected_bytes(Inventory::Synthetic).unwrap(), 223);
        assert_eq!(selected_bytes(Inventory::Official).unwrap(), 55_742_749);
        // The stage retains its own independent identity/ACL and read-only
        // handles after the source admission capability has been released.
        drop(input);
        lease.verify().unwrap();
        for (index, staged) in &lease.files {
            assert_eq!(fs::read(&staged.path).unwrap(), bytes(*index));
            assert!(!source_ids.contains(&staged.id));
            assert!(OpenOptions::new().write(true).open(&staged.path).is_err());
            assert!(fs::remove_file(&staged.path).is_err());
            assert!(fs::rename(&staged.path, stage_path.join("unwanted-rename")).is_err());
            assert_eq!(hash_file_checked(&staged.file, staged.pin.size, deadline(), &mut || Ok(())).unwrap(), staged.pin.sha);
        }
        assert!(fs::rename(&stage_path, lease.owner.root.path.join("unwanted-child-rename")).is_err());
        assert!(!stage_path.join(SYNTHETIC_ENTRIES[3].pin.name).exists());
        lease.verify().unwrap();
        let staged_root = lease.owner.root.path.clone();
        lease.cleanup_before_launch().unwrap();
        assert!(!staged_root.exists());
        for (index, entry) in SYNTHETIC_ENTRIES.iter().enumerate() {
            assert_eq!(fs::read(source_path.join(entry.pin.name)).unwrap(), bytes(index));
        }
        let admitted = admit(&source).unwrap();
        assert!(admitted.files.iter().zip(&source_ids).all(|(file, id)| file.id == *id));
        drop(admitted);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn owned_folder_lease_returns_exact_owner_on_failure() {
        let source = source_fixture();
        let input = admit(&source).unwrap();
        let stage = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        let id = stage.root.id;
        let (stage, error) = stage.stage_owned(&input, deadline(), |copied| copied > 0).err().unwrap();
        assert_eq!(error, "Native stage cancelled");
        assert!(stage.root.id == id && stage.attempted && stage.created[0].is_some());
        assert!(stage.created[1..].iter().all(Option::is_none));
        assert_eq!(folder_names(&stage.child.path, Inventory::Synthetic).unwrap(),
            BTreeSet::from([SYNTHETIC_ENTRIES[0].pin.name.to_owned()]));
        let (stage, error) = stage.stage_owned(&input, deadline(), |_| false).err().unwrap();
        assert_eq!(error, "Runtime fixture stage already attempted");
        assert!(stage.root.id == id);
        stage.cleanup_owned().unwrap();

        // Force cancellation specifically at the final moved-proof fence.
        // No timing or repeated callback count assumption.
        let mut stage = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        let id = stage.root.id;
        let files = stage.stage_files(&input, deadline(), &mut |_| false).unwrap();
        let (stage, error) = stage.finish_owned(files, deadline(), &mut |_| true).err().unwrap();
        assert_eq!(error, "Native stage cancelled");
        assert!(stage.root.id == id && stage.attempted);
        assert_eq!(stage.created.iter().filter(|id| id.is_some()).count(), 3);
        stage.cleanup_owned().unwrap();

        let stage = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        let id = stage.root.id;
        let (stage, error) = stage.stage_owned(&input, Instant::now(), |_| false).err().unwrap();
        assert_eq!(error, "Native stage deadline exceeded");
        assert!(stage.root.id == id && stage.created.iter().all(Option::is_none));
        stage.cleanup_owned().unwrap();

        let stage = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        let id = stage.root.id;
        let unknown = stage.child.path.join(SYNTHETIC_ENTRIES[0].pin.name);
        let unknown_id = known_extra(&stage, &unknown);
        let (stage, error) = stage.stage_owned(&input, deadline(), |_| false).err().unwrap();
        assert_eq!(error, "Runtime fixture stage not empty");
        assert!(stage.root.id == id && stage.created.iter().all(Option::is_none));
        assert!(stage.cleanup_entries_verified().is_err());
        assert_eq!(fs::read(&unknown).unwrap(), b"owned extra");
        remove_extra(&stage, &unknown, unknown_id);
        stage.cleanup_owned().unwrap();
        input.verify().unwrap();
        drop(input);
        source.cleanup_owned().unwrap();
    }

    #[test]
    fn owned_folder_lease_capacity_is_caller_available_and_bounded() {
        let bytes = selected_bytes(Inventory::Synthetic).unwrap();
        assert_eq!(bytes, 223);
        assert_eq!(require_folder_capacity(bytes + FOLDER_STAGE_RESERVE_BYTES - 1, bytes).err(),
            Some("Runtime fixture stage capacity insufficient"));
        require_folder_capacity(bytes + FOLDER_STAGE_RESERVE_BYTES, bytes).unwrap();
        assert_eq!(require_folder_capacity(u64::MAX, u64::MAX).err(),
            Some("Runtime fixture capacity count overflow"));
        let stage = FolderStage::create(&fixture_parent(), Inventory::Synthetic).unwrap();
        check_folder_capacity(&stage.child, Inventory::Synthetic).unwrap();
        stage.cleanup_owned().unwrap();
    }

    #[test]
    #[ignore = "requires exact hosted runtime-only verified extraction fixture"]
    fn official_folder_stage_exact_inventory_no_launch() {
        assert_eq!(std::env::var("GITHUB_ACTIONS").as_deref(), Ok("true"));
        assert_eq!(std::env::var("RUNNER_OS").as_deref(), Ok("Windows"));
        assert_eq!(std::env::var("GITHUB_REPOSITORY").as_deref(), Ok("tahadeab-ai/silent-exec"));
        assert_eq!(std::env::var("GITHUB_REF").as_deref(), Ok("refs/heads/qual/official-folder-9b439d-v2"));
        assert_eq!(std::env::var("GITHUB_EVENT_NAME").as_deref(), Ok("push"));
        assert_eq!(std::env::var("GITHUB_RUN_ATTEMPT").as_deref(), Ok("1"));
        let root_name = std::env::var("SILENTEXEC_OFFICIAL_FOLDER_ROOT").unwrap();
        let nonce = root_name.strip_prefix("silentexec-native-owned-gguf-").unwrap();
        assert!(nonce.len() == 32 && nonce.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)));
        // The only selected source is the exact hosted fixture child of the
        // validated runner temp, never a renderer path or user's filesystem.
        let runner = fixture_parent();
        let canonical_runner = PathBuf::from(std::env::var("RUNNER_TEMP").unwrap()).canonicalize().unwrap();
        assert_eq!(runner, PathBuf::from(canonical_runner.to_str().unwrap().strip_prefix(r"\\?\").unwrap()));
        let extracted = runner.join(root_name).join("extracted");
        let budget = Instant::now() + Duration::from_secs(240);
        let input = AdmittedFolder::admit(&extracted, Inventory::Official, budget, || Ok(())).unwrap();
        assert_eq!(input.files.len(), 52);
        assert_eq!(input.files.iter().map(|file| file.pin.size).sum::<u64>(), 71_961_885);
        eprintln!("NATIVE_OFFICIAL_FOLDER_EXACT_SOURCE_52_VERIFIED");
        let mut stage = FolderStage::create(&runner, Inventory::Official).unwrap();
        let proof = stage.stage(&input, budget, |_| false).unwrap();
        proof.verify().unwrap();
        assert_eq!(proof.files.len(), 31);
        assert_eq!(proof.files.iter().map(|(_, file)| file.pin.size).sum::<u64>(), 55_742_749);
        assert_eq!(proof.files.iter().filter(|(index, _)| OFFICIAL_ENTRIES[*index].role == Role::Server).count(), 1);
        assert_eq!(proof.files.iter().filter(|(index, _)| OFFICIAL_ENTRIES[*index].role == Role::Dll).count(), 29);
        let (_, notice) = proof.files.iter().find(|(index, _)| OFFICIAL_ENTRIES[*index].role == Role::Notice).unwrap();
        assert_eq!(notice.pin.name, "LICENSE-LLVM-OpenMP");
        assert_eq!(notice.pin.size, 19_741);
        assert_eq!(notice.pin.sha, "fdad1758a9e1f9d5a81e18879b3406772115edc92c24bfa36b70c654f325e8e4");
        for (index, file) in &proof.files {
            assert!(input.files.iter().all(|original| original.id != file.id));
            assert_eq!(hash_file_checked(&file.file, file.pin.size, budget, &mut || Ok(())).unwrap(), OFFICIAL_ENTRIES[*index].pin.sha);
        }
        for entry in OFFICIAL_ENTRIES.iter().filter(|entry| entry.role == Role::Ignore) {
            assert!(!proof.owner.child.path.join(entry.pin.name).exists());
        }
        for (index, original) in input.files.iter().enumerate() {
            assert_eq!(hash_file_checked(&original.file, original.pin.size, budget, &mut || Ok(())).unwrap(), OFFICIAL_ENTRIES[index].pin.sha);
        }
        input.verify().unwrap();
        eprintln!("NATIVE_OFFICIAL_FOLDER_PRIVATE_31_NOTICE_VERIFIED");
        drop(proof);
        stage.cleanup_owned().unwrap();
        input.verify().unwrap();
        drop(input);
        // The holder owns and cleans the extracted fixture; this test did
        // not delete or rewrite source files, and never launched a binary.
        eprintln!("NATIVE_OFFICIAL_FOLDER_STAGE_CLEANUP_VERIFIED");
    }

}

#[path = "chat_native_retained_inputs.rs"]
mod retained_inputs;
