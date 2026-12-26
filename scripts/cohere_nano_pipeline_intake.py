"""Locked fresh test-only FLEURS intake. No audio/reference text in public logs."""
import argparse, hashlib, json, math, random, re, struct, urllib.parse, wave
from pathlib import Path
from whisper_bilingual_cpu_smoke import normalize, require, sha
from whisper_bilingual_validation import (
    HOST, REV, LOCK_PATH, checked_lock, canonical_pcm, fetch, MAX_WAV,
)
PRIOR_LOCK_SHA = "a17312db3028d727adf360c9386c56902e774ac4581eb3ca1b1392d2756ea8bf"
MAX_METADATA = 3_000_000
MAX_TOTAL = 48_000_000
CONFIGS = ("ar_eg", "en_us")

def lock_bytes(lock):
    return (json.dumps(lock, ensure_ascii=True, sort_keys=True, separators=(",",":")) + "\n").encode("ascii")

def prior():
    require(sha(LOCK_PATH.read_bytes()) == PRIOR_LOCK_SHA, "Prior validation lock changed")
    old = checked_lock()["rows"]
    smoke_path = LOCK_PATH.with_name("whisper_bilingual_sample_lock.json")
    smoke = json.loads(smoke_path.read_text(encoding="utf-8"))
    require(smoke["dataset"] == "google/fleurs" and smoke["revision"] == REV and len(smoke["samples"]) == 6, "Prior smoke identity")
    ids = {int(r["id"]) for r in old+smoke["samples"]}
    audio = {r["raw_sha256"] for r in old} | {r["audio_sha"] for r in smoke["samples"]}
    pcm = {r["pcm_sha256"] for r in old}
    refs = {r["transcription_sha256"] for r in old}
    return ids, audio, pcm, refs, sha(smoke_path.read_bytes())

def candidate_rows(config):
    rows = []
    total_bytes = 0
    total = None
    for offset in range(0,1000,100):
        query = urllib.parse.urlencode({"dataset":"google/fleurs","config":config,"split":"test","offset":offset,"length":100})
        payload = fetch(f"https://{HOST}/rows?{query}", MAX_METADATA-total_bytes)
        total_bytes += len(payload)
        require(total_bytes<=MAX_METADATA,"Metadata cap")
        result = json.loads(payload)
        count = result.get("num_rows_total")
        require(type(count) is int and 0 < count <= 1000 and not result.get("partial",False),"Incomplete metadata count")
        if total is None: total=count
        require(total==count,"Metadata count changed")
        block=result["rows"]
        require(len(block)==min(100,total-offset),"Incomplete metadata page")
        for pos,item in enumerate(block):
            require(item["row_idx"]==offset+pos and not item.get("truncated_cells"),"Missing or truncated row")
            row=item["row"]
            require(type(row["id"]) is int and type(row["num_samples"]) is int,"Malformed row metadata")
            url=row["audio"][0]["src"]
            parsed=urllib.parse.urlparse(url)
            prefix=f"/cached-assets/google/fleurs/--/{REV}/--/{config}/test/{item['row_idx']}/audio/"
            require(parsed.scheme=="https" and parsed.hostname==HOST and parsed.path.startswith(prefix),"Dataset cache revision/row changed")
            require(type(row["transcription"]) is str,"Reference schema")
            if 48000 <= row["num_samples"] <= 240000 and normalize(row["transcription"]):
                rank=sha(f"silentexec-nano-pipeline-v1|{config}|test|{item['row_idx']}|{row['id']}".encode("utf-8"))
                rows.append((rank,item["row_idx"],row))
        if offset+len(block)==total: break
    else: raise RuntimeError("Metadata page cap")
    return sorted(rows,key=lambda item:(item[0],item[1])),total,total_bytes

def write_pcm(path, pcm):
    with wave.open(str(path),"wb") as wav:
        wav.setnchannels(1); wav.setsampwidth(2); wav.setframerate(16000); wav.writeframes(pcm)

def negatives(folder):
    rng=random.Random(20261227)
    n=6*16000
    cases={
        "silence_4s":[0]*(4*16000),
        "silence_7s":[0]*(7*16000),
        "quiet_white_noise":[rng.randint(-350,350) for _ in range(n)],
        "moderate_white_noise":[rng.randint(-3500,3500) for _ in range(n)],
        "173hz_hum":[round(900*math.sin(2*math.pi*173*i/16000)) for i in range(n)],
        "intermittent_230hz":[round(1100*math.sin(2*math.pi*230*i/16000)) if i%16000<4000 else 0 for i in range(n)],
    }
    rows=[]
    for name,values in cases.items():
        pcm=struct.pack(f"<{len(values)}h",*values)
        write_pcm(folder/(name+".wav"),pcm)
        rows.append({"case":name,"num_samples":len(values),"pcm_sha256":sha(pcm)})
    return rows

def prepare(folder,expected=None):
    folder.mkdir(parents=True,exist_ok=False)
    seen_ids,seen_audio,seen_pcm,seen_refs,smoke_sha=prior()
    all_rows=[]; private=[]; selected={}; totals={}; seen_norm=set(); seen_names=set()
    for config in CONFIGS:
        candidates,total,meta_bytes=candidate_rows(config)
        totals[config]={"rows":total,"metadata_bytes":meta_bytes}
        pool=[]
        for rank,row_idx,row in candidates:
            if row["id"] in seen_ids: continue
            seen_ids.add(row["id"]);pool.append((rank,row_idx,row))
            if len(pool)==24: break
        require(len(pool)==24,"Insufficient fixed cohort")
        selected[config]=pool
    downloaded=0
    for config in CONFIGS:
        for rank,row_idx,row in selected[config]:
            ref=row["transcription"]
            ref_sha=sha(ref.encode("utf-8")); norm_sha=sha(normalize(ref).encode("utf-8"))
            require(ref_sha not in seen_refs and norm_sha not in seen_norm,"Duplicate or prior reference")
            seen_refs.add(ref_sha); seen_norm.add(norm_sha)
            source_name=Path(row["path"]).name
            require(re.fullmatch(r"[0-9]+\.wav",source_name) is not None and source_name not in seen_names,"Noncanonical or duplicate source filename")
            seen_names.add(source_name)
            raw=fetch(row["audio"][0]["src"],MAX_WAV)
            downloaded+=len(raw)
            require(downloaded<=MAX_TOTAL,"WAV aggregate cap")
            raw_sha=sha(raw)
            form,bits,pcm=canonical_pcm(raw,row["num_samples"]); pcm_sha=sha(pcm)
            require(raw_sha not in seen_audio and pcm_sha not in seen_pcm,"Duplicate or prior audio")
            seen_audio.add(raw_sha); seen_pcm.add(pcm_sha)
            fn=f"{config}-{row_idx}-{row['id']}.wav"
            write_pcm(folder/fn,pcm)
            all_rows.append({"config":config,"row":row_idx,"id":row["id"],"num_samples":row["num_samples"],
                             "bytes":len(raw),"raw_sha256":raw_sha,"pcm_sha256":pcm_sha,"format":form,"bits":bits,
                             "transcription_sha256":ref_sha,"normalized_reference_sha256":norm_sha,
                             "source_filename":source_name,"source_family":f"fleurs-sentence-{row['id']}","selection_sha256":rank})
            private.append({"config":config,"row":row_idx,"id":row["id"],"filename":fn,"reference":ref})
    lock={"dataset":"google/fleurs","license":"CC-BY-4.0","cache_revision":REV,"split":"test",
          "paper":"https://arxiv.org/abs/2205.12446","prior_validation_lock_sha256":PRIOR_LOCK_SHA,
          "prior_smoke_lock_sha256":smoke_sha,"selection":"silentexec-nano-pipeline-v1 SHA256 lexical rank, AR then EN, no prior/parallel IDs",
          "speaker_limit":"Paper reports dev/test disjoint speakers; viewer exposes no speaker ID; older six test-smoke speaker overlap unknown",
          "source_totals":{k:v["rows"] for k,v in totals.items()},"source_bytes":downloaded,"rows":all_rows,"negatives":negatives(folder)}
    require(len(all_rows)==48 and len(lock["negatives"])==6,"Invalid lock count")
    output=lock_bytes(lock)
    if expected is not None:
        require(output==expected.read_bytes(),"Fresh frozen intake content changed")
    (folder/"lock.json").write_bytes(output)
    (folder/"fixtures.private.json").write_text(json.dumps(private,ensure_ascii=False),encoding="utf-8")
    print("NANO_PIPELINE_INTAKE "+json.dumps({"lock_sha256":sha(output),"rows":len(all_rows),"source_bytes":downloaded,
          "negative_pcm_fixtures":len(lock["negatives"]),"source_counts":lock["source_totals"],"metadata_bytes":{k:v["metadata_bytes"] for k,v in totals.items()}},sort_keys=True),flush=True)
    if expected is None: print("NANO_PIPELINE_LOCK "+output.decode("ascii").strip(),flush=True)

def main():
    parser=argparse.ArgumentParser()
    parser.add_argument("folder",type=Path)
    parser.add_argument("--expected-lock",type=Path)
    args=parser.parse_args()
    prepare(args.folder,args.expected_lock)
if __name__=="__main__": main()
