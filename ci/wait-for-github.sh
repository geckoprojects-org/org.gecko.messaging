#!/bin/bash
# Jenkins gate before publishing: waits for GitHub Actions (.github/workflows/build.yml) on
# $GIT_COMMIT and fails if a run fails or does not finish within GATE_TIMEOUT seconds.
# For a branch the run of the push to this very branch counts: the same commit may have been pushed
# to a feature branch before, and that run has no TCK. For a pull request (PR-<n>), or without
# BRANCH_NAME, every check "verify" of the commit has to succeed. The repository is public, so no token is needed. Without one GitHub allows
# only 60 requests an hour for all builds behind the same address. That is why the script asks
# rarely, and waits until GitHub accepts requests again when the limit is reached.
repo="https://api.github.com/repos/geckoprojects-org/org.gecko.messaging"
case "${BRANCH_NAME:-PR-}" in
    PR-*) api="$repo/commits/${GIT_COMMIT}/check-runs?check_name=verify" ;;
    *) api="$repo/actions/workflows/build.yml/runs?event=push&branch=${BRANCH_NAME}&head_sha=${GIT_COMMIT}" ;;
esac
end=$(($(date +%s) + ${GATE_TIMEOUT:-4200}))
headers=$(mktemp) && trap 'rm -f "$headers"' EXIT
header() { tr -d '\r' < "$headers" | sed -n "s/^$1: *//Ip" | tail -1; }
# the values of all runs, one per line
field() { printf '%s' "$json" | grep -o "\"$1\": *\"[a-z_]*\"" | sed 's/.*"\([a-z_]*\)"$/\1/'; }

while :; do
    wait=${GATE_SLEEP:-120}
    : > "$headers"
    if json=$(curl -fsS -m 30 -D "$headers" -H 'Accept: application/vnd.github+json' "$api"); then
        status=$(field status) conclusion=$(field conclusion)
        echo "GitHub CI for ${GIT_COMMIT}:" status=${status:-none} conclusion=${conclusion:-none}
        if printf '%s\n' "$conclusion" | grep -qv -e '^success$' -e '^$'; then
            echo "GitHub CI did not succeed, not publishing" >&2; exit 1
        fi
        # nothing there yet is no success
        if [ -n "$status" ] && ! printf '%s\n' "$status" | grep -qv '^completed$'; then
            [ -n "$conclusion" ] && exit 0
        fi
    elif [ "$(header x-ratelimit-remaining)" = 0 ]; then
        reset=$(header x-ratelimit-reset)
        wait=$((${reset:-0} - $(date +%s) + 5))
        [ "$wait" -ge 5 ] || wait=${GATE_SLEEP:-120}
        echo "The request limit of GitHub for this address is used up, next try in $wait s"
    else
        echo "GitHub did not answer the request, next try in $wait s"
    fi
    if [ $(($(date +%s) + wait)) -gt "$end" ]; then
        echo "No result of the GitHub CI in time, not publishing" >&2; exit 1
    fi
    sleep "$wait"
done
