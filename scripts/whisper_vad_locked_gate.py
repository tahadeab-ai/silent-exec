"""Bounded test-only VAD qualification of the already locked FLEURS cohort.
Reuse the exact four numerical test fixtures and pinned MIT Silero gate from
fec9581d974ec3658612a83916b77fb3b9c24fb9. No speech/noise files are retained.
Real Small decode only on the first locked clip per language after VAD admission.
The earlier full Small WER is not rerun or represented as a new gated WER.
"""
import argparse
import json
import math
import random
import re
import struct
import subprocess
import time
import wave
from pathlib import Path

from whisper_bilingual_cpu_smoke import ENGINE_REV, require, sha, normalize, edit_distance
from whisper_bilingual_validation import (
    checked_lock, canonical_pcm, verify_isolated_network, decode,
    SMALL_MODEL, SMALL_MODEL_REV, LOCK_PATH,
)

VAD_REV = "9ffd54a1e1ee413ddf265af9913beaf518d1639b"
VAD_SHA = "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf"
VAD_BYTES = 885098
VAD_TAG = "v5.1.2"
VAD_SOURCE_COMMIT = "6478567951ae5c9979ad7b234185b5515f4be7a1"


def parse_segments(output, duration):
    counts = re.findall(r"^Detected (\d+) speech segments:$", output, re.M)
    rows = re.findall(r"^Speech segment (\d+): start = (\d+\.\d+), end = (\d+\.\d+)$", output, re.M)
    require(len(counts) == 1 and int(counts[0]) == len(rows), "Missing or inconsistent VAD result")
    segments = []
    for i, (index, start, end) in enumerate(rows):
        # Pinned v1.8.3 samples_to_cs stores centiseconds; the example CLI
        # prints raw get_segment_t0/t1 values without the /100 used by logs.
        # Convert once, then validate bounded rounding/window padding.
        a, b = float(start) / 100.0, float(end) / 100.0
        require(int(index) == i and math.isfinite(a) and math.isfinite(b) and
                0 <= a < b <= duration + 0.07,
                f"Invalid VAD timestamp: raw_cs=({start},{end}), clip_s={duration}")
        require(not segments or segments[-1][0] <= a, "VAD segments out of order")
        segments.append((a, b))
    return segments


def detect(vad_cli, model, wav_path, duration):
    start = time.perf_counter()
    # v1.8.3 standalone VAD example defaults to CPU. Pin the default 0.5
    # threshold, 250ms speech, 100ms silence and 30ms speech padding.
    # Do not pass the upstream example's conflicting -vsd flags.
    cmd = [str(vad_cli), "-f", str(wav_path), "-vm", str(model), "-t", "4", "-vt", "0.5", "-np"]
    result = subprocess.run(cmd, capture_output=True, text=True, timeout=30)
    if result.returncode:
        raise RuntimeError(f"VAD failed ({result.returncode})")
    return parse_segments(result.stdout, duration), time.perf_counter() - start


def synthetic_negatives(folder):
    rng = random.Random(20261222)
    size = 5 * 16_000
    fixtures = {
        "silence": [0] * size,
        "quiet_white_noise": [rng.randint(-500, 500) for _ in range(size)],
        "moderate_white_noise": [rng.randint(-4500, 4500) for _ in range(size)],
        "steady_hum": [round(1000 * math.sin(2 * math.pi * 120 * i/16_000)) for i in range(size)],
    }
    for name, values in fixtures.items():
        path = folder / f"{name}.wav"
        with wave.open(str(path), "wb") as f:
            f.setnchannels(1)
            f.setsampwidth(2)
            f.setframerate(16_000)
            f.writeframes(struct.pack(f"<{len(values)}h", *values))
        yield name, path



def main():
    p = argparse.ArgumentParser()
    p.add_argument("vad_cli", type=Path)
    p.add_argument("whisper_cli", type=Path)
    p.add_argument("model_folder", type=Path)
    p.add_argument("folder", type=Path)
    p.add_argument("--host-netns", required=True)
    a = p.parse_args()
    verify_isolated_network(a.host_netns)
    require(parse_segments("Detected 0 speech segments:\n", 5) == [], "Zero parser")
    require(parse_segments("Detected 1 speech segments:\nSpeech segment 0: start = 10.00, end = 120.00\n", 5) == [(0.1, 1.2)], "Positive parser")
    for bad in ("", "Detected 2 speech segments:\n",
                "Detected 1 speech segments:\nSpeech segment 0: start = 200.00, end = 100.00\n"):
        try:
            parse_segments(bad, 5)
        except RuntimeError:
            pass
        else:
            raise RuntimeError("Malformed VAD result accepted")

    lock = checked_lock()
    records = json.loads((a.folder / "fixtures.private.json").read_text(encoding="utf-8"))
    index = {(r["config"], r["row"], r["id"]): r for r in records}
    require(len(records) == len(index) == 24, "Unexpected fixture count")
    vad = a.model_folder / "ggml-silero-v5.1.2.bin"
    small = a.model_folder / "ggml-small-q5_1.bin"
    size, digest = SMALL_MODEL["small-q5_1"]
    require(vad.stat().st_size == VAD_BYTES and sha(vad.read_bytes()) == VAD_SHA, "Wrong VAD bytes")
    require(small.stat().st_size == size and sha(small.read_bytes()) == digest, "Wrong Small bytes")

    negatives = []
    for name, path in synthetic_negatives(a.folder):
        segments, seconds = detect(a.vad_cli, vad, path, 5.0)
        # No actual ASR for known negatives, even if the qualification fails.
        negatives.append({"case": name, "gate_passed": bool(segments),
                          "decoder_invoked": False, "vad_seconds": round(seconds, 4),
                          "segment_count": len(segments)})

    positives = []
    probes = []
    eligible = []
    for config in ("ar_eg", "en_us"):
        cohort = [r for r in lock["rows"] if r["config"] == config]
        # Select the probe before seeing VAD results, never replace a failed row.
        first = cohort[0]["row"]
        for e in cohort:
            row = index[(config, e["row"], e["id"])]
            filename = f"{config}-{e['row']}-{e['id']}.wav"
            require(row["filename"] == filename and
                    sha(row["reference"].encode("utf-8")) == e["transcription_sha256"], "Reference changed")
            path = a.folder / filename
            form, bits, pcm = canonical_pcm(path.read_bytes(), e["num_samples"])
            require((form, bits) == (1, 16) and sha(pcm) == e["pcm_sha256"], "Prepared PCM changed")
            duration = e["num_samples"] / 16000
            segments, seconds = detect(a.vad_cli, vad, path, duration)
            positives.append({"config": config, "row": e["row"], "id": e["id"],
                              "audio_seconds": duration, "vad_seconds": round(seconds, 4),
                              "gate_passed": bool(segments), "segment_count": len(segments)})
            if e["row"] == first and segments:
                eligible.append((config, row, path, duration, seconds))

    # Qualification must fail before any probe inference on an unsafe gate.
    accepted = sum(r["gate_passed"] for r in positives)
    false_accepts = sum(r["gate_passed"] for r in negatives)
    print("WHISPER_VAD_LOCKED_GATE " + json.dumps({
        "engine_revision": ENGINE_REV, "vad_revision": VAD_REV,
        "vad_source_commit": VAD_SOURCE_COMMIT, "vad_bytes": VAD_BYTES,
        "small_model_revision": SMALL_MODEL_REV, "lock_sha256": sha(LOCK_PATH.read_bytes()),
        "segment_unit": "seconds_after_pinned_centisecond_conversion",
        "speech_accepted": accepted, "speech_total": len(positives),
        "negative_false_accepts": false_accepts, "negative_total": len(negatives),
        "positives": positives, "negatives": negatives,
        "inference_network": "isolated"}, sort_keys=True), flush=True)
    require(accepted == 24 and false_accepts == 0 and len(eligible) == 2,
            "Locked VAD gate did not qualify; no ASR invoked")

    for config, row, path, duration, vad_seconds in eligible:
        text, seconds, rss = decode(a.whisper_cli, small, path, config.split("_")[0],
                                    a.folder / f"small-gated-{config}")
        ref, hyp = normalize(row["reference"]), normalize(text)
        probes.append({"config": config, "row": row["row"], "id": row["id"],
                       "decoder_invoked": True, "output_nonempty": bool(hyp),
                       "word_edits": edit_distance(ref.split(), hyp.split()),
                       "reference_words": len(ref.split()),
                       "vad_seconds": round(vad_seconds, 4), "decode_seconds": round(seconds, 3),
                       "gated_cold_rtf": round((vad_seconds + seconds) / duration, 4),
                       "decode_rss_kib": rss})
    print("WHISPER_SMALL_GATED_PROBES " + json.dumps({
        "model": "small-q5_1", "model_bytes": size, "model_revision": SMALL_MODEL_REV,
        "full_cohort_asr_repeated": False, "inference_network": "isolated",
        "probes": probes}, sort_keys=True), flush=True)
    require(all(r["output_nonempty"] for r in probes), "Gated probe produced no normalized output")


if __name__ == "__main__":
    main()
