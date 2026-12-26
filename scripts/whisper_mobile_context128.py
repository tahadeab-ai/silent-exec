"""Fixed small subset, exact reduced native parameters, no transcript output."""
import argparse, hashlib, json, subprocess, time, statistics, wave
from pathlib import Path
from whisper_short_command_evidence import (prepare, verify_isolated_network, require, sha_file,
    SMALL_MODEL, VAD_BYTES, VAD_SHA, WORDS, normalize, edit_distance, ENGINE_REV, SMALL_MODEL_REV, VAD_REV)

def main():
    p=argparse.ArgumentParser()
    for name in ("ar_folder","ar_lock","en_archive","models","driver","folder"):
        p.add_argument(name,type=Path)
    p.add_argument("--host-netns",required=True)
    a=p.parse_args()
    verify_isolated_network(a.host_netns)
    small=a.models/"ggml-small-q5_1.bin"
    vad=a.models/"ggml-silero-v5.1.2.bin"
    size,digest=SMALL_MODEL["small-q5_1"]
    require(small.stat().st_size==size and sha_file(small)==digest and vad.stat().st_size==VAD_BYTES and sha_file(vad)==VAD_SHA,"pinned assets")
    positives,negatives=prepare(a.ar_folder,a.ar_lock,a.en_archive,a.folder)
    # Fixed selection before any inference. Different mobile configuration;
    # subset of prior 42 locked cases, NOT a new independent evaluation corpus.
    seed="silentexec-mobile-context128-v1:"
    picked=[]
    for lang in ("ar","en"):
        for label in sorted(WORDS):
            rows=[r for r in positives if r["language"]==lang and r["label"]==label]
            require(len(rows)==3,"cohort mismatch")
            picked.append(min(rows,key=lambda r:hashlib.sha256((seed+r["pcm_sha256"]).encode()).hexdigest()))
    require(len(picked)==14,"cohort mismatch")
    (a.folder/"mobile-subset.private.json").write_text(json.dumps([r["pcm_sha256"] for r in picked]))
    for seconds, name in [(1.0,"zero-1s"),(2.56,"zero-max")]:
        w=a.folder/(name+".wav")
        with wave.open(str(w),"wb") as f:
            f.setnchannels(1);f.setsampwidth(2);f.setframerate(16000);f.writeframes(b"\0\0"*round(seconds*16000))
        negatives.append({"wav":w,"duration":seconds,"label":name})
    def run(mode,row,i):
        rss=a.folder/f"rss-{mode}-{i}.txt"
        command=["/usr/bin/time","-f","%M","-o",str(rss),str(a.driver),mode,str(small),str(vad),row.get("language","en"),str(row["wav"])]
        start=time.perf_counter()
        r=subprocess.run(command,capture_output=True,timeout=90)
        elapsed=time.perf_counter()-start
        require(r.returncode==0 and len(r.stdout)<=16387 and rss.is_file(),"bounded mobile driver failed")
        peak=int(rss.read_text().strip());rss.unlink()
        header,_,transcript=r.stdout.decode("utf-8",errors="strict").partition("\n")
        require(header in ("1","0") and (mode=="decode" or not transcript),"invalid driver response")
        return header=="1",transcript,elapsed,peak
    bad=0
    for i,row in enumerate(negatives):
        require(row["duration"]<=2.56,"negative input out of bound")
        admitted,_,_,_=run("vad",row,i)
        bad+=admitted
    print("MOBILE_CONTEXT_NEGATIVE_GATE "+json.dumps({"n":len(negatives),"false_accepts":bad,"decoder_invoked":False}),flush=True)
    require(bad==0,"negative VAD gate failed; no positive decode")
    summary={}
    for lang in ("ar","en"):
        rows=[]
        vocabulary={normalize(ar if lang=="ar" else label):label for label,ar in WORDS.items()}
        for i,row in enumerate(r for r in picked if r["language"]==lang):
            admitted,transcript,ms,rss=run("decode",row,i)
            ref=normalize(WORDS[row["label"]] if lang=="ar" else row["label"])
            hyp=normalize(transcript);intent=vocabulary.get(hyp)
            rows.append(dict(exact=hyp==ref,miss=not admitted,unknown=intent is None,
                wrong=intent is not None and intent!=row["label"],wer=edit_distance(ref.split(),hyp.split()),
                chars=edit_distance(ref.replace(" ",""),hyp.replace(" ","")),refchars=len(ref.replace(" ","")),wall=ms,rss=rss))
        summary[lang]={"n":len(rows),"exact":sum(r["exact"] for r in rows),
            "VAD_misses":sum(r["miss"] for r in rows),"lexical_abstain":sum(r["unknown"] for r in rows),
            "wrong_known":sum(r["wrong"] for r in rows),"WER":sum(r["wer"] for r in rows)/len(rows),
            "CER":sum(r["chars"] for r in rows)/sum(r["refchars"] for r in rows),
            "median_cold_wall_s":statistics.median(r["wall"] for r in rows),"peak_rss_kib":max(r["rss"] for r in rows)}
    print("MOBILE_CONTEXT128_HOST_EVIDENCE "+json.dumps(dict(engine=ENGINE_REV,small_revision=SMALL_MODEL_REV,vad_revision=VAD_REV,
        context=128,max_tokens=16,threads=2,subset="known_locked_cohort_one_per_label",results=summary),sort_keys=True),flush=True)
if __name__=="__main__": main()
