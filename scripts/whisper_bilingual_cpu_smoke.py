"""Small, reproducible local-ASR smoke: Whisper tiny/base Q5_1, same six FLEURS clips.

FLEURS by Google: CC BY 4.0 (https://huggingface.co/datasets/google/fleurs).
No audio or transcripts are committed; bounded stream reads exact public members.
Whisper code/weights MIT, whisper.cpp MIT. This is not a benchmark of handset,
command intent recognition, dialect generalization, or full FLEURS performance.
"""
import argparse
import csv
import hashlib
import io
import json
import math
from pathlib import Path, PurePosixPath
import struct
import subprocess
import tarfile
import time
import unicodedata
import urllib.request
import wave

DATA = "70bb2e84b976b7e960aa89f1c648e09c59f894dd"
MODEL_REV = "5359861c739e955e79d9a303bcbc70fb988958b1"
ENGINE_REV = "2eeeba56e9edd762b4b38467bab96c2517163158"
MODELS = {
    "tiny-q5_1": (32152673, "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7"),
    "base-q5_1": (59707625, "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898"),
}


def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


class BoundedRead:
    def __init__(self, response, limit):
        self.response, self.limit, self.n = response, limit, 0

    def read(self, count=-1):
        require(0 <= count <= self.limit - self.n, "Compressed archive read cap")
        chunk = self.response.read(count)
        self.n += len(chunk)
        return chunk


def wav_pcm16(data, dest, expected_duration):
    require(data[:4] == b"RIFF" and data[8:12] == b"WAVE", "Not RIFF/WAVE")
    chunks, pos = {}, 12
    while pos + 8 <= len(data):
        name = data[pos:pos+4]
        size, = struct.unpack_from("<I", data, pos+4)
        start = pos+8
        require(start+size <= len(data), "Truncated WAV")
        if name in (b"fmt ", b"data"):
            require(name not in chunks, "Duplicate required WAV chunk")
            chunks[name] = data[start:start+size]
        pos = start+size+(size%2)
    fmt, samples = chunks[b"fmt "], chunks[b"data"]
    form, channels, rate, byte_rate, align, bits = struct.unpack_from("<HHIIHH", fmt)
    require(channels == 1 and rate == 16000 and align == bits//8 and byte_rate == rate*align,
            "Unexpected audio format")
    require(len(samples)%align == 0 and abs(len(samples)/byte_rate - expected_duration) < 0.001,
            "Audio length differs")
    if form == 3 and bits == 32:
        pcm = bytearray()
        for (v,) in struct.iter_unpack("<f", samples):
            require(math.isfinite(v), "Nonfinite public audio")
            pcm.extend(struct.pack("<h", round(max(-1.0, min(1.0, v))*32767)))
    elif form == 1 and bits == 16:
        pcm = samples
    else:
        raise RuntimeError("Unsupported WAV codec")
    with wave.open(str(dest), "wb") as f:
        f.setnchannels(1)
        f.setsampwidth(2)
        f.setframerate(16000)
        f.writeframes(pcm)


def fetch_fixtures(lock, folder):
    folder.mkdir(parents=True, exist_ok=False)
    require(lock["dataset"] == "google/fleurs" and lock["revision"] == DATA, "Wrong dataset")
    require(len(lock["samples"]) == 6, "Expected six samples")
    base = f"https://huggingface.co/datasets/google/fleurs/resolve/{DATA}/data"
    results = []
    for lang in ("ar_eg", "en_us"):
        selected = [r for r in lock["samples"] if r["language"] == lang]
        require(len(selected) == 3 and len({r["id"] for r in selected}) == 3, "Bad split selection")
        with urllib.request.urlopen(f"{base}/{lang}/test.tsv",timeout=30) as response:
            raw = response.read(1_000_001)
        require(len(raw) <= 1_000_000 and all(sha(raw)==r["tsv_sha"] for r in selected), "Reference TSV changed")
        refs = {r[1]:r for r in csv.reader(io.StringIO(raw.decode()),delimiter="\t") if len(r)>=4}
        expected = {r["member"]:r for r in selected}
        require(len(expected)==3, "Duplicate members")
        with urllib.request.urlopen(f"{base}/{lang}/audio/test.tar.gz",timeout=30) as response:
            bounded = BoundedRead(response,12*1024*1024)
            with tarfile.open(fileobj=bounded, mode="r|gz") as archive:
                for member in archive:
                    if member.name not in expected:
                        continue
                    row = expected.pop(member.name)
                    require(member.isfile() and 0 < member.size <= 1_500_000, "Unexpected member")
                    data = archive.extractfile(member).read()
                    require(sha(data)==row["audio_sha"], "Audio SHA mismatch")
                    name = PurePosixPath(member.name).name
                    require(name==row["file"] and refs[name][0]==row["id"], "Reference mismatch")
                    path = folder / f"{lang}-{row['id']}.wav"
                    wav_pcm16(data, path, row["duration"])
                    results.append({**row, "path": str(path), "reference": refs[name][3]})
                    if not expected:
                        break
            require(not expected, "Missing pinned archive member")
            print("WHISPER_FIXTURES " + json.dumps({"language":lang,"count":3,"compressed_bytes_read":bounded.n}))
    require(len(results)==6, "Incorrect prepared sample count")
    return results


def normalize(s):
    # Unicode canonical compatibility/case, remove Arabic diacritics and tatweel,
    # replace punctuation/symbols with spaces. No letter folding or translation.
    text = unicodedata.normalize("NFKC", s).casefold()
    out = []
    for c in text:
        kind = unicodedata.category(c)
        if kind.startswith("M") or c=="ـ":
            continue
        out.append(" " if kind.startswith(("P","S","C")) else c)
    return " ".join("".join(out).split())


def edit_distance(a, b):
    row = list(range(len(b)+1))
    for i, x in enumerate(a,1):
        next_row=[i]
        for j,y in enumerate(b,1):
            next_row.append(min(row[j]+1,next_row[-1]+1,row[j-1]+(x!=y)))
        row=next_row
    return row[-1]


def decode(cli, model, path, language, out, threads=4):
    rss=out.with_suffix(".rss")
    start=time.perf_counter()
    # No language auto-detection or translation, no prompt, no GPU.
    cmd=["/usr/bin/time","-f","%M","-o",str(rss),str(cli),"-m",str(model),
         "-f",str(path),"-l",language,"-t",str(threads),"-ng","-nt","-bs","1","-bo","1","-tp","0","-nf","-otxt","-of",str(out),"-np"]
    result=subprocess.run(cmd,capture_output=True,text=True,timeout=90)
    elapsed=time.perf_counter()-start
    if result.returncode:
        raise RuntimeError(f"Whisper CLI failed ({result.returncode}): {result.stderr[-1000:]}")
    text_path=out.with_suffix(".txt")
    require(text_path.is_file(), "Missing decoder result")
    return text_path.read_text(encoding="utf-8"),elapsed,int(rss.read_text().strip())


def evaluate(cli, model_folder, fixtures, folder):
    require(edit_distance(["a","b"],["a","c"])==1 and edit_distance([],["a"])==1, "Metric self-check")
    require(normalize("  أَهْلًا، World! ")=="أهلا world", "Normalization self-check")
    silence=folder/"silence.wav"
    with wave.open(str(silence),"wb") as f:
        f.setnchannels(1);f.setsampwidth(2);f.setframerate(16000)
        f.writeframes(b"\0\0"*16000*5)
    for name,(size,digest) in MODELS.items():
        model=model_folder/f"ggml-{name}.bin"
        require(model.stat().st_size==size and sha(model.read_bytes())==digest, f"Incorrect {name} bytes")
        stats = {}
        for lang in ("ar_eg","en_us"):
            rows=[r for r in fixtures if r["language"]==lang]
            per=[]
            for row in rows:
                err, seconds, rss=decode(cli,model,Path(row["path"]),lang.split("_")[0],
                                        folder/f"{name}-{lang}-{row['id']}")
                ref, hyp=normalize(row["reference"]),normalize(err)
                require(bool(ref), "Empty reference after normalization")
                words, hwords=ref.split(),hyp.split()
                chars,hchars=ref.replace(" ",""),hyp.replace(" ","")
                item={"id":row["id"],"audio_seconds":row["duration"],"word_edits":edit_distance(words,hwords),
                      "reference_words":len(words),"char_edits":edit_distance(chars,hchars),
                      "reference_chars":len(chars),"wall_seconds":round(seconds,3),"rss_kib":rss,"output_nonempty":bool(hyp)}
                per.append(item)
            silence_text,silence_seconds,silence_rss=decode(cli,model,silence,lang.split("_")[0],folder/f"{name}-{lang}-silence")
            stats[lang]={"clips":per,
                "wer":sum(x["word_edits"] for x in per)/sum(x["reference_words"] for x in per),
                "cer":sum(x["char_edits"] for x in per)/sum(x["reference_chars"] for x in per),
                "silence_nonempty":bool(normalize(silence_text)),
                "silence_wall_seconds":round(silence_seconds,3),"silence_rss_kib":silence_rss}
        print("WHISPER_LOCAL_CPU_SMOKE "+json.dumps({"model":name,"model_bytes":size,"engine_revision":ENGINE_REV,
              "model_revision":MODEL_REV,"dataset_revision":DATA,"host_cpu_threads":4,"metrics":stats},sort_keys=True))


if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("cli",type=Path)
    p.add_argument("model_folder",type=Path)
    p.add_argument("output",type=Path)
    p.add_argument("--prepare-only",action="store_true")
    a=p.parse_args()
    lock=json.loads(Path(__file__).with_name("whisper_bilingual_sample_lock.json").read_text())
    fixtures=fetch_fixtures(lock,a.output)
    if not a.prepare_only:
        evaluate(a.cli,a.model_folder,fixtures,a.output)
