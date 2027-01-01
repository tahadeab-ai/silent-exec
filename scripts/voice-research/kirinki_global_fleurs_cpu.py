"""Kirinki-Global one frozen CPU qualification; no owner audio or product publication."""
import argparse
import hashlib
import importlib.util
import json
import math
import os
from pathlib import Path
import re
import signal
import stat
import statistics
import struct
import sys
import time
import zipfile

ENGINE_REV = "cafd4191917b27dcaf65d9595231d7e828ff85bd"
MODEL_REV = "89ee3f888432076d31830bc5373405cdd62b317a"
MODEL_BASE = "https://huggingface.co/FeanorLabs/Kirinki-Global"
SUPERVISOR_REV = "0aa87ba2636d1787448bc679d3552ec28d47166f"
SUPERVISOR_GIT = "65695382b84d21add6d23a08cbfc450fa48fdf94"
SUPERVISOR_SHA = "ead6a68b99bcfd0e2bfaaffd09f4842e1c3656da54f33fe213e4745fd506b906"
LOCK_SOURCE = "0c7e17fab1955039c88bb161a1fb893fa0aba5f5"
LOCK_SHA = "a17312db3028d727adf360c9386c56902e774ac4581eb3ca1b1392d2756ea8bf"
MODEL_METADATA = {
    "LICENSE": ("c5699573b2108164a50efe2b496dc9039b30c899",10763),
    "NOTICE": ("9e4df7c19a1ff7171d94b7fcff48077c0fd24755",894),
    "README.md": ("5daa15737b1653cd7217020f848bfc6543a536a3",25602),
    "portable/manifest.json": ("b128ab14cb08a442aa64619fa81cb838b59f07a0",1046),
}
ZIP_NAME = "portable/kirinki-global-v1.zip"
ZIP_GIT = "7e1a40978547754a20c144bd005078ca67c7a6c9"
ZIP_SIZE = 133233274
ZIP_SHA = "ac0e9efac7337aac28cd6973a9b3bb8741a36a7e578417e9153ed451063d39e9"
KBIN_NAME = "kirinki-global-v1.kbin"
KBIN_SIZE = 138551104
KBIN_SHA = "d306e155b15787e1377e360eee16c978c4688ed9dd666cf6cd9229a87d32049e"
LEGACY_RSS_KIB = int(1.2*1024**2)
TARGET_RSS_KIB = 350*1024
TOTAL_SECONDS = 600
MAX_OUTPUT = 32768
supervisor = None

def require(ok):
    if not ok: raise RuntimeError("frozen qualification admission")

def regular(path):
    return stat.S_ISREG(path.lstat().st_mode)

def git_blob(payload):
    return hashlib.sha1(b"blob "+str(len(payload)).encode("ascii")+b"\0"+payload).hexdigest()

def load_supervisor(path):
    global supervisor
    require(regular(path) and path.stat().st_size==34522)
    data=path.read_bytes()
    require(git_blob(data)==SUPERVISOR_GIT and hashlib.sha256(data).hexdigest()==SUPERVISOR_SHA)
    spec=importlib.util.spec_from_file_location("frozen_native_supervisor",path)
    require(spec is not None and spec.loader is not None)
    supervisor=importlib.util.module_from_spec(spec)
    spec.loader.exec_module(supervisor)
    require(Path(supervisor.__file__).resolve()==path.resolve())
    require(supervisor.LOCK_SOURCE==LOCK_SOURCE and supervisor.LOCK_SHA==LOCK_SHA)
    require(supervisor.TOTAL_SECONDS==TOTAL_SECONDS and supervisor.TARGET_RSS_KIB==TARGET_RSS_KIB)
    # The proven intake helper keeps exact HTTPS host, protocol, redirect,
    # output and deadline restrictions. Change only this candidate's HF root.
    supervisor.MODEL_BASE=MODEL_BASE

def check_metadata(folder):
    for name,(oid,size) in MODEL_METADATA.items():
        p=folder/name
        require(regular(p) and p.stat().st_size==size and git_blob(p.read_bytes())==oid)
    require("Apache License" in (folder/"LICENSE").read_text(encoding="utf-8"))
    notice=(folder/"NOTICE").read_text(encoding="utf-8")
    require("Cohere Transcribe 2.0 Nano" in notice and "Apache License" in notice)
    catalog=json.loads((folder/"portable/manifest.json").read_text(encoding="utf-8"),object_pairs_hook=supervisor.unique_keys)
    require(catalog["format"]=="kbin-v1" and catalog["repo_id"]=="FeanorLabs/Kirinki-Global")
    require(len(catalog["models"])==1)
    entry=catalog["models"][0]
    require(entry["model"]=="kirinki-global" and entry["filename"]==KBIN_NAME and
            entry["file_size"]==KBIN_SIZE and entry["file_sha256"]==KBIN_SHA and
            entry["num_assets"]==4 and entry["num_tensors"]==785 and entry["verified_tensors"]==785)
    arc=entry["zip"]
    require(arc["path"]==ZIP_NAME and arc["archive_entry"]==KBIN_NAME and
            arc["raw_bytes"]==KBIN_SIZE and arc["zip_bytes"]==ZIP_SIZE and arc["zip_sha256"]==ZIP_SHA)

def verify_zip_pointer(folder):
    pointer=folder/"model.pointer"
    require(regular(pointer) and 0<pointer.stat().st_size<=1024)
    raw=pointer.read_bytes()
    require(git_blob(raw)==ZIP_GIT)
    schema=re.fullmatch(rb"version https://git-lfs.github.com/spec/v1\noid sha256:([0-9a-f]{64})\nsize ([0-9]+)\n?",raw)
    require(schema is not None and schema[1].decode("ascii")==ZIP_SHA and schema[2].decode("ascii")==str(ZIP_SIZE))

def unpack_exact(archive, path):
    require(supervisor.digest(archive,ZIP_SIZE)==(ZIP_SHA,ZIP_SIZE))
    # One known regular DEFLATE member, bounded exact bytes; never extractall
    # or trust member paths, permissions, symlinks, timestamps or claimed sizes.
    with zipfile.ZipFile(archive,"r") as z:
        entries=z.infolist()
        require(len(entries)==1)
        e=entries[0]
        require(e.filename==KBIN_NAME and e.orig_filename==KBIN_NAME and not e.is_dir() and
                e.file_size==KBIN_SIZE and e.compress_type==zipfile.ZIP_DEFLATED and
                0<e.compress_size<=ZIP_SIZE and not e.flag_bits&1 and
                stat.S_IFMT(e.external_attr>>16) in (0,stat.S_IFREG))
        h=hashlib.sha256(); n=0
        with z.open(e,"r") as src, path.open("xb") as dst:
            while part:=src.read(65536):
                n+=len(part)
                require(n<=KBIN_SIZE)
                h.update(part)
                dst.write(part)
        require(n==KBIN_SIZE and h.hexdigest()==KBIN_SHA)
    require(supervisor.digest(path,KBIN_SIZE)==(KBIN_SHA,KBIN_SIZE))

def prepare_models(folder):
    folder.mkdir(mode=0o700,parents=False,exist_ok=False)
    (folder/"portable").mkdir(mode=0o700)
    for name,(_,size) in MODEL_METADATA.items():
        supervisor.curl_exact(f"{MODEL_BASE}/raw/{MODEL_REV}/{name}",folder/name,size,False)
    check_metadata(folder)
    supervisor.curl_exact(f"{MODEL_BASE}/raw/{MODEL_REV}/{ZIP_NAME}",folder/"model.pointer",1024,False)
    verify_zip_pointer(folder)
    supervisor.curl_exact(f"{MODEL_BASE}/resolve/{MODEL_REV}/{ZIP_NAME}",folder/"model.zip",ZIP_SIZE,True)
    unpack_exact(folder/"model.zip",folder/KBIN_NAME)
    print("KIRINKI_PINNED_INTAKE "+json.dumps(pack_receipt(),sort_keys=True),flush=True)

def pack_receipt():
    return {"model_revision":MODEL_REV,"zip_git_pointer":ZIP_GIT,"zip_sha256":ZIP_SHA,
            "zip_bytes":ZIP_SIZE,"kbin_sha256":KBIN_SHA,"kbin_bytes":KBIN_SIZE}

def check_models(folder):
    check_metadata(folder)
    verify_zip_pointer(folder)
    require(supervisor.digest(folder/KBIN_NAME,KBIN_SIZE)==(KBIN_SHA,KBIN_SIZE))
    check=folder/"model.recheck"
    try:
        unpack_exact(folder/"model.zip",check)
        require(supervisor.digest(check,KBIN_SIZE)==(KBIN_SHA,KBIN_SIZE))
    finally:
        check.unlink(missing_ok=True)
    return pack_receipt()

def decode(driver,models,folder,pcm,lang,name,total_deadline):
    # Exact canonical PCM16->float32 as in prior qualification, no resampling,
    # cropping, text filtering, external VAD or model-specific score tuning.
    require(len(pcm)%2==0 and 0<len(pcm)<=15*16000*2)
    x=struct.unpack(f"<{len(pcm)//2}h",pcm)
    float_file=folder/(name+".f32")
    output=folder/(name+".private.txt")
    meta=folder/(name+".meta")
    with float_file.open("xb") as f:
        f.write(struct.pack(f"<{len(x)}f",*(i/32768.0 for i in x)))
    start=time.perf_counter()
    drained=True
    try:
        supervisor.require_running()
        require(time.monotonic()<total_deadline)
        peak=supervisor.run_native_owned([str(driver),str(models/KBIN_NAME),lang,
                                         str(float_file),str(output)],meta,total_deadline)
        elapsed=time.perf_counter()-start
        require(regular(meta) and meta.stat().st_size<=256)
        match=re.fullmatch(rb"KIRINKI_DRIVER_OK abi=1.0.0 threads=4 mode=verbatim owned_session=1 pdeathsig=9 windows=([1-9][0-9]?) lang=(ar|en)\n",meta.read_bytes())
        require(match is not None and match[2].decode("ascii")==lang and int(match[1])==1)
        require(regular(output) and output.stat().st_size<=MAX_OUTPUT)
        result=output.read_bytes().decode("utf-8",errors="strict")
        require("\0" not in result)
        supervisor.require_running()
        require(time.monotonic()<total_deadline)
        return result,elapsed,peak,int(match[1])
    except supervisor.ContainmentError:
        drained=False
        raise
    finally:
        if drained:
            for path in (float_file,output,meta):
                path.unlink(missing_ok=True)

def evaluate(a, smoke, validation, vad, lock):
    for sig in supervisor.STOP_SIGNALS:
        signal.signal(sig,supervisor.stop_handler)
    total_deadline=time.monotonic()+TOTAL_SECONDS
    validation.verify_isolated_network(a.host_netns)
    records = check_models(a.models)
    supervisor.require_running()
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
    supervisor.require_running()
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
    supervisor.require_running()
    require(time.monotonic()<total_deadline)
    print("KIRINKI_CPU_QUALIFICATION "+json.dumps({
        "engine_revision":ENGINE_REV,"model_revision":MODEL_REV,"abi":"1.0.0","pack":records,
        "lock_source":LOCK_SOURCE,"lock_sha256":LOCK_SHA,"network":"isolated","threads":4,"mode":"verbatim","profile":"main_app_15s",
        "input":"canonical_pcm16_to_float32", "language_selection":"explicit ar/en",
        "intrinsic_engine_vad":"not_claimed","extra_external_vad":False,"negative_metric":"raw returned verbatim text",
        "metrics":metrics,"negatives":neg,"peak_rss_kib":max(rss_all),"total_wall_seconds":total,
        "engine_window_counts":sorted(set(chunk_all)),"gates":gates,"cpu_accuracy_resource_qualified":all(gates.values()),
        "cancellation_qualified":False,"android_or_samsung_qualified":False,"publication_authorized":False},
        sort_keys=True),flush=True)
    supervisor.require_running()
    return all(gates.values())

def settled_receipt(path,status):
    require(status in (0,1,2) and path is not None and not path.exists() and not path.is_symlink())
    with path.open("xb") as f:
        f.write(f"KIRINKI_EVALUATION_SETTLED status={status}\n".encode("ascii"))

def main():
    p=argparse.ArgumentParser()
    p.add_argument("mode",choices=("prepare","evaluate","verify-network","supervisor-self-test"))
    p.add_argument("--supervisor",required=True,type=Path)
    p.add_argument("--locked-scripts",required=True,type=Path)
    p.add_argument("--fixtures",type=Path)
    p.add_argument("--models",type=Path)
    p.add_argument("--driver",type=Path)
    p.add_argument("--host-netns")
    p.add_argument("--self-test-dir",type=Path)
    p.add_argument("--settlement-file",type=Path)
    a=p.parse_args()
    try:
        require(set(os.environ)<={"PATH","HOME","LC_ALL","LANG","WORK","SCRIPT","LOCKED",
                                 "HOST_NETNS","DRIVER_SRC","SUPERVISOR","PWD","SHLVL","_","OLDPWD"})
        load_supervisor(a.supervisor)
        smoke,validation,vad,lock=supervisor.load_locked_sources(a.locked_scripts)
        if a.mode=="verify-network":
            validation.verify_isolated_network(a.host_netns)
            print("KIRINKI_BUILD_NETWORK_ISOLATED",flush=True)
            return 0
        if a.mode=="supervisor-self-test":
            require(a.self_test_dir is not None)
            validation.verify_isolated_network(a.host_netns)
            for sig in supervisor.STOP_SIGNALS: signal.signal(sig,supervisor.stop_handler)
            supervisor.supervisor_self_test(a.self_test_dir)
            return 0
        require(a.fixtures is not None and a.models is not None)
        if a.mode=="prepare":
            validation.prepare(a.fixtures)
            prepare_models(a.models)
            return 0
        require(a.driver is not None and regular(a.driver) and a.host_netns and a.settlement_file is not None)
        status=0 if evaluate(a,smoke,validation,vad,lock) else 1
        supervisor.require_running()
        settled_receipt(a.settlement_file,status)
        return 2 if supervisor.STOP_REQUESTED else status
    except Exception as e:
        if supervisor is not None and isinstance(e,supervisor.ContainmentError):
            print("KIRINKI_OWNED_DRAIN_UNCONFIRMED",flush=True)
            return 3
        # Fixed stage only; no transcript, raw paths, native error, URLs or refs.
        print("KIRINKI_DIAGNOSTIC_BLOCKED phase="+a.mode,flush=True)
        if a.mode=="evaluate":
            try: settled_receipt(a.settlement_file,2)
            except Exception:
                print("KIRINKI_EVALUATION_SETTLEMENT_UNCONFIRMED",flush=True)
                return 3
        return 2

if __name__=="__main__":
    sys.exit(main())
