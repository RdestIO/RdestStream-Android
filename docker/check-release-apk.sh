#!/bin/sh
# Checks a release APK with the build tools of the sdk stage in docker/Dockerfile.build: the
# signature verifies, there is one signer and its certificate SHA-256 is <expected> (hex, colons
# and case ignored), the package is pl.rdest.screenstream, the manifest is not debuggable, and
# assets/notices.json is in it and names every lib/<abi>/*.so.
# Prints apksigner's signer certificates, which the release workflow publishes, and the APK's
# SHA-256, which equals the published rdeststream.apk.sha256 when the exported file is this APK.
#
#   sh docker/check-release-apk.sh <apk> <expected certificate SHA-256>
set -eu

if [ $# -ne 2 ]; then
    echo "usage: sh docker/check-release-apk.sh <apk> <expected certificate SHA-256>" >&2
    exit 2
fi
apk=$1
expected=$(printf '%s' "$2" | tr -d ':' | tr 'A-F' 'a-f')
tools=$ANDROID_HOME/build-tools/$BUILD_TOOLS

certs=$("$tools/apksigner" verify --verbose --print-certs "$apk")
printf '%s\n' "$certs"

if ! printf '%s\n' "$certs" | grep -qx 'Number of signers: 1'; then
    echo "the APK does not have exactly one signer" >&2
    exit 1
fi
# One line per signature scheme, all for the same certificate.
actual=$(printf '%s\n' "$certs" | sed -n 's/^.*Signer.*: certificate SHA-256 digest: \([0-9a-f]*\)$/\1/p' | sort -u)
if [ "$actual" != "$expected" ]; then
    echo "the signing certificate's SHA-256 is '$actual', expected '$expected'" >&2
    exit 1
fi

badging=$("$tools/aapt2" dump badging "$apk")
package=$(printf '%s\n' "$badging" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
if [ "$package" != pl.rdest.screenstream ]; then
    echo "package is '$package', expected pl.rdest.screenstream" >&2
    exit 1
fi
if printf '%s\n' "$badging" | grep -q '^application-debuggable'; then
    echo "the manifest is debuggable" >&2
    exit 1
fi

# The licences screen's data is in the APK and names every native library in it.
entries=$(jar tf "$apk")
if ! printf '%s\n' "$entries" | grep -qx 'assets/notices.json'; then
    echo "assets/notices.json is not in the APK" >&2
    exit 1
fi
notices=$(mktemp -d)
(cd "$notices" && jar xf "$apk" assets/notices.json)
for lib in $(printf '%s\n' "$entries" | sed -n 's|^lib/[^/]*/\([^/]*\.so\)$|\1|p' | sort -u); do
    if ! grep -qF "\"$lib\"" "$notices/assets/notices.json"; then
        echo "lib/*/$lib is in the APK, but not in assets/notices.json (scripts/third-party-notices.sh)" >&2
        exit 1
    fi
done
rm -rf "$notices"

echo "APK SHA-256: $(sha256sum "$apk" | cut -d' ' -f1)"
echo "Package: $package, not debuggable, certificate SHA-256 $actual"
