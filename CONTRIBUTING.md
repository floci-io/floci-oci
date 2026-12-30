# Contributing to floci-oci

Thank you for your interest in contributing! floci-oci is a local Oracle Cloud (OCI)
emulator built on Quarkus, sibling to floci (AWS), floci-az (Azure) and floci-gcp (GCP).

## Getting started

Requirements: JDK 25, Docker (for the compatibility suite).

```bash
./mvnw quarkus:dev     # dev mode on port 4599
./mvnw test            # unit + integration tests
make test-java-compat  # oci-java-sdk suite against a running emulator
```

## Ground rules

1. **Preserve OCI protocol compatibility.** floci-oci implements real OCI wire protocols:
   request/response shapes, error codes (`NotAuthorizedOrNotFound`, `BucketNotFound`, …),
   headers (`opc-request-id`, `opc-next-page`, `etag`, `opc-work-request-id`) must match
   what the real services return. Never invent protocol behavior: check the OCI SDK
   sources (oci-go-sdk models are the reference).
2. **No custom endpoint shapes.** If it isn't an OCI API, it doesn't belong on the wire
   (emulator-internal endpoints live under `/_floci-oci`).
3. **Behaviour changes come with a test.** Prefer SDK-based validation via
   `compatibility-tests/` in addition to RestAssured integration tests.
4. **No service-keyed switches in core.** Services register their own `ServiceDescriptor`;
   `ServiceRegistry`, `ServiceEnabledFilter` and `StorageFactory` resolve metadata through
   descriptors.
5. **`application.yml` is the source of truth** for effective defaults; keep
   `@WithDefault` annotations in agreement (`ApplicationDefaultsTest` enforces this).

## Shared code lives in floci-core

Storage (`io.floci.core.storage`) and the Docker container labels (`io.floci.core.docker`) come
from [floci-core](https://github.com/floci-io/floci-core), the library every Floci emulator
builds on. Fix a bug in those classes there, not with a local copy; floci-oci keeps only its own
side (`core/storage/`: its settings and tenancy keys).

Before you write infrastructure code, look for it there. [AGENTS.md](AGENTS.md#shared-code-floci-core) says what to
do when floci-core has it, will have it in its next release, or does not have it yet.

## Code Style

[AGENTS.md](AGENTS.md#code-style) carries the full list. The rules worth knowing
before your first PR:

- **Write explicit types. Do not use `var`.** floci-oci reproduces OCI wire contracts,
  so the concrete type at a call site is usually what a reviewer needs to see:
  whether a value is a `LinkedHashMap` or a `Map`, a `Stored*` model or a JDK one.
  The one exception is a record deconstruction pattern.
- **Import the classes you use. No fully-qualified names inline.**
  `new ArrayList<>()`, never `new java.util.ArrayList<>()`. Qualify inline only for
  a genuine name collision in that file, and say in a comment what collides.
- **No wildcard imports in `src/main`.** Static wildcards are fine in tests.
- **Never leave a `catch` block empty.** If swallowing is correct, name the
  variable `ignored` or `expected` and say why in a comment.
- **Always use braces in conditionals**, and use constructor injection.
- **Tests**: JUnit 5 with Hamcrest and RestAssured. Name methods as a camelCase
  sentence or `method_scenario_expectation`, never `testX`.
- **Docs**: no em-dashes. Use colons, commas, or periods.

Existing code does not yet satisfy all of these everywhere. Match the rules in code
you add or change; leave unrelated cleanups for their own PR.

## Adding a new OCI service

See [docs/contributing.md](docs/contributing.md) for the step-by-step checklist, and
[AGENTS.md](AGENTS.md) for the full operating rules.

## Agent instructions

`AGENTS.md` is the canonical agent instructions file for this repository, following the
[AGENTS.md standard](https://agents.md/). `CLAUDE.md` is gitignored. If your coding agent expects a different filename, create a local symlink
to `AGENTS.md` instead of copying the file:

```bash
ln -s AGENTS.md CLAUDE.md
ln -s AGENTS.md GEMINI.md
```

For Claude Code, you can instead import it and add your own local rules below:

```markdown
@AGENTS.md

# Local additions
...
```

## Pull requests

- Conventional commits: `feat:`, `fix:`, `perf:`, `docs:`, `chore:`
- Keep changes focused; avoid unrelated refactors
- Update docs when behaviour is user-facing

### Pull Request Limits and Review Bandwidth

To make sure every contribution gets a thorough, high-quality review in a reasonable time, we ask contributors to keep **no more than 4 open pull requests**, drafts included, at any time in this repository, and **no more than 2 of them ready for review**.

- **Why this policy exists:** maintainer review time is limited. Capping concurrent open PRs prevents review backlogs, reduces context switching, and keeps PR cycle times short for everyone.
- **Dependent work:** if your work depends on a PR that has not been merged yet, build on that branch or note the dependency in the discussion instead of opening separate, uncoordinated PRs.
- **Draft PRs:** drafts do not count against the limit of 2 ready pull requests, but they do count toward the total of 4. You can have, for example, 2 ready and 2 drafts, or 1 ready and 3 drafts. Use drafts for work in progress, not as a queue of finished changes waiting for a review slot, and mark a draft as ready for review only when you have review capacity available.
- **How it is applied:** a bot turns a pull request back into a draft if it would be your 3rd ready for review, and closes a pull request opened while you already have 4 open, drafts included. Your branch and commits are always kept: mark the draft ready again once one of your ready pull requests is merged, closed or turned into a draft, and reopen a closed pull request once you have fewer than 4 open. Maintainers and dependency bots are not counted.

Once your current pull requests are reviewed, merged, or closed, you are welcome to open new ones!

## Release awareness

Stable releases ship on the **15th and the last day of each month**. Merges to `main` do
not imply a release: the change rides the next train, and reaches the `nightly` image on
the next nightly build. Releases are cut from `main` by the Release Cut workflow
(semantic-release), which runs on a schedule at 00:30 US Central time on those days;
tags trigger the publishing workflows.

- `CHANGELOG.md` is generated by semantic-release from Conventional Commit
  messages. Do not edit it by hand; your commit message is the changelog
  entry. Genuine corrections require the `changelog-edit` label on the PR.
