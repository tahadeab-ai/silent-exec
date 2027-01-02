//! Windows test-only ownership gate for a future managed llama.cpp runtime.
//! Fixed self-test and reviewed hosted-only staged runtime ownership.
//! No IPC registration, production provider, or renderer-supplied executable.
//! Real runtime admission is a private test-only stage capability.
// Weighted stage/auth/real server is deliberately not registered in Stage5a.

use std::{
    ffi::{c_void, OsStr, OsString},
    fs::{self, File, OpenOptions},
    mem::{size_of, zeroed, ManuallyDrop},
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
const CHILD_TEST: &str = "local_chat::live::llama_candidate::owned_win::owned_fixture_child";
const CHILD_ENV: &str = "SILENTEXEC_OWNED_FIXTURE_PORT";
const WORKSPACE_CHILD_TEST: &str = "local_chat::live::llama_candidate::owned_win::owned_workspace_fixture_child";
pub(in crate::local_chat::live) const WORKSPACE_ALIAS: &str = "fixture-llama-workspace";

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
}
impl Drop for OwnedHandle {
    fn drop(&mut self) { unsafe { CloseHandle(self.0); } }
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

// The Stage5a workspace launch uses exactly the admitted review deadline
// and Stop watch. The older standalone synthetic self-test supplies None.
struct LaunchGuard<'a> { deadline: Instant, cancel: &'a tokio::sync::watch::Receiver<bool> }
impl LaunchGuard<'_> {
    fn check(&self) -> Result<()> {
        require(!*self.cancel.borrow() && self.cancel.has_changed().is_ok(), "Workspace launch cancelled")?;
        require(Instant::now() < self.deadline, "Workspace launch deadline exceeded")
    }
}
fn check_launch(launch: Option<&LaunchGuard<'_>>) -> Result<()> {
    if let Some(guard) = launch { guard.check()?; }
    Ok(())
}
fn clamp_deadline(deadline: Instant, launch: Option<&LaunchGuard<'_>>) -> Instant {
    launch.map_or(deadline, |guard| deadline.min(guard.deadline))
}

struct OwnedFixture {
    // On a post-create HOLD, keep every exact valid native handle and the
    // original held image open for the disposable test-process lifetime.
    // No implicit Drop retry or kill-on-close that discards ownership proof.
    job: ManuallyDrop<OwnedHandle>,
    process: ManuallyDrop<OwnedHandle>,
    thread: ManuallyDrop<Option<OwnedHandle>>,
    pid: u32,
    port: u16,
    reaped: bool,
    retirement_attempted: bool,
    image_path: PathBuf,
    image_identity: FileIdentity,
    image_held: ManuallyDrop<File>,
    job_cpu_limit: i64,
}
impl OwnedFixture {
    // No arbitrary path, command, key, environment or runtime may enter this
    // gate. Later model launching must require a separate verified stage type.
    fn spawn_self_fixture(port: u16) -> Result<Self> {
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
        Self::create_fixed(port,image_path,image_held,image_identity,cwd.to_path_buf(),cmd,Some(port_entry),JOB_CPU_100NS,None)
    }
    fn spawn_workspace_fixture(port: u16, launch: &LaunchGuard<'_>) -> Result<Self> {
        launch.check()?;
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
        cmd.push(format!("\" --ignored --exact {WORKSPACE_CHILD_TEST} --test-threads=1"));
        let port_entry = OsString::from(format!("{CHILD_ENV}={port}"));
        Self::create_fixed(port,image_path,image_held,image_identity,cwd.to_path_buf(),cmd,Some(port_entry),JOB_CPU_100NS,Some(launch))
    }
    // Only the fixed self fixture and private staged runtime gate call this.
    // No renderer data, arbitrary executable, secret or arguments accepted
    // through any IPC or public production API.
    fn create_fixed(port: u16, image_path: PathBuf, image_held: File, image_identity: FileIdentity,
        cwd: PathBuf, cmd: OsString, fixture_env: Option<OsString>, job_cpu_limit: i64,
        launch: Option<&LaunchGuard<'_>>) -> Result<Self> {
        check_launch(launch)?;
        require(port != 0 && !listeners()?.iter().any(|r| r.port == port), "Fixture port already occupied")?;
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
        // The only environment other than OS SystemRoot is the self-test
        // port variable. Real model receives no inherited environment.
        let mut env = Vec::new();
        if let Some(entry) = fixture_env { env.extend(wide(&entry)?); }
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
        check_launch(launch)?;
        let created = unsafe { CreateProcessW(image_wide.as_ptr(),command.as_mut_ptr(),null_mut(),null_mut(),0,
            0x4|0x400|0x8|0x00080000,env.as_mut_ptr().cast(),cwd_wide.as_ptr(),
            &mut start.base,&mut info) };
        drop(list);
        // Keep the array demonstrably live up to deletion even under optimization.
        std::hint::black_box(&handles);
        require(created != 0, "Native fixture launch failed")?;
        // Successful creation normally returns both valid handles. If an
        // anomalous return cannot be wrapped, retain every valid returned
        // handle, Job and image without claiming process retirement.
        let process = OwnedHandle::new(info.process);
        let primary_thread = OwnedHandle::new(info.thread);
        let (process, primary_thread) = match (process, primary_thread) {
            (Ok(process), Ok(primary_thread)) => (process, primary_thread),
            (process, primary_thread) => {
                if let Ok(process) = process { std::mem::forget(process); }
                if let Ok(primary_thread) = primary_thread { std::mem::forget(primary_thread); }
                std::mem::forget(job);
                std::mem::forget(image_held);
                return Err("Native fixture creation handles uncertain; retained");
            }
        };
        let mut fixture = Self {
            job: ManuallyDrop::new(job), process: ManuallyDrop::new(process),
            thread: ManuallyDrop::new(Some(primary_thread)),
            pid: info.pid, port, reaped: false, retirement_attempted: false,
            image_path, image_identity, image_held: ManuallyDrop::new(image_held), job_cpu_limit,
        };
        // Every post-create return explicitly attempts retirement once, or
        // keeps the original exact owner if retirement cannot be proven.
        let admitted = (|| -> Result<()> {
            check_launch(launch)?;
            let pre_resume_deadline = clamp_deadline(Instant::now()+Duration::from_millis(500), launch);
            fixture.verify_process("pre_resume",Some(pre_resume_deadline),launch)?;
            check_launch(launch)?;
            let thread = fixture.thread.as_ref().ok_or("Native fixture thread unavailable")?;
            let alive = unsafe { WaitForSingleObject(fixture.process.raw(),0) } == WAIT_TIMEOUT &&
                unsafe { WaitForSingleObject(thread.raw(),0) } == WAIT_TIMEOUT;
            require(alive && Instant::now() < pre_resume_deadline,
                "Native fixture pre-resume deadline/liveness failed")?;
            check_launch(launch)?;
            // The same admitted watch and absolute deadline apply before
            // first instruction and again immediately after ResumeThread.
            let resume_count = unsafe { ResumeThread(thread.raw()) };
            require(resume_count == 1 && Instant::now() < pre_resume_deadline,
                "Native fixture resume failed")?;
            check_launch(launch)
        })();
        if let Err(error) = admitted {
            if fixture.reap().is_err() {
                std::mem::forget(fixture);
                return Err("Native rejected fixture retirement unconfirmed; exact owner retained");
            }
            return Err(error);
        }
        // Only a verified timely resume may release the exact primary thread
        // handle; Job, process and original image remain held until reap.
        drop(fixture.thread.take());
        Ok(fixture)
    }
    fn verify_process(&self, phase: &'static str, suspended_deadline: Option<Instant>,
        launch: Option<&LaunchGuard<'_>>) -> Result<()> {
        check_launch(launch)?;
        let suspended = suspended_deadline.is_some();
        let deadline = clamp_deadline(suspended_deadline.unwrap_or_else(|| Instant::now()+Duration::from_millis(500)),launch);
        require(!self.reaped && self.pid != 0 &&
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
            check_launch(launch)?;
            require(Instant::now() <= deadline, "Native fixture job proof deadline exceeded")?;
            let state = read_job_state(self.job.raw(),phase,Some(self.pid),suspended)?;
            require(Instant::now() <= deadline, "Native fixture job proof deadline exceeded")?;
            require(unsafe { WaitForSingleObject(self.process.raw(),0) } == WAIT_TIMEOUT,
                "Native fixture exited during job proof")?;
            if state.exact_live(self.pid) {
                require(Instant::now() <= deadline, "Native fixture job proof deadline exceeded")?;
                check_launch(launch)?;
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
    fn listener_ready(&self, waiting: bool, launch: Option<&LaunchGuard<'_>>) -> Result<bool> {
        self.verify_process("before_listener",None,launch)?;
        let all = listeners()?;
        check_launch(launch)?;
        let at_port: Vec<_> = all.iter().filter(|r| r.port == self.port).copied().collect();
        let owned: Vec<_> = all.iter().filter(|r| r.pid == self.pid).copied().collect();
        if waiting && at_port.is_empty() {
            require(owned.is_empty(), "Native fixture opened unexpected listener")?;
            return Ok(false);
        }
        let exact = Listener { addr: IpAddr::V4(Ipv4Addr::LOCALHOST), port: self.port, pid: self.pid };
        require(at_port == [exact] && owned == [exact], "Native fixture listener ownership mismatch")?;
        self.verify_process("after_listener",None,launch)?;
        Ok(true)
    }
    fn reap(&mut self) -> Result<()> {
        if self.reaped { return Ok(()); }
        require(!self.retirement_attempted, "Native fixture retirement already attempted; exact owner retained")?;
        self.retirement_attempted = true;
        // Only native handles that our own CreateProcessW returned; never open
        // or terminate a PID derived from TCP discovery or caller input.
        let waited = unsafe { WaitForSingleObject(self.process.raw(),0) };
        if waited == WAIT_TIMEOUT {
            require(unsafe { TerminateJobObject(self.job.raw(),1) } != 0,
                "Native fixture job termination failed; exact owner retained")?;
        } else { require(waited == WAIT_OBJECT_0,"Native fixture wait failed")?; }
        require(unsafe { WaitForSingleObject(self.process.raw(),10_000) } == WAIT_OBJECT_0,
            "Native fixture cleanup not reaped")?;
        // A signalled process alone is not full Job/listener retirement.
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
            // Refuse even a foreign replacement on the exact old port; never touch it.
            let no_listener = !listeners()?.iter().any(|r| r.port == self.port);
            require(Instant::now() <= deadline, "Native fixture cleanup proof deadline exceeded")?;
            if state.empty(1) && no_listener { break; }
            let remaining = deadline.saturating_duration_since(Instant::now());
            require(!remaining.is_zero(), "Native fixture listener survived cleanup")?;
            thread::sleep(remaining.min(Duration::from_millis(20)));
        }
        self.reaped = true;
        Ok(())
    }
}
impl Drop for OwnedFixture {
    fn drop(&mut self) {
        // A successful explicit reap is the sole release authority. If an
        // unexpected panic or failure drops an unretired owner, the
        // ManuallyDrop fields retain exact native handles until process exit.
        // Never retry termination, clear a fence or claim cleanup here.
        if self.reaped {
            unsafe {
                ManuallyDrop::drop(&mut self.thread);
                ManuallyDrop::drop(&mut self.process);
                ManuallyDrop::drop(&mut self.job);
                ManuallyDrop::drop(&mut self.image_held);
            }
        }
    }
}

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

#[test]
fn native_creation_time_job_owns_only_exact_listener_and_reaps() {
    // Layout checked against the x64 Windows SDK and the previously reviewed
    // frozen standalone Python harness. Never permit unknown target layout.
    assert_eq!(size_of::<usize>(),8);
    assert_eq!(size_of::<BasicLimits>(),64);
    assert_eq!(size_of::<ExtendedLimits>(),144);
    assert_eq!(size_of::<Accounting>(),48);
    assert_eq!(size_of::<ProcessIds>(),24);
    assert_eq!(size_of::<StartupInfo>(),104);
    assert_eq!(size_of::<StartupInfoEx>(),112);
    assert_eq!(size_of::<ProcessInfo>(),24);
    assert_eq!(size_of::<FileIdentity>(),24);
    // Regression of the proof predicate: contradictory accounting may not
    // enter the suspended retry; a real exact PID remains mandatory.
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
    let reserve = TcpListener::bind((Ipv4Addr::LOCALHOST,0)).unwrap();
    let port = reserve.local_addr().unwrap().port();
    // Reject a foreign port rather than replacing or contacting the listener.
    assert!(matches!(OwnedFixture::spawn_self_fixture(port), Err("Fixture port already occupied")));
    assert_eq!(reserve.local_addr().unwrap().port(),port);
    // Bind the foreign listener while the first reservation is still held;
    // the OS cannot allocate the same address/port for the second listener.
    let foreign = TcpListener::bind((Ipv4Addr::LOCALHOST,0)).unwrap();
    let foreign_port = foreign.local_addr().unwrap().port();
    let foreign_row = Listener { addr: IpAddr::V4(Ipv4Addr::LOCALHOST),
        port: foreign_port, pid: std::process::id() };
    assert_ne!(foreign_port,port);
    assert!(listeners().unwrap().contains(&foreign_row));
    drop(reserve);
    let mut owned = OwnedFixture::spawn_self_fixture(port).unwrap();
    let deadline = Instant::now()+Duration::from_secs(10);
    loop {
        assert!(Instant::now() <= deadline,"Native fixture readiness deadline");
        let ready = owned.listener_ready(true,None).unwrap();
        assert!(Instant::now() <= deadline,"Native fixture readiness deadline");
        if ready { break; }
        let remaining = deadline.saturating_duration_since(Instant::now());
        assert!(!remaining.is_zero(),"Native fixture readiness deadline");
        thread::sleep(remaining.min(Duration::from_millis(20)));
    }
    assert!(owned.listener_ready(false,None).unwrap());
    assert!(Instant::now() <= deadline,"Native fixture readiness deadline");
    // The fixed child checks detached console state before binding; this
    // exact held process/PID's unique owned listener is the child proof.
    eprintln!("Native detached fixture ready: exact owned listener after no-console check");
    owned.reap().unwrap();
    assert!(owned.reaped);
    assert!(owned.listener_ready(false,None).is_err());
    // The parent-held independent loopback listener was never terminated.
    assert_eq!(foreign.local_addr().unwrap().port(),foreign_port);
    assert!(listeners().unwrap().contains(&foreign_row));
}

// Separate synthetic HTTP/SSE child. The parent owns the exact Win32 Job
// and verifies the exact listener before and after every fixed request.
// Never accept a caller-chosen port or executable in the dispatch adapter.
pub(in crate::local_chat::live) struct OwnedWorkspaceFixture { inner: OwnedFixture }
impl OwnedWorkspaceFixture {
    pub(in crate::local_chat::live) fn open(deadline: Instant, cancel: &tokio::sync::watch::Receiver<bool>) -> Result<Self> {
        let launch = LaunchGuard { deadline, cancel };
        // Before even choosing/binding a fixture port, require the exact
        // admitted execution's live watch and remaining absolute deadline.
        launch.check()?;
        let reserve = TcpListener::bind((Ipv4Addr::LOCALHOST,0)).map_err(|_|"Workspace fixture port unavailable")?;
        let port = reserve.local_addr().map_err(|_|"Workspace fixture port unavailable")?.port();
        drop(reserve);
        launch.check()?;
        let inner = OwnedFixture::spawn_workspace_fixture(port,&launch)?;
        let mut endpoint = Self {inner};
        let ready_deadline = clamp_deadline(Instant::now()+Duration::from_secs(10),Some(&launch));
        let readiness = LaunchGuard { deadline: ready_deadline, cancel };
        let ready = (|| -> Result<()> {
            loop {
                readiness.check()?;
                require(Instant::now()<ready_deadline,"Workspace fixture startup deadline")?;
                if endpoint.inner.listener_ready(true,Some(&readiness))? { break; }
                let remaining = ready_deadline.saturating_duration_since(Instant::now());
                require(!remaining.is_zero(),"Workspace fixture startup deadline")?;
                thread::sleep(remaining.min(Duration::from_millis(20)));
            }
            require(Instant::now()<ready_deadline && endpoint.inner.listener_ready(false,Some(&readiness))?,
                "Workspace fixture owner unavailable")?;
            readiness.check()?;
            require(Instant::now()<ready_deadline,"Workspace fixture startup deadline")
        })();
        if let Err(error) = ready {
            if endpoint.finish().is_err() {
                std::mem::forget(endpoint);
                return Err("Workspace fixture startup retirement unconfirmed; exact owner retained");
            }
            return Err(error);
        }
        Ok(endpoint)
    }
    pub(in crate::local_chat::live) fn check(&self,alias: &str) -> Result<u16> {
        require(alias==WORKSPACE_ALIAS && self.inner.listener_ready(false,None)?,"Workspace fixture owner unavailable")?;
        Ok(self.inner.port)
    }
    pub(in crate::local_chat::live) fn finish(&mut self) -> Result<()> { self.inner.reap() }
}

#[test]
#[ignore = "Only spawned as exact owned workspace fixture child"]
fn owned_workspace_fixture_child() {
    use std::io::{Read,Write};
    use serde_json::{Value,json};
    let Ok(raw)=std::env::var(CHILD_ENV) else { return; };
    let port:u16=raw.parse().expect("fixture port");
    assert_ne!(port,0);
    let console_cp=unsafe { GetConsoleCP() };
    let console_error=if console_cp==0 { unsafe { GetLastError() } } else {0};
    assert!(console_cp==0 && console_error==6 && unsafe { GetConsoleWindow() }.is_null(),"Workspace child console identity");
    let listener=TcpListener::bind((Ipv4Addr::LOCALHOST,port)).expect("fixture bind");
    listener.set_nonblocking(true).unwrap();
    let deadline=Instant::now()+Duration::from_secs(45);
    for step in 0..6 {
        let mut sock=loop {
            assert!(Instant::now()<deadline,"Workspace child request deadline");
            match listener.accept() {
                Ok((sock,peer)) => { assert!(peer.ip().is_loopback()); break sock; },
                Err(e) if e.kind()==std::io::ErrorKind::WouldBlock => thread::sleep(Duration::from_millis(10)),
                Err(_) => panic!("Workspace child accept failed"),
            }
        };
        sock.set_nonblocking(false).unwrap();
        sock.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
        sock.set_write_timeout(Some(Duration::from_secs(3))).unwrap();
        let mut raw=Vec::new();
        let head_end=loop {
            assert!(Instant::now()<deadline && raw.len()<16384,"Workspace child header bound");
            let mut b=[0u8;1];
            assert!(sock.read(&mut b).ok()==Some(1),"Workspace child header read");
            raw.push(b[0]);
            if raw.ends_with(b"\r\n\r\n") { break raw.len(); }
        };
        let header=std::str::from_utf8(&raw[..head_end]).expect("fixture header UTF8");
        let mut rows=header.split("\r\n");
        let first=rows.next().unwrap();
        let is_model=step%2==0;
        assert!(first==if is_model {"GET /v1/models HTTP/1.1"}else{"POST /v1/chat/completions HTTP/1.1"},"Workspace child exact route");
        let mut lengths=Vec::new(); let mut hosts=Vec::new();
        for row in rows.filter(|line|!line.is_empty()) {
            let (name,value)=row.split_once(':').expect("fixture header shape");
            let value=value.trim();
            if name.eq_ignore_ascii_case("Content-Length") { lengths.push(value.parse::<usize>().expect("fixture length")); }
            if name.eq_ignore_ascii_case("Host") { hosts.push(value.to_owned()); }
            assert!(!name.eq_ignore_ascii_case("Transfer-Encoding") && !name.eq_ignore_ascii_case("Authorization"),"Workspace child unexpected header");
        }
        assert!(hosts==vec![format!("127.0.0.1:{port}")],"Workspace child exact host");
        let (media,body)=if is_model {
            assert!(lengths.is_empty()||lengths==vec![0],"Workspace child GET body");
            ("application/json",json!({"data":[{"id":WORKSPACE_ALIAS}]}).to_string())
        } else {
            assert!(lengths.len()==1 && (1..=16384).contains(&lengths[0]),"Workspace child body bound");
            let mut bytes=vec![0u8;lengths[0]];
            let mut offset=0;
            while offset<bytes.len() {
                assert!(Instant::now()<deadline,"Workspace child body deadline");
                let got=sock.read(&mut bytes[offset..]).expect("fixture body read");
                assert!(got>0,"Workspace child incomplete body");
                offset+=got;
            }
            let payload=super::super::unique_json_object(&bytes).expect("fixture body JSON");
            assert!(payload["model"]==WORKSPACE_ALIAS && payload["stream"]==true && payload["response_format"]==json!({"type":"json_object"}),"Workspace child fixed payload");
            let messages=payload["messages"].as_array().expect("fixture messages");
            assert!(messages.len()==2 && messages[0]["role"]=="system" && messages[1]["role"]=="user","Workspace child fixed roles");
            let request=super::super::unique_json_object(messages[1]["content"].as_str().expect("fixture literal").as_bytes()).expect("fixture request");
            let observations=request["observations"].as_array().expect("fixture observations");
            let decision=match step {
                1 => { assert!(observations.is_empty()); json!({"list_files":{"call_id":1}}) },
                3 => {
                    assert!(observations.len()==1);
                    let files=observations[0]["files"]["files"].as_array().expect("fixture inventory");
                    let target=files.iter().find(|f|f["basename"]=="report.md").expect("fixture selected target");
                    json!({"read_lines":{"call_id":2,"file_id":target["file_id"],"start_line":1,"end_line":1}})
                },
                5 => {
                    assert!(observations.len()==2);
                    let receipt=observations[1]["read"]["receipt"].clone();
                    assert!(receipt["quote"]=="budget 9\n");
                    json!({"final":{"claims":[{"text":"Synthetic report value 9","citations":[receipt]}]}})
                },
                _=>unreachable!(),
            };
            let start=json!({"id":"fixture-owned","model":WORKSPACE_ALIAS,"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"role":"assistant","content":decision.to_string()},"finish_reason":Value::Null}]});
            let end=json!({"id":"fixture-owned","model":WORKSPACE_ALIAS,"object":"chat.completion.chunk","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]});
            ("text/event-stream",format!("data: {start}\n\ndata: {end}\n\ndata: [DONE]\n\n"))
        };
        let reply=format!("HTTP/1.1 200 OK\r\nContent-Type: {media}\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{body}",body.len());
        let mut offset=0;
        while offset<reply.len() {
            assert!(Instant::now()<deadline,"Workspace child reply deadline");
            let sent=sock.write(&reply.as_bytes()[offset..]).expect("fixture reply");
            assert!(sent>0,"Workspace child incomplete reply");
            offset+=sent;
        }
    }
    // Retain the live listener after all decisions. Only the parent's exact
    // Job reap, never a completed curl alone, ends this server.
    while Instant::now()<deadline {
        assert!(matches!(listener.accept(),Err(e) if e.kind()==std::io::ErrorKind::WouldBlock),"Workspace child unexpected request");
        thread::sleep(Duration::from_millis(20));
    }
}
