"""Hosted Windows-only native WebView2 acceptance against an inert local provider.
No application changes, browser mock, real model, installer, or OS input.
Only fixed categorical output; retained private fixture state until runner disposal.
"""
import argparse
import contextlib
import ctypes as C
from ctypes import wintypes as W
import hashlib
import http.server
import http.client
import ipaddress
import json
import msvcrt
import os
from pathlib import Path
from urllib.parse import urlsplit
import re
import socket
import struct
import threading
import time
import winreg

K = C.WinDLL("kernel32", use_last_error=True)
U = C.WinDLL("user32", use_last_error=True)
I = C.WinDLL("iphlpapi", use_last_error=True)
H = W.HANDLE
DWORD = W.DWORD
SIZE = C.c_size_t
VOID = C.c_void_p

def api(dll, name, result, *args):
    fn = getattr(dll, name)
    fn.restype, fn.argtypes = result, args
    return fn

def require(value):
    if not value:
        raise RuntimeError("Qualification boundary not satisfied")

def wait_until(predicate, seconds=15):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        value = predicate()
        if value:
            return value
        time.sleep(.05)
    raise RuntimeError("Qualification timeout")

def marker(name):
    print("SILENTEXEC_NATIVE_WEBVIEW2_" + name, flush=True)

class Startup(C.Structure):
    _fields_ = [("cb",DWORD),("reserved",W.LPWSTR),("desktop",W.LPWSTR),
        ("title",W.LPWSTR),*[(n,DWORD) for n in
        ("x","y","xsize","ysize","xchars","ychars","fill","flags")],
        ("show",W.WORD),("reserved2",W.WORD),("reservedPtr",VOID),
        ("stdin",H),("stdout",H),("stderr",H)]

class ProcessInfo(C.Structure):
    _fields_ = [("process",H),("thread",H),("pid",DWORD),("tid",DWORD)]

class BasicLimits(C.Structure):
    _fields_ = [("perProcess",C.c_longlong),("perJob",C.c_longlong),
        ("flags",DWORD),("minWS",SIZE),("maxWS",SIZE),("active",DWORD),
        ("affinity",SIZE),("priority",DWORD),("schedule",DWORD)]

class IoCounters(C.Structure):
    _fields_ = [(name,C.c_ulonglong) for name in
        ("readOps","writeOps","otherOps","readBytes","writeBytes","otherBytes")]

class ExtendedLimits(C.Structure):
    _fields_ = [("basic",BasicLimits),("io",IoCounters),("processMemory",SIZE),
        ("jobMemory",SIZE),("peakProcess",SIZE),("peakJob",SIZE)]

class Accounting(C.Structure):
    _fields_ = [(name,C.c_longlong) for name in ("user","kernel","periodUser","periodKernel")] + [
        (name,DWORD) for name in ("pageFaults","total","active","terminated")]

class ProcessEntry(C.Structure):
    _fields_ = [("size",DWORD),("usage",DWORD),("pid",DWORD),("heap",SIZE),
        ("module",DWORD),("threads",DWORD),("parent",DWORD),("priority",C.c_long),
        ("flags",DWORD),("exe",W.WCHAR*260)]

class Tcp4(C.Structure):
    _fields_ = [(name,DWORD) for name in ("state","local","lport","remote","rport","pid")]

class Tcp6(C.Structure):
    _fields_ = [("local",C.c_ubyte*16),("lscope",DWORD),("lport",DWORD),
        ("remote",C.c_ubyte*16),("rscope",DWORD),("rport",DWORD),
        ("state",DWORD),("pid",DWORD)]

class UserObjectFlags(C.Structure):
    _fields_ = [("inherit",W.BOOL),("reserved",W.BOOL),("flags",DWORD)]

create_job=api(K,"CreateJobObjectW",H,VOID,W.LPCWSTR)
set_job=api(K,"SetInformationJobObject",W.BOOL,H,C.c_int,VOID,DWORD)
query_job=api(K,"QueryInformationJobObject",W.BOOL,H,C.c_int,VOID,DWORD,C.POINTER(DWORD))
assign_job=api(K,"AssignProcessToJobObject",W.BOOL,H,H)
is_job=api(K,"IsProcessInJob",W.BOOL,H,H,C.POINTER(W.BOOL))
terminate_job=api(K,"TerminateJobObject",W.BOOL,H,W.UINT)
close=api(K,"CloseHandle",W.BOOL,H)
create_process=api(K,"CreateProcessW",W.BOOL,W.LPCWSTR,W.LPWSTR,VOID,VOID,W.BOOL,DWORD,
                   VOID,W.LPCWSTR,C.POINTER(Startup),C.POINTER(ProcessInfo))
resume=api(K,"ResumeThread",DWORD,H)
wait_handle=api(K,"WaitForSingleObject",DWORD,H,DWORD)
terminate_process=api(K,"TerminateProcess",W.BOOL,H,W.UINT)
open_process=api(K,"OpenProcess",H,DWORD,W.BOOL,DWORD)
image_path=api(K,"QueryFullProcessImageNameW",W.BOOL,H,DWORD,W.LPWSTR,C.POINTER(DWORD))
get_tcp=api(I,"GetExtendedTcpTable",DWORD,VOID,C.POINTER(DWORD),W.BOOL,DWORD,C.c_int,DWORD)
station=api(U,"GetProcessWindowStation",H)
object_info=api(U,"GetUserObjectInformationW",W.BOOL,H,C.c_int,VOID,DWORD,C.POINTER(DWORD))
input_desktop=api(U,"OpenInputDesktop",H,DWORD,W.BOOL,DWORD)
close_desktop=api(U,"CloseDesktop",W.BOOL,H)
create_file=api(K,"CreateFileW",H,W.LPCWSTR,DWORD,DWORD,VOID,DWORD,DWORD,H)

current_process=api(K,"GetCurrentProcess",H)
snapshot=api(K,"CreateToolhelp32Snapshot",H,DWORD,DWORD)
process_first=api(K,"Process32FirstW",W.BOOL,H,C.POINTER(ProcessEntry))
process_next=api(K,"Process32NextW",W.BOOL,H,C.POINTER(ProcessEntry))

def direct_child(pid):
    h=snapshot(2,0)
    require(h not in (None,C.c_void_p(-1).value))
    try:
        entry=ProcessEntry()
        entry.size=C.sizeof(entry)
        require(process_first(h,C.byref(entry)))
        while True:
            if entry.pid==pid:
                return entry.parent==os.getpid()
            if not process_next(h,C.byref(entry)):
                return False
    finally:
        require(close(h))

class FixtureWatchdog:
    # Own only this isolated hosted qualification process and its future
    # children. A nested app job additionally restricts each app generation.
    # Fail closed if host job constraints prevent assignment.
    def __init__(self):
        self.done=threading.Event()
        self.job=create_job(None,None)
        require(self.job)
        limits=ExtendedLimits()
        limits.basic.flags=0x2000|0x8|0x200
        limits.basic.active=48
        limits.jobMemory=5*1024**3
        require(set_job(self.job,9,C.byref(limits),C.sizeof(limits)))
        require(assign_job(self.job,current_process()))
        require(self.contains(current_process()))
        self.thread=threading.Thread(target=self.watch,daemon=True)
        self.thread.start()
        marker("OWNED_FIXTURE_WATCHDOG_ARMED")
    def contains(self,h):
        yes=W.BOOL()
        return bool(is_job(h,self.job,C.byref(yes)) and yes.value
                    and wait_handle(h,0)==258)
    def watch(self):
        if not self.done.wait(300):
            marker("HOLD")
            # Includes the watchdog's own process; never use a PID lookup.
            terminate_job(self.job,1)
            os._exit(1) # Closing our last non-inherited handle kills own job.
    def finish(self):
        def only_self():
            value=Accounting()
            require(query_job(self.job,1,C.byref(value),C.sizeof(value),None))
            return value.active==1
        wait_until(only_self,5)
        self.done.set()
        self.thread.join(timeout=2)
        require(not self.thread.is_alive())
        marker("OWNED_FIXTURE_CHILDREN_DRAINED")
        # Keep the non-inherited KILL_ON_JOB_CLOSE handle until process exit.

def preflight():
    require(os.name=="nt" and struct.calcsize("P")==8 and os.environ.get("GITHUB_ACTIONS")=="true"
            and os.environ.get("RUNNER_ENVIRONMENT")=="github-hosted")
    flags=UserObjectFlags()
    require(station() and object_info(station(),1,C.byref(flags),C.sizeof(flags),None)
            and flags.flags & 1)
    desk=input_desktop(0,False,1)  # DESKTOP_READOBJECTS only, never switch desktops.
    require(desk)
    require(close_desktop(desk))
    reg=r"Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"
    versions=[]
    for hive,key in ((winreg.HKEY_LOCAL_MACHINE,r"SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"),(winreg.HKEY_CURRENT_USER,reg)):
        try:
            with winreg.OpenKey(hive,key,0,winreg.KEY_READ) as handle:
                value,kind=winreg.QueryValueEx(handle,"pv")
            if kind==winreg.REG_SZ and re.fullmatch(r"\d+\.\d+\.\d+\.\d+",value) and value!="0.0.0.0":
                if hive==winreg.HKEY_LOCAL_MACHINE:
                    versions.append(value)
        except FileNotFoundError:
            continue
    require(len(versions)==1)
    # Require the runner's existing machine-level runtime; no profile or
    # registry modification and no installation fallback.
    runtime=Path(os.environ["ProgramFiles(x86)"])/"Microsoft"/"EdgeWebView"/"Application"/versions[0]/"msedgewebview2.exe"
    require(runtime.is_file() and runtime.resolve()==runtime)
    marker("RUNTIME_AND_INTERACTIVE_PREFLIGHT_PASS")
    marker("RUNTIME_VERSION "+versions[0])
    return runtime

def process_image(handle):
    out=C.create_unicode_buffer(32768)
    n=DWORD(len(out))
    require(image_path(handle,0,out,C.byref(n)) and 0<n.value<len(out))
    return Path(out.value)

def all_tcp():
    # Both address families, fixed 4 MiB allocation maximum, no shell process.
    for af,kind in ((socket.AF_INET,Tcp4),(socket.AF_INET6,Tcp6)):
        size=DWORD(0)
        require(get_tcp(None,C.byref(size),False,af,5,0)==122 and 4<=size.value<=4*1024*1024)
        for _ in range(3):
            buf=C.create_string_buffer(size.value)
            result=get_tcp(buf,C.byref(size),False,af,5,0)
            if result==122:
                require(4<=size.value<=4*1024*1024)
                continue
            require(result==0)
            count=DWORD.from_buffer_copy(buf).value
            require(4+count*C.sizeof(kind)<=len(buf))
            for index in range(count):
                row=kind.from_buffer_copy(buf,4+index*C.sizeof(kind))
                def addr(value):
                    raw=struct.pack("<I",value) if af==socket.AF_INET else bytes(value)
                    return str(ipaddress.ip_address(raw))
                yield (row.state,addr(row.local),socket.ntohs(row.lport & 0xffff),
                       addr(row.remote),socket.ntohs(row.rport & 0xffff),row.pid)
            break
        else:
            raise RuntimeError("TCP table unstable")

def listeners(port):
    return [r for r in all_tcp() if r[0]==2 and r[2]==port]

def established_pair(client_port,server_port,client_pid,server_pid):
    rows=list(all_tcp())
    a=(5,"127.0.0.1",client_port,"127.0.0.1",server_port,client_pid)
    b=(5,"127.0.0.1",server_port,"127.0.0.1",client_port,server_pid)
    return rows.count(a)==1 and rows.count(b)==1

class OwnedApp:
    def __init__(self,exe,env,workdir,runtime):
        self.exe=exe
        self.runtime=runtime
        self.curl=Path(env["SystemRoot"])/"System32"/"curl.exe"
        self.job=create_job(None,None)
        self.pi=ProcessInfo()
        self.assigned=False
        require(self.job)
        try:
            limits=ExtendedLimits()
            limits.basic.flags=0x2000|0x8|0x200 # close kill, active count, job memory; no breakaway.
            limits.basic.active=32
            limits.jobMemory=3*1024**3
            require(set_job(self.job,9,C.byref(limits),C.sizeof(limits)))
            si=Startup()
            si.cb=C.sizeof(si)
            env_block=C.create_unicode_buffer("\0".join(f"{k}={v}" for k,v in sorted(env.items(),key=lambda x:x[0].upper()))+"\0\0")
            require(create_process(str(exe),C.create_unicode_buffer('"'+str(exe)+'"'),
                None,None,False,0x4|0x400|0x08000000,None if not env else env_block,str(workdir),C.byref(si),C.byref(self.pi)))
            require(self.pi.pid and self.pi.process and self.pi.thread)
            require(os.path.normcase(str(process_image(self.pi.process)))==os.path.normcase(str(exe)))
            require(assign_job(self.job,self.pi.process))
            self.assigned=True
            require(self.contains(self.pi.process))
            require(resume(self.pi.thread)==1)
            require(close(self.pi.thread))
            self.pi.thread=None
        except BaseException:
            self.finish()
            raise

    def contains(self,handle):
        yes=W.BOOL()
        return bool(is_job(handle,self.job,C.byref(yes)) and yes.value
                    and wait_handle(handle,0)==258)

    @contextlib.contextmanager
    def member(self,pid,expected):
        handle=open_process(0x1000|0x100000,False,pid)
        require(handle)
        try:
            require(self.contains(handle))
            require(process_image(handle)==expected)
            yield handle
            require(self.contains(handle))
        finally:
            require(close(handle))

    def active(self):
        value=Accounting()
        require(query_job(self.job,1,C.byref(value),C.sizeof(value),None))
        return value.active

    def finish(self):
        if not self.job:
            return
        try:
            if self.pi.process:
                if self.assigned:
                    require(terminate_job(self.job,1))
                elif wait_handle(self.pi.process,0)==258:
                    # Only the exact process we created suspended, never a PID lookup.
                    require(terminate_process(self.pi.process,1))
                require(wait_handle(self.pi.process,15000)==0)
            wait_until(lambda:self.active()==0,15)
        finally:
            if self.pi.thread:
                close(self.pi.thread)
                self.pi.thread=None
            if self.pi.process:
                close(self.pi.process)
                self.pi.process=None
            require(close(self.job))
            self.job=None

    def cdp_pid(self,port):
        require(self.contains(self.pi.process))
        rows=listeners(port)
        if not rows:
            return None
        require(any(r[1]=="127.0.0.1" for r in rows))
        require(all(r[1] in ("127.0.0.1","::1") for r in rows))
        pids={r[5] for r in rows}
        require(len(pids)==1)
        pid=next(iter(pids))
        with self.member(pid,self.runtime):
            return pid

def reserve_cdp():
    with socket.socket(socket.AF_INET,socket.SOCK_STREAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET,socket.SO_EXCLUSIVEADDRUSE,1)
        sock.bind(("127.0.0.1",0))
        p=sock.getsockname()[1]
    require(p!=11434 and not listeners(p))
    return p

@contextlib.contextmanager
def held_image(path,expected):
    # Native read-sharing hold preserves exact compiled image until job teardown.
    h=create_file(str(path),0x80000000,1,None,3,0x00200000,None)
    require(h not in (None,C.c_void_p(-1).value))
    try:
        fd=msvcrt.open_osfhandle(h,os.O_RDONLY|os.O_BINARY)
    except BaseException:
        close(h)
        raise
    with os.fdopen(fd,"rb") as f:
        def digest():
            f.seek(0)
            return hashlib.file_digest(f,"sha256").hexdigest()
        original=digest()
        require(original==expected)
        yield
        require(digest()==original)

MODEL="fixture-chat:2b"
LEGACY="fixture-agent:1b"
OTHER="fixture-other:1b"
PROBE="Reply briefly to this synthetic connectivity test."
FIRST="Fixture first turn"
SECOND="Fixture follow-up"
A1="Fixture answer one"
A2="Fixture answer two"

def message(role,text):
    return {"role":role,"content":text}

def unique_pairs(pairs):
    result={}
    for key,value in pairs:
        require(key not in result)
        result[key]=value
    return result

class Provider(http.server.ThreadingHTTPServer):
    daemon_threads=False
    block_on_close=True
    allow_reuse_address=False
    def server_bind(self):
        self.socket.setsockopt(socket.SOL_SOCKET,socket.SO_EXCLUSIVEADDRUSE,1)
        super().server_bind()
    def __init__(self):
        self.guard=threading.Lock()
        self.workers=threading.BoundedSemaphore(4)
        self.owner=None
        self.calls=[]
        self.failed=False
        self.release=[threading.Event(),threading.Event()]
        self.expected=[("GET","/api/tags",None)]
        for messages in ([message("user",PROBE)],[message("user",FIRST)],
                         [message("user",FIRST),message("assistant",A1),message("user",SECOND)]):
            self.expected.extend([("GET","/api/tags",None),("POST","/api/show",{"model":MODEL}),
                 ("POST","/api/chat",{"model":MODEL,"messages":messages,"stream":True,
                     "options":{"num_ctx":4096,"num_predict":512}})])
        require(not listeners(11434))
        super().__init__(("127.0.0.1",11434),Handler)
        require(listeners(11434)==[(2,"127.0.0.1",11434,"0.0.0.0",0,os.getpid())])
    def count(self,n):
        with self.guard:
            require(not self.failed and len(self.calls)==n)
    def process_request(self,request,address):
        if not self.workers.acquire(blocking=False):
            self.fail()
            self.shutdown_request(request)
            return
        try:
            super().process_request(request,address)
        except BaseException:
            self.workers.release()
            raise
    def process_request_thread(self,request,address):
        try:
            super().process_request_thread(request,address)
        finally:
            self.workers.release()
    @contextlib.contextmanager
    def peer(self,peer):
        owner=self.owner
        require(owner is not None and peer[0]=="127.0.0.1")
        require(listeners(11434)==[(2,"127.0.0.1",11434,"0.0.0.0",0,os.getpid())])
        rows=[r for r in all_tcp() if r[0]==5 and r[1:5]==("127.0.0.1",peer[1],"127.0.0.1",11434)]
        require(len(rows)==1)
        pid=rows[0][5]
        with owner.member(pid,owner.curl):
            require(self.owner is owner and established_pair(peer[1],11434,pid,os.getpid()))
            yield (owner,pid)
    def admit(self,method,path,body,peer,identity):
        with self.peer(peer) as current:
            require(current==identity)
            with self.guard:
                index=len(self.calls)
                require(not self.failed and index<len(self.expected) and
                        (method,path,body)==self.expected[index])
                self.calls.append((method,path))
                return index
    def fail(self):
        with self.guard:
            self.failed=True
    def handle_error(self,*_):
        self.fail()

class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version="HTTP/1.1"
    def log_message(self,*_):
        pass
    def setup(self):
        super().setup()
        self.connection.settimeout(15)
        # Before BaseHTTPRequestHandler reads request headers or body.
        with self.server.peer(self.client_address) as identity:
            self.identity=identity
    def verify_peer(self):
        with self.server.peer(self.client_address) as identity:
            require(identity==self.identity)
    def frame(self,text,done):
        d={"model":MODEL,"message":message("assistant",text),"done":done}
        if done:
            d["done_reason"]="stop"
        return (json.dumps(d,separators=(",",":"),ensure_ascii=False)+"\n").encode()
    def json_reply(self,obj):
        self.verify_peer()
        b=json.dumps(obj,separators=(",",":")).encode()
        self.send_response(200)
        self.send_header("Content-Type","application/json")
        self.send_header("Content-Length",str(len(b)))
        self.send_header("Connection","close")
        self.end_headers()
        self.wfile.write(b)
        self.close_connection=True
    def chunk(self,data):
        self.verify_peer()
        self.wfile.write(("%x\r\n"%len(data)).encode()+data+b"\r\n")
        self.wfile.flush()
    def handle_request(self):
        try:
            require(self.headers.get_all("Host",[])==["127.0.0.1:11434"]
                and not self.headers.get_all("Authorization",[]) and not self.headers.get_all("Cookie",[])
                and not self.headers.get_all("Transfer-Encoding",[]))
            self.verify_peer()
            require(len(self.headers.get_all("Content-Length",[]))<=1)
            size=int(self.headers.get("Content-Length","0"))
            require(0<=size<=8192 and (self.command!="POST" or self.headers.get("Content-Type")=="application/json"))
            body=json.loads(self.rfile.read(size),object_pairs_hook=unique_pairs) if size else None
            index=self.server.admit(self.command,self.path,body,self.client_address,self.identity)
            if self.path=="/api/tags":
                self.json_reply({"models":[{"name":tag,"model":tag,"size":1,"digest":"a"*64}
                    for tag in (MODEL,OTHER)]})
            elif self.path=="/api/show":
                self.json_reply({"details":{"format":"gguf"},"model_info":{"fixture":1},
                                   "capabilities":["completion"]})
            else:
                self.verify_peer()
                self.send_response(200)
                self.send_header("Content-Type","application/x-ndjson")
                self.send_header("Transfer-Encoding","chunked")
                self.send_header("Connection","close")
                self.end_headers()
                if index==3:
                    self.chunk(self.frame("Synthetic probe complete",False))
                    self.chunk(self.frame("",True))
                else:
                    turn={6:0,9:1}[index]
                    self.chunk(self.frame("Fixture answer ",False))
                    require(self.server.release[turn].wait(20))
                    self.chunk(self.frame(("one","two")[turn],True))
                self.verify_peer()
                self.wfile.write(b"0\r\n\r\n")
                self.wfile.flush()
                self.close_connection=True
        except BaseException:
            self.server.fail()
            self.close_connection=True
    do_GET=handle_request
    do_POST=handle_request

    def send_error(self,*args,**kwargs):
        self.server.fail()
        self.close_connection=True

def write_json(path,value):
    with path.open("x",encoding="utf-8") as f:
        json.dump(value,f,separators=(",",":"))

def sandbox(root):
    require(root.is_absolute() and not root.exists() and root.parent.is_dir()
            and root.parent.resolve()==root.parent)
    for p in [root.parent,*root.parent.parents]:
        require(not (p.stat().st_file_attributes & 0x400))
    root.mkdir()
    for n in ("home","local","roaming","temp","work","wv-first","wv-second"):
        (root/n).mkdir()
    config=root/"local"/"silent-exec"
    config.mkdir()
    write_json(config/"config.json", {"language":"en","mode":"dry_run","backend":"ollama",
        "ollama_url":"https://fixture-agent.invalid","ollama_model":LEGACY,"safe_mode":True,
        "fast_router_enabled":True})
    write_json(config/"local-chat-history.json",{"next_id":2,"sessions":[
        {"id":1,"title":"Fixture other conversation","messages":[
            message("user","Fixture unrelated question"),message("assistant","Fixture unrelated answer")]},
        {"id":2,"title":"Fixture current conversation","messages":[]}]})
    write_json(config/"agent-task-summaries.json",{"next_id":0,"records":[]})
    return config

def environment(root,port,profile):
    system=Path(os.environ["SystemRoot"])
    require(system.is_absolute() and (system/"System32").is_dir())
    # No inherited GitHub/Python/SSH/token/proxy/app credentials or flags.
    return {"SystemRoot":str(system),"WINDIR":str(system),"PATH":str(system/"System32")+";"+str(system),
        "SystemDrive":system.drive,"ProgramFiles(x86)":os.environ["ProgramFiles(x86)"],
        "ProgramFiles":os.environ["ProgramFiles"],"COMSPEC":str(system/"System32"/"cmd.exe"),
        "LOCALAPPDATA":str(root/"local"),"APPDATA":str(root/"roaming"),"USERPROFILE":str(root/"home"),
        "HOME":str(root/"home"),"TEMP":str(root/"temp"),"TMP":str(root/"temp"),
        "WEBVIEW2_USER_DATA_FOLDER":str(root/profile),
        "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS":f"--remote-debugging-port={port} --remote-debugging-address=127.0.0.1"}

def ipc(page,command,args=None):
    return page.evaluate("([c,a]) => window.__TAURI__.core.invoke(c,a)",[command,args or {}])

def nav(page,label):
    page.get_by_role("navigation",name="Workspaces").get_by_role("button",name=label,exact=True).click()

def selected_model(page,tag):
    require(ipc(page,"local_chat_model_selected")==tag)

def durable(config):
    return json.loads((config/"local-chat-history.json").read_text(encoding="utf-8"))

def read_bytes(config,name):
    return (config/name).read_bytes()

APP_ORIGINS=("http://tauri.localhost/","https://tauri.localhost/","http://tauri.localhost/index.html","https://tauri.localhost/index.html")

def direct_ws(owner,port,pid):
    # No HTTP proxy, DNS, redirects or browser-discovery URL. Authenticate
    # both live TCP endpoints against held process handles before sending.
    with owner.member(pid,owner.runtime),socket.socket(socket.AF_INET,socket.SOCK_STREAM) as sock:
        sock.settimeout(5)
        sock.connect(("127.0.0.1",port))
        local=sock.getsockname()
        require(local[0]=="127.0.0.1" and sock.getpeername()==("127.0.0.1",port))
        require(owner.cdp_pid(port)==pid and established_pair(local[1],port,os.getpid(),pid))
        sock.sendall(f"GET /json/version HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n".encode("ascii"))
        with http.client.HTTPResponse(sock) as response:
            response.begin()
            require(response.status==200 and response.headers.get_content_type()=="application/json"
                and response.headers.get("Content-Encoding") in (None,"identity")
                and response.headers.get("Transfer-Encoding") is None)
            sizes=response.headers.get_all("Content-Length",[])
            require(len(sizes)==1 and re.fullmatch(r"[1-9][0-9]{0,4}",sizes[0]))
            n=int(sizes[0])
            require(n<=16384)
            raw=response.read(n)
            require(len(raw)==n)
        obj=json.loads(raw,object_pairs_hook=unique_pairs)
        require(isinstance(obj,dict))
        ws=obj.get("webSocketDebuggerUrl")
        require(isinstance(ws,str) and re.fullmatch(
            rf"ws://127\.0\.0\.1:{port}/devtools/browser/[0-9a-fA-F]{{8}}-[0-9a-fA-F]{{4}}-[0-9a-fA-F]{{4}}-[0-9a-fA-F]{{4}}-[0-9a-fA-F]{{12}}",ws))
        require(owner.cdp_pid(port)==pid)
        return ws

class OwnedDriver:
    def __init__(self,p,watchdog):
        from playwright._impl._driver import compute_driver_executable
        import playwright
        package=Path(playwright.__file__).parent.resolve()
        executable,entrypoint=map(Path,compute_driver_executable())
        require(executable==package/"driver"/"node.exe" and entrypoint==package/"driver"/"package"/"cli.js"
            and executable.resolve()==executable and entrypoint.resolve()==entrypoint
            and executable.is_file() and entrypoint.is_file())
        # Verified against the pinned v1.62.0 PipeTransport implementation:
        # direct asyncio child launched with exact executable and pipe transport.
        self.pid=p._impl_obj._connection._transport._proc.pid
        require(self.pid and direct_child(self.pid))
        self.handle=open_process(0x1000|0x100000,False,self.pid)
        require(self.handle)
        self.watchdog=watchdog
        self.executable=executable
        self.verify()
    def verify(self):
        require(self.watchdog.contains(self.handle) and direct_child(self.pid)
            and os.path.normcase(str(process_image(self.handle)))==os.path.normcase(str(self.executable)))
    def connected(self,owner,port,pid):
        self.verify()
        require(owner.cdp_pid(port)==pid)
        with owner.member(pid,owner.runtime):
            rows=[r for r in all_tcp() if r[0]==5 and r[1]=="127.0.0.1"
                and r[3:6]==("127.0.0.1",port,self.pid)]
            require(len(rows)==1 and established_pair(rows[0][2],port,self.pid,pid))
    def close(self):
        require(close(self.handle))
        self.handle=None

def get_page(p,owner,port,driver):
    pid=wait_until(lambda:owner.cdp_pid(port),30)
    # WebSocket handshake necessarily precedes tuple verification. This
    # qualification assumes a trusted disposable nonhostile runner and
    # never sends product UI commands until the live tuple is proven.
    with owner.member(pid,owner.runtime):
        driver.verify()
        ws=direct_ws(owner,port,pid)
        browser=p.chromium.connect_over_cdp(ws,timeout=15000)
        driver.connected(owner,port,pid)
    require(len(browser.contexts)==1)
    pages=browser.contexts[0].pages
    require(len(pages)==1)
    page=pages[0]
    page.wait_for_url(lambda url:url in APP_ORIGINS,timeout=15000)
    page.wait_for_function("typeof window.__TAURI__?.core?.invoke === 'function'",timeout=15000)
    require(page.evaluate("typeof window.__TAURI__?.core?.invoke")=="function")
    require(page.evaluate("typeof window.__fixtureCalls")=="undefined")
    return browser,page,pid

def assert_page_owner(owner,port,pid,page,driver):
    driver.connected(owner,port,pid)
    require(page.url in APP_ORIGINS)

def acceptance(p,provider,root,config,exe,runtime,driver):
    from playwright.sync_api import expect
    config_before=read_bytes(config,"config.json")
    agent_before=read_bytes(config,"agent-task-summaries.json")
    history_before=read_bytes(config,"local-chat-history.json")
    port=reserve_cdp()
    owner=OwnedApp(exe,environment(root,port,"wv-first"),root/"work",runtime)
    provider.owner=owner
    try:
        browser,page,pid=get_page(p,owner,port,driver)
        marker("FIRST_DRIVER_OWNED_CDP_TUPLE_PROVEN")
        page.set_default_timeout(10000)
        errors=[]
        unexpected_requests=[]
        def record_request(request):
            url=urlsplit(request.url)
            if not (url.scheme in ("data","blob") or (url.scheme in ("http","https") and url.hostname in ("tauri.localhost","ipc.localhost"))):
                unexpected_requests.append(True)
        page.on("request",record_request)
        page.on("pageerror",lambda _:errors.append(True))
        expect(page.get_by_role("heading",name="Chat",exact=True)).to_be_visible(timeout=15000)
        expect(page.get_by_role("heading",name="Chat",exact=True).locator("xpath=../..").get_by_text(LEGACY,exact=True)).to_be_visible()
        selected_model(page,LEGACY)
        require(ipc(page,"get_app_config")["ollama_url"]=="https://fixture-agent.invalid")
        require(len(ipc(page,"local_chat_list"))==2)
        provider.count(0)
        assert_page_owner(owner,port,pid,page,driver)
        marker("ACTUAL_TAURI_STARTUP_ZERO_PROVIDER_CALLS")
        nav(page,"Models")
        expect(page.locator("main").get_by_text("Selected chat model",exact=True).locator("xpath=..").get_by_text(LEGACY,exact=True)).to_be_visible()
        provider.count(0)
        page.get_by_role("button",name="Refresh list",exact=True).click()
        row=page.get_by_role("heading",name="Discovered models",exact=False).locator("xpath=../..").get_by_text(MODEL,exact=True).locator("xpath=../../..")
        expect(row.get_by_role("button",name="Select",exact=True)).to_be_enabled()
        provider.count(1)
        row.get_by_role("button",name="Select",exact=True).click()
        expect(row.get_by_role("button",name="Selected",exact=True)).to_be_visible()
        selected_model(page,MODEL)
        # Deliberately mismatched real IPC request: no provider call.
        require(page.evaluate("""async tag => {
            try { await window.__TAURI__.core.invoke('local_chat_model_test',{expectedModel:tag,requestId:77}); return false; }
            catch (_) { return true; }
        }""",OTHER))
        provider.count(1)
        page.get_by_role("button",name="Test",exact=True).click()
        expect(page.get_by_text("Fixed-loopback Chat returned a complete text exchange.",exact=False)).to_be_visible(timeout=20000)
        provider.count(4)
        require(read_bytes(config,"local-chat-history.json")==history_before)
        require(read_bytes(config,"config.json")==config_before and read_bytes(config,"agent-task-summaries.json")==agent_before)
        assert_page_owner(owner,port,pid,page,driver)
        marker("ACTUAL_MODEL_TEST_BOUND_SCRATCH_RECEIPT")
        nav(page,"Chat")
        page.get_by_role("button",name="Fixture current conversation",exact=True).click()
        trust=page.get_by_role("checkbox",name=re.compile("I trust the Ollama server on this computer"))
        trust.check()
        for turn,(question,answer) in enumerate(((FIRST,A1),(SECOND,A2))):
            assert_page_owner(owner,port,pid,page,driver)
            before=read_bytes(config,"local-chat-history.json")
            page.get_by_role("textbox",name="Message",exact=True).fill(question)
            page.get_by_role("button",name="Send",exact=True).click()
            provisional=page.locator('[aria-label="Provisional unsaved reply"]')
            expect(provisional.get_by_text("Fixture answer ",exact=False)).to_be_visible(timeout=20000)
            require(read_bytes(config,"local-chat-history.json")==before)
            provider.release[turn].set()
            expect(page.get_by_text(answer,exact=True)).to_be_visible(timeout=20000)
            expect(provisional).to_have_count(0)
            provider.count(7+turn*3)
            # Exact pinned registry increments only ordinary Chat tickets from 1.
            # Probe's registry is separate; two UI sends yield request IDs 1 and 2.
            ticket={"session_id":2,"request_id":turn+1}
            result=ipc(page,"local_chat_stream_receipt",{"ticket":ticket})
            require(result=={"ticket":ticket,"outcome":"committed"})
            assert_page_owner(owner,port,pid,page,driver)
        saved=durable(config)
        require(saved["sessions"][0]["messages"]==[message("user","Fixture unrelated question"),message("assistant","Fixture unrelated answer")])
        require(saved["sessions"][1]["messages"]==[message("user",FIRST),message("assistant",A1),
            message("user",SECOND),message("assistant",A2)])
        marker("ACTUAL_CHAT_CHANNEL_TWO_COMMITTED_RECEIPTS_CONTEXT")
        nav(page,"Agent")
        expect(page.get_by_role("heading",name="Agent Workspace",exact=True)).to_be_visible()
        page.get_by_role("textbox",name="Task goal").fill("Fixture held draft")
        expect(page.get_by_role("button",name="Start task",exact=True)).to_be_disabled()
        require(ipc(page,"list_agent_history")==[])
        require(read_bytes(config,"agent-task-summaries.json")==agent_before and read_bytes(config,"config.json")==config_before)
        provider.count(10)
        require(not errors and not unexpected_requests)
        marker("ACTUAL_AGENT_HELD_AND_SEPARATE_HISTORY")
        # Do not use window Close or native shortcuts; terminate own job only.
    finally:
        owner.finish()
        provider.owner=None
        require(not listeners(port))
        marker("OWNED_FIRST_JOB_EXIT_VERIFIED")
    # New process and fresh WebView profile, same isolated Chat disk store.
    port=reserve_cdp()
    owner=OwnedApp(exe,environment(root,port,"wv-second"),root/"work",runtime)
    provider.owner=owner
    try:
        browser,page,pid=get_page(p,owner,port,driver)
        marker("RESTART_DRIVER_OWNED_CDP_TUPLE_PROVEN")
        page.set_default_timeout(10000)
        expect(page.get_by_role("heading",name="Chat",exact=True)).to_be_visible(timeout=15000)
        expect(page.get_by_text(A2,exact=True)).to_be_visible(timeout=15000)
        require(ipc(page,"local_chat_model_selected")==LEGACY)
        require(durable(config)==saved)
        require(read_bytes(config,"agent-task-summaries.json")==agent_before and read_bytes(config,"config.json")==config_before)
        provider.count(10)
        assert_page_owner(owner,port,pid,page,driver)
        marker("ACTUAL_RESTART_PERSISTENCE_NO_PROVIDER")
    finally:
        owner.finish()
        provider.owner=None
        require(not listeners(port))
        marker("OWNED_RESTART_JOB_EXIT_VERIFIED")

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("--preflight",action="store_true")
    parser.add_argument("--exe",type=Path)
    parser.add_argument("--root",type=Path)
    parser.add_argument("--sha256")
    args=parser.parse_args()
    runtime=preflight()
    if args.preflight:
        return
    require(args.exe and args.root and args.sha256 and re.fullmatch(r"[0-9a-f]{64}",args.sha256) and args.exe.is_absolute() and args.exe.is_file()
            and not args.exe.is_symlink() and args.exe.resolve()==args.exe
            and args.exe.name=="silent-exec-desktop.exe" and not (args.exe.stat().st_file_attributes & 0x400))
    watchdog=FixtureWatchdog()
    config=sandbox(args.root)
    # PipeTransport copies the current environment. Replace it rather than
    # attempting to enumerate proxy names, Node flags or credential variables.
    clean=environment(args.root,0,"wv-first")
    del clean["WEBVIEW2_USER_DATA_FOLDER"],clean["WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS"]
    os.environ.clear()
    os.environ.update(clean)
    provider=Provider()
    thread=threading.Thread(target=provider.serve_forever,daemon=False)
    thread.start()
    try:
        from playwright.sync_api import sync_playwright
        with held_image(args.exe,args.sha256),sync_playwright() as p:
            driver=OwnedDriver(p,watchdog)
            try:
                acceptance(p,provider,args.root,config,args.exe,runtime,driver)
            finally:
                driver.close()
    finally:
        for e in provider.release:
            e.set()
        provider.shutdown()
        provider.server_close() # joins all tracked non-daemon handler workers
        thread.join(timeout=5)
        require(not thread.is_alive() and not listeners(11434))
    # Check only after acceptance is closed, workers drained and no listener.
    provider.count(10)
    marker("PROVIDER_WORKERS_DRAINED_EXACT_TEN")
    watchdog.finish()
    marker("PASS_ACTUAL_SYNTHETIC_PROVIDER_NO_RELEASE")

if __name__=="__main__":
    try:
        main()
    except BaseException:
        marker("HOLD")
        raise SystemExit(1)
