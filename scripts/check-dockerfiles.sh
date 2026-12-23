#!/bin/sh
# The sdk stage, from its "# linux/amd64:" comment to "COPY . .", is the same text in
# docker/Dockerfile.build, .lint and .test: tests and lint run on the toolchain that builds the
# release, and BuildKit builds the stage once for all three.
#
#   sh scripts/check-dockerfiles.sh
set -eu

block() {
    sed -n '/^# linux\/amd64:/,/^COPY \. \.$/p' "$1"
}

reference=$(block docker/Dockerfile.build)
if [ -z "$reference" ]; then
    echo "no sdk stage in docker/Dockerfile.build" >&2
    exit 1
fi
status=0
for f in docker/Dockerfile.lint docker/Dockerfile.test; do
    if [ "$(block "$f")" != "$reference" ]; then
        echo "$f: the sdk stage differs from docker/Dockerfile.build" >&2
        status=1
    fi
done
[ "$status" -eq 0 ] && echo "sdk stage identical in docker/Dockerfile.build, .lint and .test"
exit "$status"
