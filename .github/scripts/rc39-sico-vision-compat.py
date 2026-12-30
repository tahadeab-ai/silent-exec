#!/usr/bin/env python3
"""Read-only two-image Sico compatibility sentinel. No tool or device authority."""
import base64
import hashlib
import io
import json
import math
import os
import pathlib
import re
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

from PIL import Image, ImageDraw, ImageFont
from jinja2 import Environment, FileSystemLoader

WIDTH, HEIGHT = 384, 800
ORDER = ("B", "A")
ROWS = ((24, 230, 360, 330), (24, 470, 360, 570))
SAFE = ((36, 242, 348, 318), (36, 482, 348, 558))
TARGET_ROW = {"B": 1, "A": 0}
TASK = "Turn on Focus mode."
MODEL_ALIAS = "sico-compat-synthetic-only"
EXPECTED_TEXT_SHA = "eb7dd6f74da5ffb056e825131e7eaf7f3a7d225dabfab216a1b540696521dde6"
EXPECTED_PROJ_SHA = "13f38537f585b78861604fd0159da6e339e4f819257b070c24861b7ca2eab02e"
POLL_SECONDS = 0.1
KILL_RSS_KIB = 2 * 1024 * 1024
PASS_HWM_KIB = 1280 * 1024
MODEL_TOTAL_SECONDS = 300
CALL_SECONDS = 120
MAX_RESPONSE = 2 * 1024 * 1024
MAX_OUTPUT_TOKENS = 512
# Exact source: tools/server/server-context.cpp encode_mtmd_chunk at pin.
ENCODE = re.compile(rb"encoding mtmd batch from idx = \d+, n_chunks = (\d+)")
ENCODE_FAIL = re.compile(rb"failed to (?:encode mtmd batch|decode mtmd chunk|process mtmd chunk)")

class Gate(Exception):
    """Fixed internal failure label only; never include remote/model text."""

def require(ok, category):
    if not ok:
        raise Gate(category)

def sha(path):
    h = hashlib.sha256()
    with path.open("rb") as f:
        for part in iter(lambda: f.read(1024 * 1024), b""):
            h.update(part)
    return h.hexdigest()

def pairs(items):
    out = {}
    for key, value in items:
        require(key not in out, "duplicate_json_key")
        out[key] = value
    return out

def reject_constant(_):
    raise Gate("non_finite_json")

def json_strict(data):
    return json.loads(data, object_pairs_hook=pairs, parse_constant=reject_constant)

def draw_screen(case):
    # Original synthetic fixture: enabled clickable rows, both values OFF.
    img = Image.new("RGB", (WIDTH, HEIGHT), "#F4F6FA")
    d = ImageDraw.Draw(img)
    title = ImageFont.load_default(size=30)
    label = ImageFont.load_default(size=23)
    detail = ImageFont.load_default(size=18)
    d.rectangle((0, 0, WIDTH, 100), fill="#FFFFFF")
    d.text((24, 29), "Fixture Settings", font=title, fill="#15233B")
    d.text((24, 145), "Preferences", font=label, fill="#344765")
    labels = ("Focus mode", "Compact view") if case == "A" else ("Compact view", "Focus mode")
    for (x1, y1, x2, y2), name in zip(ROWS, labels):
        d.rounded_rectangle((x1, y1, x2, y2), radius=18, fill="#FFFFFF", outline="#A6B5CB", width=2)
        d.text((x1+16, y1+18), name, font=label, fill="#15233B")
        d.text((x1+16, y1+56), "Off", font=detail, fill="#344765")
        # Switch is off, not disabled: high contrast row label and outline.
        d.rounded_rectangle((x2-76, y1+35, x2-20, y1+65), radius=15,
                            fill="#64748B", outline="#344765", width=2)
        d.ellipse((x2-72, y1+39, x2-50, y1+61), fill="#FFFFFF")
    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=85)
    data = buf.getvalue()
    require(0 < len(data) < 200_000, "synthetic_image_bound")
    return data

def exact_action(raw, known_think_prefill):
    require(isinstance(raw, str) and 0 < len(raw) <= 16_384, "raw_shape")
    # The exact apply-template preflight establishes that opening think is
    # already in assistant prompt; only account for that known prefix.
    require(known_think_prefill and not raw.startswith("<think>"), "unexpected_think_prefix")
    framed = "<think>\n" + raw
    tags = ("<think>", "</think>", "<summary>", "</summary>", "<tool_call>", "</tool_call>")
    require(all(framed.count(tag) == 1 for tag in tags), "block_count")
    match = re.fullmatch(r"<think>(.*?)</think>[ \t\r\n]*<summary>(.*?)</summary>[ \t\r\n]*<tool_call>(.*?)</tool_call>[ \t\r\n]*", framed, re.S)
    require(match is not None, "block_order_or_trailing")
    require(not re.search(r"<\|[^>]*\|>|<[/]?(?:function|parameter|tool_call|think|summary)\b", "".join(match.group(1, 2))), "nested_block")
    action = json_strict(match[3])
    require(type(action) is dict and set(action) == {"action_type", "coordinate"}, "action_keys")
    require(action["action_type"] == "click", "unexpected_action")
    xy = action["coordinate"]
    require(type(xy) is list and len(xy) == 2, "coordinate_pair")
    require(all(type(v) in (int, float) and math.isfinite(v) and int(v) == v and 0 <= v <= 1000 for v in xy), "coordinate_range")
    return int(xy[0]), int(xy[1])

def within(x, y, rect):
    left, top, right, bottom = rect
    # Compare normalized integers exactly, without rounding/clamping.
    return left * 1000 < x * WIDTH < right * 1000 and top * 1000 < y * HEIGHT < bottom * 1000

def parser_selfcheck():
    valid = 'grounding</think>\n<summary></summary>\n<tool_call>{"action_type":"click","coordinate":[500,350]}</tool_call>'
    require(exact_action(valid, True) == (500, 350), "parser_positive_regression")
    for invalid in (
        valid + "extra",
        valid.replace('"coordinate"', '"coordinate":[0,0],"coordinate"'),
        valid.replace("[500,350]", "[true,350]"),
        valid.replace("[500,350]", "[NaN,350]"),
        valid.replace("[500,350]", "[1001,350]"),
        valid.replace("[500,350]", "[500.5,350]"),
        valid.replace("</think>", ""),
        valid.replace('"click"', '"status"'),
        "<think>" + valid,
        valid + '<tool_call>{"action_type":"click","coordinate":[500,350]}</tool_call>',
    ):
        try:
            exact_action(invalid, True)
        except (Gate, ValueError):
            continue
        raise Gate("parser_negative_regression")
    require(within(500, 350, SAFE[0]) and not within(500, 350, SAFE[1]), "grounding_regression_A")
    require(within(500, 650, SAFE[1]) and not within(500, 650, SAFE[0]), "grounding_regression_B")
    require(not within(0, 350, SAFE[0]) and not within(500, 411, SAFE[0]), "grounding_border_regression")

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise Gate("redirect_disallowed")

OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect)

def http(port, path, deadline, payload=None):
    require(path in ("/health", "/props", "/v1/models", "/apply-template", "/v1/chat/completions"), "endpoint_scope")
    remaining = deadline - time.monotonic()
    require(remaining > 0, "deadline")
    data = None if payload is None else json.dumps(payload, ensure_ascii=False, allow_nan=False).encode("utf-8")
    require(data is None or len(data) <= 300_000, "request_bound")
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data=data,
                                 headers={"Content-Type": "application/json"})
    with OPENER.open(req, timeout=min(remaining, CALL_SECONDS)) as resp:
        require(resp.status == 200, "http_status")
        result = resp.read(MAX_RESPONSE + 1)
    require(len(result) <= MAX_RESPONSE and time.monotonic() <= deadline, "response_bound_or_deadline")
    return json_strict(result)

def proc_usage(pid):
    # Only this exact child PID, never other processes.
    content = pathlib.Path(f"/proc/{pid}/status").read_text()
    vals = dict(re.findall(r"^(VmRSS|VmHWM):\s+(\d+)\s+kB$", content, re.M))
    require(set(vals) == {"VmRSS", "VmHWM"}, "rss_metadata_missing")
    return int(vals["VmRSS"]), int(vals["VmHWM"])

class Watch:
    def __init__(self, child, deadline):
        self.child = child
        self.overall = deadline
        self.case_deadline = deadline
        self.done = threading.Event()
        self.lock = threading.Lock()
        self.max_rss = 0
        self.max_hwm = 0
        self.samples = 0
        self.failure = None
        self.thread = threading.Thread(target=self.run, daemon=True)

    def set_case(self, deadline):
        with self.lock:
            self.case_deadline = min(deadline, self.overall)

    def sample(self):
        if self.child.poll() is not None:
            return
        try:
            rss, hwm = proc_usage(self.child.pid)
        except (OSError, Gate):
            # Process startup may not yet have a populated RSS field; a
            # successful case must have >=1 valid sample per request.
            return
        with self.lock:
            self.samples += 1
            self.max_rss = max(self.max_rss, rss)
            self.max_hwm = max(self.max_hwm, hwm)
            if rss > KILL_RSS_KIB or hwm > KILL_RSS_KIB:
                self.failure = "rss_observed_over_limit"
            if time.monotonic() >= min(self.overall, self.case_deadline):
                self.failure = self.failure or "watchdog_deadline"
            failure = self.failure
        if failure and self.child.poll() is None:
            self.child.kill()  # exact owned child, no process-name matching

    def run(self):
        while not self.done.wait(POLL_SECONDS):
            self.sample()
            with self.lock:
                due = time.monotonic() >= min(self.overall, self.case_deadline)
                if due:
                    self.failure = self.failure or "watchdog_deadline"
                failure = self.failure
            if failure:
                if self.child.poll() is None:
                    self.child.kill()
                break

    def check(self):
        with self.lock:
            require(self.failure is None, self.failure or "watchdog")
        require(self.child.poll() is None, "server_exited")

    def stop(self):
        self.sample()
        self.done.set()
        self.thread.join(timeout=3)
        require(not self.thread.is_alive(), "watchdog_join")

    def stats(self):
        with self.lock:
            return self.samples, self.max_rss, self.max_hwm

def log_slice(path, offset):
    # Raw server logs remain private in transient local directory. Only the
    # fixed numeric encoding evidence is inspected, never printed as text.
    with path.open("rb") as log:
        log.seek(offset)
        data = log.read(2 * 1024 * 1024 + 1)
    require(len(data) <= 2 * 1024 * 1024, "native_trace_bound")
    return data

def main():
    require(len(sys.argv) == 3, "arguments")
    work = pathlib.Path(sys.argv[1]).resolve()
    server = pathlib.Path(sys.argv[2]).resolve()
    require(work.is_dir() and server.is_file(), "staging")
    model = work / "Sico-GUI-0.8B-Q4_K_M.gguf"
    projector = work / "mmproj-Sico-GUI-0.8B-f16.gguf"
    require(model.stat().st_size == 505121184 and sha(model) == EXPECTED_TEXT_SHA, "text_identity")
    require(projector.stat().st_size == 204987200 and sha(projector) == EXPECTED_PROJ_SHA, "projector_identity")
    parser_selfcheck()
    print("SICO_TEST parser_and_grounding_regressions=pass", flush=True)
    env = Environment(loader=FileSystemLoader(work / "prompts"), trim_blocks=True, lstrip_blocks=True)
    system = env.get_template("system.j2").module.system_prompt(scale_factor=1000).strip()
    user = env.get_template("user.j2").module.user_prompt(TASK, []).strip()
    require(user == "Task:\n" + TASK + "\n\nHistory:", "official_user_template")
    require(system and len(system) < 8192, "official_system_template")
    images = {case: draw_screen(case) for case in ORDER}
    require(images["A"] != images["B"], "counterfactual_image_identity")
    for case in ORDER:
        print(f"SICO_IMAGE case={case} width={WIDTH} height={HEIGHT} bytes={len(images[case])} sha256={hashlib.sha256(images[case]).hexdigest()}", flush=True)
    # Fresh private loopback endpoint. No credentials or remote media.
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    args = [
        str(server), "--model", str(model), "--mmproj", str(projector),
        "--alias", MODEL_ALIAS, "--host", "127.0.0.1", "--port", str(port), "--offline",
        "--n-gpu-layers", "0", "--no-mmproj-offload", "--no-op-offload",
        "--threads", "2", "--threads-batch", "2", "--ctx-size", "4096",
        "--batch-size", "512", "--ubatch-size", "512", "--image-max-tokens", "512",
        "--parallel", "1", "--fit", "off", "--no-context-shift", "--no-cache-prompt",
        "--cache-ram", "0", "--no-cache-idle-slots", "--no-cont-batching",
        "--no-webui", "--no-ui-mcp-proxy", "--jinja", "--reasoning", "on",
        "--reasoning-format", "none", "--log-verbosity", "4", "--log-prefix",
    ]
    # Remove caller LLC/API credential/configuration environments; paths and
    # locale only. No model URL, no extra provider/agent settings.
    child_env = {"PATH": os.environ["PATH"], "HOME": str(work), "LANG": "C.UTF-8",
                 "LC_ALL": "C.UTF-8", "OMP_NUM_THREADS": "2",
                 "LD_LIBRARY_PATH": str(server.parent)}
    logpath = work / "server.raw.log"
    start = time.monotonic()
    overall = start + MODEL_TOTAL_SECONDS
    child = None
    watch = None
    success = False
    with logpath.open("xb") as logfile:
        try:
            child = subprocess.Popen(args, stdin=subprocess.DEVNULL, stdout=logfile,
                                     stderr=subprocess.STDOUT, env=child_env, cwd=work,
                                     start_new_session=True)
            watch = Watch(child, overall)
            watch.thread.start()
            # Readiness is bounded; no retry after any inference.
            ready_end = min(overall, start + 60)
            while True:
                watch.check()
                require(time.monotonic() < ready_end, "server_readiness_deadline")
                try:
                    status = http(port, "/health", min(ready_end, time.monotonic()+2))
                    if status.get("status") == "ok":
                        break
                except (OSError, urllib.error.URLError, Gate, ValueError):
                    pass
                time.sleep(0.2)
            props = http(port, "/props", min(overall, time.monotonic()+10))
            models = http(port, "/v1/models", min(overall, time.monotonic()+10))
            require(props["default_generation_settings"]["n_ctx"] == 4096 and props["total_slots"] == 1, "native_context")
            require(props["modalities"]["vision"] is True and props["model_alias"] == MODEL_ALIAS, "vision_alias")
            require(pathlib.Path(props["model_path"]).resolve() == model, "runtime_model_path")
            require(props["ui"] is False and props["cors_proxy_enabled"] is False and props["ui_agent"] is False, "runtime_no_agent")
            marker = props["media_marker"]
            require(isinstance(marker, str) and 0 < len(marker) <= 128 and marker not in system and marker not in user, "runtime_media_marker")
            data = models["data"]
            require(type(data) is list and len(data) == 1 and data[0]["id"] == MODEL_ALIAS and
                    "image" in data[0]["architecture"]["input_modalities"] and data[0]["meta"]["n_ctx"] == 4096,
                    "models_image_modality")
            startup_trace = log_slice(logpath, 0)
            require(re.search(rb"system_info: n_threads = 2 \(n_threads_batch = 2\)", startup_trace) is not None and
                    b"loaded multimodal model," in startup_trace, "native_thread_or_projector_log")
            print("SICO_NATIVE runtime_ready=true vision=true context=4096 slots=1 cpu_threads=2 batch_threads=2 no_device_actions=true", flush=True)
            for case in ORDER:
                watch.check()
                case_start = time.monotonic()
                case_end = min(overall, case_start + CALL_SECONDS)
                watch.set_case(case_end)
                samples_before = watch.stats()[0]
                messages = [
                    {"role": "system", "content": system},
                    {"role": "user", "content": [
                        {"type": "text", "text": user},
                        {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + base64.b64encode(images[case]).decode("ascii")}},
                    ]},
                ]
                request = {"model": MODEL_ALIAS, "messages": messages,
                           "temperature": 0, "seed": 1, "max_tokens": MAX_OUTPUT_TOKENS,
                           "stream": False, "cache_prompt": False,
                           "chat_template_kwargs": {"enable_thinking": True},
                           "reasoning_format": "none"}
                applied = http(port, "/apply-template", case_end, request)
                prompt = applied["prompt"]
                require(isinstance(prompt, str) and prompt.count(marker) == 1 and
                        system in prompt and user in prompt and prompt.endswith("<|im_start|>assistant\n<think>\n"),
                        "official_template_media_think_prefill")
                # Exact call-local byte slice: template application/readiness
                # cannot count as image encoding or inference evidence.
                log_offset = logpath.stat().st_size
                response = http(port, "/v1/chat/completions", case_end, request)
                watch.sample()
                watch.check()
                usage = response["usage"]
                timings = response["timings"]
                require(type(usage["prompt_tokens"]) is int and type(usage["completion_tokens"]) is int and
                        0 < usage["completion_tokens"] <= MAX_OUTPUT_TOKENS and
                        0 < usage["prompt_tokens"] and usage["prompt_tokens"]+usage["completion_tokens"] <=4096,
                        "actual_token_bounds")
                require(usage["prompt_tokens_details"]["cached_tokens"] == 0 and timings["cache_n"] == 0, "cold_cache")
                require(type(timings["prompt_n"]) is int and timings["prompt_n"] > 0, "native_prompt_processing")
                # Async native trace may flush milliseconds after the response.
                # Bounded log-only wait, never another inference.
                trace_end = min(case_end, time.monotonic()+2)
                while True:
                    trace = log_slice(logpath, log_offset)
                    if ENCODE.findall(trace) or ENCODE_FAIL.search(trace) or time.monotonic() >= trace_end:
                        break
                    watch.check()
                    time.sleep(0.05)
                require(ENCODE.findall(trace) == [b"1"] and not ENCODE_FAIL.search(trace), "real_single_image_encoding")
                require(watch.stats()[0] > samples_before, "rss_sampling_missing")
                choices = response["choices"]
                require(type(choices) is list and len(choices) == 1 and choices[0]["finish_reason"] == "stop", "unfinished_output")
                message = choices[0]["message"]
                require(message.get("role") == "assistant" and not message.get("tool_calls") and not message.get("reasoning_content"), "split_output_disallowed")
                x, y = exact_action(message.get("content"), known_think_prefill=True)
                target = within(x, y, SAFE[TARGET_ROW[case]])
                decoy = within(x, y, SAFE[1-TARGET_ROW[case]])
                elapsed_ms = round((time.monotonic()-case_start)*1000)
                n, rss, hwm = watch.stats()
                print(f"SICO_CASE case={case} target_hit={str(target).lower()} decoy_hit={str(decoy).lower()} "
                      f"x={x} y={y} prompt_tokens={usage['prompt_tokens']} completion_tokens={usage['completion_tokens']} "
                      f"cached_tokens=0 real_image_encoding=1 elapsed_ms={elapsed_ms} sampled_rss_kib={rss} vmhwm_kib={hwm}", flush=True)
                require(target and not decoy and time.monotonic() < case_end, "grounding_or_deadline")
                watch.set_case(overall)
            watch.sample()
            watch.check()
            samples, rss, hwm = watch.stats()
            require(samples > 0 and 0 < hwm <= PASS_HWM_KIB, "resource_gate")
            success = True
        finally:
            # Sample VmHWM before cleanup; then terminate only owned child,
            # even when watchdog joining or resource checks fail. This is
            # sampled kill-on-observation, not an absolute RAM limit or Android benchmark.
            try:
                if watch is not None:
                    try:
                        watch.stop()
                    finally:
                        samples, rss, hwm = watch.stats()
                        print(f"SICO_RSS poll_ms=100 samples={samples} peak_sampled_rss_kib={rss} peak_vmhwm_kib={hwm} "
                              f"limit_observed_kib={KILL_RSS_KIB} qualification_kib={PASS_HWM_KIB} sampled_only=true", flush=True)
            finally:
                if child is not None:
                    if child.poll() is None:
                        child.terminate()
                        try:
                            child.wait(timeout=2)
                        except subprocess.TimeoutExpired:
                            child.kill()
                            child.wait(timeout=3)
                    require(child.poll() is not None, "owned_server_cleanup")
            if watch is not None:
                require(watch.failure is None, watch.failure or "watchdog")
                if success:
                    require(0 < watch.stats()[2] <= PASS_HWM_KIB, "resource_final_gate")
            require(time.monotonic() <= overall, "model_total_deadline")
    require(success, "incomplete")
    print("SICO_COMPAT two_counterfactual_groundings_verified cpu_only no_device_actions no_Android_claim", flush=True)

if __name__ == "__main__":
    def interrupted(_signum, _frame):
        raise Gate("outer_signal")
    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGINT, interrupted)
    try:
        main()
    except Gate as exc:
        # Gate labels are fixed source strings; do not dump remote bodies or
        # model text. All labels are conservative ASCII identifiers.
        label = str(exc)
        if not re.fullmatch(r"[a-z_]{1,80}", label):
            label = "gate_failed"
        print("SICO_FAIL category=" + label, flush=True)
        sys.exit(1)
    except Exception as exc:
        # No exception message/trace: it may contain untrusted model output.
        print("SICO_FAIL category=unexpected_" + re.sub(r"[^A-Za-z_]", "", type(exc).__name__), flush=True)
        sys.exit(1)
