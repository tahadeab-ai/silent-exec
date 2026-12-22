"""Test an explicit fail-closed Silero gate before local Whisper decoding.

Pinned MIT Silero v5.1.2 converted GGML from ggml-org/whisper-vad.
Use the same public CC BY 4.0 FLEURS clips as the prior bilingual smoke.
Never invoke Whisper for silent, rejected, failed, or malformed VAD results.
The tiny negative set is not a general speech-activity accuracy benchmark.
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

from whisper_bilingual_cpu_smoke import (
    DATA, MODEL_REV, ENGINE_REV, MODELS, require, sha, fetch_fixtures, normalize, edit_distance, decode,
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
        raise RuntimeError(f"VAD failed ({result.returncode}): {result.stderr[-500:]}")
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
    p.add_argument("output", type=Path)
    a = p.parse_args()
    # Parser must not conflate bad/empty/error output with a valid zero-segment detection.
    require(parse_segments("Detected 0 speech segments:\n", 5) == [], "Zero parser")
    require(parse_segments("Detected 1 speech segments:\nSpeech segment 0: start = 10.00, end = 120.00\n", 5) == [(0.1,1.2)], "Positive parser")
    for bad in ("", "Detected 2 speech segments:\n", "Detected 1 speech segments:\nSpeech segment 0: start = 200.00, end = 100.00\n"):
        try:
            parse_segments(bad,5)
        except RuntimeError:
            pass
        else:
            raise RuntimeError("Malformed VAD result was accepted")

    lock = json.loads(Path(__file__).with_name("whisper_bilingual_sample_lock.json").read_text())
    fixtures = fetch_fixtures(lock,a.output)
    vad_model = a.model_folder / "ggml-silero-v5.1.2.bin"
    base = a.model_folder / "ggml-base-q5_1.bin"
    require(vad_model.stat().st_size == VAD_BYTES and sha(vad_model.read_bytes()) == VAD_SHA, "VAD bytes changed")
    size, digest = MODELS["base-q5_1"]
    require(base.stat().st_size == size and sha(base.read_bytes()) == digest, "Base bytes changed")

    negatives=[]
    for name,path in synthetic_negatives(a.output):
        segments, elapsed=detect(a.vad_cli,vad_model,path,5.0)
        # Any accepted known-negative condition is a failed qualification; do not
        # spend resources generating text for it. A decoded false-positive still
        # cannot be claimed safe; the gate result is explicitly recorded.
        negatives.append({"case":name,"segments":segments,"gate_passed":bool(segments),
                          "decoder_invoked":False,"vad_seconds":round(elapsed,4)})

    positive=[]
    for row in fixtures:
        path=Path(row["path"])
        segments,elapsed=detect(a.vad_cli,vad_model,path,row["duration"])
        transcription=""
        decode_s=None
        rss=None
        if segments:
            # Full original clip, same Base decoding settings as the earlier run.
            # VAD is an authorization-to-decode gate, not a speech crop transform.
            transcription, decode_s, rss=decode(a.whisper_cli,base,path,row["language"].split("_")[0],
                                    a.output/f"gate-{row['language']}-{row['id']}")
        ref,hyp=normalize(row["reference"]),normalize(transcription)
        require(ref,"Empty reference")
        words,hwords=ref.split(),hyp.split()
        chars,hchars=ref.replace(" ",""),hyp.replace(" ","")
        positive.append({"language":row["language"],"id":row["id"],"segments":segments,
                         "audio_seconds":row["duration"],"vad_seconds":round(elapsed,4),
                         "gate_passed":bool(segments),"decoder_invoked":bool(segments),"output_nonempty":bool(hyp),
                         "word_edits":edit_distance(words,hwords),"reference_words":len(words),
                         "char_edits":edit_distance(chars,hchars),"reference_chars":len(chars),
                         "decode_seconds":round(decode_s,3) if decode_s is not None else None,"decode_rss_kib":rss})
    metrics={}
    for lang in ("ar_eg","en_us"):
        rows=[r for r in positive if r["language"]==lang]
        metrics[lang]={"wer":sum(r["word_edits"] for r in rows)/sum(r["reference_words"] for r in rows),
                       "cer":sum(r["char_edits"] for r in rows)/sum(r["reference_chars"] for r in rows)}
    accepted=sum(r["gate_passed"] for r in positive)
    false_accepts=sum(r["gate_passed"] for r in negatives)
    print("WHISPER_VAD_GATE_SMOKE "+json.dumps({"engine_revision":ENGINE_REV,"vad_revision":VAD_REV,
        "vad_source_commit":VAD_SOURCE_COMMIT,"vad_bytes":VAD_BYTES,"segment_unit":"seconds_after_pinned_centisecond_conversion","model_revision":MODEL_REV,
        "dataset_revision":DATA,"speech_accepted":accepted,"speech_total":len(positive),
        "negative_false_accepts":false_accepts,"negative_total":len(negatives),
        "positives":positive,"negatives":negatives,"metrics":metrics},sort_keys=True),flush=True)
    require(accepted==len(positive) and false_accepts==0,
            "VAD gate did not qualify on the frozen smoke set; do not integrate automatically")


if __name__=="__main__":
    main()
