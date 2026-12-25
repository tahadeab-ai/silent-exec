#!/usr/bin/env bash
# Read-only gate. Called before signing and again immediately before publication.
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

# Do not reuse a published APK versionCode, including any Android asset under an old
# shared desktop tag. Fail closed on unknown/unavailable published source versions.
version_file="$(mktemp "$RUNNER_TEMP/silentexec-prior-version.XXXXXX")"
trap 'rm -f -- "$version_file"' EXIT
complete=false
for page in $(seq 1 10); do
  releases="$(gh api --method GET "repos/$repo/releases" -F per_page=100 -F page="$page")"
  count="$(jq -er 'if type=="array" then length else error("invalid release page") end' <<< "$releases")"
  jq -e 'type=="array" and all(.[]; (.draft | type=="boolean") and (.assets | type=="array") and (.tag_name | type=="string") and all(.assets[]; (.name | type=="string")))' <<< "$releases" >/dev/null
  # A release/draft already using this tag blocks creation. After staging,
  # the only allowed matching entry is our exact unpublished draft ID.
  jq -e --arg tag "$tag" --arg draft "${DRAFT_RELEASE_ID:-}" \
    'all(.[]; if .tag_name==$tag then ($draft != "" and (.id|tostring)==$draft and .draft==true) else true end)' <<< "$releases" >/dev/null ||
    { echo "Existing release/draft for this tag; owner review required." >&2; exit 1; }
  released_tags="$(jq -r '.[] | select(.draft == false and any(.assets[]; (.name | ascii_downcase | endswith(".apk")))) | .tag_name' <<< "$releases")"
  if [[ -n "$released_tags" ]]; then
    while IFS= read -r prior_tag; do
      [[ "$prior_tag" =~ ^v[0-9]+\.[0-9]+\.[0-9]+(-android(-rc[1-9][0-9]*)?)?$ ]] ||
        { echo "Unrecognized APK-bearing release tag; review required." >&2; exit 1; }
      gh api --method GET "repos/$repo/contents/android-agent/app/build.gradle.kts" -f ref="$prior_tag" \
        --jq '.content' | base64 --decode > "$version_file"
      prior_code="$(python3 android-agent/tools/android_release_policy.py published-code "$version_file")"
      [[ "$prior_code" =~ ^[1-9][0-9]{0,9}$ ]] && (( code > prior_code )) ||
        { echo "VersionCode must exceed every already published Android APK source version." >&2; exit 1; }
    done <<< "$released_tags"
  fi
  if (( count < 100 )); then complete=true; break; fi
done
[[ "$complete" == true ]] || { echo "Release census exceeded its bounded pagination." >&2; exit 1; }
check_refs
echo "Exact main/tag, CI and published version gates passed for $commit"
