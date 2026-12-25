# AGENTS.md

Instructions for AI coding agents working in this repository. They bind
human contributors too; [CONTRIBUTING.md](CONTRIBUTING.md) holds the rest of
the contribution rules. `CLAUDE.md` and `.github/copilot-instructions.md`
only point here: every instruction lives in this file.

## The project

RdestStream is an Android app that streams the screen, or a USB video
grabber, to a self-hosted
[RdestStream Server](https://github.com/RdestIO/RdestStream-Server). It
pairs with the server by one-time PIN or QR code, publishes over RTSP or
WebRTC (WHIP), records locally and uploads recordings, and plays the
server's streams over WHEP. It is a fork of
[ScreenStream](https://github.com/dkrivoruchko/ScreenStream). Package
`pl.rdest.screenstream` (debug builds: `.dev`); minSdk 24, targetSdk 37
(`build.gradle.kts`); Kotlin with `explicitApi()`, JVM toolchain 17.

| Module | Contents |
|---|---|
| `app` | the application: pairing; the Stream, Preview (with the views), Settings and About tabs; sign-in (OIDC), in-app update, local recording and upload, overlay button, boot start, app identification headers |
| `common` | shared module API, settings, notifications, network monitor, reconnect policy, remote stop, update and changelog models |
| `rtsp` | RTSP/RTSPS publishing: encoders, RTSP client, the RTSP streaming module and its settings UI |
| `webrtc` | WebRTC publishing over WHIP |
| `whep` | WHEP player and the grid engine of the views |
| `recording` | MP4 recording of the published stream |
| `usbgrabber` | UVC grabber as a video source |
| `docker` | the Dockerfiles of every build, test and lint run; `check-release-apk.sh` |
| `scripts` | release rehearsal, changelog check, DCO check and its test |
| `tools` | `changelog-json.py` (CHANGELOG.md to `changelog.json`) and the Python image that runs it |

## Build and test

Builds, tests and linters run in Docker. On the host you need Docker with
BuildKit, a POSIX shell and git; never install a JDK, Gradle or the Android
SDK there. The stages run as `linux/amd64` (AAPT2 has no arm64 Linux build),
under emulation on arm64 hosts. The jobs of `.github/workflows/ci.yml`
(Unit tests, Android Lint, Debug APK, Static checks, DCO) are the gates and
run these commands from the repository root:

- Unit tests of every module:
  `docker build --no-cache-filter run -f docker/Dockerfile.test .`
  (reports of the last run: `docker build --no-cache-filter report
  -f docker/Dockerfile.test --target report --output type=local,dest=out-test .`).
  Without `--no-cache-filter run` BuildKit replays an earlier result of the
  same tree, a failure included; without `--no-cache-filter report`, an
  earlier report export.
- Android Lint of every module:
  `docker build --no-cache-filter run -f docker/Dockerfile.lint .`
  (reports of the last run: `docker build --no-cache-filter report
  -f docker/Dockerfile.lint --target report --output type=local,dest=out-lint .`).
- Debug APK: `docker build -f docker/Dockerfile.build --output type=local,dest=out .`
  writes `out/debug/app-debug.apk`.
- Release APK with a throwaway key: `sh scripts/release-rehearsal.sh`.
- Third-party notices: `sh scripts/third-party-notices.sh --check`, a step
  of the Unit tests job. After a change of dependencies or of `licenses/`,
  run it without `--check` and commit `THIRD-PARTY-NOTICES.md` and
  `app/src/main/assets/notices.json` (the licences screen). It fails when a
  dependency's licence is not on its allow-list, when a component that is
  not Apache-2.0 or that bundles native libraries has no entry in
  `licenses/components.json`, and when a pinned native AAR changes version
  ([licenses/README.md](licenses/README.md)).
- Static checks: the `run:` steps of the job `static` in `ci.yml`, among
  them `sh scripts/check-dockerfiles.sh` (the sdk stage is the same text in
  the three Dockerfiles; change all three together).
- DCO: `sh scripts/dco-check-test.sh`, the self-test step of the job `dco`
  (the check itself needs a pull request's commit range).
- Remove every container, volume and image you create.

Tests are JVM unit tests (`kotlin-test-junit`) in `<module>/src/test`;
there are no instrumented tests. Behaviour that lives in Compose code or
resources is pinned by contract tests that read the source or resource
text (`*ContractTest.kt`, `*StringsTest.kt`); a change to such code updates
its contract test in the same change. A test of a server that is down keeps
a socket it owns: `TestHttpServer.resetConnections()` (app), never a request
to a port it has closed, which another socket may take and which may still
be answered right after `close()`.

## Physical devices and real servers

Never install on or test with a physical device or emulator (adb), and never
pair with, publish to or call a real server, from an agent session without
the maintainer's word for that session. Servers in tests are local fakes on
loopback; host names in fixtures use the `example` domains (RFC 2606),
addresses the documentation ranges `192.0.2.0/24` and `198.51.100.0/24`.

## Definition of done

- A behaviour change starts with a test that fails without it; bug fixes
  add the test that reproduces the bug.
- Every CI gate above passes locally.
- Every change to the app bumps `versionCode` (by one) and `versionName` in
  `app/build.gradle.kts` and adds the matching entry at the top of
  `CHANGELOG.md`, written for the person holding the device; the in-app
  update shows it. `sh scripts/check-changelog.sh` checks the pair.
- `README.md` changes when one of its statements changes.
- A lint error is fixed in the code. `lint-baseline.xml` of a module only
  shrinks: remove the entries of findings you fixed.

## Security rules

- No server address, issuer or update URL is compiled in: the app learns
  its server from pairing. The update check, uploads, the device endpoints
  and the identification headers take it from
  `PairingSettings.Data.pairedServer()`, null while the device is unpaired.
- The Preview login goes to the address typed on its card (`LoginServer`,
  prefilled with the paired server). Its redirect URI is
  `<applicationId>:/auth/callback/<key>` with `RedirectKey` of that
  address's host, computed in the app, never from a server's answer.
  `AuthSession` takes a code or a refusal only on the redirect URI of its
  pending login, before any token request. A server given by an IPv6
  literal gets no login. The server registers the same URI for its own
  host: changing the key or the path changes the contract with the server.
- Every server client uses the one `ServerUrlPolicy` from Koin (https;
  plain http only in debug builds).
- RTSPS media goes over TCP, interleaved in the TLS stream, whatever the
  transport setting says; UDP only for a plain `rtsp://` address (debug).
  The client has no SRTP, so no media goes over plain UDP beside an
  RTSPS session: `RtspClient` and the service take the transport from
  `mediaTransport` (`rtsp/.../internal/rtsp/PublishAddress.kt`). Every
  start path (Stream tab, floating button, background start, the
  service's start) checks `isPublishAddress` before any consent.
- Every TLS connection to a server checks the certificate's names in
  `HostVerifyingTrustManager` (`common/.../net/ServerNameCheck.kt`): a
  DNS host needs a matching dNSName, an IP host a matching iPAddress; the
  common name never counts. Ktor's own check is not enough: it passes a
  certificate without a name of the host's type.
- A new HTTP client in `app` comes from `ServerHttpClients`
  (`app/.../network/ServerHttpClients.kt`), which builds one client per
  host with that trust manager and `refuseDisallowedServers`; never
  `HttpClient(...)` directly. Outside `app` (`WhipClient`, the RTSP
  socket) the client installs `HostVerifyingTrustManager` for the URL
  host itself.
- The `X-Rdest-*` headers go only to the host of the paired server
  (`identity/AppHeaders.kt`); a new HTTP client installs `AppHeaders` and
  sends nothing identifying anywhere else.
- Release builds are not debuggable and trust only the system's
  certificate authorities (`app/src/main/res/xml/network_security_config.xml`;
  its cleartext ban does not reach Ktor's CIO engine or the RTSP client,
  which open their own sockets). Debug overrides live in `app/src/debug`
  only.
- Release signing comes from the four `RELEASE_*` values of
  `app/build.gradle.kts`; a release build without them fails. Never commit
  a keystore, a password or a signing config that falls back to a debug key.
- A new log line carries no secret, token, password or URL with
  credentials.
- Docker base images are pinned by tag and digest, actions by full commit
  SHA with the version in a comment, the Gradle distribution and the
  Android command-line tools by SHA-256.

## Compatibility

Devices in the field pair with servers of other versions. The device
contract is the server's
[docs/integration.md](https://github.com/RdestIO/RdestStream-Server/blob/main/docs/integration.md)
(the QR format, pairing, `/api/v1/devices/*`, the app identification
headers) and its `docs/api.md`. The app uses only what they document, must
keep working when a server answers with fields it does not know
(`ignoreUnknownKeys`), and must treat an endpoint a server lacks as an
unsupported feature, not an error. A change the contract does not cover
yet is made in the server repository first.

## Language

- English for code, identifiers, comments, documentation, log messages,
  commit messages and pull requests.
- User-visible strings live in resources, never inline: English in
  `values/strings.xml` of the module (the default), Polish in
  `values-pl/strings.xml`. Every new string goes into both, with the same
  format placeholders; `PolishTranslationTest` (app) fails otherwise, in
  every module. A string that is not translated (a protocol name, a format
  without words) is `translatable="false"` in `values/` and has no Polish
  entry. English and Polish are the only languages: no other `values-<lang>`
  folder, and `app/src/main/res/xml/locales_config.xml` and
  `localeFilters` in `app/build.gradle.kts` name the same two.

## Writing style

Docs, comments, UI copy and pull request texts are written for a competent
reader. Do not define terms the reader already uses, explain what a named
control or a common operation does, or add preambles, reassurance or
closing summaries. Every sentence adds a fact, an action or a constraint.
A comment says why the code does what it does when the code cannot say it;
it does not narrate the code. State limits as numbers, and name the file,
variable or command they come from. Nothing private goes into the tree:
no secrets, no host names or addresses of real deployments, no device
serial numbers, network names or personal data.

## Commits and pull requests

- Every commit carries a `Signed-off-by:` line of its author, who is the
  human submitting the change (`git commit -s`, Developer Certificate of
  Origin, CONTRIBUTING.md). An agent never signs off in its own name; the
  DCO is a certification only a person can make. CI checks every commit
  of a pull request (`scripts/dco-check.sh`).
- The pull request states that an agent wrote the change.
- An agent never pushes, tags or creates releases. A `v*` tag starts
  `.github/workflows/release-apk.yml`.
- An agent never changes workflow `permissions:`, a `lint-baseline.xml`
  beyond removing fixed findings, `.trivyignore.yaml` beyond removing
  entries, or the DCO job's bot exemption, and never adds a
  `@SuppressLint`, a `tools:ignore` or a lint option, to make a gate pass,
  unless a human approved the reason; the pull request quotes it.

## Decisions for a human

Ask before:

- adding a dependency: a library or Gradle plugin, a base image, a GitHub
  Action;
- anything licence-relevant: `LICENSE`, `NOTICE`, `TRADEMARKS.md`,
  `licenses/` (including an entry of `components.json`), copyright headers,
  code taken from another project, a dependency under a new licence or
  with native libraries;
- a new permission in an `AndroidManifest.xml`, or data the app sends that
  it did not send before;
- any change to `applicationId`, signing, the network security
  configuration or `.github/workflows/release-apk.yml`;
- a change that needs a server change (see Compatibility).

New features are discussed in GitHub Discussions before code is written;
bug fixes go straight to a pull request. Vulnerabilities are reported
privately as [SECURITY.md](SECURITY.md) describes, never in issues or pull
requests.
