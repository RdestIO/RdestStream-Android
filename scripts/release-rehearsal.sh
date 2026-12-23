#!/bin/sh
# Builds the release APK with the docker build command of .github/workflows/release-apk.yml,
# signed with a throwaway key: keytool generates it in a container, and it is deleted when the
# script ends. The build checks the APK's certificate against the throwaway key's SHA-256, or
# against RELEASE_CERT_SHA256 when that is set (a wrong value must fail the build). The APK and
# its certificate listing land in <output dir>/release/.
#
#   sh scripts/release-rehearsal.sh [output dir]    # default: out
set -eu

out=${1:-out}
jdk=$(sed -n 's/^FROM --platform=linux\/amd64 \(eclipse-temurin:[^ ]*\) AS sdk$/\1/p' docker/Dockerfile.build)
if [ -z "$jdk" ]; then
    echo "no eclipse-temurin sdk stage in docker/Dockerfile.build" >&2
    exit 1
fi

key=$(mktemp -d)
trap 'rm -rf "$key"' EXIT INT TERM

# Fixed throwaway values, not secrets: the key exists for the length of this script.
docker run --rm --user "$(id -u):$(id -g)" -v "$key:/key" "$jdk" \
    keytool -genkeypair -keystore /key/release.jks -storetype PKCS12 \
    -storepass rehearsal -keypass rehearsal -alias rehearsal \
    -keyalg RSA -keysize 3072 -validity 1 -dname "CN=Throwaway rehearsal key" > /dev/null
# apksigner's "certificate SHA-256 digest" is the SHA-256 of the DER certificate.
generated=$(docker run --rm --user "$(id -u):$(id -g)" -v "$key:/key:ro" "$jdk" \
    sh -c 'keytool -exportcert -keystore /key/release.jks -storepass rehearsal -alias rehearsal | sha256sum' | cut -d' ' -f1)
if [ ${#generated} -ne 64 ]; then
    echo "no certificate SHA-256 from the throwaway key" >&2
    exit 1
fi
expected=${RELEASE_CERT_SHA256:-$generated}
echo "throwaway key: certificate SHA-256 $generated; expected by the build: $expected"

# --no-cache-filter release-build,release: BuildKit keeps secret contents out of its cache key,
# so a cached stage would return an APK signed with the key of an earlier build, and a cached
# copy in release an APK other than the one this build checked.
RELEASE_KEYSTORE_PASSWORD=rehearsal RELEASE_KEY_ALIAS=rehearsal RELEASE_KEY_PASSWORD=rehearsal \
    docker build --no-cache-filter release-build,release -f docker/Dockerfile.build --target release \
    --build-arg "RELEASE_CERT_SHA256=$expected" \
    --secret "id=release_keystore,src=$key/release.jks" \
    --secret id=release_keystore_password,env=RELEASE_KEYSTORE_PASSWORD \
    --secret id=release_key_alias,env=RELEASE_KEY_ALIAS \
    --secret id=release_key_password,env=RELEASE_KEY_PASSWORD \
    --output "type=local,dest=$out" .

cat "$out/release/rdeststream.apk.certificate.txt"
