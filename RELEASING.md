# Releasing Signum Node

Releases are driven by a single command and a single source of truth
(`gradle.properties` `version=`). You never hand-edit version strings — the
version is injected at build time into `Signum.VERSION`, the OpenAPI spec, and the
Windows installer.

## TL;DR — cut a release

From an up-to-date, clean `develop`:

```bash
git switch develop
git pull
./gradlew releaseTag
```

Answer the three prompts (bump / hard fork? / notes). The task opens a release PR
into `develop`. Merge it, and a PR that promotes `develop` → `main` is opened for
you. Merge that one, and the tag + GitHub release are produced automatically.

## Prerequisites

- You are on `develop`, the working tree is clean, and it is in sync with origin.
  (The task refuses to run otherwise.)
- The [`gh` CLI](https://cli.github.com/) is installed and authenticated, so the
  release PR can be opened for you. (If it is missing, the task still pushes the
  branch and prints a link to open the PR manually.)
- One-time, by a repo admin: the `RELEASE_TAG_PAT` secret exists (see
  [One-time setup](#one-time-setup)).

## Step by step

### 1. Run the release command

```bash
./gradlew releaseTag
```

You will be asked for:

- **bump** — `patch` | `minor` | `major`. Computed from the current
  `gradle.properties` version (e.g. `3.9.11` + `minor` → `3.10.0`).
- **hard fork?** — a mandatory-upgrade release. When `yes`, the bump must be at
  least `minor` (a `patch` is rejected) and the changelog/release are marked with
  a mandatory-upgrade warning.
- **release notes** — a single line. You can refine the full notes later by
  editing `CHANGELOG.md` on the release branch before the PR is merged.

What the task does, in order:

1. Pre-flight guards (on `develop`, clean tree, in sync with origin).
2. Creates `release/<version>`, bumps `gradle.properties`, adds a `CHANGELOG.md`
   section above the previous release, commits (`release: vX.Y.Z`), pushes the
   branch, and opens a PR into `develop`.

The task does not build or test locally: CI builds and tests the release PR, and
again on `main` before anything is tagged.

For a hard fork, the section starts with the line
`> ⚠️ **Hard Fork — mandatory upgrade.**`. Keep that line when you rewrite the
notes: it is what marks the GitHub release and the promotion PR as a hard fork.

### 2. Review and merge the release PR

Review the release PR (refine the CHANGELOG entry on the branch if needed) and
merge it into `develop`.

### 3. Promote `develop` → `main`

Merging the release PR opens the PR from `develop` into `main` automatically
(**release-promote.yml**), with the release notes as its body. Review it and merge
it with a **merge commit** (not squash). Merging into `main` stays a human action.

That PR is opened with the workflow's own token, so GitHub does not run the build
on it. The same code was already built and tested on `develop`, and is built
again on `main` before it is tagged.

### 4. Automatic tag, build, and release

After the push to `main`, the **Build Signum Node** workflow runs the build and
tests. Only when it succeeds does the **auto-tag** workflow run (it is triggered
by that workflow's successful completion, not by the raw push). It reads the
version from `gradle.properties` at the built commit and, if no `vX.Y.Z` tag
exists yet, creates and pushes it. This means a tag can only exist for a commit
whose build and tests were green. That tag triggers:

- **release.yml** — builds the Windows artifacts and drafts a GitHub release whose
  body is the matching `CHANGELOG.md` section (titled with a hard-fork warning when
  applicable).
- **dockerhub.yml** — builds and pushes the multi-arch Docker images.

### 5. Publish

Review the drafted GitHub release and publish it.

## Non-interactive (CI / scripted)

Provide the answers as properties to skip the prompts:

```bash
./gradlew releaseTag \
  -Prelease.bump=minor \
  -Prelease.hardFork=true \
  -Prelease.notes="What changed in this release"
```

Additional properties:

- `-Prelease.notesFile=<path>` — read multi-line notes from a file.
- `-Prelease.branch=<branch>` — release from a branch other than `develop`.
- `-Prelease.repo=<owner/name>` — repo slug used for the manual-PR link fallback.

## One-time setup

The auto-tag job pushes the tag using the `RELEASE_TAG_PAT` repository secret — a
PAT (fine-grained or classic) with `contents: write` on this repo. This is
**required**: a tag pushed with the default `GITHUB_TOKEN` would not trigger the
downstream `release.yml` / `dockerhub.yml` workflows. Add it under
Settings → Secrets and variables → Actions.

## How the version flows

```
gradle.properties (version=X.Y.Z)   ← single source of truth, bumped by releaseTag
        │  build.gradle computes nodeVersion
        ├── version.properties resource → BuildInfo → Signum.VERSION (runtime)
        ├── OpenAPI info.version (bundled spec)
        └── Windows installer app-version
```

CI builds pass `-PreleaseBuild` so released artifacts always carry a clean
(non-prerelease) version. Local and CI builds that are not on a release tag are
suffixed `-dev` and flagged as prereleases (a `-dev` node refuses to run on
mainnet).
