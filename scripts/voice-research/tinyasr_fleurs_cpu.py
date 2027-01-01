"""One frozen, disposable TinyASR CPU diagnostic. No owner audio or publication."""
import argparse
import ctypes
import hashlib
import json
import math
import os
from pathlib import Path
import re
import resource
import select
import signal
import stat
import statistics
import struct
import subprocess
import sys
import time
import urllib.parse
import zlib

ENGINE_REV = "388ffb2eb7d3ba39d9c6b39272f2d6a47b1dc454"
MODEL_REV = "5a28c46e018f4bf51b8d77e3f8d0a632bfd948be"
MODEL_BASE = "https://huggingface.co/TelegramMessenger/TinyASR"
LOCK_SOURCE = "0c7e17fab1955039c88bb161a1fb893fa0aba5f5"
LOCK_SHA = "a17312db3028d727adf360c9386c56902e774ac4581eb3ca1b1392d2756ea8bf"
LOCK_FILES = {
    "whisper_bilingual_cpu_smoke.py": ("78f101f6596d74cca788639c2a1d9f13470eded7", 9676),
    "whisper_bilingual_sample_lock.json": ("da8f2b6a9ed17042744bb2576d37b3205700c142", 2388),
    "whisper_bilingual_validation.py": ("9231a30ba2c7910cc7aa2ee8efebc3890c77368b", 16195),
    "whisper_bilingual_validation_lock.json": ("d4cd509b1795c993c759a7d1390bc1b80b426326", 11580),
    "whisper_vad_locked_gate.py": ("d58203a11e2df8cbcfe463bb489bf650dfa877ad", 8788),
}
# Official HF LFS pointer blob identities, NOT content digests. Get each exact
# pointer first, hash it, validate the schema, then admit only its SHA256/size.
PACKS = {
    "ar": ("ar.tzf.gz", "20a7490cde23b4695ea0648d23f436860e8d78da", 31288180, 128*1024**2),
    "en": ("en-ru-uk.tzf.gz", "420270c4c45d7e0a53cfb4145615fa6156e19c8e", 33400935, 128*1024**2),
    "vad": ("silero_vad.onnx.gz", "a38a12df11f1782244fd0d90986c25a6c2b86ed1", 1936861, 8*1024**2),
}
MODEL_METADATA = {
    "LICENSE": ("7a4a3ea2424c09fbe48d455aed1eaa94d9124835",11357),
    "README.md": ("180e347c2ad8a54ef403194d505b3045ed923c68",29721),
    "models.json": ("ef385797eabf2075ba802c7e095924b45a4ed6df",5960),
}
MAX_OUTPUT = 32768
LEGACY_RSS_KIB = int(1.2*1024**2)
TARGET_RSS_KIB = 350*1024
TOTAL_SECONDS = 600
STOP_SIGNALS = {signal.SIGTERM, signal.SIGINT, signal.SIGHUP}
DOWNLOAD_HOSTS = {
    "huggingface.co", "cas-bridge.xethub.hf.co",
    "cas-server.xethub.hf.co", "cas-server.xethub-eu.hf.co",
    "transfer.xethub.hf.co", "transfer.xethub-eu.hf.co",
    "cdn-lfs-us-1.hf.co", "cdn-lfs-eu-1.hf.co",
    "us.aws.cdn.hf.co", "us.gcp.cdn.hf.co",
}
# Official HF transfer endpoint allowlist, not suffix or wildcard matching:
# https://huggingface.co/docs/hub/models-downloading
LIBC = ctypes.CDLL(None, use_errno=True)
LIBC.prctl.argtypes = [ctypes.c_int, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong, ctypes.c_ulong]
LIBC.prctl.restype = ctypes.c_int
STOP_REQUESTED = False

class AdmissionError(RuntimeError):
    pass

class ContainmentError(AdmissionError):
    pass

def require(ok):
    if not ok:
        raise AdmissionError("frozen evidence admission")

def regular(path):
    return stat.S_ISREG(path.lstat().st_mode)

def digest(path, cap):
    require(regular(path) and 0 < path.stat().st_size <= cap)
    h = hashlib.sha256()
    n = 0
    with path.open("rb") as f:
        while part := f.read(65536):
            n += len(part)
            require(n <= cap)
            h.update(part)
    require(n == path.stat().st_size)
    return h.hexdigest(), n

def git_blob(payload):
    return hashlib.sha1(b"blob " + str(len(payload)).encode("ascii") + b"\0" + payload).hexdigest()

def load_locked_sources(directory):
    require(directory.is_dir() and not directory.is_symlink())
    require({item.name for item in directory.iterdir()} == set(LOCK_FILES))
    for name, (oid, size) in LOCK_FILES.items():
        p = directory / name
        require(regular(p) and p.stat().st_size == size and git_blob(p.read_bytes()) == oid)
    require(digest(directory/"whisper_bilingual_validation_lock.json", 11580)[0] == LOCK_SHA)
    # Import exactly the previously verified source files, never ambient modules.
    sys.path.insert(0, str(directory.resolve()))
    import whisper_bilingual_cpu_smoke as smoke
    import whisper_bilingual_validation as validation
    import whisper_vad_locked_gate as vad
    for mod in (smoke, validation, vad):
        require(Path(mod.__file__).resolve().parent == directory.resolve())
    require(validation.REV == "70bb2e84b976b7e960aa89f1c648e09c59f894dd")
    lock = validation.checked_lock()
    require(len(lock["rows"]) == 24 and lock["source_bytes"] == 14036592)
    require(sum(x["config"] == "ar_eg" for x in lock["rows"]) ==
            sum(x["config"] == "en_us" for x in lock["rows"]) == 12)
    require(smoke.normalize("  أَهْلًا، World! ") == "أهلا world")
    return smoke, validation, vad, lock

def allowed_download_url(url):
    try:
        if not isinstance(url,str) or not 0 < len(url) <= 8192 or any(ord(x)<33 or ord(x)>126 for x in url):
            return False
        parsed=urllib.parse.urlsplit(url)
        host=parsed.hostname
        return (parsed.scheme=="https" and host in DOWNLOAD_HOSTS and
                parsed.netloc.lower() in (host,host+":443") and
                parsed.username is None and parsed.password is None and
                parsed.port in (None,443) and not parsed.fragment and parsed.path.startswith("/"))
    except (ValueError,TypeError):
        return False

def curl_exact(url, output, cap, redirect):
    require(not output.exists() and url.startswith(MODEL_BASE + "/") and allowed_download_url(url))
    deadline=time.monotonic()+(120 if redirect else 30)
    # No curl automatic redirect, curlrc, ambient proxy, credentials, or glob.
    # Each next host is independently checked before making the next request.
    response_meta=output.with_name(output.name+".response")
    try:
        for hop in range(6 if redirect else 1):
            remaining=deadline-time.monotonic()
            require(remaining>0 and allowed_download_url(url))
            args=["/usr/bin/curl","-q","--silent","--show-error","--fail",
                  "--globoff","--noproxy","*","--proto","=https","--proto-redir","=https",
                  "--max-redirs","0","--connect-timeout","10","--max-time",str(max(1,int(remaining))),
                  "--max-filesize",str(cap),"--output",str(output),
                  "--write-out","%{http_code}\n%{redirect_url}\n","--",url]
            # Metadata may hold a presigned URL; never print it.
            parent=os.getpid()
            def curl_limits():
                if LIBC.prctl(1,signal.SIGKILL,0,0,0)!=0 or os.getppid()!=parent:
                    os._exit(126)
                limit=max(cap,8256)
                resource.setrlimit(resource.RLIMIT_FSIZE,(limit,limit))
                resource.setrlimit(resource.RLIMIT_CORE,(0,0))
            with response_meta.open("xb") as meta:
                run=subprocess.run(args,stdout=meta,stderr=subprocess.DEVNULL,
                                   timeout=remaining+2,env=clean_child_env(),preexec_fn=curl_limits)
            require(time.monotonic() < deadline and run.returncode==0 and regular(output) and output.stat().st_size<=cap and
                    regular(response_meta) and response_meta.stat().st_size<=8256)
            status=response_meta.read_text(encoding="ascii").split("\n")
            response_meta.unlink()
            require(len(status)==3 and status[2]=="")
            if status[0]=="200":
                require(not status[1] and time.monotonic()<deadline)
                return
            require(redirect and hop<5 and status[0] in ("301","302","303","307","308") and
                    allowed_download_url(status[1]) and output.stat().st_size<=65536)
            url=status[1]
            output.unlink()
        raise AdmissionError("redirect bound")
    finally:
        response_meta.unlink(missing_ok=True)

def unpack_one(gzip_file, output, cap):
    require(not output.exists())
    dec = zlib.decompressobj(16 + zlib.MAX_WBITS)
    count = 0
    with gzip_file.open("rb") as src, output.open("xb") as dst:
        while part := src.read(65536):
            require(not dec.eof)
            data = dec.decompress(part, cap-count+1)
            count += len(data)
            require(count <= cap and not dec.unconsumed_tail and not dec.unused_data)
            dst.write(data)
    require(dec.eof and not dec.unconsumed_tail and not dec.unused_data and count > 0)
    return digest(output, cap)

def check_model_metadata(folder):
    for name,(oid,size) in MODEL_METADATA.items():
        p=folder/name
        require(regular(p) and p.stat().st_size == size and git_blob(p.read_bytes()) == oid)
    require("Apache License" in (folder/"LICENSE").read_text(encoding="utf-8"))
    catalog=json.loads((folder/"models.json").read_text(encoding="utf-8"))
    for key,languages in (("ar",{"ar","ar-YE"}),("en",{"en"}),("vad",{"silero-vad"})):
        filename=PACKS[key][0]
        matches=[r for r in catalog if r["model"] == f"{MODEL_BASE}/resolve/main/models/{filename}"]
        require(len(matches)==1 and matches[0]["version"]==10 and languages<=set(matches[0]["languages"]))

def prepare_models(folder):
    folder.mkdir(mode=0o700, parents=False, exist_ok=False)
    for name,(_,size) in MODEL_METADATA.items():
        curl_exact(f"{MODEL_BASE}/raw/{MODEL_REV}/{name}",folder/name,size,False)
    check_model_metadata(folder)
    records = {}
    for key, (name, pointer_oid, expected_size, cap) in PACKS.items():
        pointer = folder/(key+".pointer")
        packed = folder/(key+".gz")
        output = folder/(key+(".onnx" if key == "vad" else ".tzf"))
        curl_exact(f"{MODEL_BASE}/raw/{MODEL_REV}/models/{name}", pointer, 1024, False)
        require(git_blob(pointer.read_bytes()) == pointer_oid)
        schema = re.fullmatch(rb"version https://git-lfs.github.com/spec/v1\noid sha256:([0-9a-f]{64})\nsize ([0-9]+)\n?",
                              pointer.read_bytes())
        require(schema is not None and schema[2] == str(expected_size).encode("ascii"))
        expected_sha = schema[1].decode("ascii")
        curl_exact(f"{MODEL_BASE}/resolve/{MODEL_REV}/models/{name}", packed, expected_size, True)
        require(digest(packed, expected_size) == (expected_sha, expected_size))
        unpacked_sha, unpacked_size = unpack_one(packed, output, cap)
        records[key] = {"pointer_blob": pointer_oid, "packed_sha256": expected_sha,
                        "packed_bytes": expected_size, "unpacked_sha256": unpacked_sha,
                        "unpacked_bytes": unpacked_size}
    (folder/"intake.private.json").write_text(json.dumps(records, sort_keys=True), encoding="ascii")
    print("TINYASR_PINNED_INTAKE " + json.dumps({"model_revision":MODEL_REV,"packs":records},
                                               sort_keys=True), flush=True)

def check_models(folder):
    check_model_metadata(folder)
    p = folder/"intake.private.json"
    require(regular(p) and p.stat().st_size <= 4096)
    records = json.loads(p.read_text(encoding="ascii"))
    require(set(records) == set(PACKS))
    for key, (_, pointer_oid, expected_size, cap) in PACKS.items():
        pointer = folder/(key+".pointer")
        packed = folder/(key+".gz")
        unpacked = folder/(key+(".onnx" if key == "vad" else ".tzf"))
        row = records[key]
        require(regular(pointer) and pointer.stat().st_size <= 1024)
        require(git_blob(pointer.read_bytes()) == pointer_oid)
        schema = re.fullmatch(rb"version https://git-lfs.github.com/spec/v1\noid sha256:([0-9a-f]{64})\nsize ([0-9]+)\n?",
                              pointer.read_bytes())
        require(schema is not None and schema[2] == str(expected_size).encode("ascii"))
        require(row["pointer_blob"] == pointer_oid and row["packed_bytes"] == expected_size and
                row["packed_sha256"] == schema[1].decode("ascii") and
                digest(packed, expected_size) == (row["packed_sha256"], expected_size))
        require(digest(unpacked, cap) == (row["unpacked_sha256"], row["unpacked_bytes"]))
        # Reconstruct in a fresh private file to independently bind the exact
        # uncompressed bytes to the pinned compressed pointer before execution.
        check = folder/(key+".recheck")
        try:
            require(unpack_one(packed, check, cap) ==
                    (row["unpacked_sha256"], row["unpacked_bytes"]))
        finally:
            check.unlink(missing_ok=True)
    return records

def unique_keys(pairs):
    out={}
    for key,value in pairs:
        require(key not in out)
        out[key]=value
    return out

def transcript(path):
    require(regular(path) and path.stat().st_size <= MAX_OUTPUT)
    raw = path.read_text(encoding="utf-8", errors="strict")
    pieces = []
    count = 0
    for line in raw.splitlines():
        require(bool(line))
        words = json.loads(line,object_pairs_hook=unique_keys)
        require(isinstance(words, list))
        for w in words:
            require(isinstance(w, dict) and set(w) in ({"text","start","end"}, {"text","start","end","join"}))
            token = w["text"]
            require(isinstance(token,str) and len(token) <= 4096 and
                    not any(ord(c) < 32 for c in token))
            require(type(w["start"]) in (int,float) and type(w["end"]) in (int,float) and
                    math.isfinite(w["start"]) and math.isfinite(w["end"]) and
                    0 <= w["start"] <= w["end"] <= 16)
            require("join" not in w or w["join"] is True)
            count += 1
            require(count <= 2048)
            if pieces and not w.get("join", False):
                pieces.append(" ")
            pieces.append(token)
    return "".join(pieces)

def clean_child_env():
    # No credential, proxy, preload, certificate override, Python or curl config environment.
    home=os.environ.get("HOME")
    require(home is not None and Path(home).is_dir() and not Path(home).is_symlink())
    return {"PATH":"/usr/sbin:/usr/bin:/sbin:/bin","HOME":home,"LC_ALL":"C.UTF-8"}

def stop_handler(_signum,_frame):
    # Only record the request. Never raise asynchronously: a signal delivered
    # on unmask during bounded drainage must not overwrite ContainmentError.
    global STOP_REQUESTED
    STOP_REQUESTED=True

def require_running():
    if STOP_REQUESTED:
        raise AdmissionError("supervisor stop")

def poll_owned(proc):
    # Do not let a signal interrupt the tiny interval between reaping a PID and
    # marking it reaped: never issue a kill against a potentially recycled PID.
    mask=signal.pthread_sigmask(signal.SIG_BLOCK,STOP_SIGNALS)
    try:
        pid,status,usage=os.wait4(proc.pid,os.WNOHANG)
        if pid==0:
            return None
        require(pid==proc.pid)
        proc.returncode=os.waitstatus_to_exitcode(status)
        return usage
    finally:
        signal.pthread_sigmask(signal.SIG_SETMASK,mask)

def wait_owned(proc,deadline,draining=False):
    while True:
        if not draining:
            require_running()
        # Reap before considering the observed deadline every time; a late
        # successful reap is cleanup only, never an accepted decode.
        usage=poll_owned(proc)
        observed=time.monotonic()
        if observed>=deadline:
            raise AdmissionError("owned process deadline")
        if not draining:
            require_running()
        if usage is not None:
            return usage
        time.sleep(min(0.02,max(0.0,deadline-observed)))

def kill_and_drain_owned(proc):
    # Popen returned the direct child and nobody else reaps it. Until wait4
    # completes, its PID cannot be recycled. Group and session must both match
    # our freshly created leader; never issue a system-wide kill.
    try:
        mask=signal.pthread_sigmask(signal.SIG_BLOCK,STOP_SIGNALS)
        try:
            if proc.returncode is not None or poll_owned(proc) is not None:
                return
            proved=False
            try:
                proved=os.getpgid(proc.pid)==proc.pid and os.getsid(proc.pid)==proc.pid
                if proved:
                    os.killpg(proc.pid,signal.SIGKILL)
                else:
                    # Only the still-unreaped direct child is safe when group
                    # proof failed. The pinned driver creates no child process.
                    os.kill(proc.pid,signal.SIGKILL)
            except ProcessLookupError:
                pass
            usage=wait_owned(proc,time.monotonic()+5,draining=True)
            require(usage is not None and proved)
            print("TINYASR_OWNED_GROUP_DRAINED",flush=True)
        finally:
            signal.pthread_sigmask(signal.SIG_SETMASK,mask)
    except Exception:
        raise ContainmentError("owned group drain unconfirmed") from None

def set_parent_death(parent):
    if LIBC.prctl(1,signal.SIGKILL,0,0,0)!=0 or os.getppid()!=parent:
        os._exit(126)

def run_native_owned(args, meta, total_deadline):
    require_running()
    parent=os.getpid()
    proc=None
    deadline=min(time.monotonic()+60,total_deadline)
    # A worker is its own session/group and direct child of this supervisor;
    # kernel parent-death SIGKILL is set before exec (and checked by the driver).
    mask=signal.pthread_sigmask(signal.SIG_BLOCK,STOP_SIGNALS)
    try:
        def child_setup():
            set_parent_death(parent)
            resource.setrlimit(resource.RLIMIT_AS,(3*1024**3,3*1024**3))
            resource.setrlimit(resource.RLIMIT_FSIZE,(1*1024**2,1*1024**2))
            resource.setrlimit(resource.RLIMIT_CORE,(0,0))
            signal.pthread_sigmask(signal.SIG_SETMASK,mask)
        try:
            with meta.open("xb") as safe_stdout:
                proc=subprocess.Popen(args+[str(parent)],stdout=safe_stdout,stderr=subprocess.DEVNULL,
                                      stdin=subprocess.DEVNULL,start_new_session=True,
                                      preexec_fn=child_setup,env=clean_child_env())
                require(proc.pid>0 and os.getpgid(proc.pid)==proc.pid and os.getsid(proc.pid)==proc.pid)
        finally:
            signal.pthread_sigmask(signal.SIG_SETMASK,mask)
        usage=wait_owned(proc,deadline)
        require_running()
        require(time.monotonic()<deadline and proc.returncode==0 and 0<usage.ru_maxrss<=3*1024**2)
        return int(usage.ru_maxrss)
    finally:
        if proc is not None and proc.returncode is None:
            # Drain ignores pending STOP; containment failure remains the
            # dominating error, not an ordinary interruption.
            kill_and_drain_owned(proc)

def supervisor_self_test(folder):
    folder.mkdir(mode=0o700,parents=False,exist_ok=False)
    # Same launcher and PID/session verification as the real native driver,
    # exercised with a no-data child before any model/audio transfer.
    check=("import ctypes,os,signal,sys,time;"
           "s=ctypes.c_int();lib=ctypes.CDLL(None);"
           "assert lib.prctl(2,ctypes.byref(s),0,0,0)==0 and s.value==9;"
           "assert os.getppid()==int(sys.argv[1]) and os.getpid()==os.getsid(0)==os.getpgid(0);"
           "print('OWNED_CHILD_READY',flush=True);")
    py=sys.executable
    normal=folder/"normal.meta"
    timed=folder/"timed.meta"
    require(run_native_owned([py,"-I","-c",check],normal,time.monotonic()+5)>0)
    require_running()
    require(normal.read_bytes()==b"OWNED_CHILD_READY\n")
    try:
        run_native_owned([py,"-I","-c",check+"time.sleep(60)"],timed,time.monotonic()+2)
    except ContainmentError:
        raise
    except AdmissionError as e:
        require(str(e)=="owned process deadline")
    else:
        raise AdmissionError("timeout fixture unexpectedly finished")
    require_running()
    require(timed.read_bytes()==b"OWNED_CHILD_READY\n")
    # Independently prove kernel parent-death backstop. The helper spawns
    # exactly one sleeping child in a separate session; hold its pidfd before
    # killing the exact unreaped helper. Never infer death from PID reuse.
    require(hasattr(os,"pidfd_open") and hasattr(signal,"pidfd_send_signal"))
    # Test process only: adopt and reap the one synthetic grandchild after
    # killing its helper parent, rather than leave a zombie for init.
    require(LIBC.prctl(36,1,0,0,0)==0)
    helper_code=(
        "import ctypes,os,signal,subprocess,sys,time\n"
        "lib=ctypes.CDLL(None,use_errno=True);parent=os.getpid()\n"
        "def setup():\n"
        "    if lib.prctl(1,9,0,0,0)!=0 or os.getppid()!=parent: os._exit(126)\n"
        "child=subprocess.Popen([sys.executable,'-I','-c','import time;time.sleep(60)'],"
        "start_new_session=True,preexec_fn=setup,stdin=subprocess.DEVNULL,"
        "stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)\n"
        "print(child.pid,flush=True)\n"
        "child.wait()\n")
    owner=os.getpid()
    helper=None
    childfd=None
    child=None
    child_reaped=False
    mask=signal.pthread_sigmask(signal.SIG_BLOCK,STOP_SIGNALS)
    try:
        def helper_setup():
            set_parent_death(owner)
            signal.pthread_sigmask(signal.SIG_SETMASK,mask)
        try:
            helper=subprocess.Popen([py,"-I","-c",helper_code],start_new_session=True,
                                    preexec_fn=helper_setup,stdin=subprocess.DEVNULL,
                                    stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,
                                    env=clean_child_env())
            require(os.getpgid(helper.pid)==helper.pid and os.getsid(helper.pid)==helper.pid)
        finally:
            signal.pthread_sigmask(signal.SIG_SETMASK,mask)
        require(bool(select.select([helper.stdout],[],[],5)[0]))
        require_running()
        raw=os.read(helper.stdout.fileno(),32)
        require(re.fullmatch(rb"[1-9][0-9]{0,9}\n",raw) is not None)
        child=int(raw)
        require(child!=helper.pid and os.getpgid(child)==child and os.getsid(child)==child)
        status=Path(f"/proc/{child}/status").read_text(encoding="ascii")
        require(re.search(r"^PPid:\s+"+str(helper.pid)+r"$",status,re.MULTILINE) is not None)
        childfd=os.pidfd_open(child,0)
        p=select.poll()
        p.register(childfd,select.POLLIN)
        require(not p.poll(0))
        kill_and_drain_owned(helper)
        if not p.poll(5000):
            signal.pidfd_send_signal(childfd,signal.SIGKILL)
            p.poll(5000)
            raise ContainmentError("parent-death backstop unconfirmed")
        owned,status,_=os.wait4(child,os.WNOHANG)
        child_reaped=owned==child
        require(child_reaped and os.WIFSIGNALED(status) and os.WTERMSIG(status)==signal.SIGKILL)
        require_running()
        print("TINYASR_SUPERVISOR_SELF_TEST_OK normal_exit=1 owned_timeout=1 parent_death_pidfd_reaped=1",flush=True)
    finally:
        # Every held child fd is settled even if helper drain or pipe close
        # failed. Convert uncertain cleanup to ContainmentError so it cannot
        # be reported as an ordinary interrupted but safely drained job.
        try:
            if helper is not None and helper.returncode is None:
                kill_and_drain_owned(helper)
        finally:
            try:
                if helper is not None and helper.stdout is not None:
                    try:
                        helper.stdout.close()
                    except OSError:
                        raise ContainmentError("helper pipe cleanup") from None
            finally:
                if childfd is not None:
                    try:
                        if not child_reaped:
                            pending=select.poll()
                            pending.register(childfd,select.POLLIN)
                            fallback=not pending.poll(5000)
                            if fallback:
                                signal.pidfd_send_signal(childfd,signal.SIGKILL)
                                require(bool(pending.poll(5000)))
                            # Even if helper cleanup failed, explicitly try to
                            # settle this exact child fd under our subreaper.
                            owned,_,_=os.wait4(child,os.WNOHANG)
                            require(owned==child)
                            if fallback:
                                raise ContainmentError("helper child backstop failed")
                    except Exception:
                        raise ContainmentError("helper child settlement unconfirmed") from None
                    finally:
                        try:
                            os.close(childfd)
                        except OSError:
                            raise ContainmentError("helper pidfd close") from None
    require_running()

def decode(driver, models, folder, pcm, lang, name, total_deadline):
    # Canonical signed PCM16 maps to normalized float32; no resample/crop.
    require(len(pcm) % 2 == 0 and 0 < len(pcm) <= 15*16000*2)
    x = struct.unpack(f"<{len(pcm)//2}h", pcm)
    float_file = folder/(name+".f32")
    output = folder/(name+".private.jsonl")
    meta = folder/(name+".meta")
    with float_file.open("xb") as f:
        f.write(struct.pack(f"<{len(x)}f", *(i/32768.0 for i in x)))
    start = time.perf_counter()
    drained=True
    try:
        require_running()
        require(time.monotonic()<total_deadline)
        peak=run_native_owned([str(driver),str(models/(lang+".tzf")),str(models/"vad.onnx"),
                               lang,str(float_file),str(output)],meta,total_deadline)
        elapsed=time.perf_counter()-start
        require(regular(meta) and meta.stat().st_size<=256)
        match=re.fullmatch(rb"TINYASR_DRIVER_OK abi=10 threads=4 beam=4 owned_session=1 pdeathsig=9 chunk_ms=([0-9]{1,4}) lang=(ar|en)\n",
                           meta.read_bytes())
        require(match is not None and match[2].decode("ascii")==lang and 0<int(match[1])<=2000)
        result=transcript(output)
        require_running()
        require(time.monotonic()<total_deadline)
        return result,elapsed,peak,int(match[1])
    except ContainmentError:
        drained=False
        raise
    finally:
        # Only remove per-call input/output after the direct worker was reaped
        # or no native worker was created. Unconfirmed drain fails the entire
        # ephemeral job; kernel parent-death SIGKILL is the emergency backstop.
        if drained:
            for path in (float_file,output,meta):
                path.unlink(missing_ok=True)

def evaluate(a, smoke, validation, vad, lock):
    for sig in STOP_SIGNALS:
        signal.signal(sig,stop_handler)
    total_deadline=time.monotonic()+TOTAL_SECONDS
    validation.verify_isolated_network(a.host_netns)
    records = check_models(a.models)
    require_running()
    idx_file = a.fixtures/"fixtures.private.json"
    require(regular(idx_file) and idx_file.stat().st_size <= 65536)
    fixtures = json.loads(idx_file.read_text(encoding="utf-8"))
    index = {(r["config"],r["row"],r["id"]):r for r in fixtures}
    require(len(fixtures) == len(index) == 24)
    for expected in lock["rows"]:
        row = index[(expected["config"],expected["row"],expected["id"])]
        filename = f"{expected['config']}-{expected['row']}-{expected['id']}.wav"
        require(row["filename"] == filename and smoke.sha(row["reference"].encode("utf-8")) == expected["transcription_sha256"])
        wav = a.fixtures/filename
        require(regular(wav) and wav.stat().st_size <= 15*16000*2+44)
        form,bits,pcm = validation.canonical_pcm(wav.read_bytes(),expected["num_samples"])
        require((form,bits)==(1,16) and smoke.sha(pcm)==expected["pcm_sha256"])
    negatives = list(vad.synthetic_negatives(a.fixtures))
    require(len(negatives)==4)
    metrics, neg, rss_all, chunk_all = {}, [], [], []
    total = 0.0
    for cfg in ("ar_eg","en_us"):
        lang = cfg.split("_")[0]
        clips = []
        for expected in lock["rows"]:
            if expected["config"] != cfg:
                continue
            row = index[(cfg,expected["row"],expected["id"])]
            _,_,pcm = validation.canonical_pcm((a.fixtures/row["filename"]).read_bytes(),expected["num_samples"])
            hyp,secs,rss,chunk = decode(a.driver,a.models,a.fixtures,pcm,lang,f"positive-{cfg}-{row['row']}",total_deadline)
            ref,hyp_norm = smoke.normalize(row["reference"]),smoke.normalize(hyp)
            words,chars = ref.split(),ref.replace(" ","")
            require(bool(words) and bool(chars))
            clips.append({"word_edits":smoke.edit_distance(words,hyp_norm.split()),
                          "reference_words":len(words),"char_edits":smoke.edit_distance(chars,hyp_norm.replace(" ","")),
                          "reference_chars":len(chars),"exact":ref==hyp_norm,"nonempty":bool(hyp_norm),
                          "cold_rtf":secs/(expected["num_samples"]/16000),"wall_seconds":secs,"rss_kib":rss})
            total += secs
            rss_all.append(rss)
            chunk_all.append(chunk)
        require(len(clips)==12)
        metrics[cfg] = {"wer":sum(x["word_edits"] for x in clips)/sum(x["reference_words"] for x in clips),
                        "cer":sum(x["char_edits"] for x in clips)/sum(x["reference_chars"] for x in clips),
                        "exact":sum(x["exact"] for x in clips),"nonempty":sum(x["nonempty"] for x in clips),
                        "median_cold_rtf":statistics.median(x["cold_rtf"] for x in clips),
                        "p95_cold_rtf":sorted(x["cold_rtf"] for x in clips)[math.ceil(0.95*len(clips))-1],
                        "peak_rss_kib":max(x["rss_kib"] for x in clips)}
        for name,path in negatives:
            form,bits,pcm = validation.canonical_pcm(path.read_bytes(),5*16000)
            require((form,bits)==(1,16))
            hyp,secs,rss,chunk = decode(a.driver,a.models,a.fixtures,pcm,lang,f"negative-{cfg}-{name}",total_deadline)
            neg.append({"language":lang,"case":name,"raw_returned_nonblank":bool(hyp.strip()),
                        "wall_seconds":secs,"rss_kib":rss})
            total += secs
            rss_all.append(rss)
            chunk_all.append(chunk)
    require_running()
    require(time.monotonic()<total_deadline)
    ar,en = metrics["ar_eg"],metrics["en_us"]
    gates = {"ar_wer":ar["wer"]<=.18,"ar_cer":ar["cer"]<=.065,
             "ar_exact_legacy":ar["exact"]>=2,"ar_exact_stronger":ar["exact"]>=8,
             "en_wer":en["wer"]<=.055,"en_cer":en["cer"]<=.03,"en_exact":en["exact"]>=8,
             "all_positives_nonempty":ar["nonempty"]==en["nonempty"]==12,
             "no_false_returned_text":len(neg)==8 and not any(x["raw_returned_nonblank"] for x in neg),
             "rss_legacy":max(rss_all)<=LEGACY_RSS_KIB,"rss_target_350mib":max(rss_all)<=TARGET_RSS_KIB,
             "median_cold_rtf":all(x["median_cold_rtf"]<=1 for x in metrics.values()),
             "total_wall":total<=TOTAL_SECONDS}
    require_running()
    require(time.monotonic()<total_deadline)
    print("TINYASR_CPU_QUALIFICATION "+json.dumps({
        "engine_revision":ENGINE_REV,"model_revision":MODEL_REV,"abi":10,"packs":records,
        "lock_source":LOCK_SOURCE,"lock_sha256":LOCK_SHA,"network":"isolated","threads":4,"beam":4,
        "input":"canonical_pcm16_to_float32", "language_selection":"explicit ar/en",
        "intrinsic_engine_vad":True,"extra_external_vad":False,"negative_metric":"raw returned text after intrinsic VAD",
        "metrics":metrics,"negatives":neg,"peak_rss_kib":max(rss_all),"total_wall_seconds":total,
        "engine_chunk_ms":sorted(set(chunk_all)),"gates":gates,"cpu_accuracy_resource_qualified":all(gates.values()),
        "cancellation_qualified":False,"android_or_samsung_qualified":False,"publication_authorized":False},
        sort_keys=True),flush=True)
    require_running()
    return all(gates.values())

def settled_receipt(path,status):
    require(status in (0,1,2) and path is not None and not path.exists() and not path.is_symlink())
    with path.open("xb") as f:
        f.write(f"TINYASR_EVALUATION_SETTLED status={status}\n".encode("ascii"))

def main():
    p = argparse.ArgumentParser()
    p.add_argument("mode",choices=("prepare","evaluate","verify-network","supervisor-self-test"))
    p.add_argument("--locked-scripts",required=True,type=Path)
    p.add_argument("--fixtures",type=Path)
    p.add_argument("--models",type=Path)
    p.add_argument("--driver",type=Path)
    p.add_argument("--host-netns")
    p.add_argument("--self-test-dir",type=Path)
    p.add_argument("--settlement-file",type=Path)
    a = p.parse_args()
    phase = a.mode
    try:
        require(set(os.environ) <= {"PATH","HOME","LC_ALL","LANG","CARGO_HOME","CARGO_NET_OFFLINE",
                                   "CARGO_TARGET_DIR","RUSTC","RUSTFLAGS","WORK","CARGO","SCRIPT","LOCKED",
                                   "HOST_NETNS","DRIVER_SRC","PWD","SHLVL","_","OLDPWD"})
        smoke,validation,vad,lock = load_locked_sources(a.locked_scripts)
        if a.mode == "verify-network":
            validation.verify_isolated_network(a.host_netns)
            print("TINYASR_BUILD_NETWORK_ISOLATED",flush=True)
            return 0
        if a.mode == "supervisor-self-test":
            require(a.self_test_dir is not None)
            validation.verify_isolated_network(a.host_netns)
            for sig in STOP_SIGNALS:
                signal.signal(sig,stop_handler)
            supervisor_self_test(a.self_test_dir)
            return 0
        require(a.fixtures is not None and a.models is not None)
        if a.mode == "prepare":
            validation.prepare(a.fixtures)
            prepare_models(a.models)
            return 0
        require(a.driver is not None and regular(a.driver) and a.host_netns and a.settlement_file is not None)
        status=0 if evaluate(a,smoke,validation,vad,lock) else 1
        require_running()
        settled_receipt(a.settlement_file,status)
        # A pending late stop is never returned as success. Receipt/status
        # mismatch intentionally retains disposable temp on uncertain exit.
        return 2 if STOP_REQUESTED else status
    except ContainmentError:
        print("TINYASR_OWNED_DRAIN_UNCONFIRMED",flush=True)
        return 3
    except Exception:
        # Never render native output, paths, references, URLs or exception data.
        print("TINYASR_DIAGNOSTIC_BLOCKED phase="+phase,flush=True)
        if a.mode=="evaluate":
            try:
                settled_receipt(a.settlement_file,2)
            except Exception:
                print("TINYASR_EVALUATION_SETTLEMENT_UNCONFIRMED",flush=True)
                return 3
        return 2

if __name__ == "__main__":
    sys.exit(main())
