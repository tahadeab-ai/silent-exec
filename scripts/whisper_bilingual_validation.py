"""Independent bounded validation cohort for the existing local Whisper CPU smoke.

FLEURS (Google, CC BY 4.0), viewer cache revision and raw+canonical byte locks.
No audio, transcript, speaker metadata, signed URL or model is committed/uploaded.
Reuses the previous engine, model pins, normalization and greedy cold CLI options.
This is a validation feasibility comparison, not phone performance or dialect evidence.
"""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import statistics
import struct
import subprocess
import time
import urllib.parse
import urllib.request
import wave

from whisper_bilingual_cpu_smoke import ENGINE_REV, MODEL_REV, MODELS, normalize, edit_distance, require, sha

HOST = "datasets-server.huggingface.co"
REV = "70bb2e84b976b7e960aa89f1c648e09c59f894dd"
LOCK_PATH = Path(__file__).with_name("whisper_bilingual_validation_lock.json")
MAX_WAV = 1_500_000
MAX_TOTAL = 16_000_000
# Small multilingual Q5_1 source pointer verified at this maintainer revision.
SMALL_MODEL_REV = "fb5ed9369c26eaf08392504d8446da431e0fffb9"
SMALL_MODEL = {"small-q5_1": (190085487, "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb")}


class RestrictedRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        parsed = urllib.parse.urlparse(newurl)
        require(parsed.scheme == "https" and parsed.hostname == HOST, "Unexpected asset redirect")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def fetch(url, cap):
    parsed = urllib.parse.urlparse(url)
    require(parsed.scheme == "https" and parsed.hostname == HOST, "Unexpected host")
    request = urllib.request.Request(url, headers={"User-Agent": "SilentExec-Voice-Validation/1"})
    try:
        with urllib.request.build_opener(RestrictedRedirect()).open(request, timeout=30) as response:
            payload = response.read(cap+1)
            require(len(payload) <= cap, "Download cap exceeded")
            return payload
    except Exception as exc:
        # Never include signed URLs, headers or speech data in logs.
        raise RuntimeError(f"Bounded viewer fetch failed ({type(exc).__name__})") from None


def canonical_pcm(raw, expected_frames):
    require(raw[:4] == b"RIFF" and raw[8:12] == b"WAVE" and len(raw) >= 12,
            "Expected RIFF/WAVE")
    require(struct.unpack_from("<I", raw, 4)[0]+8 == len(raw), "Wrong RIFF length")
    chunks, pos = {}, 12
    while pos+8 <= len(raw):
        kind = raw[pos:pos+4]
        size, = struct.unpack_from("<I", raw, pos+4)
        start = pos+8
        require(start+size <= len(raw), "Truncated chunk")
        if kind in (b"fmt ", b"data"):
            require(kind not in chunks, "Duplicate required chunk")
            chunks[kind] = raw[start:start+size]
        pos = start+size+(size%2)
    require(b"fmt " in chunks and b"data" in chunks and len(chunks[b"fmt "]) >= 16,
            "Missing WAV format or samples")
    fmt, data = chunks[b"fmt "], chunks[b"data"]
    form, ch, rate, byte_rate, align, bits = struct.unpack_from("<HHIIHH", fmt)
    require((form, bits) in ((3, 32), (1, 16)), "Unsupported WAV codec")
    require((ch, rate, align, byte_rate) == (1, 16000, bits//8, 16000*(bits//8)),
            "Unexpected channel/sample rate/width; no resampling")
    require(len(data) == expected_frames*align, "Unexpected sample count")
    if (form, bits) == (3, 32):
        pcm = bytearray()
        for (value,) in struct.iter_unpack("<f", data):
            require(math.isfinite(value), "Nonfinite sample")
            pcm.extend(struct.pack("<h", round(max(-1.0, min(1.0, value))*32767)))
    else:
        pcm = data
    return form, bits, bytes(pcm)


def checked_lock():
    lock = json.loads(LOCK_PATH.read_text(encoding="utf-8"))
    require(lock["dataset"] == "google/fleurs" and lock["cache_revision"] == REV and
            lock["split"] == "validation" and lock["engine_revision"] == ENGINE_REV and
            lock["model_revision"] == MODEL_REV, "Lock metadata mismatch")
    require(len(lock["rows"]) == 24 and sum(r["bytes"] for r in lock["rows"]) <= MAX_TOTAL,
            "Invalid cohort size or byte cap")
    for config in ("ar_eg", "en_us"):
        rows = [r for r in lock["rows"] if r["config"] == config]
        require(len(rows) == 12 and len({r["id"] for r in rows}) == 12 and
                len({r["row"] for r in rows}) == 12 and
                all(48000 <= r["num_samples"] <= 240000 for r in rows), "Invalid cohort")
    return lock


def prepare(folder):
    lock = checked_lock()
    folder.mkdir(parents=True, exist_ok=False)
    manifest = []
    downloaded = 0
    for config in ("ar_eg", "en_us"):
        selected = [e for e in lock["rows"] if e["config"] == config]
        query = urllib.parse.urlencode({"dataset": "google/fleurs", "config": config,
                                      "split": "validation", "offset": 0,
                                      "length": max(e["row"] for e in selected)+1})
        metadata = json.loads(fetch(f"https://{HOST}/rows?{query}", 500000))
        records = {item["row_idx"]: item["row"] for item in metadata["rows"]}
        for expected in selected:
            observed = records[expected["row"]]
            ref = observed["transcription"]
            require(observed["id"] == expected["id"] and observed["num_samples"] == expected["num_samples"]
                    and sha(ref.encode("utf-8")) == expected["transcription_sha256"], "Reference or row changed")
            require(bool(normalize(ref)), "Empty normalized reference")
            url = observed["audio"][0]["src"]
            parsed = urllib.parse.urlparse(url)
            prefix = f"/cached-assets/google/fleurs/--/{REV}/--/{config}/validation/{expected['row']}/audio/"
            require(parsed.hostname == HOST and parsed.path.startswith(prefix), "Viewer cache revision/row changed")
            raw = fetch(url, MAX_WAV)
            downloaded += len(raw)
            require(downloaded <= MAX_TOTAL and len(raw) == expected["bytes"] and
                    sha(raw) == expected["raw_sha256"], "Source WAV bytes changed")
            form, bits, pcm = canonical_pcm(raw, expected["num_samples"])
            require((form, bits) == (expected["format"], expected["bits"]) and
                    sha(pcm) == expected["pcm_sha256"], "Canonical PCM changed")
            filename = f"{config}-{expected['row']}-{expected['id']}.wav"
            with wave.open(str(folder / filename), "wb") as audio:
                audio.setnchannels(1)
                audio.setsampwidth(2)
                audio.setframerate(16000)
                audio.writeframes(pcm)
            # Only ephemeral runner-local references and audio, never artifacts.
            manifest.append({"config": config, "row": expected["row"], "id": expected["id"],
                             "filename": filename, "reference": ref})
    require(len(manifest) == 24, "Incomplete cohort")
    (folder / "fixtures.private.json").write_text(json.dumps(manifest, ensure_ascii=False), encoding="utf-8")
    print("WHISPER_VALIDATION_INTAKE " + json.dumps({"rows": len(manifest), "source_bytes": downloaded,
          "cache_revision": REV, "lock_sha256": sha(LOCK_PATH.read_bytes())}, sort_keys=True))


def decode(cli, model, wav, language, out):
    # Same options as the earlier smoke. Fresh process for each clip; no history.
    rss = out.with_suffix(".rss")
    text_file = out.with_suffix(".txt")
    command = ["/usr/bin/time", "-f", "%M", "-o", str(rss), str(cli),
               "-m", str(model), "-f", str(wav), "-l", language, "-t", "4",
               "-ng", "-nt", "-bs", "1", "-bo", "1", "-tp", "0", "-nf", "-otxt",
               "-of", str(out), "-np"]
    start = time.perf_counter()
    result = subprocess.run(command, capture_output=True, timeout=90)
    elapsed = time.perf_counter()-start
    require(result.returncode == 0 and text_file.is_file() and rss.is_file(), "Decoder failed")
    transcript = text_file.read_text(encoding="utf-8")
    peak_rss = int(rss.read_text().strip())
    text_file.unlink()
    rss.unlink()
    return transcript, elapsed, peak_rss


def isolated_network_snapshot(links, ipv4, ipv6):
    """Fail closed on any usable interface or external route.

    /proc/net/route may have no header when RT_TABLE_MAIN does not exist
    (Linux net/ipv4/fib_trie.c); it also only enumerates the main IPv4 table.
    Inspect every routing table and both protocol families instead.
    """
    if not isinstance(links, list) or len(links) != 1 or not isinstance(links[0], dict):
        return False
    link = links[0]
    flags = link.get("flags")
    if (link.get("ifname") != "lo" or not isinstance(flags, list)
            or "LOOPBACK" not in flags or "UP" in flags or "LOWER_UP" in flags):
        return False
    if ipv4 != [] or not isinstance(ipv6, list):
        return False
    for route in ipv6:
        if not isinstance(route, dict):
            return False
        if any(key in route for key in ("gateway", "via", "nexthops", "nhid", "encap")):
            return False
        if route.get("type") in ("unreachable", "prohibit", "blackhole"):
            if route.get("dev") not in (None, "lo"):
                return False
        elif not (route.get("type") == "local" and route.get("dev") == "lo"
                  and route.get("dst") in ("::1", "::1/128")):
            return False
    return True


def verify_isolated_network(host_netns):
    require(os.geteuid() != 0 and os.readlink("/proc/self/ns/net") != host_netns,
            "Evaluation must run as unprivileged user in separate network namespace")
    # Pure parser checks: no external probes, no interface or route mutation.
    lo = [{"ifname": "lo", "flags": ["LOOPBACK"]}]
    require(isolated_network_snapshot(lo, [], []), "Empty network snapshot self-check")
    require(isolated_network_snapshot(lo, [], [{"type": "unreachable", "dst": "default",
                                               "dev": "lo"}]), "Unreachable route self-check")
    require(not isolated_network_snapshot([{"ifname": "lo", "flags": ["LOOPBACK", "UP"]}],
                                           [], []), "Active interface self-check")
    require(not isolated_network_snapshot(lo + [{"ifname": "eth0"}], [], []),
            "External interface self-check")
    require(not isolated_network_snapshot(lo, [{"dst": "default", "dev": "lo"}], []),
            "IPv4 route self-check")
    require(not isolated_network_snapshot(lo, [], [{"dst": "default", "dev": "lo"}]),
            "IPv6 route self-check")
    require(not isolated_network_snapshot(lo, [], [{"type": "unreachable", "dst": "default",
                                                    "gateway": "::1"}]), "Gateway self-check")

    def ip_json(*args):
        return json.loads(subprocess.check_output(["ip", "-j", *args], timeout=10, text=True))

    links = ip_json("link", "show")
    ipv4 = ip_json("-4", "route", "show", "table", "all")
    ipv6 = ip_json("-6", "route", "show", "table", "all")
    require(isolated_network_snapshot(links, ipv4, ipv6), "Unexpected interface or route in inference namespace")
    print("WHISPER_NETWORK_ISOLATION " + json.dumps({"only_loopback_down": True,
          "ipv4_routes": len(ipv4), "nonforwarding_ipv6_routes": len(ipv6),
          "host_namespace_differs": True, "unprivileged": True}, sort_keys=True))


def evaluate(cli, model_folder, folder, host_netns, small_only=False):
    verify_isolated_network(host_netns)
    require(edit_distance(["a","b"],["a","c"]) == 1 and edit_distance([],["a"]) == 1,
            "Metric self-check")
    require(normalize("  أَهْلًا، World! ") == "أهلا world", "Normalization self-check")
    lock = checked_lock()
    records = json.loads((folder / "fixtures.private.json").read_text(encoding="utf-8"))
    require(len(records) == 24, "Missing fixtures")
    fixture_index = {(r["config"],r["row"],r["id"]): r for r in records}
    require(len(fixture_index) == 24, "Duplicate fixture")
    for expected in lock["rows"]:
        fixture = fixture_index[(expected["config"],expected["row"],expected["id"])]
        filename = f"{expected['config']}-{expected['row']}-{expected['id']}.wav"
        require(fixture["filename"] == filename and
                sha(fixture["reference"].encode("utf-8")) == expected["transcription_sha256"], "Prepared reference changed")
        form,bits,pcm = canonical_pcm((folder / filename).read_bytes(),expected["num_samples"])
        require((form,bits)==(1,16) and sha(pcm)==expected["pcm_sha256"], "Prepared PCM changed")
    # Two negative cases: the same numeric zero PCM buffer, evaluated once in
    # each fixed language for each model. No generated speech, music or noise.
    silence = folder / "silence-fixture.wav"
    with wave.open(str(silence),"wb") as audio:
        audio.setnchannels(1)
        audio.setsampwidth(2)
        audio.setframerate(16000)
        audio.writeframes(b"\0\0"*16000*5)
    models = SMALL_MODEL if small_only else MODELS
    artifact_revision = SMALL_MODEL_REV if small_only else MODEL_REV
    for name,(size,digest) in models.items():
        model = model_folder / f"ggml-{name}.bin"
        require(model.stat().st_size == size and sha(model.read_bytes()) == digest, "Wrong model")
        metrics={}
        for config in ("ar_eg","en_us"):
            clips=[]
            for expected in (r for r in lock["rows"] if r["config"] == config):
                row=fixture_index[(config,expected["row"],expected["id"])]
                text,elapsed,rss=decode(cli,model,folder/row["filename"],config.split("_")[0],
                                        folder/f"{name}-{config}-{row['row']}")
                ref,hyp=normalize(row["reference"]),normalize(text)
                words,hwords=ref.split(),hyp.split()
                chars,hchars=ref.replace(" ",""),hyp.replace(" ","")
                duration=expected["num_samples"]/16000
                clips.append({"row":row["row"],"id":row["id"],"audio_seconds":duration,
                              "word_edits":edit_distance(words,hwords),"reference_words":len(words),
                              "char_edits":edit_distance(chars,hchars),"reference_chars":len(chars),
                              "wall_seconds":round(elapsed,3),"cold_rtf":round(elapsed/duration,4),
                              "rss_kib":rss,"output_nonempty":bool(hyp)})
            silence_text,seconds,rss=decode(cli,model,silence,config.split("_")[0],folder/f"{name}-{config}-silence")
            metrics[config]={"clips":clips,"wer":sum(x["word_edits"] for x in clips)/sum(x["reference_words"] for x in clips),
                             "cer":sum(x["char_edits"] for x in clips)/sum(x["reference_chars"] for x in clips),
                             "median_cold_rtf":statistics.median(x["cold_rtf"] for x in clips),
                             "peak_rss_kib":max(x["rss_kib"] for x in clips),
                             "raw_silence_false_positive":bool(normalize(silence_text)),
                             "silence_wall_seconds":round(seconds,3),"silence_rss_kib":rss}
        print("WHISPER_VALIDATION_CPU " + json.dumps({"model":name,"model_bytes":size,
              "engine_revision":ENGINE_REV,"model_revision":artifact_revision,"cache_revision":REV,
              "lock_sha256":sha(LOCK_PATH.read_bytes()),"threads":4,"inference_network":"isolated",
              "metrics":metrics},sort_keys=True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    subs = parser.add_subparsers(dest="phase",required=True)
    p = subs.add_parser("prepare")
    p.add_argument("folder",type=Path)
    e = subs.add_parser("evaluate")
    e.add_argument("cli",type=Path)
    e.add_argument("model_folder",type=Path)
    e.add_argument("folder",type=Path)
    e.add_argument("--host-netns",required=True)
    e.add_argument("--small-only", action="store_true")
    args=parser.parse_args()
    if args.phase == "prepare":
        prepare(args.folder)
    else:
        evaluate(args.cli,args.model_folder,args.folder,args.host_netns,args.small_only)
