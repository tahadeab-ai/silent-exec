"""One exact pre-existing FLEURS EN fixture for test-only JNI context compatibility.
Google FLEURS, CC BY 4.0, https://huggingface.co/datasets/google/fleurs.
Same source revision, original member hash and PCM16 conversion as the prior JNI smoke.
No audio or transcript committed; no transcript fetched or logged by this fixture.
"""
import argparse
import hashlib
import math
from pathlib import Path
import struct
import tarfile
import urllib.request
import wave

def require(ok, message):
    if not ok:
        raise RuntimeError(message)


def sha(raw):
    return hashlib.sha256(raw).hexdigest()


class BoundedRead:
    def __init__(self, response, limit):
        self.response, self.limit, self.n = response, limit, 0

    def read(self, count=-1):
        require(0 <= count <= self.limit - self.n, "Compressed archive read cap")
        chunk = self.response.read(count)
        self.n += len(chunk)
        return chunk


def wav_pcm16(data, dest, expected_duration):
    require(data[:4] == b"RIFF" and data[8:12] == b"WAVE", "Not RIFF/WAVE")
    chunks, pos = {}, 12
    while pos + 8 <= len(data):
        name = data[pos:pos+4]
        size, = struct.unpack_from("<I", data, pos+4)
        start = pos+8
        require(start+size <= len(data), "Truncated WAV")
        if name in (b"fmt ", b"data"):
            require(name not in chunks, "Duplicate required WAV chunk")
            chunks[name] = data[start:start+size]
        pos = start+size+(size%2)
    fmt, samples = chunks[b"fmt "], chunks[b"data"]
    form, channels, rate, byte_rate, align, bits = struct.unpack_from("<HHIIHH", fmt)
    require(channels == 1 and rate == 16000 and align == bits//8 and byte_rate == rate*align,
            "Unexpected audio format")
    require(len(samples)%align == 0 and abs(len(samples)/byte_rate - expected_duration) < 0.001,
            "Audio length differs")
    if form == 3 and bits == 32:
        pcm = bytearray()
        for (v,) in struct.iter_unpack("<f", samples):
            require(math.isfinite(v), "Nonfinite public audio")
            pcm.extend(struct.pack("<h", round(max(-1.0, min(1.0, v))*32767)))
    elif form == 1 and bits == 16:
        pcm = samples
    else:
        raise RuntimeError("Unsupported WAV codec")
    with wave.open(str(dest), "wb") as f:
        f.setnchannels(1)
        f.setsampwidth(2)
        f.setframerate(16000)
        f.writeframes(pcm)



def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    folder = parser.parse_args().output
    folder.mkdir(parents=True, exist_ok=False)
    url = ("https://huggingface.co/datasets/google/fleurs/resolve/"
           "70bb2e84b976b7e960aa89f1c648e09c59f894dd/data/en_us/audio/test.tar.gz")
    member_name = "test/1003119935936341070.wav"
    original_sha = "33aca50159ec2e3cbcc894eb26faa916d6badb1b49fb75994973561540a7f012"
    with urllib.request.urlopen(url, timeout=30) as response:
        bounded = BoundedRead(response, 12 * 1024 * 1024)
        with tarfile.open(fileobj=bounded, mode="r|gz") as archive:
            for member in archive:
                if member.name != member_name:
                    continue
                require(member.isfile() and 0 < member.size <= 1500000, "Unexpected member")
                raw = archive.extractfile(member).read()
                require(sha(raw) == original_sha, "Original audio SHA mismatch")
                path = folder / "en_us-1904.wav"
                wav_pcm16(raw, path, 10.56)
                require(path.stat().st_size == 337964, "Canonical PCM size mismatch")
                pcm_sha = sha(path.read_bytes())
                (folder / "en_us-1904.pcm.sha256").write_text(pcm_sha + "\n", encoding="ascii")
                print("WHISPER_LIFECYCLE_INPUT source_sha256=" + original_sha + " pcm_sha256=" + pcm_sha)
                return
    raise RuntimeError("Missing pinned member")

if __name__ == "__main__":
    main()
