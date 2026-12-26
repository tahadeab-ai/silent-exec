"""One immutable, offline CPU comparison; no transcripts or audio in logs/artifacts."""
import argparse, hashlib, json, os, resource, statistics, subprocess, time
from pathlib import Path
from whisper_bilingual_cpu_smoke import normalize, edit_distance, require, sha
from whisper_bilingual_validation import checked_lock, canonical_pcm, verify_isolated_network, LOCK_PATH, prepare
from whisper_vad_locked_gate import synthetic_negatives

LOCK_SHA="a17312db3028d727adf360c9386c56902e774ac4581eb3ca1b1392d2756ea8bf"
MODEL_REV="e964315c3683c5c767418452ccce0819f455ac11"
MODEL_BYTES=527797280
ENGINE_REV="fcdf11ce393741db1bf7a84c9d3b6d74c6684866"
LIMIT_RSS_KIB=int(1.2*1024*1024)
BASELINE={"ar_eg":{"wer":54/214,"cer":76/1055,"exact":0,"median_cold_rtf":0.6912},
          "en_us":{"wer":11/203,"cer":18/963,"exact":8,"median_cold_rtf":1.0523}}

def hash_file(path):
    digest=hashlib.sha256()
    with path.open("rb") as f:
        while chunk:=f.read(1024*1024): digest.update(chunk)
    return digest.hexdigest()

def decode(driver,model,path,lang,folder,name,mode="normal"):
    out=folder/(name+".private.txt")
    rss=folder/(name+".rss")
    start=time.perf_counter()
    def limit():
        resource.setrlimit(resource.RLIMIT_AS,(3*1024**3,3*1024**3))
    try:
        run=subprocess.run(["/usr/bin/time","-f","%M","-o",str(rss),str(driver),str(model),
                            str(path),lang,str(out),mode],
                           capture_output=True,text=True,timeout=60,preexec_fn=limit)
    except subprocess.TimeoutExpired:
        raise RuntimeError("Bounded decode timed out") from None
    elapsed=time.perf_counter()-start
    require(run.returncode==0 and rss.is_file(), f"Native decode failed status {run.returncode}")
    meta=json.loads(run.stdout)
    peak=int(rss.read_text().strip())
    rss.unlink()
    if mode=="abort":
        require(not out.exists(),"Abort unexpectedly wrote result")
        return meta,elapsed,peak
    require(out.is_file() and out.stat().st_size<=32768,"Output unavailable or oversized")
    text=out.read_text(encoding="utf-8")
    out.unlink()
    require(meta.get("cpu") is True,"CPU backend not verified")
    return text,elapsed,peak

def evaluate(a):
    verify_isolated_network(a.host_netns)
    require(sha(LOCK_PATH.read_bytes())==LOCK_SHA,"Frozen cohort identity")
    require(a.model.stat().st_size==MODEL_BYTES and hash_file(a.model)==a.model_sha256,"Model bytes changed")
    lock=checked_lock()
    records=json.loads((a.folder/"fixtures.private.json").read_text(encoding="utf-8"))
    index={(r["config"],r["row"],r["id"]):r for r in records}
    require(len(index)==len(records)==24,"Cohort size")
    for row in lock["rows"]:
        fixture=index[(row["config"],row["row"],row["id"])]
        filename=f"{row['config']}-{row['row']}-{row['id']}.wav"
        require(fixture["filename"]==filename and sha(fixture["reference"].encode())==row["transcription_sha256"],"Reference changed")
        form,bits,pcm=canonical_pcm((a.folder/filename).read_bytes(),row["num_samples"])
        require((form,bits)==(1,16) and sha(pcm)==row["pcm_sha256"],"PCM changed")
    require(normalize("  أَهْلًا، World! ")=="أهلا world","Normalization self-check")
    negatives=list(synthetic_negatives(a.folder))
    metrics={}
    total=0.0
    all_rss=[]
    rows=[]
    for cfg in ("ar_eg","en_us"):
        lang=cfg.split("_")[0]
        clips=[]
        for expected in lock["rows"]:
            if expected["config"]!=cfg: continue
            rec=index[(cfg,expected["row"],expected["id"])]
            text,secs,rss=decode(a.driver,a.model,a.folder/rec["filename"],lang,a.folder,f"positive-{cfg}-{rec['row']}")
            ref,hyp=normalize(rec["reference"]),normalize(text)
            words,chars=ref.split(),ref.replace(" ","")
            duration=expected["num_samples"]/16000
            clips.append({"row":rec["row"],"word_edits":edit_distance(words,hyp.split()),
                          "reference_words":len(words),"char_edits":edit_distance(chars,hyp.replace(" ","")),
                          "reference_chars":len(chars),"exact":ref==hyp,"nonempty":bool(hyp),
                          "cold_rtf":secs/duration,"wall_seconds":secs,"rss_kib":rss})
            total+=secs; all_rss.append(rss)
        metrics[cfg]={"wer":sum(x["word_edits"] for x in clips)/sum(x["reference_words"] for x in clips),
                      "cer":sum(x["char_edits"] for x in clips)/sum(x["reference_chars"] for x in clips),
                      "exact":sum(x["exact"] for x in clips),"nonempty":sum(x["nonempty"] for x in clips),
                      "median_cold_rtf":statistics.median(x["cold_rtf"] for x in clips),
                      "peak_rss_kib":max(x["rss_kib"] for x in clips),"clips":clips}
        for name,path in negatives:
            text,secs,rss=decode(a.driver,a.model,path,lang,a.folder,f"negative-{cfg}-{name}")
            rows.append({"lang":lang,"case":name,"raw_nonblank":bool(text.strip()),"normalized_nonempty":bool(normalize(text)),
                         "wall_seconds":secs,"rss_kib":rss})
            total+=secs; all_rss.append(rss)
    first=next(r for r in lock["rows"] if r["config"]=="ar_eg")
    fixture=index[(first["config"],first["row"],first["id"])]
    # This duplicate input is cancellation-only, excluded from accuracy.
    abort,seconds,rss=decode(a.driver,a.model,a.folder/fixture["filename"],"ar",a.folder,"abort",mode="abort")
    total+=seconds; all_rss.append(rss)
    ar,en=metrics["ar_eg"],metrics["en_us"]
    gates={"arabic_wer":ar["wer"]<=.18,"arabic_cer":ar["cer"]<=.065,"arabic_exact":ar["exact"]>=2,
           "english_wer":en["wer"]<=.055,"english_cer":en["cer"]<=.03,"english_exact":en["exact"]>=8,
           "all_positives_nonempty":ar["nonempty"]==en["nonempty"]==12,
           "no_false_text":len(rows)==8 and not any(x["raw_nonblank"] for x in rows),
           "abort":abort.get("aborted") is True and abort.get("abort_calls",0)>0 and abort.get("run_ms",60000)<=5100,
           "rss":max(all_rss)<=LIMIT_RSS_KIB,
           "median_rtf":all(x["median_cold_rtf"]<=1.0 for x in metrics.values()),
           "total_wall":total<=600}
    print("COHERE_NANO_CPU_DIAGNOSTIC "+json.dumps({"model_revision":MODEL_REV,"model_sha256":a.model_sha256,
          "model_bytes":MODEL_BYTES,"engine_revision":ENGINE_REV,"lock_sha256":LOCK_SHA,"threads":4,
          "network":"isolated","metrics":metrics,"prior_whisper_small":BASELINE,"negatives":rows,"abort":abort,
          "abort_wall_seconds":seconds,"peak_rss_kib":max(all_rss),"total_wall_seconds":total,"gates":gates,
          "qualified":all(gates.values())},sort_keys=True),flush=True)
    # Diagnostic outcome is explicit; a failed gate is a failed qualification (not a broken runner).
    require(all(gates.values()),"Frozen diagnostic did not qualify; no model publication or tuning")

def main():
    p=argparse.ArgumentParser()
    sub=p.add_subparsers(dest="mode",required=True)
    q=sub.add_parser("prepare");q.add_argument("folder",type=Path)
    e=sub.add_parser("evaluate")
    for k in ("driver","model","folder"): e.add_argument(k,type=Path)
    e.add_argument("--model-sha256",required=True); e.add_argument("--host-netns",required=True)
    a=p.parse_args()
    if a.mode=="prepare":
        require(sha(LOCK_PATH.read_bytes())==LOCK_SHA,"Frozen cohort identity")
        prepare(a.folder)
    else: evaluate(a)
if __name__=="__main__": main()
