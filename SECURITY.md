# Security policy

## Reporting a vulnerability

Report privately, by either of:

- "Report a vulnerability" on the Security tab of
  https://github.com/RdestIO/RdestStream-Android (GitHub private
  vulnerability reporting);
- e-mail to info@rdest.io.

Do not open a public issue, discussion or pull request about it.

Include:

- the affected version (versionName, shown in the About tab; release tag
  or commit) and whether it is a release or a debug build;
- the device model and Android version;
- the component: pairing, publishing (RTSP, RTSPS, WebRTC), the in-app
  update, sign-in, playback, local recording or upload, the overlay button;
- the server version it talks to, if the server takes part;
- steps to reproduce or a proof of concept, and the impact you see.

Replace device tokens, passwords, PINs and stream keys with placeholders.

Reports are acknowledged as soon as the maintainers can.

## Supported versions

Only the latest release receives security fixes.

## Out of scope

- Debug builds (package `pl.rdest.screenstream.dev`): debuggable, and they
  trust user-installed certificate authorities.
- APKs not published on this repository's GitHub releases, or signed with
  another key.
- Vulnerabilities in the server: report them to
  [RdestStream Server](https://github.com/RdestIO/RdestStream-Server/blob/main/SECURITY.md).
- Vulnerabilities in Android, the libraries the app uses or upstream
  ScreenStream themselves: report them to those projects. In scope is an
  outdated or vulnerable version that the app ships, and any vulnerability
  caused by how this repository uses them.
