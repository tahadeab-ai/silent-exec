"""Pre-registered short-command evidence, never an Android action runner.

No download, network client, device access, training, audio publication or model
adoption. The plan emits only private runner-local source paths for authorized
intake. Evaluate requires pinned data and the existing offline VAD/ASR engine.
"""
import argparse
import csv
import hashlib
import io
import json
import re
import statistics
import tarfile
import wave
from pathlib import Path

from whisper_bilingual_cpu_smoke import ENGINE_REV, require, sha, normalize, edit_distance
from whisper_bilingual_validation import decode, verify_isolated_network, SMALL_MODEL, SMALL_MODEL_REV, canonical_pcm
from whisper_vad_locked_gate import detect, synthetic_negatives, VAD_REV, VAD_BYTES, VAD_SHA

AR_REV = "72f3438212ff6cf8fbe5ae8068361840646429bd"
AR_ROOT = "https://raw.githubusercontent.com/abdulkaderghandoura/arabic-speech-commands-dataset/" + AR_REV + "/"
AR_CSV = {
    "train": ("3679974c9ec7f174f4cea04126ce43e190584d01", 7200, 18),
    "val": ("fd63cdaa699f5d322a2cde3ba5e60bc2a3ea09a1", 2400, 6),
    "test": ("ae3e02432bd694e4e3f3546a10ab853d3f477dfc", 2400, 6),
}
AR_LOCK = Path(__file__).with_name("whisper_short_command_ar_lock.json")
EN_BYTES = 112563277
EN_SHA = "cc2a00c1147c2254e9be3fa0f779d8c17421dc349b86366567a8edfa9acd51df"
WORDS = {
    "yes": "نعم", "no": "لا", "up": "أعلى", "down": "أسفل",
    "left": "يسار", "right": "يمين", "stop": "توقف",
}
N_PER_WORD = 3
MAX_WAV_BYTES = 100_000
SEED = "silentexec-short-command-protocol-v1"
AR_PATH = re.compile(r"dataset/([a-z_ ]+)/([0-9]{8})_[A-Z]{2}_([0-9]{2})\.wav")
EN_PATH = re.compile(r"([a-z]+)/([0-9a-f]{8})_nohash_([0-9]+)\.wav")


def git_blob_sha(raw):
    return hashlib.sha1(b"blob " + str(len(raw)).encode("ascii") + b"\0" + raw).hexdigest()


def rank(value):
    return hashlib.sha256((SEED + ":" + value).encode("utf-8")).digest()


def select_by_label(rows):
    picks = []
    for label in WORDS:
        by_speaker = {}
        for word, speaker, path in rows:
            if word == label:
                by_speaker.setdefault(speaker, []).append(path)
        require(len(by_speaker) >= N_PER_WORD, "Insufficient held-out speaker groups")
        for speaker in sorted(by_speaker, key=lambda v: rank(label + ":" + v))[:N_PER_WORD]:
            path = min(by_speaker[speaker], key=rank)
            picks.append((label, path))
    require(len(picks) == len(WORDS) * N_PER_WORD, "Wrong selection size")
    return picks


def ar_selection(folder):
    groups, all_paths, tests = set(), set(), []
    for split, (expected, count, n_speakers) in AR_CSV.items():
        p = folder / (split + ".csv")
        require(p.stat().st_size <= 400_000, "CSV cap")
        raw = p.read_bytes()
        require(git_blob_sha(raw) == expected, "Wrong immutable CSV")
        reader = csv.DictReader(io.StringIO(raw.decode("utf-8"), newline=""))
        require(reader.fieldnames == ["file", "class"], "Unexpected CSV columns")
        rows = list(reader)
        require(len(rows) == count, "Wrong split count")
        speakers, labels = set(), {}
        for row in rows:
            m = AR_PATH.fullmatch(row["file"])
            require(m is not None and m[1] == row["class"], "Invalid metadata row")
            label, speaker = m[1], m[2]
            require(row["file"] not in all_paths, "Duplicate source path")
            all_paths.add(row["file"])
            speakers.add(speaker)
            labels[label] = labels.get(label, 0) + 1
            if split == "test":
                tests.append((label, speaker, row["file"]))
        require(len(labels) == 40 and set(labels.values()) == {n_speakers * 10}
                and len(speakers) == n_speakers and not groups.intersection(speakers),
                "Class balance or held-out speaker leakage")
        groups.update(speakers)
    require(len(groups) == 30 and len(all_paths) == 12000, "Cohort totals changed")
    picks = select_by_label(tests)
    pinned = json.loads(AR_LOCK.read_text(encoding="utf-8"))
    require(pinned["source_revision"] == AR_REV and [(r["label"], r["path"]) for r in pinned["files"]] == picks,
            "Pre-registered Arabic selection mismatch")
    return pinned["files"]


def sha_file(p):
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def en_test_speaker(speaker):
    # The official TensorFlow v2 split groups the _nohash_ prefix, not utterances.
    maximum = (1 << 27) - 1
    value = (int(hashlib.sha1(speaker.encode("ascii")).hexdigest(), 16) % (maximum + 1)) * (100.0 / maximum)
    return 10 <= value < 20


def canonical_file(raw, dest):
    require(0 < len(raw) <= MAX_WAV_BYTES, "Audio size exceeds fixed bound")
    with wave.open(io.BytesIO(raw), "rb") as w:
        frames = w.getnframes()
        require(w.getnchannels() == 1 and w.getframerate() == 16000 and
                w.getsampwidth() == 2 and w.getcomptype() == "NONE" and 1 <= frames <= 16000,
                "Unexpected audio format; no resampling or truncation")
    form, bits, pcm = canonical_pcm(raw, frames)
    require((form, bits) == (1, 16), "Only signed 16-bit PCM accepted")
    with wave.open(str(dest), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(pcm)
    return frames / 16000, sha(raw), sha(pcm)


def prepare(ar_folder, ar_lock, en_archive, folder):
    picks = ar_selection(ar_folder)
    require(ar_lock.stat().st_size <= 16_000, "Arabic intake lock cap")
    lock = json.loads(ar_lock.read_text(encoding="utf-8"))
    require(lock["source_revision"] == AR_REV and len(lock["files"]) == len(picks),
            "Missing authorized immutable-source intake lock")
    records = {row["path"]: row for row in lock["files"]}
    require(set(records) == {r["path"] for r in picks}, "Intake changed selected cohort")
    require(en_archive.stat().st_size == EN_BYTES and sha_file(en_archive) == EN_SHA,
            "Wrong official English test-only archive")
    folder.mkdir(mode=0o700, parents=True, exist_ok=False)
    positives, negatives = [], []
    def write(language, label, raw):
        slot = len(positives) + len(negatives)
        target = folder / ("case-%03d.wav" % slot)
        duration, source_hash, pcm_hash = canonical_file(raw, target)
        row = {"language": language, "label": label, "duration": duration, "wav": target,
               "source_sha256": source_hash, "pcm_sha256": pcm_hash}
        return row

    for pinned in picks:
        label, path = pinned["label"], pinned["path"]
        file = ar_folder / path
        expected = records[path]
        require(file.stat().st_size == expected["bytes"] == pinned["bytes"] <= MAX_WAV_BYTES and
                expected["url"] == AR_ROOT + path and not file.is_symlink(),
                "Unexpected Arabic source identity or size")
        raw = file.read_bytes()
        require(git_blob_sha(raw) == pinned["git_blob_sha1"] and sha(raw) == expected["sha256"],
                "Arabic source bytes changed or not pinned git blob")
        item = write("ar", label, raw)
        require(item["duration"] == 1, "Arabic one-second invariant")
        positives.append(item)

    # Inspect a bounded immutable test-only tar twice sequentially; never
    # extract paths or repeatedly seek across the compressed archive.
    members, candidates, silence = set(), [], []
    with tarfile.open(en_archive, "r|gz") as archive:
        for count, member in enumerate(archive, 1):
            require(count <= 6000, "Unexpected tar member count")
            if member.isdir():
                continue
            name = member.name.removeprefix("./")
            require(member.isfile() and 0 < member.size <= MAX_WAV_BYTES and
                    name not in members and ".." not in name.split("/") and not name.startswith("/"),
                    "Unsafe or oversized test archive member")
            members.add(name)
            match = EN_PATH.fullmatch(name)
            if match and match[1] in WORDS:
                require(en_test_speaker(match[2]), "English speaker split does not match official held-out hash")
                candidates.append((match[1], match[2], name))
            elif re.fullmatch(r"_silence_/[^/]+\.wav", name):
                silence.append(name)
    require(len(silence) >= 4, "Missing official noise test clips")
    selected = dict((path, label) for label, path in select_by_label(candidates))
    negative_paths = set(sorted(silence, key=rank)[:4])
    seen = set()
    with tarfile.open(en_archive, "r|gz") as archive:
        for count, member in enumerate(archive, 1):
            require(count <= 6000, "Unexpected tar member count")
            path = member.name.removeprefix("./")
            if path not in selected and path not in negative_paths:
                continue
            require(member.isfile() and path not in seen and member.size <= MAX_WAV_BYTES,
                    "Invalid selected test archive member")
            seen.add(path)
            with archive.extractfile(member) as f:
                raw = f.read(MAX_WAV_BYTES + 1)
            if path in selected:
                positives.append(write("en", selected[path], raw))
            else:
                negatives.append(write("en", "official_silence", raw))
    require(seen == set(selected) | negative_paths, "Missing selected test archive members")
    require(len(positives) == 42 and len(negatives) == 4, "Wrong frozen cohort counts")
    # Lock private per-clip provenance BEFORE any VAD or ASR. Never print names,
    # voice hashes, transcript, or speaker identifiers into logs/artifacts.
    entries = [{k: str(v) if k == "wav" else v for k, v in row.items()}
               for row in positives + negatives]
    (folder / "cohort.private.json").write_text(json.dumps(entries, sort_keys=True), encoding="utf-8")
    return positives, negatives


def evaluate(a):
    verify_isolated_network(a.host_netns)
    small = a.models / "ggml-small-q5_1.bin"
    vad = a.models / "ggml-silero-v5.1.2.bin"
    size, digest = SMALL_MODEL["small-q5_1"]
    require(small.stat().st_size == size and sha_file(small) == digest and
            vad.stat().st_size == VAD_BYTES and sha_file(vad) == VAD_SHA, "Unverified model bytes")
    positives, negatives = prepare(a.ar_folder, a.ar_lock, a.en_archive, a.folder)
    numeric = [{"language": "none", "label": name, "wav": path, "duration": 5.0}
               for name, path in synthetic_negatives(a.folder)]
    zero = a.folder / "one-second-zero.wav"
    with wave.open(str(zero), "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000); w.writeframes(b"\0\0" * 16000)
    numeric.append({"label": "short_numeric_zero", "wav": zero, "duration": 1.0})
    negatives += numeric
    failed = 0
    for row in negatives:
        segments, _ = detect(a.vad_cli, vad, row["wav"], row["duration"])
        failed += bool(segments)
    print("SHORT_COMMAND_NEGATIVE_GATE " + json.dumps({"total": len(negatives),
          "false_accepts": failed, "decoder_invoked": False}), flush=True)
    require(failed == 0, "Negative VAD gate failed; no ASR invoked")
    stats = {}
    for lang in ("ar", "en"):
        stats[lang] = []
        vocabulary = {normalize(ar if lang == "ar" else label): label for label, ar in WORDS.items()}
        require(len(vocabulary) == len(WORDS), "Ambiguous fixed vocabulary")
        for i, row in enumerate(r for r in positives if r["language"] == lang):
            segments, vad_seconds = detect(a.vad_cli, vad, row["wav"], row["duration"])
            text, elapsed, rss = "", 0., 0
            if segments:
                text, elapsed, rss = decode(a.whisper_cli, small, row["wav"], lang, a.folder / ("%s-decode-%d" % (lang, i)))
            ref = normalize(WORDS[row["label"]] if lang == "ar" else row["label"])
            hyp = normalize(text)
            intent = vocabulary.get(hyp)
            stats[lang].append({"label": row["label"], "intent_correct": intent == row["label"],
                                "intent_wrong_known": intent is not None and intent != row["label"],
                                "intent_abstain": intent is None, "vad_admitted": bool(segments),
                                "exact": bool(hyp) and hyp == ref,
                                "word_edits": edit_distance(ref.split(), hyp.split()),
                                "char_edits": edit_distance(ref.replace(" ", ""), hyp.replace(" ", "")),
                                "ref_chars": len(ref.replace(" ", "")),
                                "wall_seconds": vad_seconds + elapsed, "rss_kib": rss})
    summary = {}
    for lang, rows in stats.items():
        require(len(rows) == 21, "Incomplete language cohort")
        summary[lang] = {"n": len(rows), "exact": sum(row["exact"] for row in rows),
                         "VAD_misses": sum(not row["vad_admitted"] for row in rows),
                         "lexical_intent_correct": sum(row["intent_correct"] for row in rows),
                         "lexical_intent_wrong_known": sum(row["intent_wrong_known"] for row in rows),
                         "lexical_intent_abstain": sum(row["intent_abstain"] for row in rows),
                         "WER": sum(row["word_edits"] for row in rows) / len(rows),
                         "CER": sum(row["char_edits"] for row in rows) / sum(row["ref_chars"] for row in rows),
                         "median_cold_wall_s": statistics.median(row["wall_seconds"] for row in rows),
                         "peak_decoder_rss_kib": max(row["rss_kib"] for row in rows)}
    print("SHORT_COMMAND_EVIDENCE " + json.dumps({"engine": ENGINE_REV, "small_revision": SMALL_MODEL_REV,
          "vad_revision": VAD_REV, "ar_revision": AR_REV, "en_test_sha256": EN_SHA,
          "network": "isolated", "results": summary}, sort_keys=True), flush=True)
    # Diagnostic result only. No numeric product-acceptance claim and never a
    # route mapping or auto-dispatch. Report errors even when accuracy is low.


def main():
    parser = argparse.ArgumentParser()
    sub = parser.add_subparsers(dest="phase", required=True)
    plan = sub.add_parser("plan")
    plan.add_argument("ar_folder", type=Path)
    plan.add_argument("private_plan", type=Path)
    test = sub.add_parser("evaluate")
    for key in ("ar_folder", "ar_lock", "en_archive", "models", "vad_cli", "whisper_cli", "folder"):
        test.add_argument(key, type=Path)
    test.add_argument("--host-netns", required=True)
    args = parser.parse_args()
    if args.phase == "plan":
        selected = ar_selection(args.ar_folder)
        with args.private_plan.open("x", encoding="utf-8") as f:
            json.dump({"source_revision": AR_REV, "files": [{**r, "url": AR_ROOT+r["path"]}
                       for r in selected]}, f, sort_keys=True)
    else:
        evaluate(args)


if __name__ == "__main__":
    main()
