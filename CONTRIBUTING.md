# Contributing to RdestStream for Android

Contributions are welcome as pull requests on
https://github.com/RdestIO/RdestStream-Android. Everyone taking part follows
the [Code of Conduct](CODE_OF_CONDUCT.md). Vulnerabilities are reported
privately, as [SECURITY.md](SECURITY.md) describes, not in issues or pull
requests.

## Before you write code

A new feature is discussed in GitHub Discussions before code is written.
Bug fixes can go straight to a pull request. A change that needs something
new from the server (an endpoint, a field, a header) starts in
[RdestStream Server](https://github.com/RdestIO/RdestStream-Server), whose
`docs/integration.md` is the contract between the two.

## Build and test

Everything builds and runs in Docker; nothing needs a JDK, Gradle or the
Android SDK on the host. The commands run from the repository root and are
the ones CI (`.github/workflows/ci.yml`) runs:

```sh
docker build --no-cache-filter run -f docker/Dockerfile.test .           # unit tests, every module
docker build --no-cache-filter run -f docker/Dockerfile.lint .           # Android Lint, every module
docker build -f docker/Dockerfile.build --output type=local,dest=out .   # out/debug/app-debug.apk
```

Without `--no-cache-filter run`, BuildKit replays an earlier result of the
same tree, a failure included. A failed test or lint run prints Gradle's
output; the reports of the last run come out without running again:

```sh
docker build --no-cache-filter report -f docker/Dockerfile.test --target report --output type=local,dest=out-test .
docker build --no-cache-filter report -f docker/Dockerfile.lint --target report --output type=local,dest=out-lint .
```

Lint fails on an error that the module's `lint-baseline.xml` does not list.
Fix it in the code; when you fix a listed one, remove its entry. A baseline
never grows without a maintainer's approval.

The debug APK (package `pl.rdest.screenstream.dev`) is signed with the debug
key that the build generates in its cache; install it next to a release
build. `sh scripts/release-rehearsal.sh` builds the release APK as the
release workflow does, with a throwaway key.

## Pull requests

A pull request needs:

- a description of what changes and why, with the issue or discussion it
  belongs to;
- tests for the change, and every check above passing. Behaviour that lives
  in Compose code or resources is pinned by the contract tests that read the
  source (`*ContractTest.kt`, `*StringsTest.kt`);
- for any change to the app, `versionCode` and `versionName` bumped in
  `app/build.gradle.kts` and the matching entry at the top of
  `CHANGELOG.md`, which the app shows on its update card;
- updated documentation (`README.md`) when one of its statements changes;
- after a change of dependencies or of `licenses/`, the output of
  `sh scripts/third-party-notices.sh` committed (`THIRD-PARTY-NOTICES.md`
  and `app/src/main/assets/notices.json`; CI fails when they are stale). A
  new dependency whose licence is not Apache-2.0, or that bundles native
  libraries, needs an entry in `licenses/components.json`
  ([licenses/README.md](licenses/README.md));
- no secrets: no keystores, passwords, tokens or keys, not even in tests or
  examples, and no host names or addresses of real deployments;
- a `Signed-off-by:` line on every commit (below).

Code, comments, documentation and log lines are in English. User-visible
strings are resources: English in `values/strings.xml` (the default),
Polish in `values-pl/strings.xml`; a new string goes into both. Only
English and Polish are maintained; open an issue before translating into
another language.

## AI-assisted contributions

Code written with AI coding agents is welcome under the same rules as any
other contribution. The person who opens the pull request answers for every
line of it and signs off every commit (next section); an agent cannot
certify the Developer Certificate of Origin. The pull request states that
an agent wrote the change. Instructions for agents are in
[AGENTS.md](AGENTS.md).

## Licence of contributions

This project is licensed under the [Apache License 2.0](LICENSE).
Contributions are accepted under the same licence (inbound = outbound, as
section 5 of the licence states); there is no contributor licence
agreement. Code taken from another project keeps its copyright and licence
notices and is listed in `NOTICE` and `licenses/components.json`; adding it
is a licence-relevant change for a maintainer to approve.

## Developer Certificate of Origin

Every commit carries a sign-off certifying the Developer Certificate of
Origin 1.1 (https://developercertificate.org):

```text
Developer Certificate of Origin
Version 1.1

Copyright (C) 2004, 2006 The Linux Foundation and its contributors.

Everyone is permitted to copy and distribute verbatim copies of this
license document, but changing it is not allowed.


Developer's Certificate of Origin 1.1

By making a contribution to this project, I certify that:

(a) The contribution was created in whole or in part by me and I
    have the right to submit it under the open source license
    indicated in the file; or

(b) The contribution is based upon previous work that, to the best
    of my knowledge, is covered under an appropriate open source
    license and I have the right under that license to submit that
    work with modifications, whether created in whole or in part
    by me, under the same open source license (unless I am
    permitted to submit under a different license), as indicated
    in the file; or

(c) The contribution was provided directly to me by some other
    person who certified (a), (b) or (c) and I have not modified
    it.

(d) I understand and agree that this project and the contribution
    are public and that a record of the contribution (including all
    personal information I submit with it, including my sign-off) is
    maintained indefinitely and may be redistributed consistent with
    this project or the open source license(s) involved.
```

`git commit -s` adds the line from your `user.name` and `user.email`:

```text
Signed-off-by: Your Name <you@example.com>
```

The name and e-mail must equal the commit's author exactly. CI checks every
commit of a pull request (`scripts/dco-check.sh`; run it locally with
`sh scripts/dco-check.sh origin/main HEAD`), with these exceptions:

- a merge commit is skipped when it only merges its parents. A merge that
  changes anything beyond the automatic merge (a conflict resolution or
  other edits, as `git show --remerge-diff` shows them) is checked like any
  commit, so its author signs it off; merges of more than two parents are
  always checked. The commits a merge brings in are checked themselves;
- co-authors (`Co-authored-by:`) need no sign-off, only the author does;
- pull requests opened by the bots listed in the `dco` job of
  `.github/workflows/ci.yml` (`dependabot[bot]`) are not checked. The list
  matches the account that opened the pull request, not commit authors.

To sign off commits already made: `git commit --amend -s` for the last one,
`git rebase --signoff origin/main` for all of a branch.
