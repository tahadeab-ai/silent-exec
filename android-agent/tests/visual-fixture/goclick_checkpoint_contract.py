"""Test-only contracts for the original GoClick checkpoint; no model or UI execution."""
import json
import math
import re
import struct

BASE_VOCAB = 50265
SOURCE_VOCAB = 51289
COORD_BINS = 1000
BEFORE_LOCATION = ("<od>", "</od>", "<ocr>", "</ocr>")
AFTER_LOCATION = (
    "<cap>", "</cap>", "<ncap>", "</ncap>", "<dcap>", "</dcap>", "<grounding>",
    "</grounding>", "<seg>", "</seg>", "<sep>", "<region_cap>", "</region_cap>",
    "<region_to_desciption>", "</region_to_desciption>", "<proposal>", "</proposal>",
    "<poly>", "</poly>", "<and>",
)
LOCATION_START = BASE_VOCAB + len(BEFORE_LOCATION)
PAIR = re.compile(r"<loc_(0|[1-9][0-9]{0,2})>\s*,\s*<loc_(0|[1-9][0-9]{0,2})>", re.ASCII)
FILE_SIZE = 1_083_916_964
MAX_HEADER_SIZE = 131_072


def register_source_tokens(tokenizer):
    """Register the checkpoint's tokens before adding any native image token."""
    if len(tokenizer) != BASE_VOCAB:
        raise ValueError("unexpected raw tokenizer vocabulary")
    tokens = [*BEFORE_LOCATION, *(f"<loc_{i}>" for i in range(COORD_BINS)), *AFTER_LOCATION]
    if SOURCE_VOCAB != BASE_VOCAB + len(tokens):
        raise ValueError("wrong checkpoint vocabulary size")
    vocab = tokenizer.get_vocab()
    if any(token in vocab for token in tokens):
        raise ValueError("model tokens already in tokenizer")
    added = tokenizer.add_special_tokens({"extra_special_tokens": tokens},
                                         replace_extra_special_tokens=False)
    ids = tokenizer.convert_tokens_to_ids(tokens)
    if added != len(tokens) or ids != list(range(BASE_VOCAB, SOURCE_VOCAB)):
        raise ValueError("checkpoint token IDs shifted")
    return tokenizer


def point_from(text, width, height):
    """Return a bin-centred point for exactly one coordinate pair or fail."""
    if not isinstance(text, str) or len(text) > 128:
        raise ValueError("unexpected output")
    if type(width) is not int or type(height) is not int or min(width, height) < 1:
        raise ValueError("invalid image dimensions")
    text = text.strip()
    # Native generation may retain the decoder-start EOS, then forced BOS.
    if text.startswith("</s>"):
        text = text.removeprefix("</s>").lstrip()
    if text.startswith("<s>"):
        text = text.removeprefix("<s>").lstrip()
    text = text.removesuffix("</s>").rstrip()
    match = PAIR.fullmatch(text)
    if not match:
        raise ValueError("not a single coordinate pair")
    return tuple((int(token) + 0.5) * dim / COORD_BINS
                 for token, dim in zip(match.groups(), (width, height), strict=True))


def reject_duplicate_fields(items):
    obj = {}
    for key, value in items:
        if key in obj:
            raise ValueError("duplicate header field")
        obj[key] = value
    return obj


def header_from(stream):
    """Validate metadata only, including contiguous bounded float32 ranges."""
    length = stream.read(8)
    if len(length) != 8:
        raise ValueError("truncated tensor length")
    size = struct.unpack("<Q", length)[0]
    if not 0 < size <= MAX_HEADER_SIZE:
        raise ValueError("tensor header exceeds audit cap")
    raw = stream.read(size)
    if len(raw) != size:
        raise ValueError("truncated tensor header")
    header = json.loads(raw, object_pairs_hook=reject_duplicate_fields)
    header.pop("__metadata__", None)
    if len(header) != 667:
        raise ValueError("unexpected tensor count")
    spans = []
    for meta in header.values():
        shape = meta["shape"]
        lo, hi = meta["data_offsets"]
        if meta["dtype"] != "F32" or not shape or not all(type(n) is int and n > 0 for n in shape):
            raise ValueError("unexpected tensor shape or dtype")
        if type(lo) is not int or type(hi) is not int or hi - lo != 4 * math.prod(shape):
            raise ValueError("unexpected tensor length")
        spans.append((lo, hi))
    end = 0
    for lo, hi in sorted(spans):
        if lo != end:
            raise ValueError("overlapping or missing tensor data")
        end = hi
    if end != FILE_SIZE - 8 - size:
        raise ValueError("wrong full file size")
    for name, shape in {
        "image_projection": [1024, 768],
        "language_model.model.shared.weight": [SOURCE_VOCAB, 768],
        "language_model.lm_head.weight": [SOURCE_VOCAB, 768],
    }.items():
        if header[name]["shape"] != shape:
            raise ValueError(f"wrong shape: {name}")
    return header
