"""Host-only Arabic OCR on exact frozen synthetic raster bytes.
No renderer, font transfer, Android, owner data or upload. Fixture generated
with stock DejaVu Sans Book 2.37 (Bitstream Vera/Arev permissive; DejaVu
additions public domain) and Pillow13/RAQM0.11 in a separate private host.
See https://dejavu-fonts.github.io/License.html. No font software included.
"""
import base64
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
PACKAGES={
    "tesseract-ocr":("5.3.4-1build5","pool/universe/t/tesseract/",327852,"2dfac382d77215aee0c3de4a2a2205505d5f2195e72e79b54ad32154fc08da77"),
    "libtesseract5":("5.3.4-1build5","pool/universe/t/tesseract/",1291308,"a38438115dc203b5abc1e6a6b24eb5273ba82161a11faa2f619bf5f7622efb14"),
    "liblept5":("1.82.0-3build4","pool/universe/l/leptonlib/",1099276,"c2bb81d58f032b09917c0d50994cce905287a1596304a4e99681a03601456ea8"),
}
SHA=re.compile(r"[0-9a-f]{64}")
SAFE_PATH=re.compile(r"[A-Za-z0-9_.+\-/]+")
STAGE="INIT"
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

def short_run(argv, cwd, env, label, seconds=30, cap=2*1024*1024, out_cap=None):
    # Never log subprocess arguments, paths, raw streams or exception text.
    children_absent()
    out=cwd/("receipt-"+label+".out"); err=cwd/("receipt-"+label+".err")
    with out.open("xb") as of,err.open("xb") as ef:
        p=subprocess.Popen(argv,cwd=cwd,env=env,stdin=subprocess.DEVNULL,stdout=of,stderr=ef,
                           start_new_session=True,preexec_fn=child_limit(cap,seconds+5),close_fds=True)
        code,_=wait_owned(p,time.monotonic()+seconds)
    need(code==0 and out.stat().st_size<=(out_cap if out_cap is not None else min(cap,2*1024*1024))
         and err.stat().st_size<=min(cap,2*1024*1024),"COMMAND_EXIT")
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

FROZEN={
    "AR1": [
        20001,
        "81426d49f1c02ba8fdf42a4eafa52fc14a11253fd303d138ce0faf19792e2487",
        "ef324d79fae0b32657b7454857ea7bae14624c5a",
        26668,
        "0bc1ede70082d74bd7ecd0f293721ecc0a9d6ffd015f2cfbe3f8e94e1bdd26a6"
    ],
    "AR2": [
        15266,
        "c299ea291ecb04c6a69ca3db0d013cfe359fcc2b2d8afc2983c5edcaba1ac79c",
        "3cbd19de709451aeff01883f18408c3734877d64",
        20356,
        "ef3a1adcf60b7172b750e303682be066713c290b7198ed4beb0d84c85e9bd9cc"
    ],
    "AR3": [
        16833,
        "a08465d83e2d9f51ad4b42a08803f75b9a707c155fc32636d65c6430bf397c15",
        "cd502c3b0f20e8412b1dda7c995851b80464deea",
        22444,
        "7cae13694c4f9db4f25040194ac276d704ddeff95fab3d75c3fc62c15d38cab5"
    ],
    "AR4": [
        16080,
        "4b99422c782c981d658a7fe8bc138f4e4fbb0450948085acb61f73d05f27297b",
        "3c9d08ff6358f8597607652928a6431eced5bfd4",
        21440,
        "6e7d2106041d3cacac75a5d47ea9b62a96dea5158c68a7bc304c123adfa600a4"
    ],
    "EN1": [
        18660,
        "1a0ba361473f39a8dedf5cf3e04fe5551f1b04ce4102aeed207665db9078cd4f",
        "f4b92028abd3d027211dfac791c2790b2291e13b",
        24880,
        "ffbbe34d7c5c116bdd183dbdbc1b2708d8ef023102cee371db518754af941547"
    ],
    "EN2": [
        14722,
        "1f0c77a46f456941fb1db5f44befa43b28f2d6f8883755f10f67482f18790bc0",
        "4d322350f0ee230e528e5e98d46d8fb9218ec50e",
        19632,
        "1d3153d313e2894e16f8a5a815d76f0918c3927d501776e1df017fec3b66ec4d"
    ],
    "EN3": [
        18321,
        "3fa82d1a699ccabc07dddb90ab8fe258fa26f094a4dff1c6059c241ff3ba8720",
        "14663351bd3c4bfef8afb406c63b0a7e233ff4bf",
        24428,
        "be917b26f3c23ec5c65d7e23ea41ff996d51b6529ecc8ce6341bdba0466680df"
    ],
    "EN4": [
        16444,
        "6f49ebeb6c8933432a06591d17a342f96202065ca6ecd17e736198068b34ea29",
        "0bdb7083ab4aba56e353e5ad2d68a331abaabdf4",
        21928,
        "e5562acb1681bc92f09cc8992cce3f884be5303d217a63672b82d2e64c522e5e"
    ],
    "MX1": [
        17968,
        "4a18e251cc79d809e52fa4656e9bf89451e424c0afe9888b050c103a3ab5d310",
        "e46bff9d080e4efa8bb73fab7a18a7ebe278880a",
        23960,
        "163cf841f53bf7c68ed7982dff16c6a28000450e241134004ef73f277cc9f1d2"
    ],
    "MX2": [
        17933,
        "4058411f5ce5656cda6d30578d02bd52a9c9b29ee79fd0d35a25aec95334ecfa",
        "e266bfda1fa53af4f126438defe0133447f98e6d",
        23912,
        "c7b5164d30e0dfa7509bd4d54ab574ffc12ef610232e18925f3110e1832c8286"
    ],
    "MX3": [
        15292,
        "eaa631a1967ed20ea62e61d6e7c276b323adf576643bbfb22a05ceeadb594cc3",
        "25f456092a58e46260443f10953daf5e25d709cf",
        20392,
        "4ad421405829faf6006dee2f34c9de62bb1025b10242cbd2f4f094c9cdaba649"
    ],
    "MX4": [
        16763,
        "c1a4771cdd0983772c4e778e0cd0ac12bc9eb0114145ab5d40b3abda76c5f4ce",
        "6fe3937d961043952aa2bbf93390099c0b65698e",
        22352,
        "150ecd0e9005a1efc4df8f4a5e6d1c26115faaf5c3cb59b16996356384958538"
    ],
    "BLANK1": [
        2247,
        "81f3962ff8b51a58b9f4d8585b74c73a35a0c4dfd67bbcfebc54e3c0602f0fe6",
        "dc9b698286d1edcb7d6a823667970510de7361ea",
        2996,
        "8de42e4c4f6bc1311f8bc88cb4beb33db0fad9853e0a03b1c975d20935d73bbf"
    ],
    "BLANK2": [
        2247,
        "81f3962ff8b51a58b9f4d8585b74c73a35a0c4dfd67bbcfebc54e3c0602f0fe6",
        "dc9b698286d1edcb7d6a823667970510de7361ea",
        2996,
        "8de42e4c4f6bc1311f8bc88cb4beb33db0fad9853e0a03b1c975d20935d73bbf"
    ]
}
def verify_png(data):
    need(data[:8]==b"\x89PNG\r\n\x1a\n","CORPUS_PNG_MAGIC")
    off=8; kinds=[]
    while off<len(data):
        need(off+12<=len(data),"CORPUS_PNG_SECTION")
        count=int.from_bytes(data[off:off+4],"big");kind=data[off+4:off+8]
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
        kinds.append(kind);off=end
    need(kinds[:2]==[b"IHDR",b"pHYs"] and kinds[-1:]==[b"IEND"] and len(kinds)>=4 and
         all(k==b"IDAT" for k in kinds[2:-1]),"CORPUS_PNG_LAYOUT")

def frozen_images(root):
    source=Path(__file__).absolute()
    need(source.resolve(strict=True)==source and source.is_file(),"FIXTURE_SOURCE")
    carrier=source.parent/"fixtures"/"arabic-ocr-frozen-v1"
    need(carrier.resolve(strict=True)==carrier and carrier.is_dir() and
         set(os.listdir(carrier))=={n+".png.b64" for n in FROZEN},"FIXTURE_CARRIER_INVENTORY")
    images=mk(root/"images")
    for name,(size,sha,git,b64_size,b64_sha) in FROZEN.items():
        raw=file_data(carrier/(name+".png.b64"),b64_size)
        need(len(raw)==b64_size and digest(raw)==b64_sha,"FIXTURE_CARRIER_BYTES")
        data=base64.b64decode(raw,validate=True)
        need(len(data)==size and digest(data)==sha and git_blob(data)==git and
             base64.b64encode(data)==raw,"FIXTURE_DECODE")
        verify_png(data)
        new_file(images/(name+".png"),data)
    verify_images(root)
    print("OCR_CPU_FROZEN_CORPUS_PASS renderer=PRE_RENDERED_DEJAVU2_37_PILLOW13 clean=12 blank=2 bytes=208777",flush=True)

def verify_images(root):
    images=root/"images";own_dir(images)
    need(set(os.listdir(images))=={n+".png" for n in FROZEN},"FIXTURE_INVENTORY")
    for name,(size,sha,git,_,_) in FROZEN.items():
        data=file_data(images/(name+".png"),size)
        need(len(data)==size and digest(data)==sha and git_blob(data)==git,"FIXTURE_REPROOF")
        verify_png(data)

def inputs_reproof(root,phase):
    for name,(size,sha) in PACKS.items():
        b=file_data(root/"tessdata"/(name+".traineddata"),size)
        need(len(b)==size and git_blob(b)==sha,"PACK_REPROOF")
    need(set(os.listdir(root/"tessdata"))=={name+".traineddata" for name in PACKS},"PACK_INVENTORY")
    need(git_blob(file_data(root/"tessdata-LICENSE",11358))=="d645695673349e3947e8e5ae42332d0ac3164cd7","PACK_LICENSE")
    runtime_reproof(root,phase)
    verify_images(root)

def prepare(root,uid,gid):
    global STAGE
    own_dir(root)
    need(not list(root.iterdir()) and os.getuid()==os.geteuid()==uid>0 and
         os.getgid()==os.getegid()==gid and os.getresuid()==(uid,uid,uid) and
         os.getresgid()==(gid,gid,gid) and sys.version_info[:2]==(3,12)
         and os.uname().machine=="x86_64" and os.getppid()==1 and os.getgroups()==[],"HOST_ADMISSION")
    status={line.split(":",1)[0]:line.split(":",1)[1].strip()
            for line in Path("/proc/self/status").read_text().splitlines() if ":" in line}
    need(all(int(status[k],16)==0 for k in ("CapInh","CapPrm","CapEff","CapBnd","CapAmb")) and
         status["NoNewPrivs"]=="1","HOST_PRIVILEGE")
    subreaper()
    home=mk(root/"home")
    env=clean_env(home)
    STAGE="FROZEN_CORPUS"
    frozen_images(root)
    STAGE="RUNTIME_PACKAGES"
    runtime,lib,lept=packages(root,env)
    STAGE="RUNTIME_LOADER"
    proof=loader_proof(root,"pre")
    new_file(root/"runtime-proof.json",json.dumps(proof).encode())
    print("OCR_CPU_LOADER_OBSERVED count="+str(len(proof)-1)+" sha256="+digest(json.dumps([(r[0],r[3],r[4],r[5],r[6]) for r in proof]).encode()),flush=True)
    STAGE="PRE_PACK_REPROOF"
    runtime_reproof(root,"before-packs")
    verify_images(root)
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

# Exact frozen synthetic corpus references. No external datasets. The fixed
# pixels were rendered from these lines and directions before this run.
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

def evaluate(root,old_ns,uid,gid):
    global STAGE
    own_dir(root)
    need(os.getuid()==os.geteuid()==uid>0 and os.getgid()==os.getegid()==gid and os.getgroups()==[]
         and os.getresuid()==(uid,uid,uid) and os.getresgid()==(gid,gid,gid)
         and os.getppid()==1 and os.readlink("/proc/self/ns/net")!=old_ns,"OFFLINE_OWNER")
    status={line.split(":",1)[0]:line.split(":",1)[1].strip()
            for line in Path("/proc/self/status").read_text().splitlines() if ":" in line}
    need(all(int(status[k],16)==0 for k in ("CapInh","CapPrm","CapEff","CapBnd","CapAmb")) and
         status["NoNewPrivs"]=="1","OFFLINE_PRIVILEGE")
    subreaper()
    e=clean_env(root/"home")
    link,err=short_run(["/usr/sbin/ip","-j","link","show"],root,e,"offline-links")
    need(not err,"OFFLINE_LINK_STDERR")
    links=json.loads(link)
    need(len(links)==1 and links[0]["ifname"]=="lo" and "LOOPBACK" in links[0]["flags"] and "UP" not in links[0]["flags"],
         "OFFLINE_LINK")
    for family in ("-4","-6"):
        r,err=short_run(["/usr/sbin/ip","-j",family,"route","show","table","all"],root,e,"offline-"+family[1])
        need(not err and json.loads(r)==[],"OFFLINE_ROUTES")
    print("OCR_CPU_OFFLINE_NONROOT_NAMESPACE_PASS",flush=True)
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
    images=root/"images"
    need(len(CASES)==12 and len(BLANKS)==2 and set(FROZEN)=={r[0] for r in (*CASES,*BLANKS)},"CORPUS_COUNT")
    verify_images(root)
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
    children_absent()
    print("OCR_CPU_FINAL_INPUTS_REPROOF_PASS",flush=True)
    need(all_ok,"QUALITY_GATE")
    print("OCR_CPU_SYNTHETIC_HOST_ONLY_PASS NO_ANDROID_NO_VISION_NO_RELEASE",flush=True)

def main():
    os.umask(0o077)
    need(len(sys.argv) in (5,6),"ARGS")
    root=Path(sys.argv[2])
    need(root.is_absolute() and root.resolve(strict=True)==root,"ROOT")
    if sys.argv[1]=="prepare" and len(sys.argv)==5: prepare(root,int(sys.argv[3]),int(sys.argv[4]))
    elif sys.argv[1]=="evaluate" and len(sys.argv)==6:
        evaluate(root,sys.argv[3],int(sys.argv[4]),int(sys.argv[5]))
    else: raise Hold("MODE")
if __name__=="__main__":
    try: main()
    except Hold as exc:
        print("OCR_CPU_HOLD stage="+STAGE+" reason="+str(exc),flush=True); sys.exit(1)
    except BaseException:
        print("OCR_CPU_HOLD stage="+STAGE+" reason=FIXED_UNCLASSIFIED",flush=True); sys.exit(1)
