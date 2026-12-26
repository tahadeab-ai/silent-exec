#!/usr/bin/env bash
# Read-only gate. Called before signing and again before publication.
set -euo pipefail
repo="${GITHUB_REPOSITORY:?}"
tag="${GITHUB_REF_NAME:?}"
commit="${RELEASE_COMMIT:?}"
code="${EXPECTED_VERSION_CODE:?}"
[[ "$repo" == tahadeab-ai/silent-exec && "$commit" =~ ^[0-9a-f]{40}$ && "$code" =~ ^[1-9][0-9]{0,9}$ ]]
[[ "$(git rev-parse HEAD)" == "$commit" ]]

check_refs() {
  local object kind sha i
  [[ "$(gh api "repos/$repo/git/ref/heads/main" --jq '.object.sha')" == "$commit" ]] || {
    echo "Release commit is no longer the exact current main." >&2; exit 1;
  }
  object="$(gh api "repos/$repo/git/ref/tags/$tag" --jq '.object')"
  for i in $(seq 1 5); do
    kind="$(jq -er '.type' <<< "$object")"
    sha="$(jq -er '.sha' <<< "$object")"
    [[ "$sha" =~ ^[0-9a-f]{40}$ ]]
    if [[ "$kind" == commit ]]; then
      [[ "$sha" == "$commit" ]] || { echo "Release tag moved." >&2; exit 1; }
      return
    fi
    [[ "$kind" == tag ]]
    object="$(gh api "repos/$repo/git/tags/$sha" --jq '.object')"
  done
  echo "Could not resolve exact release tag." >&2
  exit 1
}
check_refs
if [[ "${1:-}" == refs-only ]]; then exit 0; fi
[[ "$#" == 0 ]]
if [[ "${RELEASE_CHANNEL:?}" == stable ]]; then
  for publisher in .github/workflows/release-pc.yml .github/workflows/release.yml; do
    python3 android-agent/tools/android_release_policy.py latest-reservation "$publisher"
  done
fi

for workflow in ci.yml android-ci.yml android-emulator-smoke.yml; do
  eligible='[.workflow_runs[] | select(.head_sha == $commit and .head_branch == "main" and (.event == "push" or .event == "workflow_dispatch"))]'
  if [[ "$workflow" == android-emulator-smoke.yml ]]; then
    eligible+=' | map(select(.display_title == "Android core emulator suite"))'
  fi
  latest='{}'
  # GitHub caps head/branch-filtered searches at 1000 results.
  # Walk newest-first pages until the latest eligible run is found;
  # do not skip a failed or incomplete eligible run.
  for page in $(seq 1 10); do
    runs="$(gh api --method GET "repos/$repo/actions/workflows/$workflow/runs" \
      -f head_sha="$commit" -f branch=main -F per_page=100 -F page="$page")"
    count="$(jq -er '.workflow_runs | if type == "array" then length else error("invalid run page") end' <<< "$runs")"
    latest="$(jq -c --arg commit "$commit" "$eligible | first // {}" <<< "$runs")"
    [[ "$latest" == '{}' ]] || break
    if (( count < 100 )); then break; fi
  done
  if [[ "$latest" == '{}' ]]; then
    echo "No eligible $workflow evidence found within the bounded search for $commit." >&2
    exit 1
  fi
  if [[ "$(jq -r '.conclusion // ""' <<< "$latest")" != success ]]; then
    echo "The latest required $workflow check on main must pass for $commit." >&2
    exit 1
  fi
  if [[ "$workflow" == android-emulator-smoke.yml ]]; then
    run_id="$(jq -er '.id' <<< "$latest")"
    jobs="$(gh api --method GET "repos/$repo/actions/runs/$run_id/jobs" -F per_page=100)"
    jq -e '[.jobs[] | select(.conclusion == "success") | .steps[] | select(.name == "Core emulator suite verified" and .conclusion == "success" and .status == "completed")] | length == 1' <<< "$jobs" >/dev/null ||
      { echo "Required core emulator completion step missing for $commit." >&2; exit 1; }
  fi
done

# Inspect actual historical APK bytes, not the Gradle version at their tags.
# The first gate records a canonical census after inspecting every listed APK.
# Later gates fail closed on any changed census rather than trusting stale data.
work="$(mktemp -d "$RUNNER_TEMP/silentexec-prior-versions.XXXXXX")"
trap 'rm -rf -- "$work"' EXIT
echo '[]' > "$work/releases.json"
complete=false
for page in $(seq 1 10); do
  gh api --method GET "repos/$repo/releases" -F per_page=100 -F page="$page" > "$work/page.json"
  count="$(jq -er 'if type=="array" then length else error("invalid release page") end' "$work/page.json")"
  jq -e 'type=="array" and all(.[]; (.draft | type=="boolean") and (.assets | type=="array") and (.tag_name | type=="string") and all(.assets[]; (.name | type=="string")))' "$work/page.json" >/dev/null
  jq -e --arg tag "$tag" --arg draft "${DRAFT_RELEASE_ID:-}" \
    'all(.[]; if .tag_name==$tag then ($draft != "" and (.id|tostring)==$draft and .draft==true) else true end)' "$work/page.json" >/dev/null ||
    { echo "Existing release/draft for this tag; owner review required." >&2; exit 1; }
  jq -s 'add' "$work/releases.json" "$work/page.json" > "$work/union.json"
  mv "$work/union.json" "$work/releases.json"
  if (( count < 100 )); then complete=true; break; fi
done
[[ "$complete" == true ]] || { echo "Release census exceeded its bounded pagination." >&2; exit 1; }
python3 android-agent/tools/android_release_policy.py historical-assets "$work/releases.json" > "$work/census.json"
receipt="$RUNNER_TEMP/silentexec-historical-apk-census.json"
if [[ -v DRAFT_RELEASE_ID ]]; then
  cmp -s "$work/census.json" "$receipt" ||
    { echo "Historical APK census changed after verification; owner review required." >&2; exit 1; }
else
  # Public downloads only; no GitHub credential is passed to curl.
  sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK not configured}}"
  apkanalyzer="$(find "$sdk/cmdline-tools" -type f -name apkanalyzer | sort -V | tail -n 1)"
  test -x "$apkanalyzer"
  while IFS= read -r row; do
    asset_id="$(jq -er '.id' <<< "$row")"
    url="$(jq -er '.url' <<< "$row")"
    size="$(jq -er '.size' <<< "$row")"
    digest="$(jq -r '.digest // ""' <<< "$row")"
    apk="$work/prior.apk"
    curl --fail --silent --show-error --location --proto '=https' --proto-redir '=https' \
      --max-redirs 5 --max-time 180 --max-filesize "$size" --output "$apk" "$url"
    [[ "$(stat -c %s "$apk")" == "$size" ]]
    [[ -z "$digest" || "$(sha256sum "$apk" | cut -d' ' -f1)" == "${digest#sha256:}" ]]
    package="$("$apkanalyzer" manifest application-id "$apk")"
    prior_code="$("$apkanalyzer" manifest version-code "$apk")"
    python3 android-agent/tools/android_release_policy.py historical-code "$package" "$prior_code" "$asset_id" "$digest"
    rm -f -- "$apk"
  done < <(jq -c '.[]' "$work/census.json")
  cp "$work/census.json" "$receipt"
fi
check_refs
echo "Exact main/tag, CI and distributed APK version gates passed for $commit"
