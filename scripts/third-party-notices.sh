#!/bin/sh
# Generates THIRD-PARTY-NOTICES.md and app/src/main/assets/notices.json, the data of the app's
# licences screen, with the task thirdPartyNotices of gradle/third-party-notices.gradle.kts, run in
# Docker by docker/Dockerfile.build (target notices). The task names what it cannot account for
# and fails; its header lists the cases. The host needs a POSIX shell and Docker.
#
#   sh scripts/third-party-notices.sh           rewrite both files
#   sh scripts/third-party-notices.sh --check   exit 1 when a committed file differs from a fresh
#                                               generation
set -eu

usage() {
    echo "usage: sh scripts/third-party-notices.sh [--check]" >&2
    exit 2
}
case ${1-} in
    '') mode=generate ;;
    --check) mode=check ;;
    *) usage ;;
esac
[ $# -le 1 ] || usage

repo=$(cd "$(dirname "$0")/.." && pwd)
out=$(mktemp -d)
trap 'rm -rf "$out"' EXIT INT TERM

mkdir "$out/files"
if ! docker build --progress=plain -f "$repo/docker/Dockerfile.build" --target notices \
    --output "type=local,dest=$out/files" "$repo" > "$out/build.log" 2>&1; then
    cat "$out/build.log" >&2
    exit 1
fi

status=0
for pair in "THIRD-PARTY-NOTICES.md:THIRD-PARTY-NOTICES.md" "notices.json:app/src/main/assets/notices.json"; do
    generated=$out/files/${pair%%:*}
    committed=$repo/${pair#*:}
    if [ "$mode" = check ]; then
        if ! cmp -s "$generated" "$committed"; then
            echo "${pair#*:} is not what scripts/third-party-notices.sh generates; run it and commit the result" >&2
            diff -u "$committed" "$generated" | head -n 40 >&2 || true
            status=1
        fi
    else
        mkdir -p "$(dirname "$committed")"
        cp "$generated" "$committed"
        echo "wrote ${pair#*:}"
    fi
done
exit "$status"
