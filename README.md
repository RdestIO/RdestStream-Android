# RdestStream for Android

RdestStream streams the screen of an Android device, or the picture of a USB video grabber, to a
self-hosted [RdestStream Server](https://github.com/RdestIO/RdestStream-Server). The app pairs with
the server by a one-time PIN or QR code, gets its publishing credentials from it and publishes over
RTSP or WebRTC (WHIP) to the server's MediaMTX. The server's web panel manages streams, viewers,
recordings and app updates.

It is a fork of [dkrivoruchko/ScreenStream](https://github.com/dkrivoruchko/ScreenStream) (MIT
licensed). The MJPEG module of the original was removed; the RTSP module remains, and the WebRTC
module publishes over WHIP.

## Features

- **Publishing**: H.264, H.265 or AV1 video, optional AAC, Opus or G.711 audio, over RTSPS to the
  server's `rtsps_url`, the media over TCP inside the TLS connection (never over plain UDP), or over
  WebRTC (WHIP). With "Debug options" off the app always uses the RTSP module and picks the picture
  settings itself. A server whose `rtsps_url` is empty gives the RTSP module no address; the app
  publishes to it over WebRTC, with "Debug options" on.
- **Video sources**: the screen (MediaProjection) or a UVC USB grabber, which needs no
  screen-capture consent.
- **Pairing**: the server address and a one-time PIN, typed in or scanned as the panel's QR code.
  Pairing returns a device token and the publish address; nothing else is typed on the device.
  No server address is built in.
- **Floating button**: an optional bubble over other apps that starts and stops the stream from any
  screen, and comes back after a reboot or an update.
- **Automatic reconnect**: a network outage keeps the capture session and rebuilds only the
  transport, so it never asks for screen-capture consent again.
- **Recording**: local MP4 recording, with or without a stream, and upload of recordings to the
  server.
- **Preview and Views**: after signing in with an account of the server, its streams play in the
  app over WHEP, one at a time or in saved grid views.
- **In-app update**: the app asks the paired server for a newer APK at most once a day, and shows
  the release notes of every version between the installed and the offered one.

Android 7.0 or newer (minSdk 24). The interface is in English, and in Polish where the device or the
app language setting is Polish.

## Build, test and lint

Everything runs in Docker with BuildKit; the host needs no JDK, Gradle or Android SDK. The build
stages are `linux/amd64` and run under emulation on arm64 hosts. Gradle runs on the JDK 21 of the
build image and compiles with the JDK 17 of a second pinned image; it downloads no JDK.

```sh
docker build --no-cache-filter run -f docker/Dockerfile.test .           # unit tests, every module
docker build --no-cache-filter run -f docker/Dockerfile.lint .           # Android Lint, every module
docker build -f docker/Dockerfile.build --output type=local,dest=out .   # debug APK
sh scripts/release-rehearsal.sh                                          # release APK, throwaway key
sh scripts/third-party-notices.sh                                        # THIRD-PARTY-NOTICES.md, licences screen
```

- `--no-cache-filter run` runs the tests or lint again; without it BuildKit replays the result of an
  earlier run of the same tree, a failure included.
- The debug APK, `out/debug/app-debug.apk`, has the package `pl.rdest.screenstream.dev`, is signed
  with a debug key generated in the build cache and installs next to a release build.
- A failed test or lint run prints Gradle's output; `--no-cache-filter report --target report
  --output type=local,dest=out-test` (or `out-lint`) exports the reports of the last run without
  running it again; without that filter an earlier export of the same tree comes back.
- Lint fails on any error that the module's `lint-baseline.xml` does not list. The baselines hold
  the findings the code had when this repository started.
- The release rehearsal generates a throwaway key, builds as the release workflow does and writes
  `out/release/rdeststream.apk` and the output of `apksigner verify --print-certs`; it fails unless
  the APK carries the throwaway key's certificate, is `pl.rdest.screenstream`, is not debuggable
  and has the licences screen's data, naming every native library in the APK.
- `scripts/third-party-notices.sh` regenerates `THIRD-PARTY-NOTICES.md` and
  `app/src/main/assets/notices.json` from the dependencies of the release APK and `licenses/`
  ([licenses/README.md](licenses/README.md)); with `--check` it fails when either is stale. Run it
  after a dependency change and commit the result.

CI (`.github/workflows/ci.yml`) runs the same commands, `scripts/third-party-notices.sh --check`
included, plus actionlint, zizmor, hadolint, shellcheck, the Gradle wrapper checksum, the check
that the three Dockerfiles share one sdk stage, the changelog check and the DCO sign-off check.
A weekly workflow scans the libraries of the release APK with Trivy; `.trivyignore.yaml` lists
reviewed findings until their `expired_at`.

## Pairing with your server

1. Run RdestStream Server as its
   [self-hosting guide](https://github.com/RdestIO/RdestStream-Server/blob/main/docs/self-hosting.md)
   describes.
2. In the web panel, create a stream whose source is the RdestStream app and generate a pairing
   PIN for it. The dialog shows a QR code and the six-digit PIN.
3. In the app, scan the QR code, or type the server address (the panel's address, e.g.
   `https://stream.example.com`) and the PIN.
4. Start the stream from the Stream tab or the floating button.

The release build connects only to `https://` servers and trusts only the certificate authorities
that ship with Android: the server's HTTPS address and its RTSPS port need a certificate from a
public CA such as Let's Encrypt. A server with a certificate from a private CA, Caddy's internal one
included, pairs only with the debug build, after that CA is installed on the device as a user
certificate. Every connection, HTTPS and RTSPS, accepts only a certificate that names the host in
the address among its subject alternative names: a DNS name for a server given by name, an IP
address for one given by address. The common name does not count, and a redirect to another host is
followed only when that host's certificate also names the host in the address.

Logging in on the Preview tab returns from the browser to `pl.rdest.screenstream:/auth/callback/<host>`
(`pl.rdest.screenstream.dev:` for the debug build), where `<host>` is the host of the address typed
there, in lower case and without the port. The app accepts the login only on that address. The
server's identity provider has it registered for the panel's domain, so logging in works with the
panel's address, not with another name of the server, and not with an IPv6 address.

The contract between the app and the server, also for writing another client, is the server's
[integration guide](https://github.com/RdestIO/RdestStream-Server/blob/main/docs/integration.md).

## Updates

The app updates itself from the server it is paired with: `GET /api/v1/app` and
`/api/v1/app/download` serve the `rdeststream.apk` that the server's operator put into its APK
directory, and `/api/v1/app/changelog` the `changelog.json` next to it. Both files come from this
repository's GitHub releases. Android installs an update only when it is signed with the same key as
the installed app.

## Release

A pushed tag `v<versionName>` runs `.github/workflows/release-apk.yml` in the GitHub
environment `release`. It refuses a tag whose commit is not on `main`, a tag that differs from
`versionName` in `app/build.gradle.kts`, a newest `CHANGELOG.md` entry that differs from
`versionName (versionCode)`, and a tag that already has a release. It builds the release APK with
`docker/Dockerfile.build`, never from the build cache, fails unless the signing certificate's
SHA-256 equals the variable `RELEASE_CERT_SHA256` of the `release` environment and the APK is
`pl.rdest.screenstream` and not debuggable, and publishes a GitHub release with `rdeststream.apk`,
`rdeststream.apk.sha256`, `changelog.json` and the source bundles of `licenses/components.json`;
the run's summary shows the certificate and the bundles' SHA-256. A source bundle, today
`UVCAndroid-1.0.13-source.tar.gz`, is the corresponding source of the LGPL-2.1 libusb inside the
UVCAndroid AAR: the upstream commit, checked against its tree hash and repacked reproducibly by
`scripts/source-bundles.sh`, which also builds it locally. The app's licences screen names it.

The bundles are fetched before the keystore is read and the APK is built. A download that fails on
the network, with HTTP 408, 429 or 5xx is tried three times, 30 seconds apart, or after the
`Retry-After` of a 429 if that is at most 5 minutes; a failure ends the run before anything is
published. If the upstream commit or repository is gone for good, no release can be made until
`url` of that bundle in `licenses/components.json` points to another copy of the same tree, such
as the asset of the same name attached to an earlier release of this repository. `treeSha256`
stays as it is and is checked against whatever the URL returns.

The workflow relies on repository settings it cannot check itself:

- Environment `release`: deployment branches and tags limited to the tag rule `v*`, and a required
  reviewer, so no other ref and no unapproved run reads the key.
- The four values below as secrets of the `release` environment, and `RELEASE_CERT_SHA256` as its
  variable; never as repository or organization secrets or variables, which write access can
  change.
- A tag ruleset on `v*` that lets only maintainers create, update or delete release tags.
- Release immutability (Settings, Releases, "Enable release immutability"): the assets and tag of
  a published release cannot be replaced, moved or deleted while it exists. Without it, anyone with
  write access can swap `rdeststream.apk` of a published release. A broken immutable release is
  followed by a new patch version, not repaired.

Signing key, once: generate it outside the repository with the JDK image of
`docker/Dockerfile.build` (keytool asks for the passwords), keep an offline copy, and never commit
it. Losing it means every device has to uninstall the app and pair again.

```sh
mkdir -p ~/rdeststream-key && cd ~/rdeststream-key
docker run --rm -it --user "$(id -u):$(id -g)" -v "$PWD:/work" -w /work \
  eclipse-temurin:21.0.13.1_2-jdk-resolute@sha256:bafa85c7fec16609937ed516e7d9218ff5b9a1f09eb8d61fb58be9ecbcf37b67 \
  keytool -genkeypair -keystore release.jks -storetype PKCS12 -alias rdeststream \
  -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=RdestStream"
```

The same image with `keytool -list -v -keystore release.jks` prints, under "Certificate
fingerprints", a line `SHA256: DB:E6:…:1E:31`. The value after `SHA256: ` (32 colon-separated hex
pairs; colons and case do not matter) is the variable `RELEASE_CERT_SHA256` of the `release`
environment. A release run without it, or with the `SHA256:` label left in, fails.

Secrets of the `release` environment, read by the workflow:

| Secret | Value |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | the keystore file, base64-encoded (`base64 < release.jks`) |
| `RELEASE_KEYSTORE_PASSWORD` | the keystore password |
| `RELEASE_KEY_ALIAS` | the key alias (`rdeststream` above) |
| `RELEASE_KEY_PASSWORD` | the key password; for a PKCS12 keystore, the keystore password |

The Gradle build reads the same values, with `RELEASE_KEYSTORE` (the keystore's path) in place of
the base64 one, as Gradle properties or environment variables; `assembleRelease` without all four
fails instead of signing with a debug key. `docker/Dockerfile.build` shows the full Docker command;
it needs `--no-cache-filter release-build,release`, because BuildKit keeps secrets out of its
cache key and would otherwise return an APK signed with an earlier key, or export an earlier
build's APK in place of the one it just checked.

For each release:

1. Add the notes under a new `## <versionName> (<versionCode>) - <YYYY-MM-DD>` heading at the top
   of [CHANGELOG.md](CHANGELOG.md) and set the same `versionCode` and `versionName` in
   `app/build.gradle.kts`; CI checks that they match.
2. After the change is on `main`, tag that commit `v<versionName>` and push the tag.
3. Server operators put `rdeststream.apk` and `changelog.json` of the release into their server's
   APK directory; paired apps offer the update at their next daily check.

## Known limitations

- On Android 14 and newer, every streaming session from the screen needs the user's consent in the
  system dialog; a reconnect inside a session does not.
- The floating button needs the "Display over other apps" permission, granted in system settings.
- After a reboot the floating button comes back, the stream does not: the first tap asks for
  screen-capture consent. With a screen lock, the button comes back after the first unlock; a
  force-stopped app starts nothing until it is opened once.
- The publish address is set by the server during pairing; to change it, change the stream on the
  server and pair again.
- Reconnecting does not survive the death of the app's process.

## License

Apache License 2.0: [LICENSE](LICENSE) and [NOTICE](NOTICE). The app is based on
[ScreenStream](https://github.com/dkrivoruchko/ScreenStream), Copyright (c) 2016 Dmytro
Kryvoruchko, under the MIT License, whose text is in
[licenses/screenstream/LICENSE](licenses/screenstream/LICENSE) and in `NOTICE`. Third-party
components of the APK, native libraries included, and their licences:
[THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md); the app shows the same under About,
Open-source licences. The logo files are under the Apache License too; it grants no rights to the
names "Rdest" and "RdestStream" or the logo as trademarks: [TRADEMARKS.md](TRADEMARKS.md).
