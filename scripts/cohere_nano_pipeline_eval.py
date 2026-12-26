"""One gated host CPU diagnostic; no raw transcript, audio or model outputs retained."""
import argparse, hashlib, json, math, re, resource, statistics, subprocess, time
from pathlib import Path
from whisper_bilingual_cpu_smoke import normalize, edit_distance, require, sha
from whisper_bilingual_validation import canonical_pcm, verify_isolated_network
from whisper_vad_locked_gate import parse_segments, VAD_SHA, VAD_BYTES, VAD_REV, VAD_SOURCE_COMMIT
from cohere_nano_diagnostic import hash_file, MODEL_BYTES, MODEL_REV, ENGINE_REV, LIMIT_RSS_KIB
from cohere_nano_pipeline_intake import CONFIGS, prior

MODEL_SHA="2afb16bce03e75f2c25aefc3dbc0eaba8734a98a6ddb3bba50147d6b6fcbcd89"
VAD_ENGINE_REV="2eeeba56e9edd762b4b38467bab96c2517163158"
PRIOR_RAW={"qualified":False,"ar_eg":{"wer":8/214,"cer":9/1055,"exact":8,"total":12},
           "en_us":{"wer":7/203,"cer":16/963,"exact":7,"total":12},"english_exact_gate":False,
           "silence_false_text":2,"peak_rss_kib":579604}
def checked(a):
    verify_isolated_network(a.host_netns)
    lock_path=a.folder/"lock.json"
    require(sha(lock_path.read_bytes())==a.lock_sha256,"Frozen fresh lock identity")
    lock=json.loads(lock_path.read_text(encoding="ascii"))
    require(lock["dataset"]=="google/fleurs" and lock["cache_revision"]=="70bb2e84b976b7e960aa89f1c648e09c59f894dd"
            and lock["split"]=="test" and lock["license"]=="CC-BY-4.0"
            and lock["source_container_bytes"]==699013816 and 0<lock["source_bytes"]<=48000000,"Frozen source identity")
    expected_sources={
        "ar_eg":(297291130,"3386d58ff9619c2b1395dcaed0a476363fae15420bc68b7ca4870cffdff9936d","19d674de80c9dff16e6aff94f9c237bbf1447277"),
        "en_us":(401722686,"6428a4d04d3aac29e16b45e039bb1470a8bd7aa334cf92f7984c9c520d1f234d","b196dd5d51771c9519cfa4e85260753a3ab14136"),
    }
    require(lock["converted_revision"]=="d5f215a493cfee7cb1c6cf53fca907904cd02f61" and set(lock["source_parquet"])==set(expected_sources),"Frozen container provenance")
    for cfg,(size,digest,pointer) in expected_sources.items():
        source=lock["source_parquet"][cfg]
        require((source["bytes"],source["sha256"],source["pointer_git_sha"])==(size,digest,pointer),"Frozen container pointer changed")
        receipt=lock["rank_receipts"][cfg]
        require(receipt["eligible"]>=24 and re.fullmatch(r"[0-9a-f]{64}",receipt["rank_receipt_sha256"]) is not None,"Frozen rank receipt")
    require(sum(r["bytes"] for r in lock["rows"])==lock["source_bytes"],"Selected bytes mismatch")
    require(not list(a.folder.glob("*.parquet")),"Source containers retained")
    seen_ids,seen_raw,seen_pcm,seen_refs,_=prior()
    data=json.loads((a.folder/"fixtures.private.json").read_text(encoding="utf-8"))
    index={(r["config"],r["row"],r["id"]):r for r in data}
    require(len(index)==len(data)==len(lock["rows"])==48,"Frozen cohort count")
    seen_norm=set()
    for cfg in CONFIGS:
        rows=[r for r in lock["rows"] if r["config"]==cfg]
        require(len(rows)==24 and rows==sorted(rows,key=lambda r:(r["selection_sha256"],r["row"])) and rows[-1]["selection_sha256"]==lock["rank_receipts"][cfg]["last_selected_rank"],"Frozen ranking/count")
        for row in rows:
            key=(cfg,row["row"],row["id"]); fixture=index[key]
            fn=f"{cfg}-{row['row']}-{row['id']}.wav"
            ref=fixture["reference"]
            rank=sha(f"silentexec-nano-pipeline-v1|{cfg}|test|{row['row']}|{row['id']}".encode("utf-8"))
            require(rank==row["selection_sha256"] and fixture["filename"]==fn and
                    sha(ref.encode("utf-8"))==row["transcription_sha256"] and
                    sha(normalize(ref).encode("utf-8"))==row["normalized_reference_sha256"],"Frozen reference or rank changed")
            form,bits,pcm=canonical_pcm((a.folder/fn).read_bytes(),row["num_samples"])
            require((form,bits)==(1,16) and sha(pcm)==row["pcm_sha256"],"Frozen PCM changed")
            require(row["id"] not in seen_ids and row["raw_sha256"] not in seen_raw and
                    row["pcm_sha256"] not in seen_pcm and row["transcription_sha256"] not in seen_refs and
                    row["normalized_reference_sha256"] not in seen_norm,"Prior or duplicate lock content")
            seen_ids.add(row["id"]);seen_raw.add(row["raw_sha256"]);seen_pcm.add(row["pcm_sha256"])
            seen_refs.add(row["transcription_sha256"]);seen_norm.add(row["normalized_reference_sha256"])
    expected_negatives={"silence_4s":64000,"silence_7s":112000,"quiet_white_noise":96000,"moderate_white_noise":96000,"173hz_hum":96000,"intermittent_230hz":96000}
    require(len(lock["negatives"])==6 and {x["case"]:x["num_samples"] for x in lock["negatives"]}==expected_negatives,"Frozen negatives")
    for n in lock["negatives"]:
        require(re.fullmatch(r"[a-z0-9_]+",n["case"]) is not None,"Negative case name")
        form,bits,pcm=canonical_pcm((a.folder/(n["case"]+".wav")).read_bytes(),n["num_samples"])
        require((form,bits)==(1,16) and sha(pcm)==n["pcm_sha256"],"Negative PCM changed")
    require(normalize("  أَهْلًا، World! ")=="أهلا world","Normalization self-check")
    return lock,index

def limit():
    resource.setrlimit(resource.RLIMIT_AS,(3*1024**3,3*1024**3))

def timed_command(cmd,a,tag,timeout):
    peak=a.folder/(tag+".rss")
    start=time.perf_counter()
    try:
        result=subprocess.run(["/usr/bin/time","-f","%M","-o",str(peak),*map(str,cmd)],
                              capture_output=True,text=True,timeout=timeout,preexec_fn=limit)
    except subprocess.TimeoutExpired:
        raise RuntimeError("Bounded subprocess timeout") from None
    elapsed=time.perf_counter()-start
    require(result.returncode==0 and peak.is_file(),"Bounded subprocess failed")
    rss=int(peak.read_text().strip());peak.unlink()
    require(rss>0,"Invalid resource measurement")
    return result.stdout,elapsed,rss

def vad(a,path,duration,tag):
    # Exact prior qualified VAD command and parser; no threshold/timing changes.
    stdout,elapsed,rss=timed_command([a.vad_cli,"-f",path,"-vm",a.vad_model,"-t","4","-vt","0.5","-np"],a,tag,30)
    segments=parse_segments(stdout,duration)
    return {"admitted":bool(segments),"segments":len(segments),"wall_seconds":elapsed,"rss_kib":rss}

class DraftBoundary:
    """Test-only explicit admission/edit/reject/cancel boundary; not Android UI."""
    def __init__(self):
        self.pending=None;self.draft=None
    def stage(self,text,admitted):
        if self.pending is not None or not admitted or not normalize(text): return False
        self.pending=text; return True
    def accept(self):
        if self.pending is None:return False
        self.draft=self.pending;self.pending=None;return True
    def edit(self,text):
        if self.draft is None:return False
        self.draft=text;return True
    def reject(self): self.pending=None
    def cancel(self): self.pending=None

def draft_selfcheck():
    b=DraftBoundary()
    require(not b.stage("blocked text",False) and b.pending is None and b.draft is None,"False gate draft admission")
    require(not b.stage("   ",True) and not b.stage("...",True) and not b.accept(),"Blank draft")
    require(b.stage("review",True) and b.draft is None and not b.edit("change"),"Premature draft mutation")
    b.reject();require(b.pending is None and b.draft is None,"Reject mutated draft")
    require(b.stage("review",True) and b.accept() and b.edit("edited") and b.draft=="edited","Editable draft")
    require(b.stage("replacement",True),"Stage second")
    b.cancel();require(b.pending is None and b.draft=="edited" and not b.accept(),"Cancellation changed existing draft")

def vad_gate(a):
    lock,index=checked(a);draft_selfcheck()
    require(a.vad_model.stat().st_size==VAD_BYTES and hash_file(a.vad_model)==VAD_SHA,"Wrong fixed VAD bytes")
    negative=[];positive=[]
    for cfg in CONFIGS:
        for n in lock["negatives"]:
            tag=f"vad-negative-{cfg}-{n['case']}"
            v=vad(a,a.folder/(n["case"]+".wav"),n["num_samples"]/16000,tag)
            b=DraftBoundary()
            # No decoder output on a negative, even if VAD erroneously admitted it.
            require(not b.stage("",v["admitted"]) and b.pending is None and b.draft is None,"Negative draft mutation")
            negative.append(dict(config=cfg,case=n["case"],decoder_invoked=False,draft_admitted=False,**v))
    false_count=sum(x["admitted"] for x in negative)
    print("NANO_PIPELINE_NEGATIVE_GATE "+json.dumps({"cases":negative,"false_admits":false_count,
          "total":len(negative),"decode_invocations":0,"draft_admissions":0},sort_keys=True),flush=True)
    require(false_count==0 and len(negative)==12,"Fixed VAD admitted non-speech; no Nano model downloaded or decoded")
    for r in lock["rows"]:
        rec=index[(r["config"],r["row"],r["id"])]
        tag=f"vad-positive-{r['config']}-{r['row']}"
        v=vad(a,a.folder/rec["filename"],r["num_samples"]/16000,tag)
        positive.append(dict(config=r["config"],row=r["row"],id=r["id"],**v))
    total=sum(x["wall_seconds"] for x in negative+positive)
    peak=max(x["rss_kib"] for x in negative+positive)
    receipt={"lock_sha256":a.lock_sha256,"vad_revision":VAD_REV,"vad_source_commit":VAD_SOURCE_COMMIT,
             "vad_engine_revision":VAD_ENGINE_REV,"negative":negative,"positive":positive,
             "total_vad_seconds":total,"peak_vad_rss_kib":peak}
    require(total<600 and peak<=LIMIT_RSS_KIB,"VAD depleted resource budget; no Nano model download")
    (a.folder/"vad-receipt.json").write_text(json.dumps(receipt,sort_keys=True),encoding="ascii")
    print("NANO_PIPELINE_VAD_RECEIPT "+json.dumps({"lock_sha256":a.lock_sha256,"negative_rejected":12,
          "positive_admitted":sum(x["admitted"] for x in positive),"positive_total":48,
          "peak_vad_rss_kib":peak,"total_vad_seconds":total,"receipt_sha256":hash_file(a.folder/"vad-receipt.json")},sort_keys=True),flush=True)

def decode(a,path,lang,tag,timeout,mode="normal"):
    out=a.folder/(tag+".private.txt")
    stdout,elapsed,rss=timed_command([a.driver,a.model,path,lang,out,mode],a,tag,timeout)
    meta=json.loads(stdout)
    if mode=="abort":
        require(not out.exists(),"Abort wrote text")
        return meta,elapsed,rss
    require(meta.get("cpu") is True and out.is_file() and out.stat().st_size<=32768,"Native output invalid")
    text=out.read_text(encoding="utf-8");out.unlink()
    return text,elapsed,rss

def evaluate(a):
    lock,index=checked(a);draft_selfcheck()
    require(a.model.stat().st_size==MODEL_BYTES and hash_file(a.model)==MODEL_SHA,"Pinned Nano bytes changed")
    path=a.folder/"vad-receipt.json"
    require(hash_file(path)==a.vad_receipt_sha256,"VAD receipt mismatch")
    v=json.loads(path.read_text(encoding="ascii"))
    require(v["lock_sha256"]==a.lock_sha256 and v["vad_revision"]==VAD_REV and
            v["vad_engine_revision"]==VAD_ENGINE_REV and v["vad_source_commit"]==VAD_SOURCE_COMMIT,"VAD provenance")
    require(len(v["negative"])==12 and all(not n["admitted"] and not n["decoder_invoked"] and not n["draft_admitted"] for n in v["negative"]),"Negative gate not safe")
    pidx={(p["config"],p["row"],p["id"]):p for p in v["positive"]}
    require(len(pidx)==len(v["positive"])==48,"VAD positive receipt count")
    total=sum(x["wall_seconds"] for x in v["negative"]+v["positive"])
    all_rss=[x["rss_kib"] for x in v["negative"]+v["positive"]]
    metrics={};draft_count=0
    for cfg in CONFIGS:
        clips=[]
        for r in lock["rows"]:
            if r["config"]!=cfg: continue
            key=(cfg,r["row"],r["id"]); rec=index[key]; gate=pidx[key]
            text="";secs=0;rss=0
            if gate["admitted"]:
                remaining=min(60.0-gate["wall_seconds"],600.0-total)
                require(remaining>0,"Positive/aggregate timing limit depleted")
                text,secs,rss=decode(a,a.folder/rec["filename"],cfg.split("_")[0],f"decode-{cfg}-{r['row']}",remaining)
                total+=secs;all_rss.append(rss)
            ref,hyp=normalize(rec["reference"]),normalize(text)
            words,chars=ref.split(),ref.replace(" ","")
            b=DraftBoundary()
            if gate["admitted"] and hyp:
                require(b.stage(text,True) and b.draft is None and b.accept() and b.draft==text,"Explicit editable admission failed")
                draft_count+=1
            else: require(not b.stage(text,gate["admitted"]) and b.draft is None,"Blank/rejected draft mutation")
            wall=gate["wall_seconds"]+secs
            clips.append({"row":r["row"],"word_edits":edit_distance(words,hyp.split()),"reference_words":len(words),
                          "char_edits":edit_distance(chars,hyp.replace(" ","")),"reference_chars":len(chars),
                          "exact":ref==hyp,"nonempty":bool(hyp),"vad_admitted":gate["admitted"],"decoder_invoked":gate["admitted"],
                          "cold_rtf":wall/(r["num_samples"]/16000),"wall_seconds":wall,"vad_seconds":gate["wall_seconds"],
                          "decode_seconds":secs,"peak_rss_kib":max(gate["rss_kib"],rss)})
            del text,ref,hyp,b
        metrics[cfg]={"wer":sum(x["word_edits"] for x in clips)/sum(x["reference_words"] for x in clips),
                      "cer":sum(x["char_edits"] for x in clips)/sum(x["reference_chars"] for x in clips),
                      "exact":sum(x["exact"] for x in clips),"nonempty":sum(x["nonempty"] for x in clips),
                      "vad_admitted":sum(x["vad_admitted"] for x in clips),
                      "median_cold_rtf":statistics.median(x["cold_rtf"] for x in clips),
                      "peak_rss_kib":max(x["peak_rss_kib"] for x in clips),"clips":clips}
    first=next(r for r in lock["rows"] if r["config"]=="ar_eg")
    rec=index[(first["config"],first["row"],first["id"])]
    require(pidx[(first["config"],first["row"],first["id"])]["admitted"],"Pinned abort probe was VAD-rejected")
    require(600-total>0,"Abort budget depleted")
    b=DraftBoundary();require(b.stage("existing",True) and b.accept(),"Abort draft precondition")
    abort,seconds,rss=decode(a,a.folder/rec["filename"],"ar","abort",min(60.0,600.0-total),mode="abort")
    total+=seconds;all_rss.append(rss)
    b.cancel();require(b.draft=="existing" and b.pending is None,"Abort mutated draft")
    ar,en=metrics["ar_eg"],metrics["en_us"]
    gates={"arabic_wer":ar["wer"]<=.18,"arabic_cer":ar["cer"]<=.065,"arabic_exact":ar["exact"]>=4,
           "english_wer":en["wer"]<=.055,"english_cer":en["cer"]<=.03,"english_exact":en["exact"]>=16,
           "all_positives_admitted_nonempty":ar["vad_admitted"]==en["vad_admitted"]==ar["nonempty"]==en["nonempty"]==24,
           "no_false_text":len(v["negative"])==12 and not any(x["admitted"] or x["decoder_invoked"] or x["draft_admitted"] for x in v["negative"]),
           "abort":abort.get("aborted") is True and abort.get("status")==13 and abort.get("abort_calls",0)>0 and abort.get("run_ms",60000)<=5100,
           "rss":max(all_rss)<=LIMIT_RSS_KIB,"median_rtf":all(x["median_cold_rtf"]<=1.0 for x in metrics.values()),
           "per_positive_wall":all(x["wall_seconds"]<=60 for m in metrics.values() for x in m["clips"]),
           "total_wall":total<=600,"draft_boundary":True}
    print("NANO_GATED_PIPELINE_DIAGNOSTIC "+json.dumps({"model_revision":MODEL_REV,"model_sha256":MODEL_SHA,"model_bytes":MODEL_BYTES,
          "engine_revision":ENGINE_REV,"vad_revision":VAD_REV,"vad_engine_revision":VAD_ENGINE_REV,
          "lock_sha256":a.lock_sha256,"prior_raw_diagnostic":PRIOR_RAW,"network":"isolated","metrics":metrics,
          "negatives":v["negative"],"abort":abort,"abort_wall_seconds":seconds,"editable_draft_acceptance_count":draft_count,
          "auto_send_supported":False,"peak_rss_kib":max(all_rss),"total_wall_seconds":total,"gates":gates,
          "qualified":all(gates.values())},sort_keys=True),flush=True)
    require(all(gates.values()),"New frozen pipeline did not qualify; prior raw still failed")

def main():
    parser=argparse.ArgumentParser();sub=parser.add_subparsers(dest="mode",required=True)
    check=sub.add_parser("verify");check.add_argument("folder",type=Path)
    v=sub.add_parser("vad")
    for k in ("vad_cli","vad_model","folder"):v.add_argument(k,type=Path)
    e=sub.add_parser("evaluate")
    for k in ("driver","model","folder"):e.add_argument(k,type=Path)
    e.add_argument("--vad-receipt-sha256",required=True)
    for p in (check,v,e):
        p.add_argument("--lock-sha256",required=True);p.add_argument("--host-netns",required=True)
    a=parser.parse_args()
    if a.mode=="verify":
        lock,_=checked(a);draft_selfcheck()
        print("NANO_PIPELINE_LOCK_INDEPENDENT_CONTENT_GATE_PASS "+json.dumps({"lock_sha256":a.lock_sha256,"rows":len(lock["rows"]),"negative_pcm_fixtures":6,"source_containers_deleted":True}),flush=True)
    elif a.mode=="vad":vad_gate(a)
    else:evaluate(a)
if __name__=="__main__":main()
