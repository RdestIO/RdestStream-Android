#!/bin/sh
# The newest entry of CHANGELOG.md is the version app/build.gradle.kts builds: a change of the app
# bumps versionCode and versionName and adds that entry (AGENTS.md, "Definition of done").
#
#   sh scripts/check-changelog.sh
set -eu

name=$(sed -n 's/^ *versionName = "\([^"]*\)"$/\1/p' app/build.gradle.kts)
code=$(sed -n 's/^ *versionCode = \([0-9][0-9]*\)$/\1/p' app/build.gradle.kts)
if [ -z "$name" ] || [ -z "$code" ]; then
    echo "versionName or versionCode not found in app/build.gradle.kts" >&2
    exit 1
fi
newest=$(sed -n 's/^## \([^ ]*\) (\([0-9][0-9]*\)).*/\1 (\2)/p' CHANGELOG.md | head -n 1)
if [ "$newest" != "$name ($code)" ]; then
    echo "the newest CHANGELOG.md entry is '$newest', app/build.gradle.kts builds '$name ($code)'" >&2
    exit 1
fi
echo "CHANGELOG.md and app/build.gradle.kts: $name ($code)"
