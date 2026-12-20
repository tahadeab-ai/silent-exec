"""Derive a manifest from trusted Florence2 source syntax and pinned tensor metadata.

Never import or evaluate the downloaded converter or the model repository.
"""
import argparse
import ast
import hashlib
import json
from pathlib import Path

from goclick_checkpoint_contract import header_from

SOURCE_SHA256 = "56f57582b5441e8660a5bd7bfafcd15e3ba04a50b001167417a2fca9c94afacc"
ZERO_BIAS_SHA256 = "354510d64c293eafcaa44a662e6a49ed80848d622e6ed7fdf6ea293a579adb81"
BIAS = "language_model.final_logits_bias"
SHARED = "language_model.model.shared.weight"
HEAD = "language_model.lm_head.weight"
EMBED_ALIASES = (
    "model.language_model.encoder.embed_tokens.weight",
    "model.language_model.decoder.embed_tokens.weight",
)


def string_from_node(node, indices):
    if isinstance(node, ast.Constant) and isinstance(node.value, str):
        return node.value
    if isinstance(node, ast.JoinedStr):
        return "".join(string_from_node(part, indices) for part in node.values)
    if (isinstance(node, ast.FormattedValue) and isinstance(node.value, ast.Name)
            and node.conversion == -1 and node.format_spec is None
            and node.value.id in indices):
        return str(indices[node.value.id])
    raise ValueError("unexpected rename syntax")


def table_from(definition, indices):
    rows = []
    for entry in definition.body:
        if not (isinstance(entry, ast.Expr) and isinstance(entry.value, ast.Call)):
            continue
        call = entry.value
        if not (isinstance(call.func, ast.Attribute) and call.func.attr == "append"
                and len(call.args) == 1 and isinstance(call.args[0], ast.Tuple)
                and len(call.args[0].elts) == 2 and not call.keywords):
            raise ValueError("unexpected source mapping entry")
        rows.append(tuple(string_from_node(part, indices) for part in call.args[0].elts))
    if not rows:
        raise ValueError("mapping table missing")
    return rows


def plan(source_bytes, header, bias_bytes):
    if header[BIAS]["shape"] != [1, 51289] or len(bias_bytes) != 51289 * 4:
        raise ValueError("unexpected logits bias shape")
    if hashlib.sha256(bias_bytes).hexdigest() != ZERO_BIAS_SHA256 or any(bias_bytes):
        raise ValueError("source logits bias is not the pinned all-zero tensor")
    if hashlib.sha256(source_bytes).hexdigest() != SOURCE_SHA256:
        raise ValueError("unexpected upstream converter blob")
    source = ast.parse(source_bytes)
    defs = {x.name: x for x in source.body if isinstance(x, ast.FunctionDef)}
    pairs = table_from(defs["multi_modal_projector"], {})
    for stage, depth in enumerate((1, 1, 9, 1)):
        pairs.extend(table_from(defs["vision_conv_embeddings"], {"idx": stage}))
        for block in range(depth):
            for name in ("vision_spatial_block", "vision_channel_block"):
                pairs.extend(table_from(defs[name], {"stage_idx": stage, "block_idx": block}))
    pairs.extend((key, "model." + key.replace(".model.", ".", 1)) for key in header
                 if key.startswith("language_model.model."))
    pairs.append((HEAD, "lm_head.weight"))
    keys, destinations = map(set, zip(*pairs))
    missing = keys - header.keys()
    extra = header.keys() - keys - {BIAS}
    if missing or extra or len(pairs) != len(keys) or len(pairs) != len(destinations):
        raise ValueError(f"incomplete map: unmapped={sorted(extra)} missing={sorted(missing)}")
    if any(k in destinations for k in EMBED_ALIASES):
        raise ValueError("unexpected destination alias collision")

    def row(key, target):
        shape = header[key]["shape"]
        transpose = key == "image_projection"
        return {"from": key, "to": target, "shape": shape[::-1] if transpose else shape,
                "transpose": transpose}

    return {
        "mapped": [row(key, target) for key, target in sorted(pairs)],
        "required_aliases": [row(SHARED, alias) for alias in EMBED_ALIASES],
        "verified_zero_bias_to_omit": {"from": BIAS, "sha256": ZERO_BIAS_SHA256},
        "shared_and_lm_head_equality": "unverified",
        "native_model_strict_load": "unverified",
    }


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("converter", type=Path)
    ap.add_argument("header", type=Path)
    ap.add_argument("bias", type=Path)
    ap.add_argument("output", type=Path)
    a = ap.parse_args()
    with a.header.open("rb") as f:
        manifest = plan(a.converter.read_bytes(), header_from(f), a.bias.read_bytes())
    with a.output.open("x", encoding="utf-8") as output:
        json.dump(manifest, output, indent=2)
        output.write("\n")
    print(f"Mapped {len(manifest['mapped'])} source tensors and verified one zero bias without loading weights.")


if __name__ == "__main__":
    main()
