# Licence texts

Verbatim licence, notice and patent texts of third-party code in this
repository and in the APK, and `components.json`, which
`gradle/third-party-notices.gradle.kts` reads to generate
`THIRD-PARTY-NOTICES.md` and the app's licences screen
(`app/src/main/assets/notices.json`). For each text, `components.json`
records where it was taken from (`source`) and its SHA-256, which the task
checks. `screenstream/LICENSE` is the licence file of upstream ScreenStream,
unchanged.

The Maven components of the APK and their licences come from their POM
files; `components.json` lists only what that leaves out:

- `app`: this app, with `LICENSE` and `NOTICE`.
- `source`: code, icons and fonts in this repository taken from other
  projects, with the `files` they are in; the task fails when a path in
  `files` matches nothing (`*` stands for any part of one path segment).
- `native`: the libraries inside the native `.so` files of an AAR or JAR.
  `artifact` is `group:name:version` for libraries built outside the
  component's own project: a new version fails the check until its native
  libraries and their licences are checked again. It is `group:name` for a
  library built from the component's own source under its POM licence.
  Dependabot proposes each pinned archive in a pull request of its own
  (`.github/dependabot.yml`), so a new version of one of them fails only
  that pull request. The task fails when an archive bundles a `.so` that no
  entry names.
- `maven`: a component whose licence is not Apache-2.0, with the texts that
  licence requires when the archive carries none; the task fails when such a
  component has no entry or the entry's licence differs from the POM's.

`sourceBundles` lists the corresponding source that every release attaches
for LGPL code bundled in binary form (`scripts/source-bundles.sh`): the
upstream commit and the SHA-256 of its unpacked tree, as
`tools/source-bundles.py` computes it.

The components of `libjingle_peerconnection_so.so` (WebRTC M125, GetStream
build `m125.4`) are taken from the libraries its source tree pins in `DEPS`
at that tag and from strings in the binary, not from its build graph.
