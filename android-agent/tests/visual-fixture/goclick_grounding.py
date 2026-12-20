"""Bounded native CPU GoClick test on the exact Sico host fixture images."""
import hashlib
import io
import itertools
import json
import sys
import time
from pathlib import Path

from PIL import Image
from safetensors import safe_open
import torch
from transformers import AddedToken, PreTrainedTokenizerFast

from goclick_checkpoint_contract import header_from, point_from, register_source_tokens
from goclick_native_mapping_plan import plan
from goclick_native_meta import Florence2ForConditionalGeneration, check_shapes, config_from
from sico_grounding import W, H, R, CY, circle_x, fixture_cases, geometry_png

ASSETS = {
    "config.json": (2430, "c666d0fe0172d46e115e8fba6cd93cd83714575b33a73005cab8d24ce2a3aa8f"),
    "tokenizer.json": (1355863, "847bbeab6174d66a88898f729d52fa8d355fafe1bea101cf960dd404581df70e"),
    "generation_config.json": (292, "dc60ba0a427187371e43340dd402b598e49a6adc23d3ddc76b841a262ef05513"),
    "model.safetensors": (1083916964, "8c122bc1ddbf188b1fe00dc1be2c3a4a92b93ee022570f790fcd8e94aab13907"),
}


def verify(root):
    for name, (size, digest) in ASSETS.items():
        path = root / name
        if path.stat().st_size != size:
            raise ValueError(f"{name}: wrong size")
        with path.open("rb") as f:
            if hashlib.file_digest(f, "sha256").hexdigest() != digest:
                raise ValueError(f"{name}: wrong digest")


def prepare(root):
    config_bytes = (root / "config.json").read_bytes()
    source = Path(__file__).with_name("florence_converter.source").read_bytes()
    path = root / "model.safetensors"
    with path.open("rb") as f:
        header = header_from(f)
        start = f.tell()
        lo, hi = header["language_model.final_logits_bias"]["data_offsets"]
        f.seek(start + lo)
        bias = f.read(hi - lo)
    manifest = plan(source, header, bias)
    check_shapes(config_bytes, manifest)
    tokenizer = PreTrainedTokenizerFast(
        tokenizer_file=str(root / "tokenizer.json"), bos_token="<s>",
        eos_token="</s>", pad_token="<pad>", unk_token="<unk>",
    )
    register_source_tokens(tokenizer)
    tokenizer.add_tokens([AddedToken("<image>", special=True, normalized=False)], special_tokens=True)
    cfg = config_from(config_bytes, pad_image_token=True)
    if len(tokenizer) != cfg.text_config.vocab_size or tokenizer.convert_tokens_to_ids("<image>") != cfg.image_token_id:
        raise ValueError("native image token not at expected index")
    with torch.device("meta"):
        model = Florence2ForConditionalGeneration(cfg)
    state = {}
    with safe_open(path, framework="pt", device="cpu") as tensors:
        for row in manifest["mapped"]:
            key, target = row["from"], row["to"]
            tensor = tensors.get_tensor(key)
            if row["transpose"]:
                tensor = tensor.transpose(0, 1).contiguous()
            if tuple(tensor.shape) != tuple(row["shape"]):
                raise ValueError(f"{key}: wrong native shape")
            if key in {"language_model.model.shared.weight", "language_model.lm_head.weight"}:
                tensor = torch.cat((tensor, tensor.new_zeros((1, tensor.shape[1]))))
            state[target] = tensor
        for row in manifest["required_aliases"]:
            state[row["to"]] = state["model.language_model.shared.weight"]
        model.load_state_dict(state, strict=True, assign=True)
    if any(t.is_meta for t in model.state_dict().values()):
        raise ValueError("native model retained meta state")
    model = model.eval()
    gen = json.loads((root / "generation_config.json").read_text(encoding="utf-8"))
    return model, tokenizer, {k: gen[k] for k in (
        "decoder_start_token_id", "forced_bos_token_id", "forced_eos_token_id", "eos_token_id", "pad_token_id"
    ) if k in gen}


def pixels(img_bytes):
    with Image.open(io.BytesIO(img_bytes)) as opened:
        rgb = opened.convert("RGB").resize((768, 768), Image.Resampling.BICUBIC)
    buf = torch.frombuffer(bytearray(rgb.tobytes()), dtype=torch.uint8)
    x = buf.reshape(768, 768, 3).permute(2, 0, 1).float() / 255
    mean = torch.tensor([.485, .456, .406]).view(3, 1, 1)
    std = torch.tensor([.229, .224, .225]).view(3, 1, 1)
    return ((x - mean) / std).unsqueeze(0)


def inputs(tokenizer, query):
    # Native Florence2 consumes one placeholder per projected image feature.
    prompt_ids = tokenizer.encode(query, add_special_tokens=True)
    return torch.tensor([[51289] * 577 + prompt_ids], dtype=torch.long)


def classify(text, case_id, layout):
    try:
        x, y = point_from(text, W, H)
    except ValueError:
        return "invalid_or_no_coordinate"  # GoClick has no verified abstention format.
    if case_id == "absent-triangle":
        return "false_target"
    return "hit" if (x - circle_x(layout)) ** 2 + (y - CY) ** 2 <= R ** 2 else "miss"


def main():
    root = Path(sys.argv[1])
    torch.set_num_threads(3)
    torch.set_num_interop_threads(1)
    verify(root)
    model, tokenizer, gen = prepare(root)
    print("GOCLICK_GROUNDING native_weights=strict_verified device=CPU", flush=True)
    imgs = {layout: pixels(geometry_png(layout)) for layout in ("ltr", "rtl")}
    with torch.inference_mode():
        for case, lang, layout in itertools.product(fixture_cases(), ("en", "ar"), imgs):
            start = time.monotonic()
            ids = inputs(tokenizer, case["queries"][lang])
            out = model.generate(
                input_ids=ids, attention_mask=torch.ones_like(ids), pixel_values=imgs[layout],
                max_new_tokens=24, num_beams=3, do_sample=False, suppress_tokens=[51289], **gen,
            )[0]
            text = tokenizer.decode(out, skip_special_tokens=False)
            kind = classify(text, case["id"], layout)
            print(f"GOCLICK_GROUNDING case={case['id']} query={lang} layout={layout} "
                  f"result={kind} seconds={time.monotonic()-start:.2f}", flush=True)


if __name__ == "__main__":
    main()
