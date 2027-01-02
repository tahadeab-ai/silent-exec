"""Host-only deterministic Arabic OCR evidence. No Android/model/provider code.
Run only in the dedicated owned disposable qualification after source review.
"""
import ctypes
import io
import hashlib
import json
import math
import os
import pwd
from pathlib import Path
import re
import resource
import signal
import stat
import subprocess
import sys
import time
import unicodedata
import zlib
from urllib.parse import urlsplit
import tarfile
import posixpath

BASE="9e8dfde503851a7bd516aa55f0e9b18fe6cafc65"
PACKS={
    "ara":(1432056,"c8d129c67821c1592cac46836686b057ecc203dc"),
    "eng":(4113088,"bbef4675053b5b468cdb477053e28b1c698ba08e"),
}
DATA_BASE="https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/65727574dfcd264acbb0c3e07860e4e9e9b22185/"
FONT_BASE="https://raw.githubusercontent.com/google/fonts/d50d12f162efc7bde4ce60f64b03949c56c9f317/ofl/notosansarabic/"
FONT=("NotoSansArabic%5Bwdth%2Cwght%5D.ttf",844676,"f1d01edce4ebaedcbe9a06fc75fec07b304ec3df")
PACKAGES={
    "tesseract-ocr":("5.3.4-1build5","pool/universe/t/tesseract/",327852,"2dfac382d77215aee0c3de4a2a2205505d5f2195e72e79b54ad32154fc08da77"),
    "libtesseract5":("5.3.4-1build5","pool/universe/t/tesseract/",1291308,"a38438115dc203b5abc1e6a6b24eb5273ba82161a11faa2f619bf5f7622efb14"),
    "liblept5":("1.82.0-3build4","pool/universe/l/leptonlib/",1099276,"c2bb81d58f032b09917c0d50994cce905287a1596304a4e99681a03601456ea8"),
}
SHA=re.compile(r"[0-9a-f]{64}")
SAFE_PATH=re.compile(r"[A-Za-z0-9_.+\-/]+")
STAGE="INIT"
PREFLIGHT_STARTED=None
class Hold(Exception): pass
def need(ok, why):
    if not ok: raise Hold(why)
def digest(data): return hashlib.sha256(data).hexdigest()
def git_blob(data): return hashlib.sha1(b"blob "+str(len(data)).encode()+b"\0"+data).hexdigest()
def file_data(path, cap):
    st=path.lstat()
    need(stat.S_ISREG(st.st_mode) and st.st_uid==os.getuid() and st.st_nlink==1 and 0<st.st_size<=cap,"FILE_BOUND")
    with path.open("rb") as f: data=f.read(cap+1)
    now=path.lstat()
    need(len(data)==st.st_size and (now.st_dev,now.st_ino,now.st_size,now.st_mtime_ns,now.st_ctime_ns)==
         (st.st_dev,st.st_ino,st.st_size,st.st_mtime_ns,st.st_ctime_ns),"FILE_IDENTITY")
    return data
def new_file(path,data):
    with path.open("xb") as f: need(f.write(data)==len(data),"WRITE")
def own_dir(path):
    st=path.lstat()
    need(stat.S_ISDIR(st.st_mode) and st.st_uid==os.getuid() and stat.S_IMODE(st.st_mode)==0o700,"OWNED_DIRECTORY")
def mk(path):
    path.mkdir(mode=0o700); own_dir(path); return path
def clean_env(home,extra=None):
    return {"PATH":"/usr/bin:/bin","HOME":str(home),"LANG":"C.UTF-8","LC_ALL":"C.UTF-8",
            "TMPDIR":str(home),"OMP_THREAD_LIMIT":"1","OMP_NUM_THREADS":"1",**(extra or {})}

def subreaper():
    # Any surviving descendant must be adopted here rather than PID1.
    libc=ctypes.CDLL(None,use_errno=True)
    flag=ctypes.c_int()
    need(libc.prctl(36,1,0,0,0)==0 and libc.prctl(37,ctypes.byref(flag),0,0,0)==0
         and flag.value==1,"CHILD_SUBREAPER")
    children_absent()

def children_absent():
    try:
        os.waitpid(-1,os.WNOHANG)
    except ChildProcessError:
        return
    # Any unexpected descendant (live or exited) fails settlement.
    # PID1 teardown retires this exclusive owned namespace.
    raise Hold("UNEXPECTED_DESCENDANT")

def child_limit(cap, cpu):
    def apply():
        for k,n in ((resource.RLIMIT_FSIZE,cap),(resource.RLIMIT_CPU,cpu),(resource.RLIMIT_NOFILE,128)):
            _,hard=resource.getrlimit(k)
            lim=n if hard==resource.RLIM_INFINITY else min(n,hard)
            resource.setrlimit(k,(lim,lim))
    return apply

def wait_owned(p,deadline):
    # wait4 is sole reaper; while zero, this exact PID cannot be reused.
    while True:
        pid,status,usage=os.wait4(p.pid,os.WNOHANG)
        if pid==p.pid:
            p.returncode=os.waitstatus_to_exitcode(status)
            children_absent()
            return p.returncode,usage
        if time.monotonic()>=deadline:
            need(os.getpgid(p.pid)==p.pid,"CHILD_GROUP")
            os.killpg(p.pid,signal.SIGKILL)
            end=time.monotonic()+5
            while True:
                pid,status,usage=os.wait4(p.pid,os.WNOHANG)
                if pid==p.pid:
                    p.returncode=os.waitstatus_to_exitcode(status)
                    children_absent()
                    raise Hold("COMMAND_TIMEOUT")
                need(time.monotonic()<end,"COMMAND_DRAIN_UNCERTAIN")
                time.sleep(.02)
        time.sleep(.01)

PREFLIGHT_COMMANDS={
    "jdk-owner":"JDK_OWNER","jdk-version":"JDK_VERSION","jdk-verify":"JDK_VERIFY",
    "jdk-list":"JDK_LIST","stock-font-owner":"FONT_OWNER","stock-font-version":"FONT_VERSION",
    "stock-font-verify":"FONT_VERIFY","shaping":"JAVA_SHAPING",
}
def diagnostic_command(label):
    for prefix,phase in (("preflight-after-","REPROOF"),("preflight-","INITIAL")):
        if label.startswith(prefix):
            stage=PREFLIGHT_COMMANDS.get(label[len(prefix):])
            if stage: return phase,stage
    return None
def diagnostic_begin(identity):
    if identity:
        print("OCR_CPU_PREFLIGHT_STEP phase="+identity[0]+" stage="+identity[1]+" status=BEGIN",flush=True)
    return time.monotonic()
def diagnostic_end(identity,start):
    if identity:
        print("OCR_CPU_PREFLIGHT_STEP phase="+identity[0]+" stage="+identity[1]+" status=RETURN ms="+
              str(int((time.monotonic()-start)*1000)),flush=True)

def short_run(argv, cwd, env, label, seconds=30, cap=2*1024*1024, out_cap=None):
    # Never log subprocess arguments, paths, raw streams or exception text.
    children_absent()
    identity=diagnostic_command(label)
    stamp=diagnostic_begin(identity)
    out=cwd/("receipt-"+label+".out"); err=cwd/("receipt-"+label+".err")
    with out.open("xb") as of,err.open("xb") as ef:
        p=subprocess.Popen(argv,cwd=cwd,env=env,stdin=subprocess.DEVNULL,stdout=of,stderr=ef,
                           start_new_session=True,preexec_fn=child_limit(cap,seconds+5),close_fds=True)
        code,_=wait_owned(p,time.monotonic()+seconds)
    need(code==0 and out.stat().st_size<=(out_cap if out_cap is not None else min(cap,2*1024*1024))
         and err.stat().st_size<=min(cap,2*1024*1024),"COMMAND_EXIT")
    diagnostic_end(identity,stamp)
    return out.read_bytes(),err.read_bytes()

def fetch(url,path,cap,env,host,expected_size=None,expected_sha=None,expected_git=None):
    u=urlsplit(url)
    need(u.scheme=="https" and u.hostname==host and u.netloc==host and not u.query and not u.fragment and
         u.path.startswith("/") and not any(c in u.path for c in ("\\","\r","\n")),"URL_ADMISSION")
    need(not path.exists() and not path.is_symlink(),"TRANSFER_PATH")
    header=path.with_name(path.name+".headers")
    need(not header.exists() and not header.is_symlink(),"TRANSFER_HEADERS")
    raw,err=short_run(["/usr/bin/curl","-q","--globoff","--fail","--silent","--show-error",
        "--proto","=https","--max-redirs","0","--connect-timeout","15","--max-time","90",
        "--max-filesize",str(cap),"--header","Accept-Encoding: identity",
        "--dump-header",str(header),"--output",str(path),"--write-out","%{http_code}","--url",url],
        Path(env["HOME"]),env,"fetch-"+path.name,seconds=95,cap=max(cap,65536))
    need(raw==b"200" and not err,"TRANSFER_HTTP_STATUS")
    h=file_data(header,65536).decode("iso-8859-1").split("\r\n")
    need(len(h)>=3 and re.fullmatch(r"HTTP/(?:1\.1|2|3) 200(?: OK| )?",h[0]) and h[-2:]==["",""],
         "TRANSFER_HTTP_HEADERS")
    fields={}
    for line in h[1:-2]:
        need(re.fullmatch(r"[A-Za-z0-9_-]+:[ \t]*[^\r\n]*",line) is not None,"TRANSFER_HEADER_ROW")
        k,v=line.split(":",1); fields.setdefault(k.lower(),[]).append(v.strip())
    need(fields.get("content-encoding",[]) in ([],["identity"]) and "location" not in fields,
         "TRANSFER_ENCODING")
    b=file_data(path,cap)
    lengths=fields.get("content-length",[])
    need(not lengths or (len(lengths)==1 and lengths[0].isdigit() and int(lengths[0])==len(b)),"TRANSFER_LENGTH")
    need(expected_size is None or len(b)==expected_size,"TRANSFER_SIZE")
    need(expected_sha is None or digest(b)==expected_sha,"TRANSFER_SHA")
    need(expected_git is None or git_blob(b)==expected_git,"TRANSFER_GIT")
    header.unlink()
    return b

def safe_tar_payload(raw, dst, name):
    # Inspect the complete bounded tar first. Never invoke tar extraction.
    # Materialize only the exact CLI or the exact library alias + target.
    members={}; root_seen=False
    with tarfile.open(fileobj=io.BytesIO(raw),mode="r:") as t:
        for m in t:
            k=m.name.removeprefix("./").rstrip("/")
            if k in ("","."):
                need(m.isdir() and not members and not root_seen,"TAR_ROOT"); root_seen=True; continue
            need(SAFE_PATH.fullmatch(k) and all(x not in ("",".","..") for x in k.split("/")) and
                 k not in members and len(members)<1024 and not m.mode&0o7000 and
                 m.type in (tarfile.DIRTYPE,tarfile.REGTYPE,tarfile.AREGTYPE,tarfile.SYMTYPE) and
                 not m.issparse() and 0<=m.size<=16*1024*1024,
                 "TAR_MEMBER")
            need(not m.isdir() or m.size==0,"TAR_DIRECTORY")
            if m.issym():
                need(m.size==0 and SAFE_PATH.fullmatch(m.linkname) and not m.linkname.startswith("/"),
                     "TAR_LINK")
                q=posixpath.normpath(posixpath.join(posixpath.dirname(k),m.linkname))
                need(q not in (".","..") and not q.startswith(("../","/")),"TAR_LINK_SCOPE")
            members[k]=m
        for k,m in members.items():
            for p in Path(k).parents:
                if str(p)!=".": need(str(p) in members and members[str(p)].isdir(),"TAR_ANCESTOR")
            if m.issym():
                q=posixpath.normpath(posixpath.join(posixpath.dirname(k),m.linkname))
                need(q in members and members[q].isreg(),"TAR_LINK_TARGET")
        target={"tesseract-ocr":"usr/bin/tesseract",
                "libtesseract5":"usr/lib/x86_64-linux-gnu/libtesseract.so.5",
                "liblept5":"usr/lib/x86_64-linux-gnu/liblept.so.5"}[name]
        alias=members.get(target)
        need(alias is not None,"TAR_TARGET")
        if name=="tesseract-ocr":
            need(alias.isreg() and alias.mode&0o100,"TAR_EXEC")
            final=target
        else:
            need(alias.issym() and re.fullmatch(re.escape(Path(target).name)+r"(?:\.\d+)+",alias.linkname),
                 "TAR_LIBRARY_ALIAS")
            final=posixpath.join(posixpath.dirname(target),alias.linkname)
        member=members[final]
        need(member.isreg() and 0<member.size<=16*1024*1024,"TAR_PAYLOAD")
        data=t.extractfile(member).read(member.size+1)
        need(len(data)==member.size,"TAR_PAYLOAD_SIZE")
        current=dst
        for part in Path(final).parts[:-1]: current=mk(current/part)
        p=dst/final; new_file(p,data)
        p.chmod(0o700 if name=="tesseract-ocr" else 0o600)
        if final!=target: (dst/target).symlink_to(alias.linkname)

def packages(root,env):
    apt=mk(root/"apt")
    lists=mk(apt/"lists"); mk(lists/"partial")
    cache=mk(apt/"cache"); archives=mk(cache/"archives"); mk(archives/"partial")
    etc=mk(apt/"etc"); mk(etc/"parts")
    deb=mk(root/"debs")
    key=Path("/usr/share/keyrings/ubuntu-archive-keyring.gpg")
    k=key.lstat()
    need(stat.S_ISREG(k.st_mode) and k.st_uid==0 and not k.st_mode&0o022,"APT_KEY")
    source=etc/"sources.list"
    new_file(source,b"deb [arch=amd64 signed-by=/usr/share/keyrings/ubuntu-archive-keyring.gpg] https://archive.ubuntu.com/ubuntu noble universe\n")
    config=etc/"apt.conf"
    # Use only official signed Noble universe, no host source/apt hooks,
    # no privileged install or maintainer scripts, no dependencies auto-added.
    settings={
      "Dir::Etc::main":"/dev/null","Dir::Etc::parts":str(etc/"parts"),
      "Dir::Etc::sourcelist":str(source),"Dir::Etc::sourceparts":"-",
      "Dir::State::lists":str(lists),"Dir::Cache":str(cache),"Dir::Cache::archives":str(archives),
      "APT::Architecture":"amd64","APT::Architectures::":"amd64",
      "APT::Sandbox::User":pwd.getpwuid(os.getuid()).pw_name,"APT::Update::Error-Mode":"any",
      "Acquire::Retries":"0","Acquire::Languages":"none","Acquire::AllowInsecureRepositories":"false",
      "Acquire::AllowDowngradeToInsecureRepositories":"false","Acquire::Check-Valid-Until":"true",
      "Acquire::https::AllowRedirect":"false","Acquire::http::AllowRedirect":"false",
      "Acquire::https::Timeout":"20","Acquire::http::Timeout":"20",
      "APT::Get::AllowUnauthenticated":"false",
    }
    new_file(config,("\n".join(k+' "'+v+'";' for k,v in settings.items())+"\n").encode())
    e={**env,"APT_CONFIG":str(config)}
    # apt's signed metadata is the authority, then every exact binary is
    # independently tied to the unique metadata stanza and byte digest.
    short_run(["/usr/bin/apt-get","update"],apt,e,"index",seconds=120,cap=128*1024*1024)
    bins={}
    for name,(version,prefix,published_size,published_sha) in PACKAGES.items():
        spec=name+":amd64="+version
        raw,err=short_run(["/usr/bin/apt-cache","show",spec],apt,e,name+"-meta")
        need(not err,"APT_META_STDERR")
        records=[]
        for stanza in raw.decode("utf-8","strict").split("\n\n"):
            fields={}
            for line in stanza.splitlines():
                if not line or line[0].isspace(): continue
                if ":" not in line: continue
                key,value=line.split(":",1)
                if key in fields: raise Hold("APT_DUP_FIELD")
                fields[key]=value.strip()
            if fields.get("Package")==name and fields.get("Version")==version and fields.get("Architecture")=="amd64":
                records.append(fields)
        need(len(records)==1,"APT_RECORD")
        f=records[0]; sha=f.get("SHA256",""); size=int(f.get("Size","0")); fn=f.get("Filename","")
        expected_name=f"{name}_{version}_amd64.deb"
        need(SHA.fullmatch(sha) and 0<size<=4*1024*1024 and fn==prefix+expected_name,"APT_PACKAGE_METADATA")
        need(size==published_size and sha==published_sha,"APT_PACKAGE_PUBLISHED")
        path=deb/expected_name
        # Transfer only the exact metadata-authenticated byte object, through
        # a fixed trusted archive host. No implicit install of eng/osd packs.
        fetch("https://archive.ubuntu.com/ubuntu/"+fn,path,size,env,"archive.ubuntu.com",size,sha)
        got,err=short_run(["/usr/bin/dpkg-deb","-f",str(path),"Package","Version","Architecture"],
                        apt,env,name+"-fields")
        parsed=dict(line.split(": ",1) for line in got.decode("ascii").splitlines())
        need(not err and parsed=={"Package":name,"Version":version,"Architecture":"amd64"},"DEB_IDENTITY")
        dst=mk(root/name)
        payload,err=short_run(["/usr/bin/dpkg-deb","--fsys-tarfile",str(path)],apt,env,name+"-payload",
                              cap=32*1024*1024,out_cap=32*1024*1024)
        need(not err,"DEB_PAYLOAD")
        safe_tar_payload(payload,dst,name)
        # No package scripts, archive path extraction, or global installation.
        bins[name]=dst
        print(f"OCR_CPU_PACKAGE_AUTHENTICATED name={name} version={version} bytes={size} sha256={sha}",flush=True)
    runtime=bins["tesseract-ocr"]/"usr/bin/tesseract"
    lib=bins["libtesseract5"]/"usr/lib/x86_64-linux-gnu"
    lept=bins["liblept5"]/"usr/lib/x86_64-linux-gnu"
    for p in (runtime,lib/"libtesseract.so.5",lept/"liblept.so.5"):
        q=p.resolve(strict=True)
        need(q.is_file() and q.is_relative_to(root) and q.stat().st_uid==os.getuid(),"RUNTIME_PATH")
    return runtime,lib,lept

def trusted_path(path,root):
    # No ambiguous ancestor or alias: private files stay in root; stock
    # paths stay in canonical root-owned /usr/lib after resolving aliases.
    need(path.is_absolute() and all(x not in ("..",".") for x in path.parts),"RUNTIME_PATH")
    resolved=path.resolve(strict=True)
    local=resolved.is_relative_to(root)
    need(local or resolved.is_relative_to(Path("/usr/lib")),"RUNTIME_SCOPE")
    if local:
        need(path.is_relative_to(root) and path.parent.resolve(strict=True)==path.parent,"PRIVATE_ALIAS_SCOPE")
        for p in resolved.parents:
            if p==root: break
            own_dir(p)
        if path.is_symlink():
            need(path.lstat().st_uid==os.getuid() and Path(os.readlink(path)).name==os.readlink(path)
                 and path.parent==resolved.parent,"PRIVATE_ALIAS")
    else:
        need(path.parts[1] in ("usr","lib","lib64"),"STOCK_ALIAS_SCOPE")
        # Every lexical prefix and every canonical ancestor is root-owned,
        # and every actual directory/file is not group/other writable.
        for p in set((path,*path.parents,resolved,*resolved.parents)):
            st=p.lstat()
            need(st.st_uid==0 and (stat.S_ISLNK(st.st_mode) or not st.st_mode&0o022),"STOCK_ANCESTOR")
            if p not in (path,resolved) and not stat.S_ISLNK(st.st_mode):
                need(stat.S_ISDIR(st.st_mode),"STOCK_DIRECTORY")
            if stat.S_ISLNK(st.st_mode):
                q=p.resolve(strict=True)
                need(q==Path("/usr/lib") or q==Path("/usr/lib64") or q.is_relative_to(Path("/usr/lib")) or
                     q.is_relative_to(Path("/usr/lib64")),"STOCK_LINK")
    st=resolved.lstat()
    need(stat.S_ISREG(st.st_mode) and (st.st_uid==os.getuid() if local else st.st_uid==0) and
         not st.st_mode&0o022 and 0<st.st_size<=128*1024*1024,"RUNTIME_FILE")
    return resolved

def package_owner(path,root,env,label,verified):
    raw,err=short_run(["/usr/bin/dpkg-query","-S",str(path)],root,env,label+"-owner")
    need(not err,"DPKG_OWNER_STDERR")
    m=re.fullmatch(r"([a-z0-9][a-z0-9+.-]*(?::amd64)?): "+re.escape(str(path))+r"\n",raw.decode("ascii"))
    need(m is not None,"DPKG_OWNER")
    package=m.group(1)
    raw,err=short_run(["/usr/bin/dpkg-query","-W","-f=${binary:Package}\t${Version}\t${Architecture}\t${db:Status-Status}\n",package],
                      root,env,label+"-version")
    need(not err,"DPKG_VERSION_STDERR")
    m=re.fullmatch(re.escape(package)+r"\t([A-Za-z0-9.+:~\-]+)\t(?:amd64|all)\tinstalled\n",raw.decode("ascii"))
    need(m is not None,"DPKG_VERSION")
    version=m.group(1)
    if package not in verified:
        raw,err=short_run(["/usr/bin/dpkg","--verify",package],root,env,label+"-verify")
        need(not raw and not err,"DPKG_VERIFY")
        verified.add(package)
    return package,version

def loader_proof(root,phase):
    runtime=root/"tesseract-ocr/usr/bin/tesseract"
    lib=root/"libtesseract5/usr/lib/x86_64-linux-gnu"; lept=root/"liblept5/usr/lib/x86_64-linux-gnu"
    env=clean_env(root/"home",{"LD_LIBRARY_PATH":str(lib)+":"+str(lept)})
    need(not Path("/etc/ld.so.preload").exists() and not Path("/etc/ld.so.preload").is_symlink(),"LOADER_PRELOAD")
    raw,err=short_run(["/usr/bin/ldd",str(runtime)],root,env,phase+"-loader")
    need(not err,"LOADER_STDERR")
    rows=raw.decode("ascii").splitlines()
    need(5<=len(rows)<=128,"LOADER_ROW_COUNT")
    names={}; interpreter=None; vdso=0
    for row in rows:
        if re.fullmatch(r"\s*linux-vdso\.so\.1 \(0x[0-9a-f]+\)",row):
            vdso+=1; continue
        m=re.fullmatch(r"\s*([A-Za-z0-9_.+-]+) => (/[A-Za-z0-9_./+-]+) \(0x[0-9a-f]+\)",row)
        if m:
            name,path=m.groups()
            need(name not in names,"LOADER_DUPLICATE")
            names[name]=Path(path); continue
        m=re.fullmatch(r"\s*(/lib64/ld-linux-x86-64\.so\.2) \(0x[0-9a-f]+\)",row)
        need(m is not None and interpreter is None,"LOADER_UNKNOWN_ROW")
        interpreter=Path(m.group(1))
    need(vdso==1 and interpreter is not None and
         names.get("libtesseract.so.5")==lib/"libtesseract.so.5" and
         names.get("liblept.so.5")==lept/"liblept.so.5","LOADER_EXACT_ROOTS")
    need(interpreter.name not in names,"LOADER_INTERP_DUP")
    names[interpreter.name]=interpreter
    verified=set(); records=[]; dependencies={}
    paths={"@runtime":runtime,**names}
    for i,(name,alias) in enumerate(sorted(paths.items())):
        p=trusted_path(alias,root)
        expected_private=name in ("@runtime","libtesseract.so.5","liblept.so.5")
        need(p.is_relative_to(root)==expected_private,"LOADER_ORIGIN")
        owner=("", "") if expected_private else package_owner(p,root,clean_env(root/"home"),phase+"-stock-"+str(i),verified)
        b=p.read_bytes()
        need(len(b)==p.stat().st_size and b[:6]==b"\x7fELF\x02\x01" and b[18:20]==b">\x00","LOADER_ELF")
        records.append([name,str(alias),str(p),len(b),digest(b),*owner])
        raw,err=short_run(["/usr/bin/readelf","-dW",str(p)],root,clean_env(root/"home"),phase+"-dynamic-"+str(i))
        need(not err,"ELF_DYNAMIC_STDERR")
        needed=[]; sonames=[]
        lines=[x for x in raw.decode("ascii").splitlines() if x.strip()]
        count=re.fullmatch(r"Dynamic section at offset 0x[0-9a-f]+ contains (\d+) entries:",lines[0])
        need(count is not None and len(lines)>=3 and len(lines)-2==int(count.group(1)) and
             re.fullmatch(r"\s*Tag\s+Type\s+Name/Value\s*",lines[1]),"ELF_DYNAMIC_TABLE")
        for row in lines[2:]:
            need(re.fullmatch(r"\s*0x[0-9a-f]+\s+\([A-Z0-9_]+\)\s+.*",row) is not None,"ELF_DYNAMIC_ROW")
            if "(NEEDED)" in row or "(SONAME)" in row:
                m=re.fullmatch(r"\s*0x[0-9a-f]+\s+\((NEEDED|SONAME)\)\s+(Shared library|Library soname): \[([A-Za-z0-9_.+-]+)\]",row)
                need(m is not None,"ELF_DYNAMIC_ENTRY")
                tag,label,value=m.groups()
                need((tag=="NEEDED" and label=="Shared library") or
                     (tag=="SONAME" and label=="Library soname"),"ELF_DYNAMIC_TAG")
                (needed if tag=="NEEDED" else sonames).append(value)
            need("(RPATH)" not in row and "(RUNPATH)" not in row and "(AUDIT)" not in row and
                 "(DEPAUDIT)" not in row and "(FILTER)" not in row and "(AUXILIARY)" not in row,
                 "ELF_DYNAMIC_REDIRECT")
        need(len(set(needed))==len(needed) and set(needed)<=set(names) and
             (sonames==[] if name=="@runtime" else sonames==[name]),"ELF_NEEDED")
        dependencies[name]=needed
    need(len({r[2] for r in records})==len(records),"LOADER_COLLISION")
    raw,err=short_run(["/usr/bin/readelf","-lW",str(runtime)],root,clean_env(root/"home"),phase+"-interp")
    need(not err and [x.strip() for x in raw.decode("ascii").splitlines() if "Requesting program interpreter" in x]==
         ["[Requesting program interpreter: "+str(interpreter)+"]"],"ELF_INTERPRETER")
    reached={"@runtime",interpreter.name}
    todo=list(reached)
    while todo:
        for n in dependencies[todo.pop()]:
            if n not in reached: reached.add(n); todo.append(n)
    need(reached==set(paths),"ELF_CLOSURE")
    return records

def runtime_reproof(root,phase):
    for name,(version,prefix,size,sha) in PACKAGES.items():
        b=file_data(root/"debs"/f"{name}_{version}_amd64.deb",size)
        need(len(b)==size and digest(b)==sha,"PACKAGE_REPROOF")
    expected=json.loads(file_data(root/"runtime-proof.json",131072))
    need(loader_proof(root,phase)==expected,"RUNTIME_REPROOF")

JAVA_HOME=Path("/usr/lib/jvm/temurin-17-jdk-amd64")
JAVA=JAVA_HOME/"bin/java"
STOCK_FONT=Path("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf")
JAVA_SOURCE=r'''import java.awt.*;
import java.awt.font.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.*;
import java.util.*;
import javax.imageio.*;
import javax.imageio.metadata.*;
import javax.imageio.stream.*;

class OcrFixture {
    static void need(boolean ok) {
        if (!ok) throw new IllegalStateException("FIXTURE_GATE");
    }
    static Graphics2D graphics(BufferedImage im) {
        Graphics2D g=im.createGraphics();
        g.setColor(Color.WHITE); g.fillRect(0,0,1280,420);
        g.setColor(Color.BLACK);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS,RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        return g;
    }
    static TextLayout layout(String text,Font f,FontRenderContext frc,boolean rtl) {
        need(f.canDisplayUpTo(text)==-1);
        AttributedString as=new AttributedString(text);
        as.addAttribute(TextAttribute.FONT,f);
        as.addAttribute(TextAttribute.RUN_DIRECTION,rtl?TextAttribute.RUN_DIRECTION_RTL:TextAttribute.RUN_DIRECTION_LTR);
        TextLayout l=new TextLayout(as.getIterator(),frc);
        need(l.isLeftToRight()!=rtl && l.getCharacterCount()==text.length());
        return l;
    }
    static void shaping(Font f) {
        BufferedImage im=new BufferedImage(1280,420,BufferedImage.TYPE_INT_RGB);
        Graphics2D g=graphics(im);
        try {
            String ar="سلام"; char[] cs=ar.toCharArray();
            FontRenderContext frc=g.getFontRenderContext();
            need(f.canDisplayUpTo(ar)==-1 && Font.textRequiresLayout(cs,0,cs.length));
            GlyphVector joined=f.layoutGlyphVector(frc,cs,0,cs.length,Font.LAYOUT_RIGHT_TO_LEFT);
            GlyphVector isolated=f.createGlyphVector(frc,ar);
            int[] a=joined.getGlyphCodes(0,joined.getNumGlyphs(),null);
            int[] b=isolated.getGlyphCodes(0,isolated.getNumGlyphs(),null);
            Arrays.sort(a); Arrays.sort(b);
            need(!Arrays.equals(a,b)); // reversal alone cannot pass
            for (int code:a) need(code!=f.getMissingGlyphCode());
            TextLayout l=layout("سلام 123 ABC",f,frc,true);
            need((l.getCharacterLevel(0)&1)==1 && (l.getCharacterLevel(5)&1)==0 && l.getBounds().getWidth()>0);
            l.draw(g,60,120);
            boolean ink=false;
            for(int y=0;y<420;y++) for(int x=0;x<1280;x++) if((im.getRGB(x,y)&0xffffff)!=0xffffff) ink=true;
            need(ink);
        } finally {g.dispose();}
    }
    static boolean hasArabic(String s) {return s.codePoints().anyMatch(c->c>=0x0600 && c<=0x06ff);}
    static void writePng(BufferedImage im,Path target) throws Exception {
        Iterator<ImageWriter> it=ImageIO.getImageWritersByFormatName("png");
        need(it.hasNext());
        ImageWriter writer=it.next();
        try (OutputStream out=Files.newOutputStream(target,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE);
             ImageOutputStream ios=ImageIO.createImageOutputStream(out)) {
            need(ios!=null);
            writer.setOutput(ios);
            ImageWriteParam p=writer.getDefaultWriteParam();
            IIOMetadata meta=writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(im),p);
            IIOMetadataNode tree=new IIOMetadataNode("javax_imageio_png_1.0");
            IIOMetadataNode phys=new IIOMetadataNode("pHYs");
            phys.setAttribute("pixelsPerUnitXAxis","11811"); phys.setAttribute("pixelsPerUnitYAxis","11811");
            phys.setAttribute("unitSpecifier","meter"); tree.appendChild(phys);
            meta.mergeTree("javax_imageio_png_1.0",tree);
            writer.write(null,new IIOImage(im,null,meta),p);
            ios.flush();
        } finally {writer.dispose();}
    }
    static void page(Font f,Path images,String id,boolean right,String[] lines) throws Exception {
        BufferedImage im=new BufferedImage(1280,420,BufferedImage.TYPE_INT_RGB);
        Graphics2D g=graphics(im);
        try {
            for(int i=0;i<lines.length;i++){
                String line=lines[i];
                TextLayout l=layout(line,f,g.getFontRenderContext(),hasArabic(line));
                Rectangle2D box=l.getBounds();
                need(box.getWidth()>0 && box.getWidth()<=1160 && box.getHeight()>0 && box.getHeight()<=90);
                double x=right?1220-box.getMaxX():60-box.getMinX();
                double y=56+i*108-box.getMinY();
                need(x+box.getMinX()>=0 && x+box.getMaxX()<=1280 && y+box.getMinY()>=0 && y+box.getMaxY()<=420);
                l.draw(g,(float)x,(float)y);
            }
        } finally {g.dispose();}
        boolean ink=false,black=false,white=false;
        int[] bands=new int[3];
        for(int y=0;y<420;y++) for(int x=0;x<1280;x++) {
            int pixel=im.getRGB(x,y)&0xffffff;
            white|=pixel==0xffffff; black|=pixel==0;
            if(pixel!=0xffffff) {
                ink=true;
                int band=(y-56)/108;
                need(y>=55 && band>=0 && band<3 && y<=56+band*108+91);
                bands[band]++;
            }
        }
        need(lines.length==0?(!ink && white):(ink && black && white && Arrays.stream(bands).allMatch(n->n>0)));
        writePng(im,images.resolve(id+".png"));
    }
    public static void main(String[] args) {
        try {
            need(GraphicsEnvironment.isHeadless() && Runtime.version().feature()==17);
            need(args.length==2 || args.length==4);
            ImageIO.setUseCache(false);
            Font f=Font.createFont(Font.TRUETYPE_FONT,Path.of(args[1]).toFile()).deriveFont(46f);
            shaping(f);
            if(args[0].equals("preflight") && args.length==2) {
                System.out.println("OCR_CPU_JAVA2D_SHAPING_PASS");
            } else {
                need(args[0].equals("render") && args.length==4);
                java.util.List<String> records=Files.readAllLines(Path.of(args[2]),StandardCharsets.UTF_8);
                need(records.size()==14);
                Path images=Path.of(args[3]); Set<String> ids=new HashSet<>();
                for(String record:records) {
                    String[] p=record.split("\\t",-1);
                    need(p.length>=2 && p[0].matches("(?:AR|EN|MX)[1-4]|BLANK[12]") && ids.add(p[0]));
                    boolean blank=p[0].startsWith("BLANK");
                    need(blank?p.length==2:p.length==5);
                    need(p[1].equals("rtl") || p[1].equals("ltr"));
                    page(f,images,p[0],p[1].equals("rtl"),Arrays.copyOfRange(p,2,p.length));
                }
                need(ids.size()==14);
                System.out.println("OCR_CPU_JAVA2D_CORPUS_PASS clean=12 blank=2");
            }
        } catch(Throwable e) {
            System.out.println("OCR_CPU_JAVA2D_FIXTURE_HOLD");
            System.exit(1);
        }
    }
}
'''

def host_regular_receipt(path,cap,allow_jdk=False):
    need(path.is_absolute() and path.resolve(strict=True)==path,"HOST_RENDERER_PATH")
    for p in path.parents:
        st=p.lstat()
        need(st.st_uid==0 and stat.S_ISDIR(st.st_mode) and
             ((allow_jdk and (p==JAVA_HOME.parent or p.is_relative_to(JAVA_HOME))) or not st.st_mode&0o022),
             "HOST_RENDERER_ANCESTOR")
    st=path.lstat()
    need(stat.S_ISREG(st.st_mode) and st.st_uid==0 and (allow_jdk or not st.st_mode&0o022) and
         (0<=st.st_size<=cap if allow_jdk else 0<st.st_size<=cap),"HOST_RENDERER_FILE")
    h=hashlib.sha256(); size=0
    with path.open("rb") as f:
        while True:
            b=f.read(1024*1024)
            if not b: break
            size+=len(b); need(size<=st.st_size,"HOST_RENDERER_SIZE"); h.update(b)
    now=path.lstat()
    need(size==st.st_size and (now.st_dev,now.st_ino,now.st_size,now.st_mtime_ns,now.st_ctime_ns)==
         (st.st_dev,st.st_ino,st.st_size,st.st_mtime_ns,st.st_ctime_ns),"HOST_RENDERER_IDENTITY")
    return [size,h.hexdigest()]

def stock_renderer(root,phase):
    # Documented GitHub runner image installs temurin-17-jdk and chmods the
    # JDK tree 0777. This exception is ONLY for fixture-only stock JDK files
    # in a fresh exclusive hosted job; never for Tesseract/model or Android.
    env=clean_env(root/"home")
    need(JAVA_HOME.resolve(strict=True)==JAVA_HOME and JAVA.resolve(strict=True)==JAVA and JAVA.is_file(),
         "STOCK_JAVA_ABSENT")
    owner=package_owner(JAVA,root,env,phase+"-jdk",set())
    need(owner[0] in ("temurin-17-jdk","temurin-17-jdk:amd64") and owner[1].startswith("17."),"STOCK_JAVA_PACKAGE")
    raw,err=short_run(["/usr/bin/dpkg-query","-L",owner[0]],root,env,phase+"-jdk-list")
    need(not err,"STOCK_JAVA_LIST_STDERR")
    listed=raw.decode("utf-8","strict").splitlines()
    need(len(listed)<=12000 and len(set(listed))==len(listed),"STOCK_JAVA_LIST")
    phase_id="REPROOF" if phase=="preflight-after" else "INITIAL"
    tree_id=(phase_id,"JDK_TREE")
    tree_start=diagnostic_begin(tree_id)
    recorded={Path(p) for p in listed if p.startswith(str(JAVA_HOME)+"/")}
    actual=set(JAVA_HOME.rglob("*"))
    need(actual==recorded and 100<=len(actual)<=12000 and JAVA in actual,"STOCK_JAVA_TREE")
    h=hashlib.sha256(); total=0
    for p in sorted(actual):
        st=p.lstat(); relative=str(p.relative_to(JAVA_HOME))
        need(st.st_uid==0 and SAFE_PATH.fullmatch(relative),"STOCK_JAVA_ENTRY")
        if stat.S_ISDIR(st.st_mode):
            row=[relative,"directory"]
        elif stat.S_ISLNK(st.st_mode):
            target=os.readlink(p); resolved=p.resolve(strict=True)
            if relative=="lib/security/cacerts":
                need(target=="/etc/ssl/certs/adoptium/cacerts" and resolved==Path(target),"STOCK_JAVA_CERT_LINK")
                entry=host_regular_receipt(resolved,8*1024*1024)
            else:
                need(not target.startswith("/") and resolved.is_relative_to(JAVA_HOME) and
                     resolved in actual and resolved.is_file(),"STOCK_JAVA_LINK")
                entry=host_regular_receipt(resolved,256*1024*1024,True)
            row=[relative,"symlink",target,*entry]
        else:
            entry=host_regular_receipt(p,256*1024*1024,True)
            total+=entry[0]; need(total<=512*1024*1024,"STOCK_JAVA_TREE_SIZE")
            row=[relative,"file",*entry]
        h.update(json.dumps(row,separators=(",",":"),ensure_ascii=True).encode()+b"\n")
    diagnostic_end(tree_id,tree_start)
    font_id=(phase_id,"FONT_BYTES")
    font_start=diagnostic_begin(font_id)
    font=host_regular_receipt(STOCK_FONT,8*1024*1024)
    diagnostic_end(font_id,font_start)
    font_owner=package_owner(STOCK_FONT,root,env,phase+"-stock-font",set())
    need(font_owner[0] in ("fonts-dejavu-core","fonts-dejavu-core:amd64"),"STOCK_FONT_PACKAGE")
    return [*owner,len(actual),total,h.hexdigest(),*font_owner,*font]

def java_fixture(root,phase,mode,font,extra=()):
    source=root/"OcrFixture.java"
    need(file_data(source,32768)==JAVA_SOURCE.encode("utf-8"),"JAVA_SOURCE_REPROOF")
    raw,err=short_run([str(JAVA),"-XX:-UsePerfData","-XX:ActiveProcessorCount=1","-Xmx128m",
         "-Djava.awt.headless=true","-Duser.home="+str(root/"home"),"-Djava.io.tmpdir="+str(root/"home"),
         "--source","17",str(source),mode,str(font),*extra],root,clean_env(root/"home"),phase,
         seconds=45,cap=16*1024*1024)
    expected=b"OCR_CPU_JAVA2D_SHAPING_PASS\n" if mode=="preflight" else b"OCR_CPU_JAVA2D_CORPUS_PASS clean=12 blank=2\n"
    need(raw==expected and not err,"JAVA_FIXTURE_RECEIPT")
    print(expected.decode("ascii").strip(),flush=True)

def inputs_reproof(root,phase):
    for name,(size,sha) in PACKS.items():
        b=file_data(root/"tessdata"/(name+".traineddata"),size)
        need(len(b)==size and git_blob(b)==sha,"PACK_REPROOF")
    need(set(os.listdir(root/"tessdata"))=={name+".traineddata" for name in PACKS},"PACK_INVENTORY")
    b=file_data(root/"font.ttf",FONT[1])
    need(len(b)==FONT[1] and git_blob(b)==FONT[2],"FONT_REPROOF")
    need(git_blob(file_data(root/"font-OFL.txt",4382))=="14c589f6384505ede3f8e52627d397513af3662d","FONT_LICENSE")
    need(git_blob(file_data(root/"tessdata-LICENSE",11358))=="d645695673349e3947e8e5ae42332d0ac3164cd7","PACK_LICENSE")
    runtime_reproof(root,phase)
    need(stock_renderer(root,phase)==json.loads(file_data(root/"renderer-proof.json",4096)),"STOCK_RENDERER_REPROOF")

def offline_check(root,old_ns,uid,gid,phase):
    own_dir(root)
    need(os.getuid()==os.geteuid()==uid>0 and os.getgid()==os.getegid()==gid and os.getgroups()==[]
         and os.getresuid()==(uid,uid,uid) and os.getresgid()==(gid,gid,gid) and
         os.getppid()==1 and os.readlink("/proc/self/ns/net")!=old_ns,"OFFLINE_OWNER")
    status={line.split(":",1)[0]:line.split(":",1)[1].strip()
            for line in Path("/proc/self/status").read_text().splitlines() if ":" in line}
    need(all(int(status[k],16)==0 for k in ("CapInh","CapPrm","CapEff","CapBnd","CapAmb")) and
         status["NoNewPrivs"]=="1","OFFLINE_PRIVILEGE")
    subreaper()
    e=clean_env(root/"home")
    link,err=short_run(["/usr/sbin/ip","-j","link","show"],root,e,phase+"-offline-links")
    need(not err,"OFFLINE_LINK_STDERR")
    links=json.loads(link)
    need(len(links)==1 and links[0]["ifname"]=="lo" and "LOOPBACK" in links[0]["flags"] and "UP" not in links[0]["flags"],
         "OFFLINE_LINK")
    for family in ("-4","-6"):
        r,err=short_run(["/usr/sbin/ip","-j",family,"route","show","table","all"],root,e,phase+"-offline-"+family[1])
        need(not err and json.loads(r)==[],"OFFLINE_ROUTES")
    print("OCR_CPU_OFFLINE_NONROOT_NAMESPACE_PASS phase="+phase,flush=True)

def preflight(root,old_ns,uid,gid):
    global STAGE,PREFLIGHT_STARTED
    own_dir(root)
    need(not list(root.iterdir()),"PREFLIGHT_FRESH")
    mk(root/"home")
    STAGE="JAVA2D_STOCK_PREFLIGHT"
    total_start=time.monotonic()
    PREFLIGHT_STARTED=total_start
    offline_check(root,old_ns,uid,gid,"preflight")
    proof=stock_renderer(root,"preflight")
    new_file(root/"OcrFixture.java",JAVA_SOURCE.encode("utf-8"))
    java_fixture(root,"preflight-shaping","preflight",STOCK_FONT)
    need(stock_renderer(root,"preflight-after")==proof,"STOCK_JAVA_PREFLIGHT_REPROOF")
    new_file(root/"renderer-proof.json",json.dumps(proof).encode())
    children_absent()
    print(f"OCR_CPU_STOCK_JAVA2D_PREFLIGHT_PASS package={proof[0]} version={proof[1]} files={proof[2]} bytes={proof[3]} tree_sha256={proof[4]} font_package={proof[5]} font_version={proof[6]} font_sha256={proof[8]}",flush=True)
    print("OCR_CPU_PREFLIGHT_TOTAL ms="+str(int((time.monotonic()-total_start)*1000))+" status=PASS NO_TRANSFERS NO_OCR",flush=True)

def prepare(root,uid,gid):
    global STAGE
    own_dir(root)
    need(os.getuid()==os.geteuid()==uid>0 and os.getgid()==os.getegid()==gid and
         os.getresuid()==(uid,uid,uid) and os.getresgid()==(gid,gid,gid) and
         sys.version_info[:2]==(3,12) and os.uname().machine=="x86_64" and
         os.getppid()==1 and os.getgroups()==[],"HOST_ADMISSION")
    status={line.split(":",1)[0]:line.split(":",1)[1].strip()
            for line in Path("/proc/self/status").read_text().splitlines() if ":" in line}
    need(all(int(status[k],16)==0 for k in ("CapInh","CapPrm","CapEff","CapBnd","CapAmb")) and
         status["NoNewPrivs"]=="1","HOST_PRIVILEGE")
    subreaper()
    own_dir(root/"home")
    env=clean_env(root/"home")
    STAGE="JAVA2D_PREFLIGHT_REPROOF"
    need(all(p.name in ("home","OcrFixture.java","renderer-proof.json") or
         (p.name.startswith("receipt-preflight-") and stat.S_ISREG(p.lstat().st_mode) and
          p.lstat().st_uid==uid and p.lstat().st_nlink==1)
         for p in root.iterdir()),"PREFLIGHT_INVENTORY")
    need(file_data(root/"OcrFixture.java",32768)==JAVA_SOURCE.encode("utf-8") and
         file_data(root/"receipt-preflight-shaping.out",1024)==b"OCR_CPU_JAVA2D_SHAPING_PASS\n" and
         (root/"receipt-preflight-shaping.err").stat().st_size==0 and
         stock_renderer(root,"prepare")==json.loads(file_data(root/"renderer-proof.json",4096)),
         "JAVA2D_PREFLIGHT_RECEIPT")
    print("OCR_CPU_JAVA2D_PREFLIGHT_REPROOF_PASS",flush=True)
    STAGE="RUNTIME_PACKAGES"
    runtime,lib,lept=packages(root,env)
    STAGE="RUNTIME_LOADER"
    proof=loader_proof(root,"pre")
    new_file(root/"runtime-proof.json",json.dumps(proof).encode())
    print("OCR_CPU_LOADER_OBSERVED count="+str(len(proof)-1)+" sha256="+digest(json.dumps([(r[0],r[3],r[4],r[5],r[6]) for r in proof]).encode()),flush=True)
    STAGE="FONT"
    b=fetch(FONT_BASE+FONT[0],root/"font.ttf",FONT[1],env,"raw.githubusercontent.com",FONT[1],expected_git=FONT[2])
    fetch(FONT_BASE+"OFL.txt",root/"font-OFL.txt",4382,env,"raw.githubusercontent.com",4382,
          expected_git="14c589f6384505ede3f8e52627d397513af3662d")
    print(f"OCR_CPU_FONT_AUTHENTICATED bytes={len(b)} sha256={digest(b)}",flush=True)
    STAGE="PRE_PACK_REPROOF"
    runtime_reproof(root,"before-packs")
    need(stock_renderer(root,"before-packs")==json.loads(file_data(root/"renderer-proof.json",4096)) and
         git_blob(file_data(root/"font.ttf",FONT[1]))==FONT[2] and
         git_blob(file_data(root/"font-OFL.txt",4382))=="14c589f6384505ede3f8e52627d397513af3662d","PRE_PACK_INPUTS")
    print("OCR_CPU_PRE_PACK_REPROOF_PASS",flush=True)
    STAGE="DATA"
    td=mk(root/"tessdata")
    fetch(DATA_BASE+"LICENSE",root/"tessdata-LICENSE",11358,env,"raw.githubusercontent.com",11358,
          expected_git="d645695673349e3947e8e5ae42332d0ac3164cd7")
    for name,(size,git) in PACKS.items():
        b=fetch(DATA_BASE+name+".traineddata",td/(name+".traineddata"),size,env,"raw.githubusercontent.com",size,expected_git=git)
        print(f"OCR_CPU_PACK_AUTHENTICATED lang={name} bytes={len(b)} sha256={digest(b)}",flush=True)
    children_absent()
    print("OCR_CPU_INPUTS_AUTHENTICATED model_packs=2",flush=True)

# Entire corpus is synthetic, fixed and clean printed text. No datasets or
# images are fetched. Every line is rendered separately with the stated
# paragraph direction, avoiding ambiguous multiline layout expectations.
CASES=(
 ("AR1","ara","rtl",("فاتورة رقم 1234","الكمية 37 وحدة","الإجمالي 275 ريال"),("1234","37","275")),
 ("AR2","ara","rtl",("رقم الطلب ٤٢٧","السعر ١٥٠ ريال","تاريخ ٢٠٢٦"),("٤٢٧","١٥٠","٢٠٢٦")),
 ("AR3","ara","rtl",("المخزن الرئيسي","الصنف 815","الرصيد 26 صندوق"),("815","26")),
 ("AR4","ara","rtl",("المبلغ 550","المدفوع 200","المتبقي 350"),("550","200","350")),
 ("EN1","eng","ltr",("INVOICE 1234","QUANTITY 37 UNITS","TOTAL 275 YER"),("1234","37","275","YER")),
 ("EN2","eng","ltr",("ORDER 427","PRICE 150","DATE 2026"),("427","150","2026")),
 ("EN3","eng","ltr",("MAIN WAREHOUSE","ITEM 815","STOCK 26 BOXES"),("815","26")),
 ("EN4","eng","ltr",("AMOUNT 550","PAID 200","BALANCE 350"),("550","200","350")),
 ("MX1","ara+eng","rtl",("رقم الطلب 123","CODE ABC","الإجمالي 275 YER"),("123","ABC","275","YER")),
 ("MX2","ara+eng","rtl",("رقم الصنف 815","STOCK 26","المخزن الرئيسي"),("815","26")),
 ("MX3","ara+eng","rtl",("فاتورة ٤٢٧","TOTAL 150","المدفوع ٥٠"),("٤٢٧","150","٥٠")),
 ("MX4","ara+eng","rtl",("العميل 1234","DATE 2026","الرصيد 350 YER"),("1234","2026","350","YER")),
)
BLANKS=(("BLANK1","ara"),("BLANK2","ara+eng"))
# Only bidi formatting characters and whitespace normalized; digit script,
# punctuation, diacritics, letter case and content remain exact.
BIDI=set("\u061c\u200e\u200f\u202a\u202b\u202c\u202d\u202e\u2066\u2067\u2068\u2069")
def norm_lines(value):
    text=unicodedata.normalize("NFC","".join(c for c in value if c not in BIDI))
    need(not any(unicodedata.category(c).startswith("C") and c not in "\r\n\t\f" for c in text),"OCR_CONTROL")
    return tuple(" ".join(line.split()) for line in text.splitlines() if line.strip())
def distance(a,b):
    row=list(range(len(b)+1))
    for i,x in enumerate(a,1):
        new=[i]
        for j,y in enumerate(b,1): new.append(min(new[-1]+1,row[j]+1,row[j-1]+(x!=y)))
        row=new
    return row[-1]
def digits(lines):
    return tuple(re.findall(r"\d+","\n".join(lines)))
def token_count(line, token):
    return len(re.findall(r"(?<![\w])"+re.escape(token)+r"(?![\w])",line))
def measure(runtime,root,env,name,lang,image):
    out=root/("case-"+name+".out"); err=root/("case-"+name+".err")
    children_absent()
    start=time.monotonic()
    with out.open("xb") as of,err.open("xb") as ef:
        p=subprocess.Popen([str(runtime),str(image),"stdout","--tessdata-dir",str(root/"tessdata"),
                            "-l",lang,"--oem","1","--psm","6","--dpi","300"],cwd=root,env=env,
                           stdin=subprocess.DEVNULL,stdout=of,stderr=ef,start_new_session=True,
                           preexec_fn=child_limit(65536,10),close_fds=True)
        code,rusage=wait_owned(p,start+12)
    ms=int((time.monotonic()-start)*1000)
    rss=int(rusage.ru_maxrss)
    need(code==0 and out.stat().st_size<=16384 and err.stat().st_size==0,"OCR_PROCESS")
    return norm_lines(out.read_bytes().decode("utf-8","strict")),ms,rss

def checked_png(data):
    need(data[:8]==b"\x89PNG\r\n\x1a\n","CORPUS_PNG_MAGIC")
    off=8; kinds=[]
    while off<len(data):
        need(off+12<=len(data),"CORPUS_PNG_SECTION")
        count=int.from_bytes(data[off:off+4],"big")
        kind=data[off+4:off+8]
        end=off+12+count
        need(0<=count<=2*1024*1024 and end<=len(data) and len(kinds)<512 and
             kind in (b"IHDR",b"pHYs",b"IDAT",b"IEND"),"CORPUS_PNG_CHUNK")
        body=data[off+8:end-4]
        need(zlib.crc32(kind+body)&0xffffffff==int.from_bytes(data[end-4:end],"big"),"CORPUS_PNG_CRC")
        if kind==b"IHDR":
            need(body==b"\x00\x00\x05\x00\x00\x00\x01\xa4\x08\x02\x00\x00\x00","CORPUS_PNG_FORMAT")
        elif kind==b"pHYs":
            need(body==(11811).to_bytes(4,"big")*2+b"\x01","CORPUS_PNG_DPI")
        elif kind==b"IEND":
            need(not body and end==len(data),"CORPUS_PNG_END")
        kinds.append(kind); off=end
    need(kinds[:2]==[b"IHDR",b"pHYs"] and kinds[-1:]==[b"IEND"] and len(kinds)>=4 and
         all(k==b"IDAT" for k in kinds[2:-1]),"CORPUS_PNG_LAYOUT")

def evaluate(root,old_ns,uid,gid):
    global STAGE
    offline_check(root,old_ns,uid,gid,"evaluate")
    STAGE="OFFLINE_INPUT_REPROOF"
    inputs_reproof(root,"eval-before")
    runtime=root/"tesseract-ocr/usr/bin/tesseract"
    lib=root/"libtesseract5/usr/lib/x86_64-linux-gnu"; lept=root/"liblept5/usr/lib/x86_64-linux-gnu"
    e=clean_env(root/"home",{"LD_LIBRARY_PATH":str(lib)+":"+str(lept),"TESSDATA_PREFIX":str(root/"tessdata")})
    version,err=short_run([str(runtime),"--version"],root,e,"version")
    need(not err and version.decode("utf-8").splitlines()[0]=="tesseract 5.3.4","TESS_VERSION")
    names,err=short_run([str(runtime),"--list-langs","--tessdata-dir",str(root/"tessdata")],root,e,"languages")
    need(not err,"TESS_LANGS_STDERR")
    lang_rows=names.decode("utf-8").splitlines()
    need(len(lang_rows)==3 and lang_rows[0].startswith("List of available languages") and
         lang_rows[0].endswith("(2):") and lang_rows[1:]==["ara","eng"],"TESS_LANGS")
    print("OCR_CPU_TESSERACT_5_3_4_LANGUAGES_PASS",flush=True)
    STAGE="SYNTHETIC_CORPUS_JAVA2D"
    images=mk(root/"images")
    spec=root/"corpus.tsv"
    rows=["\t".join((name,direction,*lines)) for name,lang,direction,lines,locked in CASES]
    rows+=["\t".join((name,"ltr")) for name,lang in BLANKS]
    source=("\n".join(rows)+"\n").encode("utf-8")
    new_file(spec,source)
    java_fixture(root,"evaluate-java2d","render",root/"font.ttf",(str(spec),str(images)))
    need(file_data(spec,8192)==source and len(CASES)==12 and len(BLANKS)==2 and
         {p.name for p in images.iterdir()}=={r[0]+".png" for r in (*CASES,*BLANKS)},"CORPUS_COUNT")
    png_hashes={}
    for p in images.iterdir():
        d=file_data(p,2*1024*1024)
        checked_png(d)
        png_hashes[p.name]=digest(d)
    print("OCR_CPU_SYNTHETIC_CORPUS_PASS renderer=JAVA2D clean=12 blank=2",flush=True)
    STAGE="OCR_EVAL"
    need(digits(("رقم ٤٢٧",))!=digits(("رقم 427",)) and digits(("12","13"))!=digits(("13","12"))
         and distance("ABC","ABC")==0 and distance("ABC","AB")==1 and norm_lines("\n\t")==()
         and token_count("ABC ABCD ABC","ABC")==2,"SCORING_SELFTEST")
    print("OCR_CPU_SCORING_SYNTHETIC_PASS",flush=True)
    all_ok=True; peak=0; slow=0; totals={}
    for name,lang,direction,expected,locked in CASES:
        actual,ms,rss=measure(runtime,root,e,name,lang,images/(name+".png"))
        reference="\n".join(expected); observed="\n".join(actual)
        errors=distance(reference,observed)
        cer=errors/max(1,len(reference))
        equal_digits=digits(actual)==digits(expected)
        exact_order=len(actual)==len(expected) and all(
             distance(x,y)<=max(1,math.floor(len(x)*.15)) for x,y in zip(expected,actual))
        keys=len(actual)==len(expected) and all(
            sum(token_count(line,t) for line in expected)>0 and
            tuple(token_count(line,t) for line in actual)==tuple(token_count(line,t) for line in expected)
            for t in locked)
        group=name[:2]; threshold=.03 if group=="EN" else .05
        ok=cer<=threshold and equal_digits and exact_order and keys and ms<=8000 and rss<=128*1024
        all_ok=all_ok and ok; peak=max(peak,rss); slow=max(slow,ms)
        old=totals.get(group,(0,0));totals[group]=(old[0]+errors,old[1]+len(reference))
        print(f"OCR_CPU_CASE id={name} errors={errors} chars={len(reference)} digits={int(equal_digits)} order={int(exact_order)} identifiers={int(keys)} ms={ms} rss_kib={rss} result={'PASS' if ok else 'HOLD'}",flush=True)
    for name,lang in BLANKS:
        actual,ms,rss=measure(runtime,root,e,name,lang,images/(name+".png"))
        ok=not actual and ms<=8000 and rss<=128*1024
        all_ok=all_ok and ok; peak=max(peak,rss); slow=max(slow,ms)
        print(f"OCR_CPU_BLANK id={name} empty={int(not actual)} ms={ms} rss_kib={rss} result={'PASS' if ok else 'HOLD'}",flush=True)
    for group in ("AR","EN","MX"):
        errors,chars=totals[group]
        print(f"OCR_CPU_GROUP id={group} errors={errors} chars={chars} cer={errors/chars:.6f}",flush=True)
    print(f"OCR_CPU_SUMMARY clean=12 blank=2 slowest_cold_ms={slow} peak_process_rss_kib={peak} result={'PASS' if all_ok else 'HOLD'}",flush=True)
    inputs_reproof(root,"eval-after")
    need(file_data(root/"OcrFixture.java",32768)==JAVA_SOURCE.encode("utf-8") and
         file_data(spec,8192)==source and {p.name:digest(file_data(p,2*1024*1024)) for p in images.iterdir()}==png_hashes,
         "CORPUS_REPROOF")
    children_absent()
    print("OCR_CPU_FINAL_INPUTS_REPROOF_PASS",flush=True)
    need(all_ok,"QUALITY_GATE")
    print("OCR_CPU_SYNTHETIC_HOST_ONLY_PASS NO_ANDROID_NO_VISION_NO_RELEASE",flush=True)

def main():
    os.umask(0o077)
    need(len(sys.argv)==6 and sys.argv[1]=="preflight","PREFLIGHT_ONLY_ARGS")
    root=Path(sys.argv[2])
    need(root.is_absolute() and root.resolve(strict=True)==root,"ROOT")
    preflight(root,sys.argv[3],int(sys.argv[4]),int(sys.argv[5]))
if __name__=="__main__":
    try: main()
    except Hold as exc:
        print("OCR_CPU_HOLD stage="+STAGE+" reason="+str(exc),flush=True)
        if PREFLIGHT_STARTED is not None:
            print("OCR_CPU_PREFLIGHT_TOTAL ms="+str(int((time.monotonic()-PREFLIGHT_STARTED)*1000))+" status=HOLD NO_TRANSFERS NO_OCR",flush=True)
        sys.exit(1)
    except BaseException:
        print("OCR_CPU_HOLD stage="+STAGE+" reason=FIXED_UNCLASSIFIED",flush=True)
        if PREFLIGHT_STARTED is not None:
            print("OCR_CPU_PREFLIGHT_TOTAL ms="+str(int((time.monotonic()-PREFLIGHT_STARTED)*1000))+" status=HOLD NO_TRANSFERS NO_OCR",flush=True)
        sys.exit(1)
