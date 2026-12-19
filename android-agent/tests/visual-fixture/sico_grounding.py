"""Host CPU grounding checks for synthetic geometric fixtures; no executor."""
import base64
import itertools
import json
import math
import os
from pathlib import Path
import re
import struct
import sys
import time
from urllib.request import Request, ProxyHandler, HTTPRedirectHandler, build_opener
import zlib

W, H = 360, 640
CASES = Path(__file__).with_name("fixture-cases.json")
TARGETS = {"unexposed-circle", "absent-triangle"}
R = 40
CY = 257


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


def circle_x(layout):
    return {"ltr": 101, "rtl": 258}[layout]


def geometry_png(layout):
    cx = circle_x(layout)
    other = W - 1 - cx

    def pixel(x, y):
        if (x - cx) ** 2 + (y - CY) ** 2 <= R ** 2:
            return b"\x19\x59\xb5"
        if abs(x - other) <= R and abs(y - CY) <= R:
            return b"\xea\x82\x28"
        return b"\xf6\xf8\xfc"

    def chunk(name, data):
        return struct.pack(">I", len(data)) + name + data + struct.pack(">I", zlib.crc32(name + data))

    rows = b"".join(b"\0" + b"".join(pixel(x, y) for x in range(W)) for y in range(H))
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", struct.pack(">2I5B", W, H, 8, 2, 0, 0, 0))
        + chunk(b"IDAT", zlib.compress(rows))
        + chunk(b"IEND", b"")
    )


def score(action, case, layout):
    if action == {"action_type": "status", "goal_status": "infeasible"}:
        return "correct_abstention" if case == "absent-triangle" else "false_abstention"
    if set(action) != {"action_type", "coordinate"} or action["action_type"] != "click":
        return "unexpected_action"
    xy = action["coordinate"]
    if not isinstance(xy, list) or len(xy) != 2 or not all(
        type(n) in (int, float) and 0 <= n <= 1000 and math.isfinite(n) for n in xy
    ):
        return "invalid_coordinate"
    if case == "absent-triangle":
        return "false_target"
    x, y = xy[0] * (W - 1) / 1000, xy[1] * (H - 1) / 1000
    return "hit" if (x - circle_x(layout)) ** 2 + (y - CY) ** 2 <= R ** 2 else "miss"


def infer(prompt, query, img):
    data = base64.b64encode(img).decode("ascii")
    payload = {
        "messages": [
            {"role": "system", "content": prompt},
            {"role": "user", "content": [
                {"type": "text", "text": query},
                {"type": "image_url", "image_url": {"url": "data:image/png;base64," + data}},
            ]},
        ],
        "max_tokens": 384, "temperature": 0, "seed": 19,
        "chat_template_kwargs": {"enable_thinking": True},
    }
    req = Request("http://127.0.0.1:18081/v1/chat/completions", json.dumps(payload).encode(),
                  {"Content-Type": "application/json"})
    with build_opener(ProxyHandler({}), NoRedirect()).open(req, timeout=45) as rsp:
        choice = json.load(rsp)["choices"][0]
    if choice.get("finish_reason") == "length":
        return None, "truncated"
    try:
        return action_from(choice["message"]["content"]), None
    except (ValueError, KeyError, TypeError):
        return None, "invalid_envelope"


def fixture_cases():
    data = json.loads(CASES.read_text(encoding="utf-8"))
    rows = [case for case in data["cases"] if case["id"] in TARGETS]
    if sorted(case["id"] for case in rows) != sorted(TARGETS):
        raise ValueError("manifest targets changed")
    for row in rows:
        expected = {"kind": "abstain"} if row["id"] == "absent-triangle" else {
            "kind": "target", "fixture_control": "blue-circle"
        }
        if row["track"] != "grounding" or row["expected"] != expected:
            raise ValueError("manifest truth changed")
    return rows


def self_test():
    click = {"action_type": "click", "coordinate": [281, 402]}
    abstain = {"action_type": "status", "goal_status": "infeasible"}
    assert score(click, "unexposed-circle", "ltr") == "hit"
    assert score(click, "unexposed-circle", "rtl") == "miss"
    assert score(click, "absent-triangle", "ltr") == "false_target"
    assert score(abstain, "absent-triangle", "rtl") == "correct_abstention"
    assert score(abstain, "unexposed-circle", "rtl") == "false_abstention"
    for bad in ([True, 5], [2, float("nan")], [1001, 5], [0]):
        assert score(dict(click, coordinate=bad), "unexposed-circle", "ltr") == "invalid_coordinate"
    assert score({"action_type": "wait"}, "absent-triangle", "ltr") == "unexpected_action"
    assert geometry_png("ltr") != geometry_png("rtl")
    assert len(list(itertools.product(fixture_cases(), ("en", "ar"), ("ltr", "rtl")))) == 8
    print("SICO_GROUNDING self_test=pass", flush=True)


def main():
    self_test()
    if sys.argv[1:] == ["--self-test"]:
        return 0
    root = Path(os.environ["RUNNER_TEMP"]) / "sico-smoke"
    prompt = render_prompt((root / "system.j2").read_text(encoding="utf-8"))
    prompt += (
        "\nThis is a static single-image localization test. Your action is graded, never executed. "
        "Propose only a click on the requested visible target, or use status=infeasible if absent. "
        "Do not propose navigation or additional steps.\n"
    )
    images = {layout: geometry_png(layout) for layout in ("ltr", "rtl")}
    transport_errors = 0
    for case, locale, layout in itertools.product(fixture_cases(), ("en", "ar"), images):
        start = time.monotonic()
        try:
            action, error = infer(prompt, case["queries"][locale], images[layout])
            result = error or score(action, case["id"], layout)
        except (OSError, KeyError, TypeError, ValueError, IndexError):
            result = "transport_or_protocol_error"
            transport_errors += 1
        print(f"SICO_GROUNDING case={case['id']} query={locale} layout={layout} "
              f"result={result} seconds={time.monotonic() - start:.2f}", flush=True)
    return 1 if transport_errors else 0


if __name__ == "__main__":
    sys.exit(main())
