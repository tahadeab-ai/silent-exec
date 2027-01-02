import hashlib,os,stat,subprocess,sys
from pathlib import Path
def need(ok):
    if not ok: raise RuntimeError("VOICE_DRAFT_OWNER_SCRATCH_FINAL_HOLD")
need(len(sys.argv)==3)
root=Path(sys.argv[1])
checkout=Path(sys.argv[2])
runner=Path(os.environ['RUNNER_TEMP'])
need(root==runner/'voice-dialog-fixture-source' and root.is_dir() and not root.is_symlink() and root.resolve(strict=True)==root)
need(checkout==Path(os.environ['GITHUB_WORKSPACE']) and checkout.is_dir() and not checkout.is_symlink() and checkout.resolve(strict=True)==checkout)
need(root!=checkout and checkout not in root.parents and root not in checkout.parents)
def git(*args):
    return subprocess.check_output(["git",*args],cwd=checkout,timeout=15)
head=git("rev-parse","HEAD").decode("ascii").strip()
need(head==os.environ["GITHUB_SHA"])
need(git("rev-list","--parents","-n","1","HEAD").decode("ascii").strip()==head+" 9e8dfde503851a7bd516aa55f0e9b18fe6cafc65")
expected={}
execute_bits={}
for row in git("ls-tree","-rz","--full-tree","HEAD").split(b"\0"):
    if not row: continue
    meta,raw=row.split(b"\t",1)
    mode,kind,digest=meta.decode("ascii").split()
    p=raw.decode("utf-8",errors="strict")
    need(mode in ("100644","100755") and kind=="blob" and len(digest)==40)
    need(not Path(p).is_absolute() and ".." not in Path(p).parts and p not in expected)
    expected[p]=digest
    execute_bits[p]=(mode=="100755")
expected["android-agent/app/src/main/java/com/silentexec/android/voice/VoiceController.kt"]="cebaa723acd71f552fb69f7e5d9c404552aec414"
expected["android-agent/app/src/androidTest/java/com/silentexec/android/ChatMarkdownUiTest.kt"]="cbd281afca430a61f8cb3255873835a9e2dda094"
expected["android-agent/app/src/main/java/com/silentexec/android/core/AttachmentExtractor.kt"]="adb0f12af1f5544d3726acf6dbf940ca04e6c74f"
expected["android-agent/app/build.gradle.kts"]="eb6c17d37ba6ecd2c317f71febb5820a6fffc393"
for p,d in expected.items():
    q=root/p
    st=q.lstat()
    need(stat.S_ISREG(st.st_mode) and st.st_size<=32*1024*1024 and bool(st.st_mode & stat.S_IXUSR)==execute_bits[p])
    for parent in q.parents:
        if parent==root: break
        need(parent.is_dir() and not parent.is_symlink())
    b=q.read_bytes()
    need(len(b)==st.st_size and hashlib.sha1(b"blob "+str(len(b)).encode()+b"\0"+b).hexdigest()==d)
# Only fixed expected generated build roots may contain new files,
# never the source tree or an unproven symlink. Redirected caches
# are outside this scratch; unknown new entries fail closed.
generated={"android-agent/app/build","android-agent/build","android-agent/app/.cxx"}
expected_dirs={p.as_posix() for entry in expected for p in Path(entry).parents}
def walk_error(error):
    raise RuntimeError("VOICE_DRAFT_OWNER_SCRATCH_WALK_HOLD") from error
seen=set()
for parent,dirs,files in os.walk(root,followlinks=False,onerror=walk_error):
    for name in dirs[:]:
        p=Path(parent)/name
        need(p.is_dir() and not p.is_symlink())
        rel=p.relative_to(root).as_posix()
        if rel in generated:
            dirs.remove(name)
        else:
            need(rel in expected_dirs)
    for name in files:
        rel=(Path(parent)/name).relative_to(root).as_posix()
        need(rel in expected)
        seen.add(rel)
need(seen==set(expected))
print("VOICE_DRAFT_OWNER_SCRATCH_SOURCE_UNCHANGED_EXCEPT_FOUR_QUALIFICATION_OVERLAYS")
