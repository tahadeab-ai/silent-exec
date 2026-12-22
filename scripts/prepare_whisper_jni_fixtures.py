"""Prepare two fixed public FLEURS audio fixtures and references for emulator test."""
import argparse
import json
from pathlib import Path
from whisper_bilingual_cpu_smoke import fetch_fixtures,sha

p=argparse.ArgumentParser()
p.add_argument("output",type=Path)
a=p.parse_args()
lock=json.loads(Path(__file__).with_name("whisper_bilingual_sample_lock.json").read_text())
fixtures=fetch_fixtures(lock,a.output)
selected=[]
for r in fixtures:
    if (r["language"],r["id"]) not in {("ar_eg","1993"),("en_us","1904")}:
        continue
    f=Path(r["path"])
    selected.append({"language":r["language"],"id":r["id"],"file":f.name,
                     "reference":r["reference"],"pcm_sha256":sha(f.read_bytes())})
assert len(selected)==2
(a.output/"cases.json").write_text(json.dumps(selected,ensure_ascii=False))
