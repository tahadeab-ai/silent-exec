"""Audit GoClick's layout with a pinned native Florence2 class on meta tensors only."""
import argparse
import hashlib
import json
from pathlib import Path

import torch
import transformers
from transformers import BartConfig, Florence2Config, Florence2ForConditionalGeneration, Florence2VisionConfig

NATIVE_VERSION = "5.24.1"
SOURCE_CONFIG_SHA = "c666d0fe0172d46e115e8fba6cd93cd83714575b33a73005cab8d24ce2a3aa8f"
TEXT_KEYS = (
    "activation_dropout", "activation_function", "attention_dropout", "bos_token_id", "d_model",
    "decoder_attention_heads", "decoder_ffn_dim", "decoder_layerdrop", "decoder_layers",
    "decoder_start_token_id", "dropout", "encoder_attention_heads", "encoder_ffn_dim",
    "encoder_layerdrop", "encoder_layers", "eos_token_id", "forced_bos_token_id",
    "forced_eos_token_id", "init_std", "max_position_embeddings", "pad_token_id", "scale_embedding",
    "vocab_size",
)
VISION_KEYS = (
    "depths", "drop_path_rate", "num_groups", "num_heads", "patch_padding", "patch_prenorm",
    "patch_size", "patch_stride", "projection_dim", "window_size",
)


def config_from(raw, *, pad_image_token=False):
    if hashlib.sha256(raw).hexdigest() != SOURCE_CONFIG_SHA:
        raise ValueError("configuration digest mismatch")
    source = json.loads(raw)
    text = source["text_config"]
    vision = source["vision_config"]
    text_options = {k: text[k] for k in TEXT_KEYS}
    # Keep LM head separate unless equality is separately proved from verified payload bytes.
    text_options["tie_word_embeddings"] = True
    text_cfg = BartConfig(**text_options)
    vision_cfg = Florence2VisionConfig(
        **{k: vision[k] for k in VISION_KEYS},
        embed_dim=vision["dim_embed"],
        max_position_embeddings=vision["image_pos_embed"]["max_pos_embeddings"],
        max_temporal_embeddings=vision["visual_temporal_embedding"]["max_temporal_embeddings"],
    )
    if text_options["vocab_size"] != 51289:
        raise ValueError("unexpected source vocabulary")
    if pad_image_token:
        text_cfg.vocab_size += 1
    return Florence2Config(
        text_config=text_cfg, vision_config=vision_cfg, image_token_id=51289, tie_word_embeddings=False
    )


def check_shapes(raw, manifest):
    if transformers.__version__ != NATIVE_VERSION:
        raise ValueError(f"requires native Transformers {NATIVE_VERSION}")
    with torch.device("meta"):
        model = Florence2ForConditionalGeneration(config_from(raw))
    native = model.state_dict()
    if not all(x.is_meta for x in native.values()):
        raise ValueError("unexpected non-meta model weight")
    matches = manifest["mapped"] + manifest["required_aliases"]
    expected = {x["to"]: tuple(x["shape"]) for x in matches}
    actual = {k: tuple(v.shape) for k, v in native.items()}
    if len(expected) != len(matches):
        raise ValueError("duplicate target")
    missing = sorted(actual.keys() - expected.keys())
    extra = sorted(expected.keys() - actual.keys())
    different = {k: (expected[k], actual[k]) for k in expected.keys() & actual.keys() if expected[k] != actual[k]}
    if missing or extra or different:
        raise ValueError(f"strict metadata mismatch: missing={missing} extra={extra} shape={different}")
    if model.lm_head.weight is model.get_input_embeddings().weight:
        raise ValueError("independent LM head unexpectedly tied")
    print(f"Native meta layout matches {len(actual)} tensors; no real weights loaded.")


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("config", type=Path)
    p.add_argument("manifest", type=Path)
    a = p.parse_args()
    check_shapes(a.config.read_bytes(), json.loads(a.manifest.read_text(encoding="utf-8")))


if __name__ == "__main__":
    main()
