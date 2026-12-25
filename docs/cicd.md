# CI/CD Design: Course Waitlist Service

Status: **Designed** (milestone CI, tasks CI-01 to CI-03 in section 9). Modelled on the owner's other repository's pipelines, adapted to this service's rules.

## 1. Goals
- Every push and every pull request (stacked PRs included) runs the same checks as the local definition of done: the full Maven suite on real PostgreSQL with **0 skipped**, the image build, and a smoke call.
- Each release is one version number. It produces a versioned, scanned and attested image on GitHub Container Registry, plus a GitHub Release carrying the runnable jar, and a job then proves that the *published* image starts and serves.
- Least privilege: read-only token by default; write scopes only on the jobs that need them; no long-lived secrets (the built-in `GITHUB_TOKEN` only).
- Nothing in a pipeline prints or stores a secret, a token, the `.env` file, or personal data (rule 5).

## 2. Workflows
| File | Trigger | Purpose |
|---|---|---|
| `.github/workflows/ci.yml` | `pull_request` (all base branches), `push` to `master`, `workflow_call` | Build, test, coverage, image build, smoke |
| `.github/workflows/release.yml` | `push` to `master` (paths below), `workflow_dispatch` | Version check, test gate (calls `ci.yml`), publish image, scan, GitHub Release, post-publish verification |
| `.github/workflows/codeql.yml` | `pull_request`, `push` to `master`, weekly schedule | CodeQL static analysis for Java |
| `.github/dependabot.yml` | weekly | Updates for Maven, GitHub Actions and the Dockerfile base images |

`pull_request` has **no branch filter**, so a stacked PR (base `task/<ID>`) is checked too. GitHub uses the workflow files from the PR merged into its base, so the CI stage must be at the bottom of the stack (merged first). Branches already pushed are then rebased onto it.

## 3. `ci.yml`: continuous integration
Settings for the whole workflow:
- `permissions: contents: read`;
- `concurrency` with `cancel-in-progress: true`. The group is `ci-${{ github.workflow }}-${{ github.event.pull_request.number || github.ref }}`: one group per pull request, and per ref for branch pushes. A new push to a PR cancels only that PR's older run; PRs never cancel each other, so several open PRs all get their checks (changed 2026-12-25 by owner decision; the earlier shared `latest-pr` group left every PR but the newest cancelled). `codeql.yml` follows the same rule. Inside a called workflow `github.workflow` is the caller's name, so the `gate` call from `release.yml` and the CI run of the same push are in different groups and never cancel each other;
- actions pinned to a major version tag.

| Job | Steps | Passes when |
|---|---|---|
| `test` | `actions/checkout`; `actions/setup-java` (Temurin 21, Maven cache); a `postgres:16-alpine` container started by a step (`docker run`, health-checked, 60 s deadline) with a password generated in that step (not a secret; masked with `::add-mask::` and never echoed). A service container cannot be used: it starts before any step can generate the password, and GitHub logs its environment values; `TEST_DATABASE_URL`, `TEST_DATABASE_USER`, `TEST_DATABASE_PASSWORD` set; `mvn -B verify` | Maven succeeds **and** the Surefire XML reports show `skipped == 0` (a script sums `target/surefire-reports/TEST-*.xml` and fails otherwise, so a silently skipped PostgreSQL suite fails the build, as rule 11 requires) |
| (same job) | Write a job summary: tests run, failures, skipped, per-class counts, JaCoCo line and branch coverage (from `jacoco.csv`). Upload `surefire-reports` and `site/jacoco` as artifacts (7-day retention) | Always runs, even on failure (`if: always()`) |
| `image` | needs `test`. `docker/setup-buildx-action`; build the `Dockerfile` with `load: true`, tag `waitlist:ci`; run it in memory (no `DATABASE_URL`) with the auth variables the image requires (a throwaway HMAC secret generated in the job, masked, never echoed; the smoke calls are public routes); poll `GET /v1/health` (60 s deadline) and expect `{"status":"UP"}`; `GET /v1/openapi.yaml` gives 200 | Both calls succeed; container logs are printed only on failure |
| `e2e` | Added by T-07: `bash scripts/e2e.sh` on the runner (Docker is available) | All three phases pass |
| `mutation` | Only when the `mutation` input is true; independent of the other jobs. Same Temurin 21 and Maven cache setup as `test`; `mvn -B -Pmutation test-compile org.pitest:pitest-maven:mutationCoverage` (no database); upload `target/pit-reports` as the `pit-reports` artifact (7-day retention, also on failure); 30-minute timeout | The PIT mutation score meets the threshold in `pom.xml` (test-strategy.md 6.8) |

From T-08, `mvn verify` also enforces the coverage gate. The mutation run stays on demand (too slow for every push): it is the `mutation` input of a manual (`workflow_dispatch`) run of `ci.yml`, off by default. Pull request and push runs skip it, and so does the `gate` call from `release.yml`, which passes no inputs.

## 4. `release.yml`: versioned delivery
**Version source:** a `VERSION` file at the root (`MAJOR.MINOR.PATCH`), and the only place a release number is written. `pom.xml` `<version>` must equal it; the `version` job checks this with `mvn help:evaluate` and fails on a mismatch. While the version is `0.x`, releases are marked pre-release. The first version is **0.1.0**; `pom.xml` moves from 1.0.0 to 0.1.0 in CI-02. SUB-04 decides whether the submission becomes 1.0.0.

**Triggers:** a push to `master` touching `src/**`, `pom.xml`, `Dockerfile`, `VERSION` or `.github/workflows/release.yml`, and manual `workflow_dispatch`. Only the default branch publishes. Runs are serialized (`concurrency: release-${{ github.ref }}`, `cancel-in-progress: false`), so a publish is never cut off and two publishes never race.

**Version tags are immutable.** Once `<version>` is released, its image tags (`<version>`, `<minor>`, `latest`) and its GitHub Release never change. A merge that does not bump `VERSION` still builds, scans and verifies an image, but publishes it only as `sha-<full sha>` and the moving `edge` tag, and creates no GitHub Release. `<version>` counts as released when `<image>:<version>` exists in the registry or release `v<version>` exists; the second check covers a registry error that is not a plain "not found".

| Job | Needs | Permissions | Steps |
|---|---|---|---|
| `version` | none | `contents: read` | Read and validate `VERSION` (regex `^[0-9]+\.[0-9]+\.[0-9]+$`); check it equals the pom version (`maven-help-plugin` pinned); output `version` and `minor` |
| `gate` | `version` | `contents: read` (the caller's scope) | `uses: ./.github/workflows/ci.yml`: the same tests, image build and smoke as CI. Nothing is published unless they pass |
| `publish` | `version`, `gate`; default branch only | `contents: read`, `packages: write`, `id-token: write`, `attestations: write` | `docker/setup-qemu-action` and `docker/setup-buildx-action`; `docker/login-action` to `ghcr.io` with `GITHUB_TOKEN`. Decide `released` (above) and output it. Not released: tags `ghcr.io/<owner>/waitlist-service:<version>`, `:<minor>`, `:latest`, `:sha-<full sha>`. Already released: tags `:sha-<full sha>` and `:edge` only, with a notice that `VERSION` must be bumped to release. `docker/build-push-action` for `linux/amd64,linux/arm64`, `provenance: mode=max`, `sbom: true`. The Dockerfile's `runtime` stage is never taken from the layer cache (`no-cache-filters: runtime`), so its `apt-get upgrade` picks up the OS fixes published by the time of the run; that stage also removes the base image's unused `/usr/bin/pebble`. OCI labels: `org.opencontainers.image.version` (`<version>`, or `<version>+edge.<short sha>` for an edge build), `revision`, `source`, `title`, `description`. Then `actions/attest-build-provenance` on the pushed digest (stored in GitHub's attestation store; not pushed to the registry, because registry storage records need an organization-owned repository and an extra permission). Outputs `image`, `digest`, `released` |
| `scan` | `publish` | `contents: read`, `security-events: write`, `packages: read` (the GHCR package is private, O8) | Trivy (`aquasecurity/trivy-action`, pinned to a commit because it has no major tag) on `<image>@<digest>` of this run: fail on CRITICAL or HIGH that has a fix (`ignore-unfixed: true`, severities also limit the SARIF); upload the SARIF to code scanning |
| `release` | `version`, `publish`, `scan`; only when `released == false` | `contents: write` | If release `v<version>` exists, leave it unchanged (notice). Otherwise build the shaded jar (`mvn -B -DskipTests package`), generate notes from merged PRs, add an images table and the digest, include `docs/releases/<version>.md` when present, and `gh release create v<version>` with `course-waitlist-<version>.jar` and its SHA-256 as assets; `--prerelease` while `0.x` |
| `verify-published` | `version`, `publish` (runs beside `scan`) | `contents: read`, `packages: read` | Check that the tags this run pushed (`sha-<full sha>`, plus `<version>` for a new release or `edge` for an edge build) resolve to this run's digest, then pull `<image>@<digest>`; start `postgres:16-alpine` with `docker/postgres/init-roles.sh` and `roles.sql` mounted, so it creates the DML-only `waitlist_app` and the `waitlist_migrator` roles with generated, masked passwords (H2-08), and the image on one Docker network with `DATABASE_URL`, the app role, the migrator role and the auth variables (migrator mode, not the single-account fallback); check health 200; register a learner and enroll it through the API (admin and learner dev tokens minted by `DevTokenCli` from the published image and masked); expect 201. This is the "deployed and working" proof |

**What a release looks like:** `v0.2.0`, a GitHub Release with notes, the jar and its checksum, and image `ghcr.io/rtrtarun/waitlist-service:0.2.0` (also `0.2`, `latest`, `sha-...`). It is multi-architecture, with an SBOM and provenance attestation, scanned, and verified by pulling and running it.

**To cut a release:** bump `VERSION` and `pom.xml` together in a PR, optionally add `docs/releases/<version>.md`, and merge. Merges without a bump publish only `sha-<full sha>` and `edge`.

**If a release run fails after `publish`** (for example in `release`), re-run the failed jobs of that same run: they reuse its `released == false` output. A new run would find `<version>` in the registry and publish an edge build instead.

## 5. `codeql.yml` and dependency hygiene
- CodeQL for `java-kotlin` with the `security-and-quality` query suite, built with `mvn -B -DskipTests package`. Runs on PRs, on pushes to `master`, and weekly. `security-events: write` on that job only.
- Dependabot weekly for `maven`, `github-actions` and `docker`; at most 5 open PRs per ecosystem; Conventional Commit prefixes (`build(deps):`, `ci(deps):`).
- Each Dependabot PR goes through the same CI. A dependency bump still needs a section 8 line (rule 9), added when the PR is merged.

## 6. Constraints carried from the design documents
- `/v1/health` stays the static `{"status":"UP"}`. The version is **not** exposed by the service (security-design 8: public endpoints leak nothing); it lives in image labels, tags and the release.
- No secret is created in the repository. Every password and HMAC key used in CI is generated inside the job, used once, and never printed.
- **Transient repository errors.** `.mvn/maven.config` makes Maven retry HTTP 429, 502, 503 and 504 up to 5 times, waiting 5 s longer each time (75 s in total, unless the server sends `Retry-After`). It applies to every Maven run started at the repository root: the workflows, the Compose `tests` and `e2e` services, and the Dockerfile build stage, which copies `.mvn/`. The property names are those of Maven Resolver 1.9 (Maven 3.9); a move to Maven 4 must check them again. The OpenTelemetry agent download uses `curl --retry 5`; base images and actions are not covered.
- **Fewer Central downloads in the image build.** The Dockerfile's `build` stage fetches what `mvn package` needs in its own layer (by packaging an empty source tree), so a source change downloads nothing while that layer is cached, locally or in the `gha` cache of `ci.yml` and `release.yml`. A BuildKit cache mount seeds that layer on a builder that has built before, so a `pom.xml` change fetches only the new artifacts, and a failed download resumes where it stopped. The mount is not exported to the `gha` cache, so on a fresh CI runner a `pom.xml` change still downloads everything once; keeping the mount across runs would need a third-party action in the release pipeline, which is not worth it. The stage runs on the builder's platform, so a multi-architecture release downloads and compiles once.
- No `Co-Authored-By` or other attribution trailer in any commit a workflow makes. In this design, workflows make no commits at all.
- Stacked PRs: CI must pass on each PR before the owner merges it.

## 7. Owner actions this adds
| ID | Decision | Default until decided |
|---|---|---|
| O7 | Deployment target for the published image (a container host, Kubernetes, a PaaS), and its secrets | Releases stop at GHCR, the GitHub Release and the `verify-published` job |
| O8 | **Decided and applied 2026-12-25:** branch protection on `master` requires the `test`, `image` and `e2e` checks (not strict, admins may bypass, no force pushes); the GHCR package stays private. Dependabot and code scanning alert settings are not covered by the decision | - |

## 8. Out of scope
- Publishing the jar to a Maven repository: nothing consumes it as a library.
- Signing with a long-lived key: provenance attestations through OIDC cover it without stored secrets.
- Performance tests in CI: T-09, on demand, no gate.

## 9. Tasks (milestone CI; one stacked PR at the bottom of the stack)
| ID | Task | Files | Done when | Level, size |
|---|---|---|---|---|
| CI-01 | `ci.yml` as in section 3 (test, skipped-is-failure gate, summary and artifacts, image build and smoke; `workflow_call` and a `mutation` dispatch input that runs PIT once T-08 exists, otherwise a no-op notice); `dependabot.yml` | `.github/workflows/ci.yml`, `.github/dependabot.yml` | `actionlint` passes (run it in Docker); the PR's CI run is green on GitHub (the lead pushes and watches it) | Routine, M |
| CI-02 | `VERSION` (0.1.0), `pom.xml` version 0.1.0, `release.yml` as in section 4 | `VERSION`, `pom.xml`, `.github/workflows/release.yml`, `docs/releases/0.1.0.md` | `actionlint` passes; after merge, the first run on `master` publishes `0.1.0`, creates pre-release `v0.1.0`, and `verify-published` is green | Careful (supply chain and permissions), M |
| CI-03 | `codeql.yml`; README "CI/CD" section and badges (CI, release, CodeQL; no license badge); handbook pointer | `.github/workflows/codeql.yml`, `README.md`, `docs/implementation/README.md` (section 1 row and the O7 and O8 rows only) | `actionlint` passes; CodeQL runs on the PR | Routine, S |

Later tasks extend `ci.yml`: T-07 (the `e2e` job), T-08 (gates, and the mutation input running PIT).
