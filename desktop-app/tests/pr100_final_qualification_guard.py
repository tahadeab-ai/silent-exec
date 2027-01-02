"""Exact first-push, source and fail-closed stage hygiene for remaining native and browser CI.
No status filenames, secrets, or raw paths emitted; no cleanup or relaxations.
"""
import json
import os
from pathlib import Path
import stat
import subprocess
import sys

BASE = "ca0c4c7d9bc0dca96156a5efd329e22cf64dd868"
BRANCH = "refs/heads/qualify/desktop-pr100-final-ca0c4c7d-v1"
REPO = "tahadeab-ai/silent-exec"
WORKFLOW = ".github/workflows/desktop-pr100-final-qualification.yml"
GUARD = "desktop-app/tests/pr100_final_qualification_guard.py"
STAGES = ("INITIAL", "PRE_NPM", "POST_NPM_CI", "POST_UI_BUILD", "PRE_NATIVE_BUILD",
          "POST_NATIVE_BUILD", "PRE_REMAINING", "POST_REMAINING", "PRE_BROWSER_DEPS",
          "POST_BROWSER_DEPS", "PRE_BROWSER", "POST_BROWSER", "FINAL")
PRIOR = {".github/workflows/desktop-ci.yml":"ff1b93088382e3a8ec48fd1407e7b2e1ee1ff66b",".github/workflows/desktop-visual-ci.yml":"b066ab57563a193722e07936c2d5a8c8e7c0fc8f",".gitignore":"0ec10d365e9851859624dbf3cdea3b996fd769e0","core-rust/crates/silent-exec-pc/src/config.rs":"dab6255688170270b70f8f763036ddcd308ea46d","desktop-app/src-tauri/Cargo.lock":"34443b606a4ad74602d36213b2f3173665f394f3","desktop-app/src-tauri/src/chat_owned_transport.rs":"a84117c4d3bee91aa7150d6419a54dc6cb46c07d","desktop-app/src-tauri/src/chat_request_ticket.rs":"d77c29f66352625a37a88c08063a9d81f888014d","desktop-app/src-tauri/src/chat_stream_parser.rs":"1cec3c8caec88dbad420589f47edf6dd9af405d0","desktop-app/src-tauri/src/history_writer.rs":"298a47300d314f6e88721bb022e5fdf34d97ff44","desktop-app/src-tauri/src/local_chat_attachment.rs":"b0df24a4d59c52c48734c49aadc4f978ae99fc7d","desktop-app/src-tauri/src/local_chat_live.rs":"735887ffed573f74ee7e50e2853752e4ded27a79","desktop-app/src-tauri/src/local_chat.rs":"5bda66b601b2a0fc9f5a3f6415d274f7b082fe06","desktop-app/src-tauri/src/main.rs":"9442074d1eb6f62b7b38d5188d277880488b7638","desktop-app/src-tauri/tests/chat_stream_ticket.rs":"f44474755d147c5cd971f81905530cda1dae68d1","desktop-app/src-tauri/tests/fixtures/chat_owned_transport.rs":"b73de68c2640c07335da28f65c21482b8dfac5fb","desktop-app/ui/src/App.tsx":"5e1cf4e3bf4d9ebab59df89761f66b0a269dcd06","desktop-app/ui/src/components/prompt-kit/PromptInput.tsx":"16b616e67badc1f205db6ff711be9562fdb2ddb2","desktop-app/ui/src/components/prompt-kit/ToolCallCard.tsx":"4f22c8c518939a2f72d751ac2dd207450e81a204","desktop-app/ui/src/components/Sidebar.tsx":"02b698079028e8d22193ae01a7de6680479e8ed0","desktop-app/ui/src/index.css":"1576e41135a777fbd5d9395e8dc2e13e686ba8b2","desktop-app/ui/src/types/tauri.ts":"39e7c2d22930d422db8320d7dd6bc373ff8c4c1c","desktop-app/ui/src/views/AgentView.tsx":"89189413972fbfa5978151b62a40374d8a7d5cd5","desktop-app/ui/src/views/ChatView.tsx":"a525d9a2f3fe81fec4adcae2ed8b290df27a263d","desktop-app/ui/src/views/McpToolsView.tsx":"4f27c464fa5b6168a55e963415f79b226267ae72","desktop-app/ui/src/views/ModelsView.tsx":"1cf168e96820307fbcdcb0dbf43962e9d517cf7f","desktop-app/ui/src/views/SettingsView.tsx":"a62060bc6538a3ed5f079bcc99b620ca6d2b19df","desktop-app/ui/tailwind.config.js":"29acafaa375f74e4cefea3451804b96dbe900cfb","desktop-app/ui/tests/ui_fixture.py":"e2339df6816a526edd13b4b4abcf8097a1f42af7","desktop-app/ui/tests/visual-requirements.txt":"fb43cfd36122eb4377fcd568f15eb83b3ca06c5c","core-rust/Cargo.lock":"61c56b66d5645cfe89b640b736c85d04967a54db","core-rust/Cargo.toml":"20a995bacbde7425bf9e1147a7be204d2e694138","core-rust/crates/silent-exec-pc/Cargo.toml":"2fcf78b144f1049b87cde6c45c850d8d13124612","desktop-app/src-tauri/Cargo.toml":"a31ac96f324c03eb769fd3f8162a8e6a975859bb","desktop-app/src-tauri/build.rs":"261851f6b60e0ae6f244b5469289870facc8c997","desktop-app/src-tauri/tauri.conf.json":"59473b506418a7a7d62fd710178a99d9e8bbc9db","desktop-app/ui/package-lock.json":"c7c63e347bde1938254570a1752163cd0460c8e2","desktop-app/ui/package.json":"0800ffc4ca7409a7110474703bffc93200aee668","desktop-app/ui/tsconfig.json":"9387615bf9ecc3665d6ff2abfaa91fde52948612","desktop-app/ui/vite.config.ts":"daa4e372eb284b24be5720bc695ec63fc945beeb",".github/workflows/desktop-pr100-review-qualification.yml":"70e6e59e5362e91fc1cc8594cd41e917dffa0f44",".github/workflows/desktop-pr100-writer-only-qualification.yml":"855849cf54cfe172f46922fed627a4e0e8dd8c2d","desktop-app/tests/pr100_writer_qualification_guard.py":"7cfeb45579e04e660ace6db866459f66029099f3"}
POST = {".github/workflows/desktop-ci.yml":"ff1b93088382e3a8ec48fd1407e7b2e1ee1ff66b",".github/workflows/desktop-visual-ci.yml":"b066ab57563a193722e07936c2d5a8c8e7c0fc8f",".gitignore":"0ec10d365e9851859624dbf3cdea3b996fd769e0","core-rust/crates/silent-exec-pc/src/config.rs":"dab6255688170270b70f8f763036ddcd308ea46d","desktop-app/src-tauri/Cargo.lock":"34443b606a4ad74602d36213b2f3173665f394f3","desktop-app/src-tauri/src/chat_owned_transport.rs":"a84117c4d3bee91aa7150d6419a54dc6cb46c07d","desktop-app/src-tauri/src/chat_request_ticket.rs":"d77c29f66352625a37a88c08063a9d81f888014d","desktop-app/src-tauri/src/chat_stream_parser.rs":"1cec3c8caec88dbad420589f47edf6dd9af405d0","desktop-app/src-tauri/src/history_writer.rs":"298a47300d314f6e88721bb022e5fdf34d97ff44","desktop-app/src-tauri/src/local_chat_attachment.rs":"b0df24a4d59c52c48734c49aadc4f978ae99fc7d","desktop-app/src-tauri/src/local_chat_live.rs":"735887ffed573f74ee7e50e2853752e4ded27a79","desktop-app/src-tauri/src/local_chat.rs":"5bda66b601b2a0fc9f5a3f6415d274f7b082fe06","desktop-app/src-tauri/src/main.rs":"9442074d1eb6f62b7b38d5188d277880488b7638","desktop-app/src-tauri/tests/chat_stream_ticket.rs":"f44474755d147c5cd971f81905530cda1dae68d1","desktop-app/src-tauri/tests/fixtures/chat_owned_transport.rs":"b73de68c2640c07335da28f65c21482b8dfac5fb","desktop-app/ui/src/App.tsx":"5e1cf4e3bf4d9ebab59df89761f66b0a269dcd06","desktop-app/ui/src/components/prompt-kit/PromptInput.tsx":"16b616e67badc1f205db6ff711be9562fdb2ddb2","desktop-app/ui/src/components/prompt-kit/ToolCallCard.tsx":"4f22c8c518939a2f72d751ac2dd207450e81a204","desktop-app/ui/src/components/Sidebar.tsx":"02b698079028e8d22193ae01a7de6680479e8ed0","desktop-app/ui/src/index.css":"1576e41135a777fbd5d9395e8dc2e13e686ba8b2","desktop-app/ui/src/types/tauri.ts":"39e7c2d22930d422db8320d7dd6bc373ff8c4c1c","desktop-app/ui/src/views/AgentView.tsx":"89189413972fbfa5978151b62a40374d8a7d5cd5","desktop-app/ui/src/views/ChatView.tsx":"a525d9a2f3fe81fec4adcae2ed8b290df27a263d","desktop-app/ui/src/views/McpToolsView.tsx":"4f27c464fa5b6168a55e963415f79b226267ae72","desktop-app/ui/src/views/ModelsView.tsx":"1cf168e96820307fbcdcb0dbf43962e9d517cf7f","desktop-app/ui/src/views/SettingsView.tsx":"a62060bc6538a3ed5f079bcc99b620ca6d2b19df","desktop-app/ui/tailwind.config.js":"29acafaa375f74e4cefea3451804b96dbe900cfb","desktop-app/ui/tests/ui_fixture.py":"e2339df6816a526edd13b4b4abcf8097a1f42af7","desktop-app/ui/tests/visual-requirements.txt":"fb43cfd36122eb4377fcd568f15eb83b3ca06c5c","core-rust/Cargo.lock":"61c56b66d5645cfe89b640b736c85d04967a54db","core-rust/Cargo.toml":"20a995bacbde7425bf9e1147a7be204d2e694138","core-rust/crates/silent-exec-pc/Cargo.toml":"2fcf78b144f1049b87cde6c45c850d8d13124612","desktop-app/src-tauri/Cargo.toml":"a31ac96f324c03eb769fd3f8162a8e6a975859bb","desktop-app/src-tauri/build.rs":"261851f6b60e0ae6f244b5469289870facc8c997","desktop-app/src-tauri/tauri.conf.json":"59473b506418a7a7d62fd710178a99d9e8bbc9db","desktop-app/ui/package-lock.json":"c7c63e347bde1938254570a1752163cd0460c8e2","desktop-app/ui/package.json":"0800ffc4ca7409a7110474703bffc93200aee668","desktop-app/ui/tsconfig.json":"9387615bf9ecc3665d6ff2abfaa91fde52948612","desktop-app/ui/vite.config.ts":"daa4e372eb284b24be5720bc695ec63fc945beeb",".github/workflows/desktop-pr100-review-qualification.yml":"70e6e59e5362e91fc1cc8594cd41e917dffa0f44",".github/workflows/desktop-pr100-writer-only-qualification.yml":"855849cf54cfe172f46922fed627a4e0e8dd8c2d","desktop-app/tests/pr100_writer_qualification_guard.py":"7cfeb45579e04e660ace6db866459f66029099f3"}

class Hold(Exception):
    pass

def need(ok, reason):
    if not ok:
        raise Hold(reason)

def git(*args):
    # Each command must succeed. Its output is kept private and bounded for
    # classification; no raw diagnostics or file names are returned to logs.
    result = subprocess.run(["git", *args], stdin=subprocess.DEVNULL,
                            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            timeout=30, check=False)
    need(result.returncode == 0, "GIT_EXIT_HOLD")
    need(len(result.stdout) <= 1024 * 1024, "GIT_OUTPUT_CAP_HOLD")
    return result.stdout

def regular(path):
    path = Path(path).absolute()
    def plain(p, expected):
        meta = p.lstat()
        return expected(meta.st_mode) and (os.name != "nt" or not meta.st_file_attributes & 0x400)
    return (plain(path, stat.S_ISREG) and all(plain(p, stat.S_ISDIR) for p in path.parents)
            and path.resolve(strict=True) == path)

def source():
    head = os.environ["GITHUB_SHA"]
    event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
    need(event.get("before") == "0"*40 and event.get("created") is True and event.get("deleted") is False
         and event.get("after") == head and event.get("ref") == BRANCH, "FIRST_PUSH_HOLD")
    need(os.environ.get("GITHUB_EVENT_NAME") == "push" and os.environ["GITHUB_REF"] == BRANCH
         and os.environ["GITHUB_REPOSITORY"] == REPO and os.environ["GITHUB_WORKFLOW_REF"] == REPO+"/"+WORKFLOW+"@"+BRANCH
         and os.environ["GITHUB_WORKFLOW_SHA"] == head and os.environ.get("GITHUB_RUN_ATTEMPT") == "1", "WORKFLOW_ID_HOLD")
    need(event.get("sender",{}).get("login") == "tahadeab-ai" and type(event.get("sender",{}).get("id")) is int
         and event["sender"]["id"] == 298242713, "OWNER_HOLD")
    need(git("rev-parse","HEAD").decode().strip() == head and
         git("rev-list","--parents","-n","1","HEAD").decode().split() == [head, BASE], "PARENT_HOLD")
    expected = {GUARD:"A", WORKFLOW:"A"}
    raw = git("diff-tree","--no-commit-id","--name-status","--no-renames","-r","-z",BASE,"HEAD").split(b"\0")
    need(raw[-1:] == [b""] and len(raw) == 2*len(expected)+1,"DELTA_SIZE_HOLD")
    need({raw[i+1].decode("utf-8"):raw[i].decode("ascii") for i in range(0,len(raw)-1,2)} == expected,"DELTA_ID_HOLD")
    for path, digest in PRIOR.items():
        need(git("ls-tree","-z",BASE,"--",path) == ("100644 blob "+digest+"\t"+path+"\0").encode("utf-8"),"BASE_PIN_HOLD")
    for path, digest in POST.items():
        need(git("ls-tree","-z","HEAD","--",path) == ("100644 blob "+digest+"\t"+path+"\0").encode("utf-8"),"HEAD_PIN_HOLD")
    for path in (GUARD, WORKFLOW):
        need(not git("ls-tree","-z",BASE,"--",path),"ADDED_PATH_HOLD")
        digest = git("rev-parse","HEAD:"+path).decode("ascii").strip()
        need(len(digest)==40 and git("ls-tree","-z","HEAD","--",path) == ("100644 blob "+digest+"\t"+path+"\0").encode("utf-8"),"NEW_PIN_HOLD")
    need(not git("ls-tree","-z","HEAD","--","desktop-app/ui/tsconfig.tsbuildinfo"),"REMOVED_PATH_HOLD")

def status(stage):
    raw = git("status","--porcelain=v1","-z","--untracked-files=all","--no-renames")
    if not raw:
        return
    rows=raw.split(b"\0")
    need(rows[-1:]==[b""] and 0<len(rows)-1<=32768,"DIRTY_FORMAT_HOLD")
    counts={"TSC_INCREMENTAL":0,"UI_DIST":0,"UI_NODE_MODULES":0,"TAURI_GEN_SCHEMAS":0,"CARGO_TARGET":0,"UNKNOWN":0}
    statuses={"UNTRACKED":0,"TRACKED_OR_INDEX":0,"UNKNOWN_STATUS":0}
    for row in rows[:-1]:
        need(len(row)>=4 and row[2:3]==b" ","DIRTY_FORMAT_HOLD")
        xy,p=row[:2],row[3:]
        if xy==b"??": statuses["UNTRACKED"]+=1
        elif all(c in b" MADRCUT" for c in xy) and xy!=b"  ": statuses["TRACKED_OR_INDEX"]+=1
        else: statuses["UNKNOWN_STATUS"]+=1
        if p==b"desktop-app/ui/tsconfig.tsbuildinfo": label="TSC_INCREMENTAL"
        elif p.startswith(b"desktop-app/ui/dist/"): label="UI_DIST"
        elif p.startswith(b"desktop-app/ui/node_modules/"): label="UI_NODE_MODULES"
        elif p.startswith(b"desktop-app/src-tauri/gen/schemas/"): label="TAURI_GEN_SCHEMAS"
        elif any(p.startswith(prefix) for prefix in (b"desktop-app/src-tauri/target/",b"core-rust/target/")): label="CARGO_TARGET"
        else: label="UNKNOWN"
        counts[label]+=1
    print("DESKTOP_PR100_FINAL_DIRTY stage="+stage+" rows="+str(len(rows)-1)
          +" "+" ".join(key+"="+str(value) for key,value in counts.items())
          +" "+" ".join(key+"="+str(value) for key,value in statuses.items()),flush=True)
    raise Hold("DIRTY_TREE_HOLD")

def working():
    for path,digest in POST.items():
        need(regular(path) and git("hash-object","--no-filters",path).decode("ascii").strip()==digest,"WORKING_PIN_HOLD")
    for path in (GUARD,WORKFLOW):
        need(regular(path) and git("hash-object","--no-filters",path)==git("rev-parse","HEAD:"+path),"WORKING_NEW_PIN_HOLD")

def main():
    need(len(sys.argv)==2 and sys.argv[1] in STAGES,"STAGE_HOLD")
    stage=sys.argv[1]
    source()
    status(stage)
    working()
    print("DESKTOP_PR100_FINAL_STAGE_SOURCE_CLEAN_PASS stage="+stage,flush=True)

if __name__=="__main__":
    try:
        main()
    except Hold as exc:
        print("DESKTOP_PR100_FINAL_HOLD "+str(exc),flush=True)
        sys.exit(1)
    except Exception:
        print("DESKTOP_PR100_FINAL_FIXED_UNCLASSIFIED_HOLD",flush=True)
        sys.exit(1)
