#!/usr/bin/env bash
# Downloads the `firmware-build` artifact that the `firmware` GitHub workflow
# produced for the commit under test. Runs on a default-queue agent so the
# bench never talks to GitHub.
#
# WALLET_HIL_FIRMWARE_RUN_ID narrows the search to one firmware run; otherwise
# every `firmware` run for BUILDKITE_COMMIT is considered, newest first. Either
# way the run has to be the `firmware` workflow, be for this commit and have
# succeeded: the artifact is uploaded before FWA and the remaining jobs run, so
# a failed run still has one.
#
# On a pull request, firmware.yml's hardware tests pass the merge commit GitHub
# built as BUILDKITE_COMMIT and their own run as WALLET_HIL_FIRMWARE_RUN_ID.
# GitHub records that run under the pull request's head, the merge commit's
# second parent. The run is still going, so for that merge commit it counts
# once its Build firmware job has succeeded.
set -euo pipefail

. bin/activate-hermit

repository="squareup/wallet"
firmware_workflow=".github/workflows/firmware.yml"
[[ "${BUILDKITE_COMMIT}" =~ ^[0-9a-f]{40}$ ]] || { echo "Invalid BUILDKITE_COMMIT" >&2; exit 1; }

# gh reads GH_TOKEN/GITHUB_TOKEN, not git credential helpers. Fall back to the
# host's credential helper, invoked by absolute path so activate-hermit's PATH
# changes don't affect it.
token_helper="/usr/local/bin/github-token-helper.py"
if [[ -z "${GH_TOKEN:-${GITHUB_TOKEN:-}}" ]]; then
  [[ -x "${token_helper}" ]] || {
    echo "GH_TOKEN is unset and ${token_helper} is not installed on this agent." >&2
    exit 1
  }
  GH_TOKEN="$(/usr/local/bin/uv --quiet run --python /usr/bin/python3 "${token_helper}" \
    | sed -n 's/^password=//p')" || true
  export GH_TOKEN
fi
[[ -n "${GH_TOKEN:-${GITHUB_TOKEN:-}}" ]] || {
  echo "No GitHub token: GH_TOKEN/GITHUB_TOKEN are unset and ${token_helper} printed no password= line (its errors, if any, are above)." >&2
  exit 1
}

# The commit the run is for, and whether an unfinished run counts. See above.
head="${BUILDKITE_COMMIT}"
building=false
if [[ -n "${WALLET_HIL_FIRMWARE_RUN_ID:-}" ]]; then
  [[ "${WALLET_HIL_FIRMWARE_RUN_ID}" =~ ^[1-9][0-9]*$ ]] || { echo "Invalid WALLET_HIL_FIRMWARE_RUN_ID" >&2; exit 1; }
  runs="$(gh api "repos/${repository}/actions/runs/${WALLET_HIL_FIRMWARE_RUN_ID}" | jq '[.]')"
  if [[ "$(jq -r '.[0].event' <<<"${runs}")" == pull_request ]]; then
    run_head="$(jq -r '.[0].head_sha' <<<"${runs}")"
    if [[ "${run_head}" != "${BUILDKITE_COMMIT}" ]]; then
      merge="$(gh api "repos/${repository}/commits/${BUILDKITE_COMMIT}" | jq --arg head "${run_head}" '(.parents | length) == 2 and .parents[1].sha == $head')"
      [[ "${merge}" != true ]] || head="${run_head}"
    fi
    if [[ "${head}" != "${BUILDKITE_COMMIT}" && "$(jq -r '.[0].status' <<<"${runs}")" != completed ]]; then
      building="$(gh api "repos/${repository}/actions/runs/${WALLET_HIL_FIRMWARE_RUN_ID}/jobs?filter=latest&per_page=100" \
        | jq 'any(.jobs[]; .name == "Build firmware" and .conclusion == "success")')"
    fi
  fi
else
  # Filtered by commit on the server, so age does not matter while the artifact is retained.
  runs="$(gh api "repos/${repository}/actions/workflows/firmware.yml/runs?head_sha=${BUILDKITE_COMMIT}&per_page=100" | jq '.workflow_runs')"
fi

jq -r --arg commit "${head}" --arg path "${firmware_workflow}" --argjson building "${building}" '
  .[] | select(.head_sha != $commit or .path != $path or (.conclusion != "success" and ($building | not)))
  | "Skipping run \(.id): \(.path) \(.conclusion // .status) for \(.head_sha)"
' <<<"${runs}" >&2

run_ids="$(jq -r --arg commit "${head}" --arg path "${firmware_workflow}" --argjson building "${building}" '
  [.[] | select(.head_sha == $commit and .path == $path and (.conclusion == "success" or $building))]
  | sort_by(.created_at) | reverse | .[].id
' <<<"${runs}")"

artifact_id=""
for run_id in ${run_ids}; do
  artifact_id="$(gh api "repos/${repository}/actions/runs/${run_id}/artifacts?per_page=100" | jq -r '
    [.artifacts[] | select(.name == "firmware-build" and .expired == false)]
    | sort_by(.created_at) | last | .id // empty
  ')"
  [[ -n "${artifact_id}" ]] && break
  echo "Skipping run ${run_id}: no unexpired firmware-build artifact" >&2
done

[[ -n "${artifact_id}" ]] || {
  echo "No firmware-build artifact from a successful firmware run for ${BUILDKITE_COMMIT}; run the firmware workflow first." >&2
  exit 1
}

# Publish only a completed download.
gh api "repos/${repository}/actions/artifacts/${artifact_id}/zip" > firmware-build.zip.part
mv firmware-build.zip.part firmware-build.zip

# The fwup and mfg_test suites update the device from an older release to the
# firmware under test, so publish that release's signed dev and mfgtest
# application ELFs too. fw-1.2.4 is a W3 customer release.
if [[ "${WALLET_HIL_TEST_SUITE:-}" == fwup || "${WALLET_HIL_TEST_SUITE:-}" == mfg_test ]]; then
  release="1.2.4"
  gh release download "fw-${release}" --repo "${repository}" --pattern "firmware-build-${release}.zip"
  unzip -qj "firmware-build-${release}.zip" \
    "*/application/${WALLET_HIL_PRODUCT:-w3}a-*-${WALLET_HIL_HARDWARE_REVISION:-pdvt}-app-a-dev.signed.elf" \
    "*/application/${WALLET_HIL_PRODUCT:-w3}a-*-${WALLET_HIL_HARDWARE_REVISION:-pdvt}-app-a-mfgtest-dev.signed.elf" -d fwup-release
  rm "firmware-build-${release}.zip"
fi
