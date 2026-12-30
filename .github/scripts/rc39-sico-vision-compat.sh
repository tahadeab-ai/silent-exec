#!/usr/bin/env bash
# Isolated CPU-only, exact upstream Sico compatibility diagnostic.
# No Android emulator, no ADB, no app build, no weights artifact, no paid runner.
set -euo pipefail
umask 077
[[ "${GITHUB_ACTIONS:-}" == true && "${GITHUB_REPOSITORY:-}" == tahadeab-ai/silent-exec ]]
[[ "${GITHUB_REF:-}" == refs/heads/test/android-rc39-sico-vision-compat-20261230 ]]
: "${RUNNER_TEMP:?}"
: "${GITHUB_WORKSPACE:?}"
src="$GITHUB_WORKSPACE/.sico-upstream"
pin=1579b02545274244eb159d204218d8dfab37baf0
test "$(git -C "$src" rev-parse HEAD)" = "$pin"
test -z "$(git -C "$src" status --porcelain)"
work="$(mktemp -d "$RUNNER_TEMP/sico-vision-compat.XXXXXXXX")"
cleanup() {
  local status=$?
  # Only dispose of exact private temporary directory reserved by this run.
  rm -rf -- "$work"
  printf 'SICO_CLEANUP transient_removed=%s\n' "$(if [[ ! -e "$work" ]]; then echo true; else echo false; fi)"
  exit "$status"
}
trap cleanup EXIT
python3 - "$work" <<'PY'
import pathlib, shutil, subprocess, sys
cpus=int(subprocess.check_output(["nproc"],text=True).strip())
if cpus < 4: sys.exit("SICO_PREFLIGHT host_affinity_denied")
root=pathlib.Path("/sys/fs/cgroup").resolve()
if not (root/"cgroup.controllers").is_file(): sys.exit("SICO_PREFLIGHT cgroup_v2_unavailable")
paths=[x.split(":",2)[2] for x in pathlib.Path("/proc/self/cgroup").read_text().splitlines() if x.startswith("0::")]
if len(paths)!=1: sys.exit("SICO_PREFLIGHT cgroup_path_unavailable")
p=(root/paths[0].lstrip("/")).resolve()
if not p.is_dir() or (p!=root and root not in p.parents): sys.exit("SICO_PREFLIGHT cgroup_scope_denied")
quotas=[]
while True:
    f=p/"cpu.max"
    if f.is_file():
        quota,period=f.read_text().split()
        period=int(period)
        if period<=0 or (quota!="max" and int(quota)<4*period): sys.exit("SICO_PREFLIGHT cgroup_cpu_denied")
        if quota!="max": quotas.append(int(quota)/period)
    if p==root: break
    p=p.parent
memory=int(next(l.split()[1] for l in pathlib.Path("/proc/meminfo").read_text().splitlines() if l.startswith("MemAvailable:")))
disk=shutil.disk_usage(sys.argv[1]).free
if memory<6*1024*1024 or disk<5*1024**3: sys.exit("SICO_PREFLIGHT memory_disk_denied")
print(f"SICO_PREFLIGHT host_nproc={cpus} min_quota={min(quotas) if quotas else 'unlimited'} mem_available_kib={memory} disk_available_bytes={disk}")
PY
test "$(uname -m)" = x86_64
python3.12 -c 'import sys; assert sys.version_info[:2]==(3,12)'
# Pin exact published CPython3.12 x86_64 wheels with SHA-256, no extras or sdist.
# Upstream PyPI publisher hashes: Pillow13.0.0 / Jinja2 3.1.6 / MarkupSafe3.0.2.
python3.12 -m venv "$work/venv"
cat > "$work/requirements.txt" <<'EOF'
Pillow==13.0.0 --hash=sha256:42d63be3af4f9b951b199b0a9d23365d37ab14687e6d77b74940432c8515c4ca
Jinja2==3.1.6 --hash=sha256:85ece4451f492d0c13c5dd7c13a64681a86afae63a5f347908daf103ce6d2f67
MarkupSafe==3.0.2 --hash=sha256:e17c96c14e19278594aa4841ec148115f9c7615a47382ecb6b82bd8fea3ab0c8
EOF
if ! timeout 90 "$work/venv/bin/python" -m pip --isolated --disable-pip-version-check install \
    --no-deps --no-cache-dir --only-binary=:all: --require-hashes --retries 0 --timeout 15 \
    --index-url https://pypi.org/simple -r "$work/requirements.txt" >"$work/deps.log" 2>&1; then
  echo 'SICO_FAIL category=pinned_wheels_unavailable'; exit 1
fi
"$work/venv/bin/python" - <<'PY'
import importlib.metadata, sys
assert sys.version_info[:2]==(3,12)
for name,version in {"Pillow":"13.0.0","Jinja2":"3.1.6","MarkupSafe":"3.0.2"}.items():
    assert importlib.metadata.version(name)==version
print("SICO_PREFLIGHT pinned_python_wheels_verified=true")
PY
# Exact two MIT harness templates only. Do not execute its device harness.
mkdir "$work/prompts"
sico_src=15d5e4612028b252925aea1bc9c58ea6e98c7950
template_base="https://raw.githubusercontent.com/microsoft/Sico/$sico_src/evolution/model-evolver/sico-gui/prompts"
for spec in 'system.j2:4d9c775f56726be4a937ec62c2ae93a1398304ec' 'user.j2:dc734bc74885d108fdf7be50ead773d1a7d173be'; do
  name="${spec%%:*}"; oid="${spec#*:}"
  if ! timeout 20 curl --fail --silent --location --max-redirs 3 --proto '=https' --proto-redir '=https' \
        --max-filesize 16384 --max-time 15 --output "$work/prompts/$name" "$template_base/$name"; then
    echo 'SICO_FAIL category=pinned_template_unavailable'; exit 1
  fi
  test "$(git hash-object "$work/prompts/$name")" = "$oid"
done
printf 'SICO_PREFLIGHT model_source=%s upstream=%s templates_verified=true\n' "$sico_src" "$pin"
build="$work/build"
# No external UI/NPM/HF assets; no platform GPU, no app, no example/test build.
if ! timeout 120 cmake -S "$src" -B "$build" \
  -DCMAKE_BUILD_TYPE=Release -DLLAMA_BUILD_COMMON=ON -DLLAMA_BUILD_TOOLS=ON -DLLAMA_BUILD_SERVER=ON \
  -DLLAMA_BUILD_APP=OFF -DLLAMA_BUILD_UI=OFF -DLLAMA_USE_PREBUILT_UI=OFF \
  -DLLAMA_BUILD_TESTS=OFF -DLLAMA_BUILD_EXAMPLES=OFF \
  -DGGML_CUDA=OFF -DGGML_VULKAN=OFF -DGGML_OPENCL=OFF -DGGML_METAL=OFF \
  -DGGML_RPC=OFF -DGGML_BACKEND_DL=OFF -DMTMD_VIDEO=OFF \
  -DLLAMA_CONNECT=OFF -DLLAMA_SUBPROCESS=OFF -DLLAMA_OPENSSL=OFF -DLLAMA_LLGUIDANCE=OFF >"$work/configure.log" 2>&1; then
  echo 'SICO_FAIL category=standalone_configure'; exit 1
fi
for flag in LLAMA_BUILD_COMMON LLAMA_BUILD_TOOLS LLAMA_BUILD_SERVER; do
  grep -Fxq "$flag:BOOL=ON" "$build/CMakeCache.txt"
done
for flag in LLAMA_BUILD_APP LLAMA_BUILD_UI LLAMA_USE_PREBUILT_UI LLAMA_BUILD_TESTS LLAMA_BUILD_EXAMPLES GGML_CUDA GGML_VULKAN GGML_OPENCL GGML_METAL GGML_RPC GGML_BACKEND_DL MTMD_VIDEO LLAMA_CONNECT LLAMA_SUBPROCESS LLAMA_OPENSSL LLAMA_LLGUIDANCE; do
  grep -Fxq "$flag:BOOL=OFF" "$build/CMakeCache.txt"
done
if ! timeout 900 cmake --build "$build" --target llama-server -j4 >"$work/build.log" 2>&1; then
  echo 'SICO_FAIL category=standalone_cpu_build'; exit 1
fi
server="$build/bin/llama-server"
test -x "$server"
test "$(git -C "$src" rev-parse HEAD)" = "$pin"
test -z "$(git -C "$src" status --porcelain)"
echo 'SICO_PREFLIGHT standalone_cpu_build_verified=true'
# Exact, authorized-for-this-diagnostic quant pair only. No original
# checkpoint, alternative quant, auto-model URL, artifact upload or caching.
quant_repo=bartowski/Sico-GUI-0.8B-GGUF
quant_rev=67245b61b8f9eaef23383d9c0bfa7a696e35fa54
stage_file() {
  local name="$1" bytes="$2" sha="$3"
  test ! -e "$work/$name"
  if ! timeout 185 curl --fail --silent --location --max-redirs 5 --proto '=https' --proto-redir '=https' \
       --max-filesize "$bytes" --max-time 180 --output "$work/$name" \
       "https://huggingface.co/$quant_repo/resolve/$quant_rev/$name"; then
    echo 'SICO_FAIL category=pinned_weight_download_or_bound'; exit 1
  fi
  test "$(stat -c %s "$work/$name")" = "$bytes"
  printf '%s  %s\n' "$sha" "$work/$name" | sha256sum -c - >/dev/null
  printf 'SICO_STAGE role=%s bytes=%s hash_verified=true\n' "$(if [[ "$name" == mmproj-* ]]; then echo projector; else echo text; fi)" "$bytes"
}
stage_file Sico-GUI-0.8B-Q4_K_M.gguf 505121184 eb7dd6f74da5ffb056e825131e7eaf7f3a7d225dabfab216a1b540696521dde6
stage_file mmproj-Sico-GUI-0.8B-f16.gguf 204987200 13f38537f585b78861604fd0159da6e339e4f819257b070c24861b7ca2eab02e
timeout --kill-after=8 310 "$work/venv/bin/python" "$GITHUB_WORKSPACE/.github/scripts/rc39-sico-vision-compat.py" "$work" "$server"
