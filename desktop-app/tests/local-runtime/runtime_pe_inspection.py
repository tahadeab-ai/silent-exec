#!/usr/bin/env python3
"""One exact hosted runtime-only archive and static PE inventory.
No model, extraction, loading of inspected DLLs, or application launch.
"""
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import sys
import time
import types
import urllib.error
import urllib.parse
import urllib.request
import zipfile

BRANCH="refs/heads/qual/desktop-runtime-pe-b13368-11db6e8b-v2"
GATE="SILENTEXEC_RUNTIME_PE_ONLY"
WORKER="SILENTEXEC_RUNTIME_PE_INTERNAL"
ROOT_ENV="SILENTEXEC_RUNTIME_PE_ROOT"
PREFIX="silentexec-runtime-pe-"
FROZEN_SIZE=35195
FROZEN_SHA="df8048cb284de15205c2872ff92d51a2c26de2fd6aaeb01f8fcd00f68d058ff1"
PARSER_SIZE=20566
PARSER_SHA="e04e9a412d4ac0fcb8337d3853341544f04d1a9c24da5ef90c0e5e7681be34f3"
RUNTIME={
    "name":"llama-b13368-bin-win-cpu-x64.zip",
    "size":27446602,
    "sha":"6ddc1b22f4d41c191097cb1474e6ccc64d76f006c2b178cb04c61e64cddc103f",
    "magic":b"PK\x03\x04",
    "url":"https://github.com/ggml-org/llama.cpp/releases/download/b13368/llama-b13368-bin-win-cpu-x64.zip",
}
ASSET="https://api.github.com/repos/ggml-org/llama.cpp/releases/assets/890029202"
TAG="https://api.github.com/repos/ggml-org/llama.cpp/git/ref/tags/b13368"
REVISION="7b923e60af99239b876f33c192b736623ab573cf"
META_MAX=256*1024
REPORT_MAX=128*1024
RETAINED=[]
ERROR_CODES=frozenset(["API_SET_CONTRACT_UNRESOLVED","DOWNLOADED_SIZE","DOWNLOAD_DEADLINE","DOWNLOAD_INCOMPLETE","DOWNLOAD_OBSERVATION_HOLD","DOWNLOAD_RETIREMENT_HOLD","EXTERNAL_UNRESOLVED","FIXED_UNCLASSIFIED_HOLD","GITHUB_ACTIONS","GITHUB_REF","GITHUB_RUN_ATTEMPT","HOLD_STATIC_GRAPH_ONLY_NO_DYNAMIC_OR_APISET_HOST_PROOF","HOSTED_GATE","KNOWN_DLL_DIRECTORY","KNOWN_DLL_REGISTRY_BOUND","KNOWN_DLL_REGISTRY_FILE_UNRESOLVED","KNOWN_DLL_REGISTRY_SYSTEM32_PRESENT","MAIN_GATE","METADATA_DUPLICATE","METADATA_LENGTH","METADATA_NONFINITE","METADATA_REDIRECT","METADATA_RESPONSE","METADATA_URL","OFFICIAL_ASSET_PIN","OFFICIAL_TAG_PIN","OWNED_ROOT_GATE","PARSER_SELFTEST_COUNT","PE_AMBIGUOUS_SECTION","PE_AMD64","PE_BOUND_IMPORT","PE_DELAY_IMPORT_UNQUALIFIED","PE_DESCRIPTOR_BOUND","PE_DESCRIPTOR_COUNT","PE_DESCRIPTOR_TERMINATOR","PE_DESCRIPTOR_TRAILING","PE_DIRECTORY_BOUND","PE_DIRECTORY_COUNT","PE_DIRECTORY_PARTIAL","PE_DOS","PE_DUPLICATE_IMPORT_MODULE","PE_EXPORT_BOUND","PE_EXPORT_COUNT","PE_EXPORT_ORDINAL","PE_EXPORT_RVA","PE_FILE_BOUND","PE_FORWARDER","PE_FORWARDER_ORDINAL","PE_GRAPH_BOUND","PE_IAT_DIRECTORY","PE_IAT_MISMATCH","PE_IAT_OVERLAP","PE_IMAGE_BOUND","PE_IMPORT_DESCRIPTOR","PE_IMPORT_SYMBOL_BUDGET","PE_MANIFEST_BOUND","PE_MANIFEST_DATA","PE_MANIFEST_DTD","PE_MANIFEST_NAME","PE_MANIFEST_STRUCTURE","PE_MANIFEST_TYPE","PE_MANIFEST_XML","PE_MEMBER_BOUND","PE_MEMBER_NAME","PE_MEMBER_SIZE","PE_MODULE_NAME","PE_OPTIONAL_BOUND","PE_ORDINAL","PE_REPORT_BOUND","PE_RESOURCE_BOUND","PE_RESOURCE_COUNT","PE_RESOURCE_DIRECTORY","PE_RESOURCE_DUPLICATE","PE_RESOURCE_ID","PE_RESOURCE_NAME_BOUND","PE_RESOURCE_NAME_ORDER","PE_RVA_BOUND","PE_RVA_UNBACKED_OR_AMBIGUOUS","PE_SECTION_RAW","PE_SECTION_VIRTUAL","PE_SELECTED_COUNT","PE_SELECTED_TOTAL","PE_SERVER_MISSING","PE_SIGNATURE","PE_STRING_ASCII","PE_STRING_TERMINATOR","PE_SYMBOL_NAME","PE_THUNK_COUNT","PE_THUNK_EMPTY","PE_THUNK_MISSING","PE_THUNK_RVA","PE_THUNK_TERMINATOR","REGULAR_FILE_GATE","ROOT_NOT_EMPTY","RUNNER_OS","RUNNER_TEMP","RUNTIME_NAMESPACE","SELF_DELAY","SELF_DEVICE_CATEGORY","SELF_DEVICE_NAME","SELF_DEVICE_NEAR","SELF_FORWARD","SELF_MANIFEST","SELF_NEGATIVE_","SELF_NEGATIVE_CATEGORY","SELF_NEGATIVE_bound_chain","SELF_NEGATIVE_bound_directory","SELF_NEGATIVE_bound_timestamp","SELF_NEGATIVE_delay_unqualified","SELF_NEGATIVE_device_import","SELF_NEGATIVE_directory_outside","SELF_NEGATIVE_duplicate_import_module","SELF_NEGATIVE_forwarder_path","SELF_NEGATIVE_iat_extent","SELF_NEGATIVE_iat_overlap","SELF_NEGATIVE_iat_terminator","SELF_NEGATIVE_iat_unbacked","SELF_NEGATIVE_iat_value","SELF_NEGATIVE_import_no_terminator","SELF_NEGATIVE_import_path","SELF_NEGATIVE_machine","SELF_NEGATIVE_manifest_dtd","SELF_NEGATIVE_overlapping_section","SELF_NEGATIVE_partial_directory","SELF_NEGATIVE_resource_cycle","SELF_NEGATIVE_unbacked_thunk","SELF_NORMAL","SILENTEXEC_RUNTIME_PE_INTERNAL","SILENTEXEC_RUNTIME_PE_ONLY","SILENTEXEC_RUNTIME_PE_ROOT","SOURCE_SHA","SOURCE_SIZE","SYSTEM32_PRESENT_UNQUALIFIED","SYSTEM_DIRECTORY_GATE","SYSTEM_DIRECTORY_QUERY","SYSTEM_ROOT","TEMP","TMP","WINDIR","WORKER_GATE"])
class Failure(Exception):pass
def require(ok,category):
    if not ok:raise Failure(category)
def hosted():
    require(sys.platform=="win32" and sys.maxsize>2**32 and
        os.environ.get("GITHUB_ACTIONS")=="true" and os.environ.get("RUNNER_OS")=="Windows" and
        os.environ.get("GITHUB_REF")==BRANCH and os.environ.get("GITHUB_RUN_ATTEMPT")=="1" and
        os.environ.get(GATE)=="1","HOSTED_GATE")
def plain_dir(path):
    info=path.lstat()
    return stat.S_ISDIR(info.st_mode) and not info.st_file_attributes&0x400
def plain_file(path):
    info=path.lstat()
    require(stat.S_ISREG(info.st_mode) and not info.st_file_attributes&0x400 and
            all(plain_dir(p) for p in path.parents) and path.resolve(strict=True)==path,
            "REGULAR_FILE_GATE")
    return info
def root_check(path):
    parent=Path(os.environ["RUNNER_TEMP"])
    require(parent.is_absolute() and path.is_absolute() and path.parent==parent and
            re.fullmatch(PREFIX+r"[0-9a-f]{32}",path.name) is not None and
            all(plain_dir(p) for p in (path,*path.parents)) and path.resolve(strict=True)==path
            and parent.resolve(strict=True)==parent,"OWNED_ROOT_GATE")
    return path
def source(name,size,sha):
    path=Path(__file__).resolve(strict=True).with_name(name)
    info=plain_file(path)
    require(info.st_size==size,"SOURCE_SIZE")
    with path.open("rb") as f:raw=f.read(size+1)
    require(len(raw)==size and hashlib.sha256(raw).hexdigest()==sha and b"\r" not in raw,"SOURCE_SHA")
    module=types.ModuleType("runtime_pe_verified_"+name.replace(".","_"))
    module.__file__=str(path)
    exec(compile(raw,str(path),"exec"),module.__dict__)
    return module
def frozen():
    # Prior exact reviewed helper, used ONLY for bounded download and ZIP
    # metadata/file lock. Its model and executable functions are never called.
    return source("real_gguf_fixture.py",FROZEN_SIZE,FROZEN_SHA)
def parser():
    return source("runtime_pe_parser.py",PARSER_SIZE,PARSER_SHA)
def unique(pairs):
    result={}
    for key,value in pairs:
        require(key not in result,"METADATA_DUPLICATE")
        result[key]=value
    return result
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs):
        raise Failure("METADATA_REDIRECT")
def metadata(url):
    require(url in (ASSET,TAG),"METADATA_URL")
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}),NoRedirect())
    req=urllib.request.Request(url,headers={"Accept":"application/json","Accept-Encoding":"identity",
        "User-Agent":"SilentExec-runtime-static-inspection/1"})
    with opener.open(req,timeout=20) as response:
        require(response.status==200 and response.geturl()==url and
                response.headers.get("Content-Encoding","identity")=="identity","METADATA_RESPONSE")
        length=response.headers.get("Content-Length")
        require(length is None or length.isdecimal() and int(length)<=META_MAX,"METADATA_LENGTH")
        raw=response.read(META_MAX+1)
        require(len(raw)<=META_MAX and (length is None or len(raw)==int(length)),"METADATA_LENGTH")
    def no_constant(_):raise Failure("METADATA_NONFINITE")
    return json.loads(raw.decode("utf-8","strict"),object_pairs_hook=unique,parse_constant=no_constant)
def verify_metadata(asset,tag):
    require(type(asset) is dict and asset.get("id")==890029202 and asset.get("name")==RUNTIME["name"]
        and asset.get("size")==RUNTIME["size"] and asset.get("digest")=="sha256:"+RUNTIME["sha"]
        and asset.get("state")=="uploaded" and asset.get("browser_download_url")==RUNTIME["url"],
        "OFFICIAL_ASSET_PIN")
    require(type(tag) is dict and tag.get("ref")=="refs/tags/b13368" and
        type(tag.get("object")) is dict and tag["object"].get("type")=="commit"
        and tag["object"].get("sha")==REVISION,"OFFICIAL_TAG_PIN")
def download_worker():
    hosted()
    require(os.environ.get(WORKER)=="1" and len(sys.argv)==2 and sys.argv[1]=="--internal-runtime-download",
            "WORKER_GATE")
    root=root_check(Path(os.environ[ROOT_ENV]))
    require(not list(root.iterdir()),"ROOT_NOT_EMPTY")
    verify_metadata(metadata(ASSET),metadata(TAG))
    helper=frozen()
    # Narrow the already reviewed helper's delivery policy: GitHub runtime
    # asset hosts only, no Hugging Face/model host even on a redirect.
    helper.DOWNLOAD_HOSTS=frozenset({"github.com","release-assets.githubusercontent.com"})
    # Single fixed runtime only, no retry, alternate mirror or model pin.
    helper.download(RUNTIME,root/RUNTIME["name"])
    info=plain_file(root/RUNTIME["name"])
    require(info.st_size==RUNTIME["size"],"DOWNLOADED_SIZE")
def one_download(root):
    system=os.environ.get("SystemRoot")
    require(system and Path(system).is_absolute(),"SYSTEM_ROOT")
    env={"SystemRoot":system,"WINDIR":system,"TEMP":str(root),"TMP":str(root),
        "RUNNER_TEMP":str(root.parent),"RUNNER_OS":"Windows","GITHUB_ACTIONS":"true",
        "GITHUB_REF":BRANCH,"GITHUB_RUN_ATTEMPT":"1",GATE:"1",WORKER:"1",ROOT_ENV:str(root)}
    image=Path(sys.executable).resolve(strict=True)
    plain_file(image)
    script=Path(__file__).resolve(strict=True)
    plain_file(script)
    deadline=time.monotonic()+120
    child=subprocess.Popen([str(image),"-I","-B",str(script),"--internal-runtime-download"],
        cwd=root,env=env,shell=False,close_fds=True,creationflags=0x8,
        stdin=subprocess.DEVNULL,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    observed=False
    try:
        remaining=deadline-time.monotonic()
        require(remaining>0,"DOWNLOAD_DEADLINE")
        child.wait(timeout=remaining)
        observed=time.monotonic()<deadline
    except (OSError,subprocess.TimeoutExpired,Failure):
        observed=False
    finally:
        try:alive=child.poll() is None
        except OSError:
            RETAINED.append(child);raise Failure("DOWNLOAD_OBSERVATION_HOLD") from None
        if alive:
            try:child.kill();child.wait(timeout=10)
            except (OSError,subprocess.TimeoutExpired):
                RETAINED.append(child);raise Failure("DOWNLOAD_RETIREMENT_HOLD") from None
    require(observed and child.returncode==0,"DOWNLOAD_INCOMPLETE")
    require({p.name for p in root.iterdir()}=={RUNTIME["name"]},"RUNTIME_NAMESPACE")
def system_directory():
    # Only trusted Windows OS API query, never loads an inspected executable
    # or DLL. No file from the import graph is executed or dynamically loaded.
    kernel=ctypes.WinDLL("kernel32",use_last_error=True)
    get=kernel.GetSystemDirectoryW
    get.argtypes=[ctypes.c_wchar_p,ctypes.c_uint32];get.restype=ctypes.c_uint32
    buffer=ctypes.create_unicode_buffer(32768)
    n=get(buffer,len(buffer))
    require(0<n<len(buffer),"SYSTEM_DIRECTORY_QUERY")
    path=Path(buffer.value)
    parent=Path(os.environ["SystemRoot"])
    require(path.is_absolute() and path.name.lower()=="system32" and path.parent==parent
        and all(plain_dir(p) for p in (path,*path.parents)) and path.resolve(strict=True)==path,"SYSTEM_DIRECTORY_GATE")
    return path
def known_dll_registry(pe,system):
    # Microsoft documents this registry class. This is read-only membership
    # inventory, not an assertion of the actual loader's object namespace.
    import winreg
    result=set()
    with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE,
        r"SYSTEM\CurrentControlSet\Control\Session Manager\KnownDLLs",0,
        winreg.KEY_QUERY_VALUE|winreg.KEY_WOW64_64KEY) as key:
        _,count,_=winreg.QueryInfoKey(key)
        require(0<count<=1024,"KNOWN_DLL_REGISTRY_BOUND")
        for index in range(count):
            name,value,kind=winreg.EnumValue(key,index)
            if name.lower()=="dlldirectory":
                require(kind in (winreg.REG_SZ,winreg.REG_EXPAND_SZ) and
                    isinstance(value,str) and (value.casefold() in (r"\systemroot\system32",r"%systemroot%\system32") or Path(value)==system),
                    "KNOWN_DLL_DIRECTORY")
            elif kind==winreg.REG_SZ and isinstance(value,str):
                try:result.add(pe.module_name(value))
                except pe.PEError:pass # Not an admitted DLL basename; never emit it.
    return result
def classify_external(name,pe,known,system):
    if pe.APISET.fullmatch(name):
        # Official API-set contracts can map to an OS-dependent host even
        # without a file of this name. Do not infer host from disk presence.
        return "API_SET_CONTRACT_UNRESOLVED"
    path=system/name
    present=False
    try:
        info=path.lstat()
        present=(stat.S_ISREG(info.st_mode) and not info.st_file_attributes&0x400
                 and path.resolve(strict=True)==path and path.parent==system)
    except (OSError,ValueError):pass
    if name in known:
        return "KNOWN_DLL_REGISTRY_SYSTEM32_PRESENT" if present else "KNOWN_DLL_REGISTRY_FILE_UNRESOLVED"
    return "SYSTEM32_PRESENT_UNQUALIFIED" if present else "EXTERNAL_UNRESOLVED"
def graph(root,pe):
    helper=frozen()
    archive=root/RUNTIME["name"]
    plain_file(archive)
    win=helper.WindowsKernel()
    modules={}
    with win.lock_verified(archive,RUNTIME["size"],RUNTIME["sha"],RUNTIME["magic"]) as held:
        # No extract_runtime call. Parse selected public archive members in
        # memory from the held, verified archive; no file is executed.
        with zipfile.ZipFile(held) as z:
            selected=helper.zip_members(z)
            require(2<=len(selected)<=256,"PE_SELECTED_COUNT")
            total=0
            graph_edges=0
            for info,parts in selected:
                name=parts[-1].lower()
                require(name=="llama-server.exe" or pe.module_name(name)==name,"PE_MEMBER_NAME")
                require(name not in modules and 0<info.file_size<=pe.MAX_PE,"PE_MEMBER_BOUND")
                total+=info.file_size
                require(total<=256*1024*1024,"PE_SELECTED_TOTAL")
                with z.open(info) as f:raw=f.read(info.file_size+1)
                require(len(raw)==info.file_size,"PE_MEMBER_SIZE")
                record=pe.PE(raw).inventory()
                graph_edges+=sum(len(record[k]) for k in ("imports","delay_imports","forwarded_modules"))
                require(graph_edges<=4096,"PE_GRAPH_BOUND")
                modules[name]={"name":name,"bytes":len(raw),"sha256":hashlib.sha256(raw).hexdigest(),**record}
                del raw
            # Only count public notice/license-name candidates. No inference
            # about bundled third-party license contents from filename alone.
            notices=sum(1 for i in z.infolist() if not i.is_dir() and
                re.search(r"(?:license|notice|copying)",i.filename.rsplit("/",1)[-1],re.IGNORECASE))
    require("llama-server.exe" in modules,"PE_SERVER_MISSING")
    system=system_directory()
    known=known_dll_registry(pe,system)
    internal=[];external={}
    for name,row in sorted(modules.items()):
        for kind in ("imports","delay_imports","forwarded_modules"):
            for edge in row[kind]:
                target=edge["module"]
                if target in modules:internal.append([name,kind,target])
                elif target not in external:
                    external[target]=classify_external(target,pe,known,system)
    require(len(internal)+len(external)<=4096,"PE_GRAPH_BOUND")
    # Source evidence: exact upstream release recipe enables dynamic backend
    # discovery, GGML_BACKEND_DIR defaults empty but the binary build flag is
    # not attested. Enumerate backend-shaped names; do not infer closure.
    families={"blas","zendnn","zdnn","cann","cuda","hip","hrx","metal","rpc","sycl","vulkan","virtgpu",
              "opencl","hexagon","musa","openvino","cpu"}
    backends=[]
    for name in sorted(modules):
        if not name.startswith("ggml-") or not name.endswith(".dll"):continue
        suffix=name[5:-4]
        family=suffix.split("-",1)[0]
        if family in families:backends.append({"name":name,"family":family})
    return {"fixture_only":True,"runtime_sha256":RUNTIME["sha"],"runtime_bytes":RUNTIME["size"],
        "modules":[modules[n] for n in sorted(modules)],"internal_edges":sorted(internal),
        "external_classes":[[n,external[n]] for n in sorted(external)],
        "backend_candidates":backends,"notice_name_candidates":notices,
        "upstream_release_recipe_git":"ad0aa6aaaac3c33510585043a3b8701a635a5ed9",
        "upstream_backend_registry_git":"680463cfa2fe2963b2f6311782fa4f3055fae942",
        "upstream_backend_loader_git":"a65cf009055283d8b0b583326452d66c62908aed",
        "upstream_ggml_options_git":"653a7b0dcc4c0984d1f4a96f3344b45aed09d03d",
        "loader_closure":"HOLD_STATIC_GRAPH_ONLY_NO_DYNAMIC_OR_APISET_HOST_PROOF",
        "model_bytes_transferred":0,"runtime_launches":0}
def main():
    hosted()
    require(len(sys.argv)==1 and os.environ.get(WORKER) is None and os.environ.get(ROOT_ENV) is None,"MAIN_GATE")
    pe=parser()
    count=pe.selftest()
    require(count==48,"PARSER_SELFTEST_COUNT")
    print("SILENTEXEC_RUNTIME_PE_SYNTHETIC_PASS cases=48",flush=True)
    parent=Path(os.environ["RUNNER_TEMP"])
    root=parent/(PREFIX+secrets.token_hex(16))
    root.mkdir()
    root_check(root)
    one_download(root)
    print("SILENTEXEC_RUNTIME_PE_PINNED_RUNTIME_PASS bytes=27446602 model_bytes=0",flush=True)
    report=graph(root,pe)
    raw=json.dumps(report,separators=(",",":"),ensure_ascii=True)
    require(0<len(raw.encode("ascii"))<=REPORT_MAX,"PE_REPORT_BOUND")
    print("SILENTEXEC_RUNTIME_PE_GRAPH "+raw,flush=True)
    print("SILENTEXEC_RUNTIME_PE_INVENTORY_PASS; LOADER_CLOSURE_HOLD; MODEL_NOT_TRANSFERRED; RUNTIME_NOT_LAUNCHED",flush=True)
if __name__=="__main__":
    try:
        if len(sys.argv)==2 and sys.argv[1]=="--internal-runtime-download":download_worker()
        else:main()
    except BaseException as exc:
        # Only allowlisted fixed diagnostic categories, never a raw exception,
        # path, remote response, signed redirect, registry or import payload.
        code=exc.args[0] if (isinstance(exc,Failure) or type(exc).__name__=="PEError") and len(exc.args)==1 else None
        if type(code) is not str or code not in ERROR_CODES:code="FIXED_UNCLASSIFIED_HOLD"
        if os.environ.get(WORKER)!="1":print("SILENTEXEC_RUNTIME_PE_HOLD "+code,file=sys.stderr,flush=True)
        sys.exit(1)
