# Contributing to Drivine4j

## Running Tests Locally

```bash
# Once in a new checkout, and again after gradle/cypher-compiler.properties moves: the pinned Cypher compiler, where it
# is a commit's build, published into .compiler-repo, which the build reads it from; a release is read from Maven
# Central (see docs/16-building-from-source.md)
scripts/compiler-local.sh

# Run all tests
./gradlew test

# Run tests with coverage report
./gradlew test jacocoTestReport

# View coverage report
open build/reports/jacoco/test/html/index.html
```

## CI/CD Pipeline

CI is a GitHub Actions workflow, `.github/workflows/ci.yml`. Its comments explain each job, so read it for detail; this
section is the map.

### When CI runs

- Every push to `main` or `develop`.
- Every pull request to `main` or `develop`, when it is opened, reopened, pushed to, or given a label. A new push or a
  new label cancels the pull request's run that is still going and starts a fresh one.
- When another workflow calls it (`workflow_call`), as the nightly and the release do. The caller can pass
  `full: true` to ask for the full run.

### What a pull request runs

Each job shows up as a check with the name in parentheses, or under its own name where none is given:

- `tree` (`record the tree`) records the git tree the run tested, as an artifact. A release uses it to decide whether
  it can trust this run.
- `cypher-spec` runs `scripts/check-cypher-spec.sh`, which checks the copied Cypher spec against its tag.
- `release-version` runs three test files, `scripts/test_release_version.py`, `scripts/test_ci_trust.py` and
  `scripts/test_ci_test_sets.py`, which cover the release version script, the CI trust script, the script that checks
  the suite's split into test sets and `scripts/ci_test_times.py`, which reads the recorded test times. The split itself
  is made by `gradle/ci-test-sets.gradle`, which these tests don't cover.
- `test-apoc` (`test (APOC_SORT_MAPS, <part>)`) runs the suite on Neo4j with APOC map sorting. It also runs the
  Postgres tests. Both Neo4j variants also run the suite's cross-engine tests on FalkorDB, Memgraph and SQLite, so a
  failure there shows in a Neo4j job, not in `test (FalkorDB)` or `test (Memgraph)`.
- `test-call-subquery` (`test (CALL_SUBQUERY, <part>)`) runs the suite on Neo4j with CALL subqueries.
- `test-falkordb` (`test (FalkorDB)`) and `test-memgraph` (`test (Memgraph)`) run what only those engines run, on a
  datasource of their own.
- `test-oracle` (`test (Oracle, <part>)`) runs the tests whose names include `Oracle` with `ORACLE_TESTS=true`, so it
  runs the Oracle integration tests, which a plain `./gradlew test` leaves out; Oracle tests that need no database, such
  as `OracleNamesTest`, run in a plain run too.
- `test-postgres` (`test (Postgres)`) builds every module, checks that each committed `.drivine/model.json` is the one
  the build writes, and runs the sample and Spring tests on Postgres.

No job has a condition that skips it, because a release trusts a CI run only when every one of its jobs passed.

The two Neo4j variants and Oracle are split into shards that run side by side, each on containers of its own. The
shards cover the pull request set: every test that is enabled for the variant and not marked `@Nightly` (a class or a
single test, see `org.drivine.test.Nightly`). Tests gated on an environment variable the shards don't set, such as
`INTEROP_PHASE` or `CLI_STORE_TESTS`, don't run in these shards; the Oracle shards set `ORACLE_TESTS`. Oracle also has
a `spring` part for the coroutines, sample and Spring tests. FalkorDB, Memgraph and Postgres run one part, `all`.
`scripts/ci-test-part.sh` says what each part runs, and the shard counts are in `.github/workflows/ci.yml`.

Every test job runs through the shared action `.github/actions/test-part/action.yml`. It sets up the JDK, puts the
pinned Cypher compiler into `.compiler-repo` with `scripts/compiler-local.sh` (a release is downloaded from Maven
Central, a commit between releases is built), pre-pulls the Oracle and Postgres images for the variants that use them,
and runs `scripts/ci-test-part.sh <variant> <part>`. The Neo4j, FalkorDB and Memgraph images are pulled by
Testcontainers when the tests start.

### The full run

The full run adds a `nightly` part to the two Neo4j variants and to Oracle, which runs only the tests marked
`@Nightly`, whether a class or a single test. These are the slow or demanding tests a pull request leaves out. Three things turn it on:

- a push to `main` or `develop`;
- the `full-ci` label on a pull request (adding the label starts a new run, but not when a workflow adds it with the
  default `GITHUB_TOKEN`);
- `full: true` passed by a workflow that calls CI.

CI on a pull request without the label runs only the pull request set. A pull request that changes a file listed in
`.github/workflows/release.yml`'s `paths` filter also gets the release workflow's dry run, which runs CI with
`full: true` unless a qualifying run has already passed on the same tree; the same wait rules as a release, below,
apply to it.

### The nightly run

`.github/workflows/nightly.yml` runs every day on a schedule, and can be run by hand. It calls CI with `full: true` on
`main`, using the images `gradle/test-images.txt` pins. When it fails it opens an issue labelled `nightly`, or
comments on the one already open, naming the failed jobs, their failing tests and the commits since the last nightly
that passed. When it passes again it closes that issue. A run started by hand on a branch other than `main` tests that
branch and writes its report to the run summary only; it does not open, update or close the `nightly` issue.
`.github/workflows/nightly-latest.yml` runs the tests on unpinned tags instead (`latest` for Neo4j, Memgraph and
FalkorDB, plus Neo4j's 5.26 for its compatibility test), except its TCK job (Neo4j, Postgres, Oracle and SQLite),
which keeps the pinned Neo4j image; Oracle and Postgres run the same moving tags in both nightlies, which follow
releases within one major version, not to the next.

### How a release reuses CI

Merging a version bump runs the release workflow. It skips running CI again when a full CI run has already passed on
the same git tree, either a push run or a pull request run that included the nightly parts and whose head commit and
the merge ref it tested both have that tree, which is why "Prepare release" labels its pull request `full-ci`.
Otherwise it runs CI with `full: true` as its gate. If a CI run on the same tree that may count is still going, the
release waits for it, up to an hour, and a failure there can stop the release with nothing released; if the wait runs
out, the release runs the full gate. `scripts/ci_trust.py` holds the exact rules: which runs count, when one is
ignored, and which failures stop a release. See `RELEASING.md`.

### Reading Test Results

#### In the GitHub UI

Each test job publishes a check named `Test Results (<name>, <part>)`, for example `Test Results (Oracle, spring)`. It
is really three checks under that one name, one for each set of results the job reads: the modules' `test` runs, the
Neo4j jobs' `standaloneTest` and `build/test-results-*/`, the results a job set aside: the Oracle `spring` and
Postgres jobs' first run of the root module, and a passing Oracle shard's whole run. The pull request shows only the
last of them, so the check you open may count only part of the shard, or read `No test results found!` even when the
shard's tests ran. Failed tests also appear as annotations. The job's artifact holds every result of those runs. The
Postgres job's TCK harness tests (`tckTest`) run in its `Build with Gradle` step and are only in that step's log. A
job that fails before its tests write any results, or is cancelled or timed out, may publish no such check, and a pull
request from a fork may get none either; use the job's artifact if one was uploaded, or its log.

#### Downloadable Reports

Each test job uploads two artifacts, kept for 30 days. Find them at the bottom of the workflow run's page:

- `test-results-<variant>-<part>` holds the XML results and the HTML test reports: each module that ran tests has its
  own `index.html` under its `build/reports/tests/test/`, the root module's at the top and the others under the module's
  folder, such as `drivine4j-sample/`. Open the report of the module whose Gradle task failed: a job stops at its first
  failing task, so a later module, the root module included, may have no report. It is uploaded whether the tests passed
  or failed, but only if report files were written; a job that fails before that, in an earlier step or early in the
  test step, has no results artifact, and the failure is in that step's log. The Neo4j jobs also run `standaloneTest`,
  whose results have no HTML report: they are only in the XML under `build/test-results/standaloneTest/`. The Oracle
  `spring` and Postgres jobs run the root module's tests twice: once the first run passes, its results are only in the
  XML under `build/test-results-spring/`; if it fails, they stay under `build/test-results/test/`.
- `coverage-report-<variant>-<part>` holds the JaCoCo coverage report, and is uploaded only when the job succeeded.

An artifact name can't hold a `/`, so a shard's part is written with `-of-`: the first shard of APOC_SORT_MAPS uploads
`test-results-APOC_SORT_MAPS-1-of-<n>`. The upload steps are in `.github/actions/test-part/action.yml`.

## Test Requirements

- All PRs must have passing tests
- New features should include test coverage
- Bug fixes should include regression tests

## Code Coverage

- Coverage reports are generated automatically
- View them locally: `./gradlew jacocoTestReport && open build/reports/jacoco/test/html/index.html`
- View them in CI: Download a `coverage-report-<variant>-<part>` artifact (uploaded only when the job succeeded)

## Local Neo4j Setup

Tests use Testcontainers by default (no local Neo4j needed). The tests name `neo4j:latest`; the suite runs that tag as
the release pinned in `gradle/test-images.txt`, in CI and locally alike.

If you want to run against a local Neo4j instance, start that pinned release with APOC, as the test container does,
and turn on local mode. `neo4j:latest` works too, but may be a newer release than the suite has been run on:

```bash
# From the repository's root: the release gradle/test-images.txt pins for neo4j:latest
NEO4J_IMAGE=$(awk '$1 == "neo4j:latest" { print $2 }' gradle/test-images.txt)

# Start Neo4j with Docker; brahmsian is the password local mode uses unless NEO4J_LOCAL_PASSWORD says otherwise
docker run --rm \
  -p 7474:7474 -p 7687:7687 \
  -e NEO4J_AUTH=neo4j/brahmsian \
  -e NEO4J_PLUGINS='["apoc"]' \
  -e NEO4J_dbms_security_procedures_unrestricted='apoc.*,gds.*' \
  "$NEO4J_IMAGE"

# Run tests against it
USE_LOCAL_NEO4J=true ./gradlew test
```

Only the tests that go through `DrivineTestContainer` or `@EnableDrivineTestConfig` read `USE_LOCAL_NEO4J`; the
cross-engine tests still start containers of their own. This instance has APOC Core but not the APOC Extended the
test container mounts, so a test that needs APOC Extended fails against it. `TEST_CONTAINERS.md` has the other settings
and backends.

## Troubleshooting CI Failures

### Test Failures

1. Check the "Test Results" section in the workflow summary
2. Click on failed tests to see full stack traces
3. Download `test-results-<variant>-<part>`, which holds the HTML report; a `standaloneTest` failure in a Neo4j job
   is only in the XML under `build/test-results/standaloneTest/`

### Build Failures

1. Check the build logs in the workflow
2. Run the same Gradle command locally: `./gradlew build --no-daemon`
3. Ensure you have a JDK 21 installed: the build's Gradle toolchain asks for Java 21 (`build.gradle`) and doesn't
   download one, and CI's test jobs run on Temurin 21

### Neo4j Connection Issues

If tests fail with connection errors:
- Neo4j is started by Testcontainers when the tests start, not by the workflow, so a startup problem shows in the
  test output
- Check the "Run the tests" step logs for Neo4j startup issues
- Verify connection settings in test configuration
