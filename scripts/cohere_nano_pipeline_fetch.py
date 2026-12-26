"""Pinned public model artifacts; no token, URL or response body in diagnostics."""
import argparse, hashlib, re, urllib.error, urllib.parse, urllib.request
from pathlib import Path
from whisper_bilingual_cpu_smoke import require
from cohere_nano_diagnostic import MODEL_REV, MODEL_BYTES
from whisper_vad_locked_gate import VAD_REV,VAD_BYTES,VAD_SHA
from cohere_nano_pipeline_eval import MODEL_SHA

ARTIFACTS={
    "vad":("ggml-org/whisper-vad",VAD_REV,"ggml-silero-v5.1.2.bin",VAD_BYTES,VAD_SHA,"fc9badd35b4943860b708554fcd76419312e7157"),
    "nano":("handy-computer/cohere-transcribe-2.0-nano-gguf",MODEL_REV,"cohere-transcribe-2.0-nano-Q8_0.gguf",MODEL_BYTES,MODEL_SHA,"031139b5e57cf1334a2af2b3043a45ff0b8e2e18"),
}
ALLOWED={"us.aws.cdn.hf.co","us.gcp.cdn.hf.co","cdn-lfs-us-1.hf.co","cdn-lfs-eu-1.hf.co"}
HEAD={"User-Agent":"SilentExec-Nano-Pipeline-Model/1","Accept-Encoding":"identity"}
class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,req,fp,code,msg,headers,newurl): return None
OPENER=urllib.request.build_opener(NoRedirect())
def fetch(name,dest):
    repo,rev,filename,size,digest,git_sha=ARTIFACTS[name]
    base=f"https://huggingface.co/{repo}"
    try:
        with OPENER.open(urllib.request.Request(f"{base}/raw/{rev}/{filename}",headers=HEAD),timeout=30) as r:
            pointer=r.read(1025)
        m=re.fullmatch(rb"version https://git-lfs.github.com/spec/v1\noid sha256:([0-9a-f]{64})\nsize ([0-9]+)\n?",pointer)
        require(m is not None and m.group(1).decode()==digest and int(m.group(2))==size
                and hashlib.sha1(b"blob "+str(len(pointer)).encode()+b"\x00"+pointer).hexdigest()==git_sha,"Artifact pointer changed")
        try:
            response=OPENER.open(urllib.request.Request(f"{base}/resolve/{rev}/{filename}",headers=HEAD),timeout=30)
        except urllib.error.HTTPError as e:
            loc=e.headers.get("Location",""); code=e.code; commit=e.headers.get("X-Repo-Commit")
            etag=e.headers.get("X-Linked-Etag","").strip('"'); length=e.headers.get("X-Linked-Size");e.close()
            u=urllib.parse.urlparse(loc)
            require(code in (302,307) and u.scheme=="https" and u.hostname in ALLOWED and u.port in (None,443)
                    and not u.username and not u.password and commit==rev and etag==digest and length==str(size),"Unexpected artifact redirect")
            response=OPENER.open(urllib.request.Request(loc,headers=HEAD),timeout=60)
        count=0; h=hashlib.sha256()
        with response as r:
            require(r.status==200 and r.headers.get("Content-Length")==str(size) and r.headers.get("Content-Encoding","identity")=="identity","Unexpected artifact length/status")
            with dest.open("xb") as f:
                while count<size:
                    chunk=r.read(min(1024*1024,size-count))
                    if not chunk:break
                    count+=len(chunk);require(count<=size,"Artifact cap")
                    h.update(chunk);f.write(chunk)
        require(count==size and h.hexdigest()==digest,"Artifact digest changed")
        print(f"PINNED_{name.upper()}_VERIFIED bytes={count} sha256={digest} revision={rev}",flush=True)
    except Exception as exc:
        dest.unlink(missing_ok=True)
        raise RuntimeError(f"Pinned {name} download failed ({type(exc).__name__})") from None
if __name__=="__main__":
    p=argparse.ArgumentParser();p.add_argument("name",choices=ARTIFACTS);p.add_argument("dest",type=Path)
    a=p.parse_args();fetch(a.name,a.dest)
