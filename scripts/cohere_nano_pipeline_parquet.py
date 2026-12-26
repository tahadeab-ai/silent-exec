"""Prospective transport-only change: exact pinned official public Parquet.
Do not use viewer, substitute rows, retain archives, or decode unselected audio.
"""
import argparse, gc, hashlib, json, re, urllib.error, urllib.parse, urllib.request
from pathlib import Path
import pyarrow as pa
import pyarrow.parquet as pq
from cohere_nano_pipeline_intake import (
    CONFIGS, MAX_TOTAL, LOCK_PATH, REV, PRIOR_LOCK_SHA, prior, lock_bytes, write_pcm, negatives
)
from whisper_bilingual_cpu_smoke import normalize, require, sha
from whisper_bilingual_validation import canonical_pcm, MAX_WAV

SOURCE = {
    "ar_eg": {
        "bytes":297291130,"sha256":"3386d58ff9619c2b1395dcaed0a476363fae15420bc68b7ca4870cffdff9936d",
        "pointer_git_sha":"19d674de80c9dff16e6aff94f9c237bbf1447277","rows":428,
    },
    "en_us": {
        "bytes":401722686,"sha256":"6428a4d04d3aac29e16b45e039bb1470a8bd7aa334cf92f7984c9c520d1f234d",
        "pointer_git_sha":"b196dd5d51771c9519cfa4e85260753a3ab14136","rows":None,
    },
}
TOTAL_CONTAINER_BYTES=699013816
CONVERT_REV="d5f215a493cfee7cb1c6cf53fca907904cd02f61"
BASE="https://huggingface.co/datasets/google/fleurs"
ALLOWED_CDN={"us.aws.cdn.hf.co"} # actual provider independently verified by HEAD and official HF docs
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,headers,newurl): return None
OPENER=urllib.request.build_opener(NoRedirect())
HEADERS={"User-Agent":"SilentExec-Nano-Pipeline-Intake/1","Accept-Encoding":"identity"}

def get_pointer(path,revision,expected):
    url=f"{BASE}/raw/{revision}/{path}"
    with OPENER.open(urllib.request.Request(url,headers=HEADERS),timeout=30) as response:
        require(response.status==200,"Pointer status")
        data=response.read(1025)
    match=re.fullmatch(rb"version https://git-lfs.github.com/spec/v1\noid sha256:([0-9a-f]{64})\nsize ([0-9]+)\n?",data)
    require(match is not None and int(match.group(2))==expected["bytes"] and
            match.group(1).decode("ascii")==expected["sha256"],"Pointer contents")
    git=hashlib.sha1(b"blob "+str(len(data)).encode()+b"\x00"+data).hexdigest()
    require(git==expected["pointer_git_sha"],"Pointer Git identity")

def download(config,folder):
    expected=SOURCE[config]
    path=f"parquet-data/{config}/test-00000-of-00001.parquet"
    # Converted branch immutable pointer equality establishes same physical row order.
    url=f"{BASE}/resolve/{REV}/{path}"
    dest=folder/f"{config}.parquet"
    try:
        get_pointer(path,REV,expected)
        get_pointer(f"{config}/test/0000.parquet",CONVERT_REV,expected)
        try:
            response=OPENER.open(urllib.request.Request(url,headers=HEADERS),timeout=30)
            response.close()
            raise RuntimeError("Unexpected direct Hub body; not read")
        except urllib.error.HTTPError as err:
            code=err.code
            loc=err.headers.get("Location","")
            commit=err.headers.get("X-Repo-Commit")
            etag=err.headers.get("X-Linked-Etag","").strip('"')
            length=err.headers.get("X-Linked-Size")
            err.close()
        u=urllib.parse.urlparse(loc)
        require(code in (302,307) and u.scheme=="https" and u.hostname in ALLOWED_CDN and
                u.port in (None,443) and not u.username and not u.password and
                commit==REV and etag==expected["sha256"] and length==str(expected["bytes"]),
                "Unexpected official CDN redirect provenance; not followed")
        digest=hashlib.sha256(); count=0
        # Fresh unauthenticated GET: no token, cookie, authorization, Referer or signed URL in logs.
        with OPENER.open(urllib.request.Request(loc,headers=HEADERS),timeout=60) as response:
            require(response.status==200 and response.headers.get("Content-Length")==str(expected["bytes"]) and
                    response.headers.get("Content-Encoding","identity")=="identity","Unexpected CDN length/status")
            with dest.open("xb") as f:
                while count<expected["bytes"]:
                    chunk=response.read(min(1024*1024,expected["bytes"]-count))
                    if not chunk: break
                    count+=len(chunk)
                    require(count<=expected["bytes"],"Container cap")
                    digest.update(chunk); f.write(chunk)
        require(count==expected["bytes"] and digest.hexdigest()==expected["sha256"],"Exact Parquet bytes changed")
        print("PINNED_PARQUET_VERIFIED "+json.dumps({"config":config,"bytes":count,"sha256":digest.hexdigest(),"pointer":expected["pointer_git_sha"]},sort_keys=True),flush=True)
        return dest
    except Exception as exc:
        dest.unlink(missing_ok=True)
        # Never log signed asset URLs or raw source content from a failed request.
        raise RuntimeError(f"Bounded original Parquet download failed ({type(exc).__name__})") from None

def select(parquet,config,seen_ids):
    pf=pq.ParquetFile(parquet,memory_map=False,pre_buffer=False)
    meta=pf.metadata
    expected=SOURCE[config]["rows"]
    require(0<meta.num_rows<=1000 and (expected is None or meta.num_rows==expected),"Pinned row count")
    names=pf.schema_arrow.names
    for name in ("id","num_samples","path","transcription","audio"):
        require(names.count(name)==1,"Unexpected source schema")
    # Only metadata columns read for rank. Original physical row index is viewer row_idx.
    projected={"id","num_samples","path","transcription"}
    projection_bytes=sum(meta.row_group(i).column(j).total_compressed_size
                         for i in range(meta.num_row_groups)
                         for j in range(meta.row_group(i).num_columns)
                         if meta.row_group(i).column(j).path_in_schema in projected)
    require(projection_bytes<=3000000,"Metadata projection cap")
    rows=pf.read(columns=["id","num_samples","path","transcription"],use_threads=False).to_pylist()
    require(len(rows)==meta.num_rows and len(json.dumps(rows,ensure_ascii=False).encode("utf-8"))<=3000000,"Incomplete metadata or projection cap")
    candidates=[]
    for row_idx,row in enumerate(rows):
        require(type(row["id"]) is int and type(row["num_samples"]) is int and
                type(row["transcription"]) is str and type(row["path"]) is str,"Malformed metadata")
        if 48000<=row["num_samples"]<=240000 and normalize(row["transcription"]):
            rank=sha(f"silentexec-nano-pipeline-v1|{config}|test|{row_idx}|{row['id']}".encode("utf-8"))
            candidates.append((rank,row_idx,row))
    ordered=sorted(candidates,key=lambda x:(x[0],x[1]))
    # Receipt commits the entire eligible metadata ranking without publishing
    # unselected row IDs or references.
    receipt_hash=sha(lock_bytes([{"rank":rank,"row":idx,"id":row["id"]} for rank,idx,row in ordered]))
    pool=[]
    for rank,row_idx,row in ordered:
        if row["id"] in seen_ids: continue
        seen_ids.add(row["id"]);pool.append((rank,row_idx,row))
        if len(pool)==24: break
    require(len(pool)==24,"Insufficient eligible fixed cohort")
    return pf,pool,meta.num_rows,{"eligible":len(ordered),"rank_receipt_sha256":receipt_hash,"last_selected_rank":pool[-1][0]}

def extract_selected(pf,pool):
    # The giant dictionary must be unpacked by the Parquet decoder. Keep only
    # selected encoded records; no unselected WAV parsing, decoding, saving or logging.
    # This is the only prospective transport exception. No whole audio to_pylist().
    chosen={}
    base=0
    for group in range(pf.num_row_groups):
        count=pf.metadata.row_group(group).num_rows
        local=[(idx,idx-base) for _,idx,_ in pool if base<=idx<base+count]
        if local:
            table=pf.read_row_group(group,columns=["audio.bytes"],use_threads=False)
            require(table.num_rows==count and table.schema.names==["audio"],"Unexpected audio projection")
            array=table.column("audio").combine_chunks()
            require(pa.types.is_struct(array.type) and array.type.names==["bytes"],"Unexpected encoded audio struct")
            subset=array.field("bytes").take(pa.array([offset for _,offset in local],type=pa.int64()))
            for (idx,_),value in zip(local,subset):
                encoded=value.as_py()
                require(isinstance(encoded,bytes) and len(encoded)<=MAX_WAV,"Selected WAV unavailable or oversized")
                chosen[idx]=encoded
            del subset,array,table
        base+=count
    require(len(chosen)==24 and set(chosen)=={idx for _,idx,_ in pool},"Incomplete selected audio")
    return chosen

def prepare(folder):
    require(pa.__version__=="25.0.1","Unexpected PyArrow")
    require(sum(r["bytes"] for r in SOURCE.values())==TOTAL_CONTAINER_BYTES,"Container cap changed")
    folder.mkdir(parents=True,exist_ok=False)
    seen_ids,seen_audio,seen_pcm,seen_refs,smoke_sha=prior()
    all_rows=[]; private=[]; totals={}; seen_norm=set(); seen_names=set(); raw_total=0; containers=0; rank_receipts={}
    for config in CONFIGS:
        path=download(config,folder)
        containers+=path.stat().st_size
        require(containers<=TOTAL_CONTAINER_BYTES,"Container total cap")
        pf=None; encoded=None
        try:
            pf,pool,total,receipt=select(path,config,seen_ids); totals[config]=total; rank_receipts[config]=receipt
            encoded=extract_selected(pf,pool)
            for rank,idx,row in pool:
                ref=row["transcription"]
                ref_sha=sha(ref.encode("utf-8")); norm_sha=sha(normalize(ref).encode("utf-8"))
                require(ref_sha not in seen_refs and norm_sha not in seen_norm,"Duplicate or prior reference")
                seen_refs.add(ref_sha); seen_norm.add(norm_sha)
                source_name=Path(row["path"]).name
                require(re.fullmatch(r"[0-9]+\.wav",source_name) is not None and source_name not in seen_names,
                        "Noncanonical or duplicate source filename")
                seen_names.add(source_name)
                raw=encoded.pop(idx)
                raw_total+=len(raw)
                require(raw_total<=MAX_TOTAL,"Selected WAV aggregate cap")
                raw_sha=sha(raw)
                form,bits,pcm=canonical_pcm(raw,row["num_samples"]);pcm_sha=sha(pcm)
                require(raw_sha not in seen_audio and pcm_sha not in seen_pcm,"Duplicate or prior audio")
                seen_audio.add(raw_sha);seen_pcm.add(pcm_sha)
                fn=f"{config}-{idx}-{row['id']}.wav"
                write_pcm(folder/fn,pcm)
                all_rows.append({"config":config,"row":idx,"id":row["id"],"num_samples":row["num_samples"],
                                 "bytes":len(raw),"raw_sha256":raw_sha,"pcm_sha256":pcm_sha,"format":form,"bits":bits,
                                 "transcription_sha256":ref_sha,"normalized_reference_sha256":norm_sha,
                                 "source_filename":source_name,"source_family":f"fleurs-sentence-{row['id']}","selection_sha256":rank})
                private.append({"config":config,"row":idx,"id":row["id"],"filename":fn,"reference":ref})
                del raw,pcm
        finally:
            if pf is not None: pf.close()
            del pf,encoded
            path.unlink(missing_ok=True)
            gc.collect()
            pa.default_memory_pool().release_unused()
    require(containers==TOTAL_CONTAINER_BYTES and len(all_rows)==48 and not list(folder.glob("*.parquet")),"Container cleanup or incomplete cohort")
    lock={"dataset":"google/fleurs","license":"CC-BY-4.0","cache_revision":REV,"split":"test",
          "prior_validation_lock_sha256":PRIOR_LOCK_SHA,
          "prior_smoke_lock_sha256":smoke_sha,"selection":"silentexec-nano-pipeline-v1 SHA256 lexical rank, AR then EN, no prior/parallel IDs",
          "speaker_limit":"Paper reports dev/test disjoint speakers; viewer exposes no speaker ID; older six test-smoke speaker overlap unknown",
          "source_transport":"prospective official original pinned Parquet only, exact same converted pointer, no viewer bypass",
          "source_container_bytes":containers,"source_parquet":SOURCE,"converted_revision":CONVERT_REV,
          "source_totals":totals,"source_bytes":raw_total,"rank_receipts":rank_receipts,"rows":all_rows,"negatives":negatives(folder)}
    output=lock_bytes(lock)
    (folder/"lock.json").write_bytes(output)
    (folder/"fixtures.private.json").write_text(json.dumps(private,ensure_ascii=False),encoding="utf-8")
    require(len(lock["negatives"])==6,"Negative count")
    print("NANO_PIPELINE_INTAKE "+json.dumps({"lock_sha256":sha(output),"rows":48,"selected_source_bytes":raw_total,
          "source_container_bytes":containers,"source_counts":totals,"negative_pcm_fixtures":6,"all_archives_deleted":True},sort_keys=True),flush=True)
    # The private lock keeps source_filename/source_family; only the
    # allowlisted public projection goes to logs. Its SHA identifies the full lock.
    public_keys=("config","row","id","num_samples","bytes","raw_sha256","pcm_sha256","format","bits",
                 "transcription_sha256","normalized_reference_sha256","selection_sha256")
    projection={k:v for k,v in lock.items() if k!="rows"}
    projection["rows"]=[{key:row[key] for key in public_keys} for row in lock["rows"]]
    projection["private_lock_sha256"]=sha(output)
    print("NANO_PIPELINE_LOCK "+json.dumps(projection,ensure_ascii=True,sort_keys=True,separators=(",",":")),flush=True)
    print("NANO_PIPELINE_LOCK_MATERIALIZED_NO_INFERENCE",flush=True)

if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("folder",type=Path);a=p.parse_args();prepare(a.folder)
