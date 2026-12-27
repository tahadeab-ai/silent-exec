#!/usr/bin/env python3
"""Static contract for the test-only Qwen3-ASR cancellation patch.

No GGUF, PCM, audio, model load or inference. A pass proves source identity
and placement of cooperative cancellation checks, not runtime latency.
Future actual tests (separate approval):
* In one session, preselect one fresh 8–10s English dev utterance before
  model access. Never use prior frozen FLEURS. Start with a successful
  baseline; keep its transcript and detected English only in memory.
* With a callback returning false, count actual polls; require at least
  one decode step (>=17 polls for this source) without guessing from time.
  The callback ordinal deterministically identifies each stage: first=1,
  post-encoder=7, post-prefill=10, first post-token graph=13, last=total.
  Cancel by ordinal at each selected boundary in the same session.
  Each must return TRANSCRIBE_ERR_ABORTED, was_aborted=true, no truncation,
  no full/raw result, no detected language, zero segments/words/tokens,
  and no draft, send or external effect.
* Then a separately armed timed callback returns true at >=100ms, with
  at least one earlier false poll and native return <=5100ms. This is an
  actual delayed cancellation gate; a short baseline finishing too soon
  is not evidence and must not be retuned or retried.
* Clear callback only after run returns. One fresh follow-up in same
  session must reset abort flag and produce the baseline's exact result;
  no stale text or callbacks. Compare in memory, emit only booleans and
  bounded resource/time data. No runtime inference is authorized by this
  file; never use the upstream toy loader GGUF as real decoding proof.
"""
from __future__ import annotations

import argparse
import hashlib
import subprocess
from pathlib import Path

ENGINE = "fcdf11ce393741db1bf7a84c9d3b6d74c6684866"
TREE = "d828a874ac95e0ee1f8cfb1c506f5d68437b03c0"
TARGET = "src/arch/qwen3_asr/model.cpp"
BASE = "e3fdb65c1b465937f9f85ac109f9f74d1be037dd"
PATCHED = "9083f929c99fb2b7d86482e30f7f6d91cd4bf518"
DEPENDENCIES = {
    "include/transcribe.h": "f9e3e9267775437c6e86c0f3b525fd5af1359377",
    "src/transcribe-asr.cpp": "179914d2491465392b15d6b245c9915f47f1dd17",
    "src/transcribe-session.h": "8f4ff9646f274415ed1add930872be68fac4cd65",
    "src/transcribe-session-core.h": "ada05d8dde7ec51692bf5e1647ac543c20e7040c",
    "src/transcribe-model.cpp": "817b5a8882fa4c1b3290a2adc492a7d8ba84a92c",
}
HEAD = "transcribe_status run(transcribe_session *"
TAIL = "// ===========================================================================\n// Offline batched decode"
CHECK = "if (abort_requested()) {"


def require(ok: bool, message: str) -> None:
    if not ok:
        raise SystemExit(message)


def blob(content: bytes) -> str:
    return hashlib.sha1(f"blob {len(content)}\0".encode() + content).hexdigest()


def run_part(text: str) -> tuple[str, str, str]:
    require(text.count(HEAD) == 1, "Single-shot function changed")
    start = text.index(HEAD)
    end = text.index(TAIL, start)
    return text[:start], text[start:end], text[end:]


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    root = parser.parse_args().source.resolve()
    def git(*args: str) -> bytes:
        return subprocess.check_output(["git", "-C", str(root), *args])
    require(git("rev-parse", "HEAD").decode().strip() == ENGINE, "Engine ref drift")
    require(git("rev-parse", "HEAD^{tree}").decode().strip() == TREE, "Engine tree drift")
    require(git("diff", "--name-only").decode().splitlines() == [TARGET], "Unexpected source changes")
    require(not git("diff", "--cached", "--name-only"), "Unexpected staged changes")
    base = git("show", f"HEAD:{TARGET}")
    patched = (root / TARGET).read_bytes()
    require(blob(base) == BASE and blob(patched) == PATCHED, "Unexpected Qwen source identity")
    for path, expected in DEPENDENCIES.items():
        require(blob((root / path).read_bytes()) == expected, f"Dependency changed: {path}")
    old_pre, old_run, old_post = run_part(base.decode("utf-8"))
    pre, run, post = run_part(patched.decode("utf-8"))
    require(pre == old_pre and post == old_post, "Changed source outside single-shot")
    require(old_run.count("cc->poll_abort()") == 1 and run.count("cc->poll_abort()") == 1,
            "Unexpected native abort callback wiring")
    require(run.count(CHECK) == 17, "Missing abort checkpoints")
    # Exact checkpoint ordering in the source, including three checks in every
    # token iteration. The source hash plus these semantic anchors prevent
    # falsely treating a pre-start-only poll or a relocated poll as sufficient.
    pieces = run.split(CHECK)
    before = (
        "const auto abort_requested", "// Mel front-end.", "cc->t_mel_us =",
        "const int64_t t_sub0", "t_subsample_us =", "t_enc_build_us",
        "cc->t_encode_us =", "t_enc_d2h_us =", "t_prefill_build_us",
        "t_prefill_compute_us =", "t_prefill_logits_us =", "while (next_tok",
        "const int64_t t_comp1", "t_step_get_us +=", "n_steps",
        "sum              %8.2f ms", "cc->segments.push_back(",
    )
    for index, (piece, anchor) in enumerate(zip(pieces[:-1], before), 1):
        require(anchor in piece, f"Checkpoint {index} moved")
        require(pieces[index].lstrip().startswith("return TRANSCRIBE_ERR_ABORTED;"),
                f"Checkpoint {index} no longer aborts")
    require("cc->clear_result();" in pieces[0]
            and "cc->was_truncated = false;" in pieces[0]
            and "cc->stopped_on_repetition = false;" in pieces[0],
            "Abort cleanup changed")
    require("cc->raw_text = std::move(raw_text);" in pieces[16]
            and "cc->detected_language = std::move(detected_language);" in pieces[16]
            and "cc->full_text" in pieces[16]
            and "cc->has_result  = true;" in pieces[16],
            "Results are no longer deferred until final checks")
    require("cc->raw_text" not in "".join(pieces[:16])
            and "cc->detected_language" not in "".join(pieces[:16]),
            "Early result publication")
    core = (root / "src/transcribe-session-core.h").read_text(encoding="utf-8")
    dispatch = (root / "src/transcribe-asr.cpp").read_text(encoding="utf-8")
    cleanup = (root / "src/transcribe-model.cpp").read_text(encoding="utf-8")
    require("abort_cb(abort_userdata)" in core and "was_aborted = true;" in core,
            "Abort status not carried by public ABI")
    require("transcribe::ScratchReleaseGuard scratch_release;" in dispatch
            and "session->clear_result();" in dispatch
            and "session->was_aborted           = false;" in dispatch,
            "Dispatcher cleanup or fresh-run reset changed")
    require(all(f"{field}.clear();" in cleanup for field in
                ("full_text", "raw_text", "detected_language", "segments", "words", "tokens")),
            "Result cleanup changed")
    print("QWEN_CANCEL_SOURCE_CONTRACT_OK checkpoints=17 runtime_executed=false")


if __name__ == "__main__":
    main()
