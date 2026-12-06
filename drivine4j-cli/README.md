# drivine4j-cli

The `drivine` command line: Cypher statements, from the argument, a file or stdin, against any store Drivine reaches,
Neo4j, Memgraph, FalkorDB, Postgres, Oracle or SQLite, printed as `table`, `plain`, `json` or `csv`. On Postgres, Oracle and SQLite,
Drivine compiles the Cypher to SQL, as it does in an application. Its contract is drivine-cypher-spec's
[`cli/README.md`](https://github.com/liberation-data/drivine-cypher-spec/tree/main/cli) (liberation-data/drivine-cypher-spec#99).
This build has part of it, for liberation-data/drivine4j#706 and #709: `--idle-timeout`, `--transaction-timeout`, `--log`
and `--driver-version` come later.

## Build

```
./gradlew :drivine4j-cli:installDist
```

That gives `drivine4j-cli/build/install/drivine/bin/drivine`, a script that runs the CLI on a JDK 21 or later.

### On a JVM, with JBang

Each release publishes the module's jar to Maven Central, `org.drivine:drivine4j-cli`, with `Main-Class` in its
manifest, and `jbang-catalog.json`, at the repository's root, gives it an alias. On any OS and arch, with only
[JBang](https://www.jbang.dev) installed (it fetches a JDK 21 if there's none), that runs the release's CLI:

```
jbang drivine@liberation-data/drivine4j -a sqlite::memory: 'RETURN 1'
```

The alias's version is the release's: Prepare release moves it with `build.gradle`'s (`scripts/release_version.py`),
and `JbangCatalogTest` checks it is this build's, on the module's JDK with the options `installDist`'s script has. The
published POM leaves out of drivine4j's dependencies what the CLI's runtime classpath leaves out (Testcontainers and
what it brings), so JBang doesn't fetch them. `cli-native.yml`'s `jbang` job runs the alias against the jar published
to Maven local, from the POMs a release would publish.

### The native binary

```
./gradlew :drivine4j-cli:nativeCompile
```

That gives `drivine4j-cli/build/native/nativeCompile/drivine`, one binary that needs no JVM. It needs a local GraalVM,
in `GRAALVM_HOME` or else `JAVA_HOME`: CI builds with GraalVM Community 25.0.2, which builds the module's JDK 21
bytecode. The build applies GraalVM's Gradle plugin, `org.graalvm.buildtools.native`, and enables its metadata
repository: the plugin fetches GraalVM's reachability metadata, for the libraries that carry none of their own such as
Jackson and the Postgres driver, when it builds the image. Its build args are in `build.gradle`, with why each is there.
`main` sets `io.netty.allocator.type=pooled` where nothing else set it: the Neo4j driver turns off Netty's use of
`Unsafe` in a native image, and Netty 4.2's default allocator then fails on Neo4j and Memgraph. `-Dio.netty.allocator.type`
on the JVM's command line, or `JAVA_OPTS`, sets another.

`.github/workflows/cli-native.yml` builds it on linux x64 and on linux arm64, each on a runner of its arch, records each
binary's size and the time `drivine --version` takes to start in the run's summary, with the times
`scripts/time-runs.py` takes of one SQLite statement, cold and with SQLite's library cached, and of a refused Bolt
address, in the log too (as `cli-macos-signed.yml` does for the signed binary), uploads them as the artifacts
`drivine-linux-x64` and `drivine-linux-arm64`, and runs the tests below against each, on each of the six stores. It runs on a pull request that changes this module, the core's `src/main`, or the build, each night,
by hand, and in each release and release dry run (`release.yml`, whose linux and macOS CLIs wait on it), apart from
`ci.yml`, so a GraalVM problem doesn't block a pull request's CI. `.github/workflows/cli-macos-signed.yml` builds it on macOS
(Apple silicon), signs and notarizes it, and runs the tests below on SQLite against the signed binary, which a release
attaches only when they pass; it runs by hand and from a release, as signing needs secrets only main and tags reach.
A release attaches all three, `drivine-linux-x64.tar.gz`, `drivine-linux-arm64.tar.gz` and `drivine-macos-arm64.zip`,
each with its `.sha256` (see RELEASING.md). Each is built with `-march=compatibility`, so they run on any machine of their arch, and each linux
build's summary says the oldest glibc its binary runs on.
There's no Intel macOS build, as decided on #706: GraalVM Community 25 has none for Intel Macs, which run the CLI
with JBang (above).

### Refreshing the reachability metadata

What the binary reaches at run time that native-image can't see, such as a class kotlin-reflect looks up or a Netty
class the Neo4j driver loads by name, is in
`src/main/resources/META-INF/native-image/org.drivine/drivine4j-cli/reachability-metadata.json`. cli-native.yml's
`trace` job records it with GraalVM's tracing agent: on each of the six stores it runs the tests below with
`DRIVINE_CLI_BINARY` naming a script that runs the CLI on GraalVM's JVM under the agent, so the CLI is traced and not the
tests. To refresh it:

1. Add the label `cli-trace` to the pull request, put `[cli-trace]` in its title and push, or run the workflow by hand (Actions, "CLI native", "Run workflow").
2. Read each store's metadata from the log of its job, `trace metadata (<store>)`: the step "Print the metadata" prints
   each file the agent wrote between `=== BEGIN <file> ===` and `=== END ===`. A failing test doesn't stop the trace.
3. Merge the six stores' files into that `reachability-metadata.json`, one entry for each class or resource, and keep
   its resource entry for `org/drivine/cli/drivine-cli.properties`, which `--version` reads. Leave out what the agent
   recorded of the JVM it ran on and not of the CLI: sqlite-jdbc's native library, as
   `org/sqlite/native/Linux/x86_64/libsqlitejdbc.so`, which sqlite-jdbc's own feature adds for the platform the binary
   is built on, and JFR's `jdk.jfr` and `jdk.management.jfr` entries. `MetadataTest` fails on them. Keep the driver
   methods the core calls by reflection, which a trace may not reach (Oracle's JSON reader, Postgres's catalog check):
   `MetadataTest` fails where one is missing.

## Run

```
drivine -a sqlite::memory: --format json 'RETURN 1 AS n'
{"columns":["n"],"rows":[[1]]}

DRIVINE_PASSWORD=… drivine -a postgresql://localhost:5432/graphs -u drivine --format plain 'MATCH (n) RETURN count(n) AS c'

drivine -a sqlite:graph.db -f export.cypher
drivine -a sqlite:graph.db --continue < statements.cypher
```

The statements are the argument's, `-c`'s, a `-f` file's, or, with none of those, stdin's. Stdin is read only where it
isn't a terminal or `--non-interactive` is given: on a terminal, that's the REPL (below). Each is split into
statements on `;`, but not on one inside a string, a backticked name or a comment, as the contract's "Files" says, and
each statement runs in a transaction of its own as it's read, its result printed as it comes. So a file larger than
memory, as an export may be, runs as it's read. The first statement that fails stops the run, with the results before
it printed; `--continue` runs the rest, reports each failure on stderr, and exits with 1. `:exit` and `:quit` stop
reading.

**Commands and parameters.** `:begin` opens a transaction that the statements after it run in, until `:commit` commits
it or `:rollback` rolls it back; an input that ends inside one rolls it back, and doesn't fail for it. Under
`--continue`, a statement that fails inside one, or a `:param` whose expression does, rolls it back too, and the
statements after it run on their own, so a `:commit` after them fails, as no transaction is open; a command that fails,
as `:nope`, leaves it open. On FalkorDB, which has no multi-statement transactions, `:begin`
warns on stderr and each statement commits as it runs; `:commit` does nothing, and `:rollback` fails. On Oracle each
transaction runs on a session of its own: the sessions it ran on are closed once it commits or rolls back, and the next
statement opens a new one, as Oracle keeps in a session the memory of each compiled statement it ran. A replay of an
`apoc.export.cypher` file, whose batches are each a statement of their own, ran a single session past the instance's
`PGA_AGGREGATE_LIMIT` (ORA-04036) in about 2,000 nodes (#955). That doesn't cap one transaction's memory, as its
statements all run on one session: one of that replay's reached 1.36 GB of the instance's 2 GB, so a transaction of more
or larger batches can still run past the limit. The parameters are the run's, not the session's, so they carry on, and
a statement outside `:begin` runs on the session there is, as before. `-P` (or
`--param`) and `:param` take `NAME => EXPRESSION`, `NAME=EXPRESSION` or a map, `{NAME: EXPRESSION, …}`: the store
evaluates the expression, as `RETURN expression`, and every statement after is given it. A `-P` whose expression fails
ends the run with 1 before any statement runs. `:params` prints them, a text in `'…'`, and `:params clear` clears them.
`:source FILE` runs a file's statements and commands in place, as though its text stood there, so a `:begin` or a
`:commit` in it opens or ends the run's transaction; a file that is being read already, as one that sources itself,
fails. One byte-order mark at the very start of a `-f` file, stdin or a `:source` file isn't part of its text. `:help`
lists the commands. `:use NAME` moves the run to another database, or Oracle's service, on the same store, once a
statement that reads nothing has run there, so one that isn't there fails as a statement does and the run stays where it
was; `:use` alone moves to the store's default. It fails as a command does inside a transaction, with cypher-shell's
line, on FalkorDB and SQLite, which name no database, and, alone, on Oracle, which has no default service. A command the contract doesn't have, as `:nope`, fails as a
statement does too, with cypher-shell's line, `Could not find command :nope, use :help to see available commands`. A command is a line that starts with `:`, so a `:` after a
statement's `;` on the same line is no command.

**Schema commands and `apoc.export.cypher` files.** An `apoc.export.cypher` file in cypher-shell format replays with
`-f` on every store, the schema commands in its `:begin` among them (`ApocReplay.kt` replays a real one). Postgres,
Oracle, SQLite and Memgraph can't run a schema command, as `CREATE INDEX`, `CREATE CONSTRAINT`, `DROP CONSTRAINT` or
`CALL db.awaitIndexes(…)`, inside a transaction. There one inside `:begin`, before any statement of the transaction that
isn't a schema command (a `:param` and an `EXPLAIN` statement are statements of it), runs and commits on its own, so
`:rollback` doesn't undo it, and the run's first warns on stderr, `Postgres can't run a schema command in a transaction;
it runs and commits on its own`, with the store's name; one after another statement of the transaction fails as a
statement does. Memgraph and FalkorDB take few of Neo4j's schema commands as Neo4j writes them, so the CLI translates
those an export writes (#928, `GraphSchema.kt`): a range index and a uniqueness constraint on one label, one property or
several, are made through Drivine's schema API (`IndexManager`, `ConstraintManager`), which sends each store its own
form, `CREATE INDEX ON :L(p)` and `CREATE CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE` on Memgraph, and `CREATE INDEX FOR
(n:L) ON (n.p)` with `GRAPH.CONSTRAINT CREATE` over it on FalkorDB. Neither store keeps a name, so a `DROP` by name finds
the item a `CREATE` of the run made under it, APOC's `UNIQUE_IMPORT_NAME`, or one whose schema API name it is, as
`Person_name_unique`; `CALL db.awaitIndexes` does nothing, as each index is built before its command ends. FalkorDB's
`GRAPH.CONSTRAINT` names only a plain property name (FalkorDB/FalkorDB#551), so a constraint on another, APOC's on
`UNIQUE IMPORT ID` among them, is made as its index alone, with a warning but for APOC's. A translated command that fails
fails as a statement does. Any other schema command in Neo4j's form that the store refuses, as a full-text index, is
skipped, with a warning on stderr that gives the store's message, and the exit code isn't changed by it, so an export's
data replays without it. A refusal of the user's permission, as Neo4j's `Forbidden` or FalkorDB's `NOPERM`, isn't
skipped: it fails as a statement does (`Failures.forbidden`).

**`--explain`** prints for each statement what the store would run, and runs none. On Postgres, Oracle and SQLite
that's the SQL it compiles to (`PersistenceManager.explain`); `--explain=plan` adds the database's plan of it
(`PersistenceManager.plan`): Postgres's `EXPLAIN`, Oracle's `EXPLAIN PLAN` as `DBMS_XPLAN.DISPLAY` gives it, and SQLite's
`EXPLAIN QUERY PLAN`. On Neo4j, Memgraph and FalkorDB, which run Cypher themselves, it's the store's plan, `--explain`
or `--explain=plan`. A plan prints as `-- plan:`, then its lines each after `-- `, or as `-- plan: none (…)` where the
store can't plan what the statement compiles to, as Oracle and Postgres can't plan what a write compiles to. Then
`-- parameters: ` and the parameters it uses, by their names, in the order it first uses them, as `json` writes them,
whatever the `--format`. A statement that starts with `EXPLAIN` is explained as `--explain=plan` explains it, and not
run, while the statements around it run. The SQL is what an application's query compiles to; the CLI's own output adds
typed reads, so its SQL differs a little. A `:source` file's statements are explained in place. `-P` and `:param` still
run, as the store evaluates their expressions, and `:begin`, `:commit` and `:rollback` open and close nothing.

**`--export`** writes the graph as Cypher, in the shape `apoc.export.cypher` writes with `format: 'cypher-shell'`,
`batchSize: 1000` and `UNWIND_BATCH` of 100, so `drivine -f` replays it onto any store, and cypher-shell onto Neo4j, as
the contract's "Exporting" says. It runs no statement:

```
drivine -a postgresql://localhost:5432/graphs -u drivine --export -o graph.cypher
drivine -a sqlite:copy.db -f graph.cypher
drivine -a bolt://localhost:7687 --export --export-where "n.managedBy = \$owner" -P "owner => 'embabel'"
```

The text is the same, byte for byte, from every store that holds the graph: the nodes are ordered by their labels, then
their properties' text, each written by its place in that order (`_id`), or by its key where a uniqueness constraint
on one property of a label gives it one; their properties are sorted by key; and the indexes and constraints are
written by the names their statements gave them (on Postgres, Oracle and SQLite, the aliases Drivine's catalog keeps),
or the schema API's where they were made with none. Range indexes and uniqueness constraints on one property of a label
are written (on FalkorDB, which lists a label's range indexes as one item, each of them); a composite index isn't; a full-text or a vector index is named in a comment, to be made again after the import. Drivine's own
nodes, the schema marker and the store's stamp, aren't written. `--export-where PREDICATE` writes the nodes `n` the
Cypher predicate holds and the relationships between them, and the indexes and constraints on their labels; `-P` binds a
`$name` in it. `-o FILE` (`--output FILE`) writes the file in place of stdout, made or replaced only once the export is
whole, so a failure leaves it as it was. `--export` with a statement, `-c`, `-f`, `--explain`, `--format` or
`--continue`, and `--export-where` or `-o` without it, are bad invocations, and so is an `-o` file that can't be written,
checked before the CLI connects.

It's read through Drivine as a statement is, compiled to SQL on Postgres, Oracle and SQLite, in pages of 1000 by the
store's id (`elementId` on Neo4j, `id` elsewhere), all of it before a line is written, and the indexes and constraints
through Drivine's schema API. It streams: the nodes and relationships are sorted by `ExternalSort`, which keeps 64 MB of
them in memory and spills the rest, sorted, to files in the temp directory, merged as the text is written and deleted
when the export ends, however it ends but `kill -9`, as `-o`'s file in the making is. What is held
for the whole export is each node's store id, its place, its labels (one list for each set of labels) and, for a node
written by its key, the key; and while it's written, one transaction's nodes or relationships, up to 1000.

**cypher-shell's flags that `drivine` takes:** `-a`/`--address`, `-u`/`--username`, `-d`/`--database`, `-f`/`--file`, `--format` (`auto`,
`table`, `plain`, `json` and `csv`), `--sample-rows`, `--wrap`, `-P`/`--param`, `--non-interactive`, `--history`, `-v`/`--version` and `-h`/`--help`. `-c`, `--continue` (cypher-shell's
`--fail-at-end`), `-g`/`--graph`, `--profile`, `--type`, `--explain`, `--export`, `--export-where` and `-o`/`--output` are drivine's own. cypher-shell's `-p`/`--password`
is refused: the password is `DRIVINE_PASSWORD`'s, a profile's or the prompt's.
The rest of the contract's flags come later, and are refused, said so, as are cypher-shell's that the contract doesn't
take, as unknown flags.

**The REPL.** On a terminal, with no statement, `-f` or `--non-interactive`, `drivine` reads statements as they're typed,
with JLine for its line editing, as the contract's "The REPL" says. It prints the banner, `Connected to SQLite at
sqlite::memory:.` and two lines more, to stderr, and prompts `drivine@NAME> `, NAME being the profile or the store's type,
`drivine@NAME# ` inside a transaction (never on FalkorDB), and `  > ` on a statement's lines after its first. A statement
runs once its `;` ends it; a failure prints its message and the REPL goes on, as `--continue` does. With stdout piped or
a file, it's still the REPL, as stdin is the terminal: its prompts go to stderr and, with no `--format`, its results print `plain`. Up and down step
through the history, which is `~/.drivine/history` (mode 0600) unless `--history` gives a file (a relative one in the
working directory), `in-memory` or `disable`, and keeps each statement and command whole, as `MILLIS:TEXT`, as
cypher-shell does. A file that can't be made, or read as UTF-8 lines of `MILLIS:TEXT`, keeps the history for the session
alone, and says so, its text left as it was. Ctrl-C drops the
statement being typed, and while a statement runs ends the CLI with 130, `sqlite::memory:`'s file deleted; `:exit`,
`:quit` or Ctrl-D leaves with `Bye!` and exit code 0, whatever failed, but 3 where the store can't be reached. The terminal is JLine's exec provider, which runs `stty`, so the native image needs no JNI for it; cli-native.yml
drives the binary's REPL on a pseudo-terminal (`scripts/repl-smoke.py`). Tests drive it on a terminal of their own
(`ReplTest`), as `cli.yaml`'s runner gives no terminal.

**Formats.** `table` prints each result as cypher-shell's `verbose` does: the table, its count of rows, the timing line,
and the store's counts of what the statement wrote, as `Created 1 node, added 1 label`, on Neo4j and Memgraph; FalkorDB
and the SQL stores give no counts, so none print there. `csv` is RFC 4180, with one empty line between results. `auto`,
the default, is `table` where stdout is a terminal and `plain` where it isn't; Java can't ask that of stdout alone, so a
run whose stdin isn't a terminal, as `cat x.cypher | drivine` at a terminal, prints `plain` too.

**`table`'s columns** are sized from the first `--sample-rows` rows, 1000 by default, counting code points, as
cypher-shell sizes them: where more rows come than were sampled, a column of numbers is at least 19 wide. A value wider
than its column, or one with a line break, is cut into pieces as wide as the column, each after the first on a line of
its own whose cell starts `\`, with `--wrap true`, the default, or is cut to its first line and ends in `…` with
`--wrap false`.

The address is `-a`'s, else `DRIVINE_ADDRESS`'s, else the profile's; the type of a `bolt://` one `--type`'s, else
the profile's; the user `-u`'s, else the address's, else
`DRIVINE_USER`'s, else the profile's; the password `DRIVINE_PASSWORD`'s, else the profile's, else that of an address
kept off the command line, else, where stdin is a terminal and the store takes one, asked for with no echo: never a
flag's. The database (Neo4j's, Memgraph's or Postgres's) or the service (Oracle's) is the address's, else `-d`'s, else
`DRIVINE_DATABASE`'s, else the profile's; the graph (FalkorDB's, or the SQL stores' Drivine graph) `-g`'s, else
`DRIVINE_GRAPH`'s, else the profile's. A store that has no database, or no graph, refuses one however it's given.

**Profiles.** `~/.drivine.yml` (`HOME`'s) and `./.drivine.yml` hold profiles by name, each with any of `address`, `type`,
`database`, `graph`, `user` and `password`. `--profile NAME` picks one, else the file's `default:`. One in
`./.drivine.yml` replaces the home's of the same name as a whole. A file that holds a password and that its group or
others can read is refused: `chmod 600` it.

```yaml
default: local
profiles:
  local:
    address: "postgresql://localhost:5432/graphs"
    user: "drivine"
    graph: "people"
```

`drivine --help` lists the flags. The exit code is 0 when everything ran,
1 when a statement or a command failed, 2 for a bad invocation, a `-f` file that can't be read among them, and 3 when the store
can't be reached or refuses the user. A
result that can't be written, as on a full disk under `> file`, exits with 1 and says so on stderr; a reader that
closes the pipe, as `| head` does, isn't a failure, and the run exits with 0.

`DRIVINE_TRACE_ERRORS=true` prints the stack trace of a statement's or a connection's failure, its causes' too, on
stderr after the message: to see why a store or the native binary fails where the message doesn't say. It's not part of
the contract, and `--log` takes its place when it comes. The password isn't in it, but the statement and the store's
messages are.

`sqlite::memory:` is a file in a directory of the run's own in the temp dir, as Drivine keeps a SQLite graph in a file
that each connection opens. It's deleted when the run ends, by Ctrl-C or `kill` too; only `kill -9` leaves it there.

**SQLite's library is cached.** On a SQLite store the CLI loads SQLite's native library from a cache of the CLI's version, which
its first run there writes, in a directory of sqlite-jdbc's version, `sqlite-jdbc-<its version>`, under
`~/Library/Caches/drivine/<version>/` on macOS, `$XDG_CACHE_HOME/drivine/<version>/` (or `~/.cache/drivine/<version>/`)
on Linux, and `%LOCALAPPDATA%\drivine\<version>\` on Windows. sqlite-jdbc would otherwise write it to a file of a new
name in the temp dir on each run, and macOS checks a library it hasn't seen before it loads it, which took about 200 ms
of each run (#946). A library there of the wrong size is written again. To clear the cache,
delete the directory: the next run writes it again. To load the library from somewhere else, set sqlite-jdbc's own
property, which the CLI then leaves alone: `-Dorg.sqlite.lib.path=<dir>` to the binary, or in `JAVA_OPTS` to the JVM's
script (with `-Dorg.sqlite.lib.name=<file>` where its name isn't sqlite-jdbc's). Where the cache can't be written, as
under a read-only home, sqlite-jdbc writes its library out itself, as before.

On Neo4j and Memgraph the run ends without waiting for the driver's threads to stop: the driver's close waits 200 ms
for them to be quiet, after its connections are closed (#946).

## Tests

`./gradlew :drivine4j-cli:test` runs the CLI in process on SQLite in memory, with no container, the contract's
cases (`src/test/resources/cli/cli.yaml`, the spec's `cli/cli.yaml`, which `scripts/sync-cypher-spec.sh` copies at the
tag the root module's `src/test/resources/cypher/VERSION` names) that this build can run, and the Cypher spec's
`queries.yaml`, `writes.yaml`, `temporal.yaml` and `results.yaml` through the CLI with `--format json` (`CliSpec.kt`),
one run of the CLI a case, so each step gives the rows or the failure the spec says, with the root module's holds and
the CLI's own (`HELD_HERE`). A contract case's `before` runs seed the store it reads, and its `written` files are
checked once it has run; the graph is emptied before each case, and its indexes and constraints dropped through
Drivine's schema API (`StoreSchema`), and on SQLite each case has a file of its own. `ExportTest` checks `--export`'s
writing of values and names, its order, its spilled sort, and its transactions and `UNWIND`s past one of each, on SQLite. The tests against the other stores start containers and are opt-in: `CLI_STORE_TESTS=true`
runs them on Neo4j, Memgraph, FalkorDB and Postgres, and `ORACLE_TESTS=true` with it on Oracle. The Cypher spec's
cases run on Neo4j, Postgres, Oracle and SQLite, the stores the root module runs them on, and not on Memgraph or
FalkorDB, which it holds to no spec. One store's:

```
CLI_STORE_TESTS=true ./gradlew :drivine4j-cli:test --tests 'org.drivine.cli.CliPostgresTest'
```

`DRIVINE_CLI_BINARY`, the path of a built `drivine`, runs the same tests against it: each run is a process of the
binary, with the run's arguments, stdin and environment and nothing of the test's own environment (a contract case's
in an empty working directory of its own), and its stdout, stderr and exit code are checked. That's how CI tests the native binary:

```
DRIVINE_CLI_BINARY=$PWD/drivine4j-cli/build/native/nativeCompile/drivine CLI_STORE_TESTS=true \
  ./gradlew :drivine4j-cli:test --tests 'org.drivine.cli.CliPostgresTest'
```
