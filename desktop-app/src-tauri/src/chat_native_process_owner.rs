//! Test-only Windows x64 synthetic process owner lifecycle qualification.
//! Fixed current test image only. No model, official runtime, IPC, arbitrary
//! executable, path, command, or caller-provided environment.
//! Reuses prior qualified Win32 Job/image/listener gates; cleanup is a
//! retained ownership proof, not a boolean set at process wait.
use std::{
    ffi::{c_void, OsStr, OsString},
    fs::{self, File, OpenOptions},
    mem::{size_of, zeroed},
    net::{IpAddr, Ipv4Addr, Ipv6Addr, TcpListener},
    os::windows::{ffi::{OsStrExt, OsStringExt}, fs::{MetadataExt, OpenOptionsExt}, io::AsRawHandle},
    path::{Path, PathBuf},
    ptr::{null, null_mut},
    thread,
    time::{Duration, Instant},
};

type Handle = *mut c_void;
type Result<T> = std::result::Result<T, &'static str>;
const JOB_FLAGS: u32 = 0x2000 | 0x8 | 0x100 | 0x200 | 0x4;
const JOB_MEMORY: usize = 3 * 1024 * 1024 * 1024;
const JOB_CPU_100NS: i64 = 30 * 10_000_000;
const WAIT_OBJECT_0: u32 = 0;
const WAIT_TIMEOUT: u32 = 258;
const MAX_TABLE: usize = 1_048_576;
const CHILD_TEST: &str = "local_chat::live::native_process_owner::owned_fixture_child";
const CHILD_ENV: &str = "SILENTEXEC_NATIVE_OWNER_FIXTURE_PORT";

#[repr(C)]
struct BasicLimits {
    process_time: i64, job_time: i64, flags: u32, ws_min: usize, ws_max: usize,
    active_limit: u32, affinity: usize, priority: u32, scheduling: u32,
}
#[repr(C)]
struct ExtendedLimits {
    basic: BasicLimits, io: [u64; 6], process_memory: usize, job_memory: usize,
    peak_process: usize, peak_job: usize,
}
#[repr(C)]
struct Accounting {
    total_user: i64, total_kernel: i64, period_user: i64, period_kernel: i64,
    page_faults: u32, total_processes: u32, active_processes: u32, terminated: u32,
}
// JOBOBJECT_BASIC_PROCESS_ID_LIST: variable ULONG_PTR array. Two slots
// detect an unexpected second member; never allocate from untrusted count.
#[repr(C)]
struct ProcessIds { assigned: u32, listed: u32, ids: [usize;2] }
struct JobState { accounting: Accounting, processes: ProcessIds }
impl JobState {
    fn exact_live(&self, pid: u32) -> bool {
        self.accounting.total_processes == 1 && self.accounting.active_processes == 1 &&
            self.accounting.terminated == 0 && self.processes.assigned == 1 &&
            self.processes.listed == 1 && self.processes.ids[0] == pid as usize
    }
    fn pending_suspended(&self, pid: u32) -> bool {
        self.accounting.total_processes == 1 && self.accounting.active_processes <= 1 &&
            self.accounting.terminated == 0 && self.processes.assigned == 1 &&
            self.processes.listed == 1 && self.processes.ids[0] == pid as usize &&
            self.accounting.total_processes >= self.accounting.active_processes &&
            self.accounting.total_processes >= self.processes.assigned
    }
    fn empty(&self, lifetime_total: u32) -> bool {
        self.accounting.total_processes == lifetime_total && self.accounting.active_processes == 0 &&
            self.accounting.terminated == 0 &&
            self.processes.assigned == 0 && self.processes.listed == 0
    }
}
#[repr(C)]
struct StartupInfo {
    cb: u32, reserved: *mut u16, desktop: *mut u16, title: *mut u16,
    x: u32, y: u32, x_size: u32, y_size: u32, x_chars: u32, y_chars: u32,
    fill: u32, flags: u32, show: u16, reserved2_len: u16, reserved2: *mut u8,
    stdin: Handle, stdout: Handle, stderr: Handle,
}
#[repr(C)]
struct StartupInfoEx { base: StartupInfo, attributes: *mut c_void }
#[repr(C)]
struct ProcessInfo { process: Handle, thread: Handle, pid: u32, tid: u32 }
// FILE_ID_INFO: volume serial plus full FILE_ID_128, not path/size identity.
#[repr(C)]
#[derive(Clone, Copy, PartialEq, Eq)]
struct FileIdentity { volume: u64, id: [u8; 16] }
#[link(name = "kernel32")]
extern "system" {
    fn CreateJobObjectW(attributes: *mut c_void, name: *const u16) -> Handle;
    fn SetInformationJobObject(job: Handle, class: i32, data: *const c_void, size: u32) -> i32;
    fn QueryInformationJobObject(job: Handle, class: i32, data: *mut c_void, size: u32, returned: *mut u32) -> i32;
    fn InitializeProcThreadAttributeList(attributes: *mut c_void, count: u32, flags: u32, size: *mut usize) -> i32;
    fn UpdateProcThreadAttribute(attributes: *mut c_void, flags: u32, attribute: usize,
        value: *const c_void, size: usize, previous: *mut c_void, returned: *mut usize) -> i32;
    fn DeleteProcThreadAttributeList(attributes: *mut c_void);
    fn CreateProcessW(image: *const u16, command: *mut u16, process_attributes: *mut c_void,
        thread_attributes: *mut c_void, inherit: i32, flags: u32, environment: *mut c_void,
        cwd: *const u16, startup: *mut StartupInfo, result: *mut ProcessInfo) -> i32;
    fn IsProcessInJob(process: Handle, job: Handle, result: *mut i32) -> i32;
    fn GetProcessId(process: Handle) -> u32;
    fn GetLastError() -> u32;
    fn GetConsoleCP() -> u32;
    fn GetConsoleWindow() -> Handle;
    fn GetFileInformationByHandleEx(file: Handle, class: i32, data: *mut c_void, size: u32) -> i32;
    fn QueryFullProcessImageNameW(process: Handle, flags: u32, file: *mut u16, size: *mut u32) -> i32;
    fn GetSystemWindowsDirectoryW(buffer: *mut u16, size: u32) -> u32;
    fn WaitForSingleObject(handle: Handle, milliseconds: u32) -> u32;
    fn ResumeThread(handle: Handle) -> u32;
    fn TerminateJobObject(job: Handle, exit: u32) -> i32;
    fn CloseHandle(handle: Handle) -> i32;
}
#[link(name = "iphlpapi")]
extern "system" {
    fn GetExtendedTcpTable(table: *mut c_void, length: *mut u32, ordered: i32,
        family: u32, class: i32, reserved: u32) -> u32;
}
fn require(ok: bool, message: &'static str) -> Result<()> { if ok { Ok(()) } else { Err(message) } }
fn wide(s: &OsStr) -> Result<Vec<u16>> {
    let mut v: Vec<u16> = s.encode_wide().collect();
    require(!v.contains(&0), "Invalid fixture wide string")?;
    v.push(0);
    Ok(v)
}
struct OwnedHandle(Handle);
impl OwnedHandle {
    fn new(handle: Handle) -> Result<Self> {
        require(!handle.is_null() && handle as isize != -1, "Invalid native handle")?;
        Ok(Self(handle))
    }
    fn raw(&self) -> Handle { self.0 }
    fn valid(&self) -> bool { !self.0.is_null() && self.0 as isize != -1 }
}
impl Drop for OwnedHandle {
    fn drop(&mut self) { if self.valid() { unsafe { CloseHandle(self.0); } } }
}
struct AttributeList {
    // Opaque Win32 allocation with native pointer alignment and stable address.
    storage: Vec<usize>,
    initialized: bool,
}
impl AttributeList {
    fn pointer(&mut self) -> *mut c_void { self.storage.as_mut_ptr().cast() }
    fn new() -> Result<Self> {
        let mut bytes = 0usize;
        let result = unsafe { InitializeProcThreadAttributeList(null_mut(), 1, 0, &mut bytes) };
        require(result == 0 && (1..=65536).contains(&bytes), "Native job attribute sizing failed")?;
        let mut list = Self { storage: vec![0; bytes.div_ceil(size_of::<usize>())], initialized: false };
        let ptr = list.pointer();
        let mut capacity = list.storage.len() * size_of::<usize>();
        require(unsafe { InitializeProcThreadAttributeList(ptr, 1, 0, &mut capacity) } != 0,
            "Native job attribute initialization failed")?;
        list.initialized = true;
        Ok(list)
    }
}
impl Drop for AttributeList {
    fn drop(&mut self) { if self.initialized { unsafe { DeleteProcThreadAttributeList(self.pointer()); } } }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct Listener { addr: IpAddr, port: u16, pid: u32 }
fn dword(row: &[u8], offset: usize) -> u32 {
    u32::from_le_bytes(row[offset..offset+4].try_into().expect("validated TCP row width"))
}
fn listeners() -> Result<Vec<Listener>> {
    let mut result = Vec::new();
    // TCP_TABLE_OWNER_PID_LISTENER (3), AF_INET (2), AF_INET6 (23).
    for (family, width) in [(2u32, 24usize), (23u32, 56usize)] {
        let mut bytes = 0u32;
        let status = unsafe { GetExtendedTcpTable(null_mut(), &mut bytes, 0, family, 3, 0) };
        require(status == 122 && (4..=MAX_TABLE).contains(&(bytes as usize)), "Native listener table sizing failed")?;
        let mut done = false;
        for _ in 0..3 {
            let capacity = bytes as usize;
            let mut aligned = vec![0u32; capacity.div_ceil(4)];
            let status = unsafe { GetExtendedTcpTable(aligned.as_mut_ptr().cast(), &mut bytes, 0, family, 3, 0) };
            if status == 122 {
                require((4..=MAX_TABLE).contains(&(bytes as usize)), "Native listener table growth exceeded bound")?;
                continue;
            }
            require(status == 0 && bytes as usize <= aligned.len()*4 && bytes >= 4, "Native listener table read failed")?;
            // SAFETY: initialized u32 allocation; limit to returned reported bytes.
            let table = unsafe { std::slice::from_raw_parts(aligned.as_ptr().cast::<u8>(), bytes as usize) };
            let count = dword(table, 0) as usize;
            let span = count.checked_mul(width).and_then(|v| v.checked_add(4)).ok_or("Invalid TCP table layout")?;
            require(span <= table.len(), "Invalid TCP table layout")?;
            for row in table[4..span].chunks_exact(width) {
                let (state, addr, port_offset, pid_offset) = if family == 2 {
                    (dword(row,0), IpAddr::V4(Ipv4Addr::new(row[4],row[5],row[6],row[7])), 8, 20)
                } else {
                    let address: [u8;16] = row[..16].try_into().expect("validated TCP6 width");
                    (dword(row,48), IpAddr::V6(Ipv6Addr::from(address)), 20, 52)
                };
                if state != 2 { continue; }
                let port = u16::from_be_bytes([row[port_offset], row[port_offset+1]]);
                result.push(Listener { addr, port, pid: dword(row,pid_offset) });
            }
            done = true;
            break;
        }
        require(done, "Native listener table refresh exhausted")?;
    }
    Ok(result)
}

fn read_job_state(job: Handle, phase: &'static str, pid: Option<u32>, diagnostic: bool) -> Result<JobState> {
    let mut accounting: Accounting = unsafe { zeroed() };
    let mut processes: ProcessIds = unsafe { zeroed() };
    let mut accounting_bytes = 0u32;
    let mut process_bytes = 0u32;
    // Query the same private job handle through independent documented classes.
    let accounting_ok = unsafe { QueryInformationJobObject(job,1,(&mut accounting as *mut Accounting).cast(),
        size_of::<Accounting>() as u32,&mut accounting_bytes) } != 0;
    let accounting_error = if accounting_ok { 0 } else { unsafe { GetLastError() } };
    let process_ok = unsafe { QueryInformationJobObject(job,3,(&mut processes as *mut ProcessIds).cast(),
        size_of::<ProcessIds>() as u32,&mut process_bytes) } != 0;
    let process_error = if process_ok { 0 } else { unsafe { GetLastError() } };
    let valid_lengths = accounting_bytes as usize == size_of::<Accounting>() &&
        processes.listed <= 2 && processes.listed <= processes.assigned &&
        process_bytes as usize >= 8 + processes.listed as usize * size_of::<usize>() &&
        process_bytes as usize <= size_of::<ProcessIds>();
    let state = JobState { accounting, processes };
    let expected = match pid { Some(value) => state.exact_live(value), None => true };
    if diagnostic || !accounting_ok || !process_ok || !valid_lengths || !expected {
        // No raw PIDs, process image paths, credentials, user data or model
        // output. Diagnose which native query/field blocked the exact gate.
        eprintln!("Native job state phase={phase} accounting_ok={accounting_ok} accounting_error={accounting_error} accounting_bytes={accounting_bytes} process_list_ok={process_ok} process_list_error={process_error} process_list_bytes={process_bytes} total={} active={} terminated={} assigned={} listed={} expected_pid_only={} valid_lengths={valid_lengths}",
            state.accounting.total_processes,state.accounting.active_processes,state.accounting.terminated,
            state.processes.assigned,state.processes.listed,
            pid.is_some_and(|value| state.processes.listed == 1 && state.processes.ids[0] == value as usize));
    }
    require(accounting_ok && process_ok && valid_lengths, "Native fixture job state query failed")?;
    Ok(state)
}

fn file_identity(file: &File) -> Result<FileIdentity> {
    let mut identity: FileIdentity = unsafe { zeroed() };
    // FileIdInfo = 18; compare the complete 128-bit ID and volume.
    require(unsafe { GetFileInformationByHandleEx(file.as_raw_handle(),18,
        (&mut identity as *mut FileIdentity).cast(),size_of::<FileIdentity>() as u32) } != 0,
        "Native test image file-ID query failed")?;
    require(identity.id != [0;16], "Native test image file-ID unavailable")?;
    Ok(identity)
}
fn open_image(path: &Path) -> Result<File> {
    let meta = fs::symlink_metadata(path).map_err(|_| "Native test image metadata unavailable")?;
    require(meta.is_file() && !meta.file_type().is_symlink() &&
        meta.file_attributes() & 0x400 == 0, "Native test image is not a regular file")?;
    // GENERIC_READ, FILE_SHARE_READ only; OPEN_REPARSE_POINT.
    let held = OpenOptions::new().read(true).share_mode(1).custom_flags(0x00200000)
        .open(path).map_err(|_| "Native test image handle unavailable")?;
    let held_meta = held.metadata().map_err(|_| "Native test image handle metadata unavailable")?;
    require(held_meta.is_file() && held_meta.len() == meta.len() &&
        !held_meta.file_type().is_symlink() && held_meta.file_attributes() & 0x400 == 0,
        "Native test image handle mismatch")?;
    Ok(held)
}
fn verify_image_path(path: &Path, expected: FileIdentity) -> Result<()> {
    // Independent handle, not a canonical-path/metadata-only comparison.
    let reopened = open_image(path)?;
    require(file_identity(&reopened)? == expected, "Native test image file-ID mismatch")
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum ProcessState {
    CreatedSuspended,
    Running,
    Quarantined,
    ProcessExited,
    CleanupVerified,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum StartFault { None, AfterCreate }
#[derive(Clone, Copy, PartialEq, Eq)]
enum ProofFault { None, Late }

// Nonclone; every raw handle is owned by this one slot. The Job is the
// last-resort kill-on-close guard on owner destruction, not a proof of reap.
struct OwnedChatProcess {
    job: OwnedHandle,
    process: OwnedHandle,
    primary_thread: OwnedHandle,
    pid: u32,
    port: u16,
    state: ProcessState,
    image_path: PathBuf,
    image_identity: FileIdentity,
    image_held: File,
    job_cpu_limit: i64,
}

#[derive(Default)]
struct OwnerSlot {
    // Any occupied state, including quarantine, blocks new launches.
    // Never take this Option merely because CreateProcess admission failed.
    owned: Option<OwnedChatProcess>,
}
impl OwnerSlot {
    fn start(&mut self, port: u16, fault: StartFault) -> Result<()> {
        require(self.owned.is_none(), "Native process slot still owns a process")?;
        require(port != 0 && !listeners()?.iter().any(|r| r.port == port), "Fixture port already occupied")?;
        let image = std::env::current_exe().map_err(|_| "Native test image unavailable")?;
        let image_held = open_image(&image)?;
        let image_identity = file_identity(&image_held)?;
        verify_image_path(&image,image_identity)?;
        // Keep original path; a separately reopened handle must match the
        // retained file ID. Canonical path text alone is not identity.
        let image_path = image.clone();
        let cwd = image.parent().ok_or("Native test image directory unavailable")?;
        let mut cmd = OsString::from("\"");
        cmd.push(image.as_os_str());
        cmd.push(format!("\" --ignored --exact {CHILD_TEST} --test-threads=1"));
        let port_entry = OsString::from(format!("{CHILD_ENV}={port}"));
        let cwd = cwd.to_path_buf();
        let job_cpu_limit = JOB_CPU_100NS;
        let image = image_path.clone();
        let image_wide = wide(image.as_os_str())?;
        let cwd_wide = wide(cwd.as_os_str())?;
        require(image.is_absolute() && !image_wide.contains(&(b'"' as u16)), "Invalid native test image")?;
        let mut command = wide(&cmd)?;
        let mut system = vec![0u16; 32768];
        let n = unsafe { GetSystemWindowsDirectoryW(system.as_mut_ptr(),system.len() as u32) } as usize;
        require(n > 0 && n < system.len(), "Native system directory unavailable")?;
        let root = OsString::from_wide(&system[..n]);
        let mut system_entry = OsString::from("SystemRoot=");
        system_entry.push(root);
        // Only the OS SystemRoot and fixed synthetic child port are provided.
        let mut env = Vec::new();
        env.extend(wide(&port_entry)?);
        env.extend(wide(&system_entry)?);
        env.push(0);

        let job = OwnedHandle::new(unsafe { CreateJobObjectW(null_mut(),null()) })?;
        let mut limits: ExtendedLimits = unsafe { zeroed() };
        limits.basic.flags = JOB_FLAGS;
        limits.basic.active_limit = 1;
        limits.basic.job_time = job_cpu_limit;
        limits.process_memory = JOB_MEMORY;
        limits.job_memory = JOB_MEMORY;
        require(unsafe { SetInformationJobObject(job.raw(),9,(&limits as *const ExtendedLimits).cast(),size_of::<ExtendedLimits>() as u32) } != 0,
            "Native job limits failed")?;
        let initial = read_job_state(job.raw(),"before_create",None,true)?;
        require(initial.empty(0) && initial.accounting.terminated == 0,
            "New native fixture job is not empty")?;
        // The attribute API retains lpValue until list destruction. Declare
        // its backing array first so RAII drops the list before the value too.
        let handles = [job.raw()];
        let mut list = AttributeList::new()?;
        // PROC_THREAD_ATTRIBUTE_JOB_LIST: assign at creation, not after launch.
        require(unsafe { UpdateProcThreadAttribute(list.pointer(),0,0x0002000D,
            handles.as_ptr().cast(),size_of::<Handle>(),null_mut(),null_mut()) } != 0,
            "Native creation-time job binding failed")?;
        let mut start: StartupInfoEx = unsafe { zeroed() };
        start.base.cb = size_of::<StartupInfoEx>() as u32;
        start.attributes = list.pointer();
        let mut info: ProcessInfo = unsafe { zeroed() };
        // SUSPENDED | UNICODE_ENVIRONMENT | DETACHED_PROCESS | EXTENDED_STARTUPINFO
        // CREATE_NO_WINDOW is deliberately absent: a hidden console may
        // still allocate a host. DETACHED_PROCESS requests no console.
        // Never set CREATE_BREAKAWAY_FROM_JOB or CREATE_NEW_CONSOLE.
        // Reopen immediately before creation; keep exact original read handle
        // throughout. This is a controlled CI fixture, not a hostile-host sandbox.
        require(file_identity(&image_held)? == image_identity, "Retained native test image identity changed")?;
        verify_image_path(&image,image_identity)?;
        let created = unsafe { CreateProcessW(image_wide.as_ptr(),command.as_mut_ptr(),null_mut(),null_mut(),0,
            0x4|0x400|0x8|0x00080000,env.as_mut_ptr().cast(),cwd_wide.as_ptr(),
            &mut start.base,&mut info) };
        // Success transfers every returned handle to the retained slot,
        // before any fallible validation or resume. Even an unexpected bad
        // raw handle stays quarantined with the exact Job/image/other handle.
        if created == 0 { return Err("Native fixture launch failed"); }
        self.owned = Some(OwnedChatProcess {
            job, process: OwnedHandle(info.process), primary_thread: OwnedHandle(info.thread),
            pid: info.pid, port, state: ProcessState::CreatedSuspended,
            image_path, image_identity, image_held, job_cpu_limit,
        });
        // The attribute API retains lpValue until list destruction.
        drop(list);
        std::hint::black_box(&handles);
        let process = self.owned.as_mut().expect("exact post-create owner retained");
        let admission = process.admit_and_resume(fault);
        if admission.is_err() { process.state = ProcessState::Quarantined; }
        admission
    }

    fn ready(&self, waiting: bool) -> Result<bool> {
        self.owned.as_ref().ok_or("No native process is retained")?.listener_ready(waiting)
    }

    fn cleanup(&mut self, fault: ProofFault) -> Result<()> {
        self.owned.as_mut().ok_or("No native process is retained")?.reap(fault)
    }

    fn release_verified(&mut self) -> Result<()> {
        let process = self.owned.as_mut().ok_or("No native process is retained")?;
        require(process.state == ProcessState::CleanupVerified, "Native process cleanup remains unverified")?;
        // Fresh full proof, not a cached boolean, before releasing the handles.
        process.reap(ProofFault::None)?;
        self.owned = None;
        Ok(())
    }
}

impl OwnedChatProcess {
    fn admit_and_resume(&mut self, fault: StartFault) -> Result<()> {
        require(self.state == ProcessState::CreatedSuspended &&
            self.process.valid() && self.primary_thread.valid() && self.pid != 0,
            "Native fixture returned invalid process ownership")?;
        let pre_resume_deadline = Instant::now()+Duration::from_millis(500);
        self.verify_process("pre_resume",Some(pre_resume_deadline))?;
        // Actual created suspended process and matching retained identity are
        // proven before this test-only injected admission rejection.
        require(fault != StartFault::AfterCreate, "Synthetic post-create rejection")?;
        let alive = unsafe { WaitForSingleObject(self.process.raw(),0) } == WAIT_TIMEOUT &&
            unsafe { WaitForSingleObject(self.primary_thread.raw(),0) } == WAIT_TIMEOUT;
        require(alive && Instant::now() <= pre_resume_deadline,
            "Native fixture pre-resume deadline/liveness failed")?;
        let resume_count = unsafe { ResumeThread(self.primary_thread.raw()) };
        require(resume_count == 1 && Instant::now() <= pre_resume_deadline,
            "Native fixture resume failed")?;
        self.state = ProcessState::Running;
        Ok(())
    }

    fn verify_process(&self, phase: &'static str, suspended_deadline: Option<Instant>) -> Result<()> {
        let suspended = suspended_deadline.is_some();
        let deadline = suspended_deadline.unwrap_or_else(|| Instant::now()+Duration::from_millis(500));
        require(matches!(self.state, ProcessState::CreatedSuspended | ProcessState::Running) &&
            self.process.valid() && self.primary_thread.valid() && self.pid != 0 &&
            unsafe { GetProcessId(self.process.raw()) } == self.pid &&
            unsafe { WaitForSingleObject(self.process.raw(),0) } == WAIT_TIMEOUT,
            "Native fixture process not alive")?;
        let mut name = vec![0u16;32768];
        let mut name_len = name.len() as u32;
        require(unsafe { QueryFullProcessImageNameW(self.process.raw(),0,name.as_mut_ptr(),&mut name_len) } != 0 &&
            name_len > 0 && (name_len as usize) < name.len(), "Native fixture image query failed")?;
        let observed = PathBuf::from(OsString::from_wide(&name[..name_len as usize]));
        // Compare actual queried process name and original path using
        // independent file handles against the retained exact volume/file ID.
        require(file_identity(&self.image_held)? == self.image_identity,
            "Retained native test image identity changed")?;
        verify_image_path(&self.image_path,self.image_identity)?;
        verify_image_path(&observed,self.image_identity)?;
        let mut member = 0i32;
        let member_ok = unsafe { IsProcessInJob(self.process.raw(),self.job.raw(),&mut member) } != 0;
        let member_error = if member_ok { 0 } else { unsafe { GetLastError() } };
        if suspended || !member_ok || member == 0 {
            eprintln!("Native job membership phase={phase} api_ok={member_ok} member={} native_error={member_error}",member != 0);
        }
        require(member_ok && member != 0, "Native fixture is outside owned job")?;
        let mut limits: ExtendedLimits = unsafe { zeroed() };
        require(unsafe { QueryInformationJobObject(self.job.raw(),9,(&mut limits as *mut ExtendedLimits).cast(),
            size_of::<ExtendedLimits>() as u32,null_mut()) } != 0 &&
            limits.basic.flags & JOB_FLAGS == JOB_FLAGS &&
            limits.basic.flags & (0x800|0x1000) == 0 &&
            limits.basic.active_limit == 1 &&
            limits.basic.job_time == self.job_cpu_limit &&
            limits.process_memory == JOB_MEMORY && limits.job_memory == JOB_MEMORY,
            "Native fixture job limits not verified")?;
        // Account publication timing is not guaranteed here. Only the newly
        // created suspended thread may be polled, for at most 500 ms. Never
        // accept partial counters or a missing/foreign PID, never resume to fix proof.
        loop {
            require(Instant::now() <= deadline, "Native fixture job proof deadline exceeded")?;
            let state = read_job_state(self.job.raw(),phase,Some(self.pid),suspended)?;
            require(Instant::now() <= deadline, "Native fixture job proof deadline exceeded")?;
            require(unsafe { WaitForSingleObject(self.process.raw(),0) } == WAIT_TIMEOUT,
                "Native fixture exited during job proof")?;
            if state.exact_live(self.pid) {
                require(Instant::now() <= deadline, "Native fixture job proof deadline exceeded")?;
                return Ok(());
            }
            // Incomplete only if lifetime total=one, exact listed PID=one,
            // active count=zero. Contradictory accounting never gets retried.
            require(suspended && state.pending_suspended(self.pid),
                "Native fixture job is not exactly one process")?;
            let remaining = deadline.saturating_duration_since(Instant::now());
            require(!remaining.is_zero(), "Native fixture job proof deadline exceeded")?;
            thread::sleep(remaining.min(Duration::from_millis(25)));
        }
    }
    fn listener_ready(&self, waiting: bool) -> Result<bool> {
        require(self.state == ProcessState::Running, "Native fixture is not running")?;
        self.verify_process("before_listener",None)?;
        let all = listeners()?;
        let at_port: Vec<_> = all.iter().filter(|r| r.port == self.port).copied().collect();
        let owned: Vec<_> = all.iter().filter(|r| r.pid == self.pid).copied().collect();
        if waiting && at_port.is_empty() {
            require(owned.is_empty(), "Native fixture opened unexpected listener")?;
            return Ok(false);
        }
        let exact = Listener { addr: IpAddr::V4(Ipv4Addr::LOCALHOST), port: self.port, pid: self.pid };
        require(at_port == [exact] && owned == [exact], "Native fixture listener ownership mismatch")?;
        self.verify_process("after_listener",None)?;
        Ok(true)
    }

    fn reap(&mut self, fault: ProofFault) -> Result<()> {
        // Revocation comes before waiting, even if a previous proof succeeded.
        // A failed fresh proof must not leave a stale verified state.
        self.state = ProcessState::Quarantined;
        require(self.process.valid() && self.primary_thread.valid() && self.pid != 0 &&
            unsafe { GetProcessId(self.process.raw()) } == self.pid,
            "Retained native process ownership unavailable")?;
        let waited = unsafe { WaitForSingleObject(self.process.raw(),0) };
        if waited == WAIT_TIMEOUT {
            // Never terminate a PID from discovery; only our private Job.
            // If the native call fails we keep ownership for reconciliation.
            require(unsafe { TerminateJobObject(self.job.raw(),1) } != 0,
                "Native fixture job termination failed")?;
        } else {
            require(waited == WAIT_OBJECT_0, "Native fixture wait failed")?;
        }
        require(unsafe { WaitForSingleObject(self.process.raw(),10_000) } == WAIT_OBJECT_0,
            "Native fixture cleanup process has not exited")?;
        self.state = ProcessState::ProcessExited;
        // Holding the process object prevents loss of the exact owned identity.
        // Process-exited alone is not a verified cleanup. Query both native Job
        // accounting classes and the complete IPv4/IPv6 listener tables anew.
        let deadline = Instant::now()+Duration::from_secs(2);
        loop {
            require(Instant::now() <= deadline, "Native fixture cleanup proof deadline exceeded")?;
            let state = read_job_state(self.job.raw(),"after_reap",None,true)?;
            require(state.accounting.total_processes == 1 && state.accounting.active_processes <= 1 &&
                state.accounting.terminated == 0 &&
                state.accounting.total_processes >= state.accounting.active_processes &&
                state.accounting.total_processes >= state.processes.assigned &&
                state.processes.assigned <= 1 && state.processes.listed <= 1 &&
                (state.processes.listed == 0 || state.processes.ids[0] == self.pid as usize),
                "Native fixture cleanup accounting failed")?;
            let no_listener = !listeners()?.iter().any(|r| r.pid == self.pid);
            let primary_exited = unsafe { WaitForSingleObject(self.primary_thread.raw(),0) } == WAIT_OBJECT_0;
            require(Instant::now() <= deadline, "Native fixture cleanup proof deadline exceeded")?;
            if state.empty(1) && no_listener && primary_exited {
                // Inject only after the real native process, thread, Job and
                // listener proof. This tests a late-proof failure without
                // weakening any actual predicate or inventing OS counters.
                require(fault != ProofFault::Late, "Synthetic late cleanup proof rejection")?;
                require(file_identity(&self.image_held)? == self.image_identity,
                    "Retained native test image identity changed")?;
                verify_image_path(&self.image_path,self.image_identity)?;
                require(Instant::now() <= deadline, "Native fixture cleanup proof deadline exceeded")?;
                self.state = ProcessState::CleanupVerified;
                return Ok(());
            }
            let remaining = deadline.saturating_duration_since(Instant::now());
            require(!remaining.is_zero(), "Native fixture cleanup remains unverified")?;
            thread::sleep(remaining.min(Duration::from_millis(20)));
        }
    }
}

// No Drop implementation calls reap or certifies cleanup. Dropping the
// private Job handle provides kill-on-close fallback only. Explicit slot
// release is the sole normal path, and requires fresh complete proof.
#[test]
#[ignore = "Only spawned as exact native fixture child"]
fn owned_fixture_child() {
    // Manual --ignored is not enough; the fixed parent must pass a nonzero
    // loopback port in its clean environment. No external connections.
    let Ok(raw) = std::env::var(CHILD_ENV) else { return; };
    let port: u16 = raw.parse().expect("fixture port");
    assert_ne!(port,0);
    // Exact child cannot bind if a console was allocated. Query only this
    // process's local console state, no process enumeration/identity logging.
    let console_cp = unsafe { GetConsoleCP() };
    let console_error = if console_cp == 0 { unsafe { GetLastError() } } else { 0 };
    assert!(console_cp == 0 && console_error == 6 &&
        unsafe { GetConsoleWindow() }.is_null(), "Detached fixture console state not verified");
    let _listener = TcpListener::bind((Ipv4Addr::LOCALHOST,port)).expect("fixture listener");
    // Parent can terminate earlier. Hard finite fallback if parent dies.
    thread::sleep(Duration::from_secs(20));
}


fn assert_native_layout_and_predicates() {
    assert_eq!(size_of::<usize>(),8);
    assert_eq!(size_of::<BasicLimits>(),64);
    assert_eq!(size_of::<ExtendedLimits>(),144);
    assert_eq!(size_of::<Accounting>(),48);
    assert_eq!(size_of::<ProcessIds>(),24);
    assert_eq!(size_of::<StartupInfo>(),104);
    assert_eq!(size_of::<StartupInfoEx>(),112);
    assert_eq!(size_of::<ProcessInfo>(),24);
    assert_eq!(size_of::<FileIdentity>(),24);
    let mut predicate = JobState {
        accounting: unsafe { zeroed() },
        processes: ProcessIds { assigned: 1, listed: 1, ids: [42,0] },
    };
    predicate.accounting.active_processes = 1;
    assert!(!predicate.pending_suspended(42));
    predicate.accounting.active_processes = 0;
    predicate.accounting.total_processes = 1;
    assert!(predicate.pending_suspended(42));
    assert!(!predicate.exact_live(42));
    assert!(!predicate.pending_suspended(43));
    predicate.accounting.active_processes = 1;
    assert!(predicate.exact_live(42));
    predicate.accounting.terminated = 1;
    assert!(!predicate.exact_live(42));
    assert!(!predicate.pending_suspended(42));
    predicate.accounting.active_processes = 0;
    predicate.processes.assigned = 0;
    predicate.processes.listed = 0;
    assert!(!predicate.empty(1));
}

fn wait_ready(slot: &OwnerSlot) {
    let deadline = Instant::now()+Duration::from_secs(10);
    loop {
        assert!(Instant::now() <= deadline,"Native fixture readiness deadline");
        let ready = slot.ready(true).unwrap();
        assert!(Instant::now() <= deadline,"Native fixture readiness deadline");
        if ready { break; }
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(!remaining.is_zero(),"Native fixture readiness deadline");
        thread::sleep(remaining.min(Duration::from_millis(20)));
    }
    assert!(slot.ready(false).unwrap());
    assert!(Instant::now() <= deadline,"Native fixture readiness deadline");
}

fn exact_local_row(listener: &TcpListener) -> Listener {
    Listener { addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
        port: listener.local_addr().unwrap().port(), pid: std::process::id() }
}

#[test]
fn native_owner_late_cleanup_failure_retains_exact_process_until_fresh_proof() {
    assert_native_layout_and_predicates();
    let reserve = TcpListener::bind((Ipv4Addr::LOCALHOST,0)).unwrap();
    let port = reserve.local_addr().unwrap().port();
    let foreign = TcpListener::bind((Ipv4Addr::LOCALHOST,0)).unwrap();
    let foreign_row = exact_local_row(&foreign);
    assert_ne!(port,foreign_row.port);
    let mut slot = OwnerSlot::default();
    assert_eq!(slot.start(port,StartFault::None),Err("Fixture port already occupied"));
    assert!(slot.owned.is_none());
    assert!(listeners().unwrap().contains(&foreign_row));
    drop(reserve);
    slot.start(port,StartFault::None).unwrap();
    wait_ready(&slot);
    let owner = slot.owned.as_ref().unwrap();
    let pid = owner.pid;
    let exact_job = owner.job.raw();
    let exact_process = owner.process.raw();
    let exact_thread = owner.primary_thread.raw();
    let image = owner.image_identity;
    assert_eq!(owner.state,ProcessState::Running);
    // Actual native child termination, process/thread waits, empty one-member
    // lifetime Job accounting and complete TCP absence precede this fault.
    for _ in 0..2 {
        assert_eq!(slot.cleanup(ProofFault::Late),Err("Synthetic late cleanup proof rejection"));
        let retained = slot.owned.as_ref().unwrap();
        assert_eq!(retained.state,ProcessState::ProcessExited);
        assert_eq!(retained.pid,pid);
        assert_eq!(retained.job.raw(),exact_job);
        assert_eq!(retained.process.raw(),exact_process);
        assert_eq!(retained.primary_thread.raw(),exact_thread);
        assert!(retained.image_identity == image && file_identity(&retained.image_held).unwrap() == image);
        assert_eq!(unsafe { WaitForSingleObject(exact_process,0) },WAIT_OBJECT_0);
        assert_eq!(unsafe { WaitForSingleObject(exact_thread,0) },WAIT_OBJECT_0);
        assert!(read_job_state(exact_job,"late_fault_retained",None,false).unwrap().empty(1));
        assert!(!listeners().unwrap().iter().any(|row| row.pid == pid));
        assert!(slot.ready(false).is_err());
        assert!(slot.release_verified().is_err());
        assert_eq!(slot.start(port,StartFault::None),Err("Native process slot still owns a process"));
    }
    slot.cleanup(ProofFault::None).unwrap();
    assert_eq!(slot.owned.as_ref().unwrap().state,ProcessState::CleanupVerified);
    // Even a failure after a prior good proof revokes cached verification.
    assert_eq!(slot.cleanup(ProofFault::Late),Err("Synthetic late cleanup proof rejection"));
    assert!(slot.release_verified().is_err());
    slot.cleanup(ProofFault::None).unwrap();
    slot.release_verified().unwrap();
    assert!(slot.owned.is_none());
    assert!(listeners().unwrap().contains(&foreign_row));
    assert_eq!(foreign.local_addr().unwrap().port(),foreign_row.port);
    eprintln!("NATIVE_OWNER_LATE_REPROOF_AND_FOREIGN_SURVIVAL_PASS");
}

#[test]
fn native_owner_post_create_rejection_retains_suspended_process_and_blocks_launch() {
    let reserve = TcpListener::bind((Ipv4Addr::LOCALHOST,0)).unwrap();
    let port = reserve.local_addr().unwrap().port();
    let foreign = TcpListener::bind((Ipv4Addr::LOCALHOST,0)).unwrap();
    let foreign_row = exact_local_row(&foreign);
    assert_ne!(port,foreign_row.port);
    drop(reserve);
    let mut slot = OwnerSlot::default();
    // Fault occurs only after actual CreateProcessW and pre-resume ownership
    // verification. The exact suspended child has never been resumed.
    assert_eq!(slot.start(port,StartFault::AfterCreate),Err("Synthetic post-create rejection"));
    let owner = slot.owned.as_ref().expect("failed admission retained actual native owner");
    assert_eq!(owner.state,ProcessState::Quarantined);
    assert_eq!(unsafe { WaitForSingleObject(owner.process.raw(),0) },WAIT_TIMEOUT);
    assert_eq!(unsafe { WaitForSingleObject(owner.primary_thread.raw(),0) },WAIT_TIMEOUT);
    let mut member = 0;
    assert_ne!(unsafe { IsProcessInJob(owner.process.raw(),owner.job.raw(),&mut member) },0);
    assert_ne!(member,0);
    assert!(read_job_state(owner.job.raw(),"partial_create_retained",Some(owner.pid),false).unwrap().exact_live(owner.pid));
    let pid = owner.pid;
    let process = owner.process.raw();
    let job = owner.job.raw();
    let primary = owner.primary_thread.raw();
    assert!(!listeners().unwrap().iter().any(|row| row.pid == pid || row.port == port));
    assert_eq!(slot.start(port,StartFault::None),Err("Native process slot still owns a process"));
    assert!(slot.ready(false).is_err());
    assert!(slot.release_verified().is_err());
    assert_eq!(slot.cleanup(ProofFault::Late),Err("Synthetic late cleanup proof rejection"));
    let retained = slot.owned.as_ref().unwrap();
    assert_eq!(retained.state,ProcessState::ProcessExited);
    assert_eq!(retained.pid,pid);
    assert_eq!(retained.process.raw(),process);
    assert_eq!(retained.job.raw(),job);
    assert_eq!(retained.primary_thread.raw(),primary);
    assert!(slot.release_verified().is_err());
    assert_eq!(slot.start(port,StartFault::None),Err("Native process slot still owns a process"));
    slot.cleanup(ProofFault::None).unwrap();
    slot.release_verified().unwrap();
    assert!(slot.owned.is_none());
    assert!(listeners().unwrap().contains(&foreign_row));
    eprintln!("NATIVE_OWNER_PARTIAL_CREATE_QUARANTINE_PASS");
}
