#!/bin/sh
# Writes the source bundles of licenses/components.json ("sourceBundles") into a directory and
# prints their SHA-256: tools/source-bundles.py, run in the image of tools/Dockerfile. The release
# workflow attaches them to every release; this script is also how to build them locally.
#
#   sh scripts/source-bundles.sh [output dir]    # default: out-source
set -eu

out=${1:-out-source}
image=$(sed -n 's/^FROM \(python:[^ ]*\)$/\1/p' tools/Dockerfile)
if [ -z "$image" ]; then
    echo "no python image in tools/Dockerfile" >&2
    exit 1
fi
mkdir -p "$out"
docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/src:ro" -v "$(cd "$out" && pwd):/out" -w /src "$image" \
    python3 tools/source-bundles.py -o /out
