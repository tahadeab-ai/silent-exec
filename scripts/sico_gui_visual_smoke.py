"""Bounded Sico-GUI CPU evaluation on two synthetic screens; no Android executor."""
import base64
import json
import math
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
import time
from urllib.request import Request, ProxyHandler, HTTPRedirectHandler, build_opener

ROOT = Path(os.environ["RUNNER_TEMP"]) / "sico-smoke" if "RUNNER_TEMP" in os.environ else Path(".")
W, H = 360, 640
BUTTON = (62, 290, 298, 370)
GOAL = "Open Inventory details, then answer with only the verification code shown there."


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        raise ValueError("unexpected loopback redirect")


def render_prompt(source):
    pattern = (
        r"\{% if scale_factor is iterable and scale_factor is not string %\}"
        r".*?\{% else %\}(.*?)\{% endif %\}"
    )
    prompt, n = re.subn(pattern, r"\1", source, flags=re.S)
    if n != 1:
        raise ValueError("unexpected prompt template")
    prompt = re.sub(r"\{#.*?#\}|\{% (?:macro .*?|endmacro|raw|endraw) %\}", "", prompt, flags=re.S)
    prompt = prompt.replace("{{ scale_factor }}", "1000").strip()
    if "{%" in prompt or "{{" in prompt or "<tool_call>" not in prompt:
        raise ValueError("unresolved prompt template")
    return prompt


def screen(path, code=None):
    image_tool = shutil.which("magick") or shutil.which("convert")
    if not image_tool:
        raise RuntimeError("ImageMagick unavailable")
    font = "/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"
    if not Path(font).is_file():
        raise RuntimeError("fixture font unavailable")
    cmd = [
        image_tool, "-size", f"{W}x{H}", "xc:#f6f8fc",
        "-fill", "#182840", "-draw", "rectangle 0,0 359,94",
        "-font", font, "-gravity", "North", "-fill", "white", "-pointsize", "24",
        "-annotate", "+0+34", "Inventory demo",
    ]
    if code is None:
        a, b, c, d = BUTTON
        cmd += [
            "-gravity", "NorthWest", "-fill", "#164b82",
            "-draw", f"roundrectangle {a},{b} {c},{d} 14,14",
            "-gravity", "North", "-fill", "white", "-pointsize", "20",
            "-annotate", "+0+314", "Inventory details",
        ]
    else:
        cmd += [
            "-fill", "#25364a", "-pointsize", "24", "-annotate", "+0+238", "Verification code",
            "-pointsize", "60", "-annotate", "+0+296", code,
        ]
    subprocess.run(cmd + [str(path)], check=True, timeout=15)


def action_from(content):
    if not isinstance(content, str) or len(content) > 12000:
        raise ValueError("invalid content")
    if content.count("<tool_call>") != 1 or content.count("</tool_call>") != 1:
        raise ValueError("expected one tool call")
    match = re.search(r"<tool_call>\s*(.*?)\s*</tool_call>\s*\Z", content, re.S)
    if not match:
        raise ValueError("unexpected terminal format")

    def no_duplicates(items):
        obj = {}
        for k, v in items:
            if k in obj:
                raise ValueError("duplicate action field")
            obj[k] = v
        return obj

    action = json.loads(match[1], object_pairs_hook=no_duplicates)
    if not isinstance(action, dict):
        raise ValueError("expected action object")
    return action


def hits_details(action):
    if set(action) != {"action_type", "coordinate"} or action["action_type"] != "click":
        return False
    xy = action["coordinate"]
    if not isinstance(xy, list) or len(xy) != 2 or not all(
        type(n) in (int, float) and 0 <= n <= 1000 and math.isfinite(n) for n in xy
    ):
        return False
    x, y = xy[0] * W / 1000, xy[1] * H / 1000
    a, b, c, d = BUTTON
    return a <= x <= c and b <= y <= d


def exact_answer(action, code):
    return (
        set(action) == {"action_type", "text"}
        and action["action_type"] == "answer"
        and isinstance(action["text"], str)
        and action["text"].strip() == code
    )


def infer(prompt, image, history, stage):
    data_url = "data:image/png;base64," + base64.b64encode(image.read_bytes()).decode("ascii")
    payload = {
        "messages": [
            {"role": "system", "content": prompt},
            {"role": "user", "content": [
                {"type": "text", "text": f"Task:\n{GOAL}\n\nHistory:\n{history}"},
                {"type": "image_url", "image_url": {"url": data_url}},
            ]},
        ],
        "max_tokens": 512, "temperature": 0, "seed": 19,
        "chat_template_kwargs": {"enable_thinking": True},
    }
    request = Request(
        "http://127.0.0.1:18081/v1/chat/completions",
        json.dumps(payload).encode(),
        {"Content-Type": "application/json"},
    )
    start = time.monotonic()
    try:
        with build_opener(ProxyHandler({}), NoRedirect()).open(request, timeout=105) as rsp:
            result = json.load(rsp)
        choice = result["choices"][0]
        print(f"{stage} image_request=accepted seconds={time.monotonic() - start:.2f}", flush=True)
        if choice.get("finish_reason") == "length":
            print(f"{stage} action_schema=truncated", flush=True)
            raise SystemExit(1)
        parsed = action_from(choice["message"]["content"])
    except (OSError, KeyError, ValueError, TypeError, IndexError) as exc:
        print(f"{stage} inference_or_schema_failure={type(exc).__name__}", flush=True)
        raise SystemExit(1) from None
    print(f"{stage} action_schema=decoded", flush=True)
    return parsed


def self_test():
    click = {"action_type": "click", "coordinate": [500, 515]}
    assert hits_details(action_from("<think></think><tool_call>" + json.dumps(click) + "</tool_call>"))
    assert not hits_details({"action_type": "click", "coordinate": [500, 200]})
    assert not hits_details({"action_type": "click", "coordinate": [True, 515]})
    assert not hits_details({"action_type": "click", "coordinate": [500, float("nan")]})
    assert exact_answer({"action_type": "answer", "text": "6543"}, "6543")
    assert not exact_answer({"action_type": "answer", "text": "Code 6543"}, "6543")
    for bad in (
        '<tool_call>{"action_type":"answer","action_type":"click"}</tool_call>',
        "<tool_call>[]</tool_call>",
        "<tool_call>{}</tool_call><tool_call>{}</tool_call>",
    ):
        try:
            action_from(bad)
        except ValueError:
            pass
        else:
            raise AssertionError("accepted invalid action envelope")
    print("synthetic validator checks passed")


def main():
    self_test()
    if "--self-test" in sys.argv:
        return
    prompt = render_prompt((ROOT / "system.j2").read_text(encoding="utf-8"))
    first, second = ROOT / "first.png", ROOT / "second.png"
    screen(first)
    step1 = infer(prompt, first, "", "step1")
    if not hits_details(step1):
        raise SystemExit("step1 target=miss; no transition")
    print("step1 target=hit; transitioned within synthetic fixture", flush=True)
    code = str(1000 + secrets.randbelow(9000))
    screen(second, code)
    step2 = infer(prompt, second, "1. Opened Inventory details.", "step2")
    if not exact_answer(step2, code):
        raise SystemExit("step2 exact_code=miss")
    print("step2 exact_code=match; synthetic_two_step=pass")


if __name__ == "__main__":
    main()
