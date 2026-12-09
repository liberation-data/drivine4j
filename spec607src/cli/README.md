# The drivine CLI

`drivine` runs Cypher from a terminal, a file or a REPL against any store Drivine reaches: Neo4j, Memgraph, FalkorDB, Postgres, Oracle and SQLite. On a SQL store, Drivine compiles the Cypher to SQL. It reads cypher-shell's file format and prints values as cypher-shell prints them, so an `apoc.export.cypher` file (format `cypher-shell`) pipes straight in. Its flags, environment variables and exit codes are Drivine's own. A mode that takes cypher-shell's comes later: see [cypher-shell compatibility (later)](#cypher-shell-compatibility-later).

This page is the CLI's contract, and `cli.yaml` holds its cases. Every build of the CLI meets both:

- the native binaries, built with Oracle GraalVM, Mandrel and Liberica NIK alike;
- the jlink/jpackage build on a bundled OpenJDK;
- any later port, such as a Node single executable on Drivine for TypeScript.

The contract is versioned with this repo's tags, as the Cypher spec is.

The reference is cypher-shell 2026.10.1, as Neo4j 2026.10.1 ships it. `record-cypher-shell.py` checks what cypher-shell gives for the cases marked `cypherShell: true`, so where the CLI prints what cypher-shell prints, that is measured, not claimed.

## Running

```
drivine [flags] [cypher]
```

| Input | What runs |
|---|---|
| `cypher`, the one positional argument, or `-c CYPHER` | That text, as a file's text is run (see [Files](#files)), then exit. |
| `-f FILE`, `--file FILE` | The file's statements, then exit. |
| stdin, when it isn't a terminal or `--non-interactive` is given | Its statements, then exit. |
| none of these, stdin a terminal | The [REPL](#the-repl). |

Each statement runs in its own transaction, unless one that `:begin` opened is open, but for a schema command a store runs on its own (see [Files](#files)): `:commit` or `:rollback` closes it, and so may a failure (see [Failures and exit codes](#failures-and-exit-codes)).

Only one of `cypher`, `-c` and `-f` may be given, and only one positional argument. Given two, the CLI refuses them as a bad invocation (see [Failures and exit codes](#failures-and-exit-codes)). Given one, stdin isn't read.

## Connecting

### The address

`-a ADDRESS` or `--address ADDRESS`, then `DRIVINE_ADDRESS`, then the profile's `address`, names the store, as a URI:

| Store | Address |
|---|---|
| Neo4j | `neo4j://host:port`, `bolt://host:port`, and their `+s` and `+ssc` forms, as cypher-shell takes them |
| Memgraph | `memgraph://host:port`, or a `bolt://` address with `--type memgraph` |
| FalkorDB | `falkordb://host:port` |
| Postgres | `postgresql://host:port/database` (`postgres://` too), or with no `/database` |
| Oracle | `oracle://host:port/service`, or with no `/service` |
| SQLite | `sqlite:path`, or `sqlite::memory:` |

- **`--type TYPE`** names the store where the address leaves it open. The types are `neo4j`, `memgraph`, `falkordb`, `postgres`, `oracle` and `sqlite`. Only a `bolt://` address, in any of its forms, leaves the store open: with no type it is Neo4j. Every other scheme names its store, and a type the scheme contradicts, as `--type neo4j` with `postgresql://`, is refused as a bad invocation. So is an address whose scheme isn't in the table.
- **With no address** from any of these, there is no default: the CLI refuses the invocation, as a bad one, and says to give `-a`, `DRIVINE_ADDRESS` or a profile.

### The database and the graph

The database and the graph are kept apart. `-d DATABASE` or `--database DATABASE`, then `DRIVINE_DATABASE`, then the profile's `database`, names the database. `-g GRAPH` or `--graph GRAPH`, then `DRIVINE_GRAPH`, then the profile's `graph`, names the graph. Each store takes them as this table says:

| Store | `--database` | `--graph` |
|---|---|---|
| Neo4j, Memgraph | The database, by its name. | Refused. |
| FalkorDB | Refused. | The graph, by its name. |
| Postgres | The database. A database named in the address wins. | The Drivine graph within the database. |
| Oracle | The service, by its name. A service named in the address wins. | The Drivine graph. |
| SQLite | Refused: `-a sqlite:path` names the file. | The Drivine graph. |

A refused one is refused however it is given, as a flag, an environment variable or a profile's key, as a bad invocation. Where no graph is given, FalkorDB and the SQL stores use Drivine's default graph.

### The user and the password

**The user** comes from `-u USER`, `--user USER` or `--username USER`, then the address's user, as below, then `DRIVINE_USER`, then the profile's `user`.

**The password** comes from the first of these that gives one:

1. `DRIVINE_PASSWORD`.
2. The profile's `password`.
3. A prompt, when stdin is a terminal. The prompt doesn't echo.

When none of these gives a password and stdin isn't a terminal, nothing prompts, as in cypher-shell: the CLI connects with no password, and with no user if none is given, and a store that needs them refuses them, which fails as a connection does, with exit code 3. Where a store needs no password, as SQLite needs none, none is asked for.

A password is never taken on the command line. `-p` and `--password` are refused as a bad invocation, with one line on stderr: `drivine: a password on the command line shows in ps and in your shell history; use DRIVINE_PASSWORD, a profile or the prompt.` An address given with `-a` that holds a password, as `postgresql://user:secret@host/db` does, is refused so too, with the same line. A user in an address (`postgresql://user@host/db`) is taken, after `-u`. An address that holds a password may come from `DRIVINE_ADDRESS` or a profile, which are kept off the command line, and its password then comes after `DRIVINE_PASSWORD`, as a profile's does.

### Profiles

`~/.drivine.yml` and `./.drivine.yml` hold named profiles. `--profile NAME` picks one. With no `--profile`, the CLI uses the profile named by the file's `default:` key, if it has one. A profile in `./.drivine.yml` replaces the one of the same name in `~/.drivine.yml`, as a whole, and its `default:` replaces `~/.drivine.yml`'s.

```yaml
default: local
profiles:
  local:
    address: "postgresql://localhost:5432/graphs"
    user: "drivine"
  prod:
    address: "oracle://db.example.com:1521/FREEPDB1"
    user: "graph"
    password: "…"
```

A profile's keys are `address`, `type`, `database`, `graph`, `user` and `password`. Any other key is refused, as a bad invocation.

A profile may hold the password, as `~/.pgpass` may. The CLI refuses to read a profile file that holds a `password` and that its group or others can read: it says so on stderr, names the file, gives the fix, `chmod 600 <file>`, and exits as a bad invocation does. On Windows, where a file has no such modes, it doesn't check.

Flags and environment variables override the profile, key by key. So `DRIVINE_PASSWORD` comes before the profile's `password`, as [the password's order](#the-user-and-the-password) says. A user or a database that the profile's `address` names is the address's, not a key's, and comes where [the user's order](#the-user-and-the-password) and [the table](#the-database-and-the-graph) put an address's: before `DRIVINE_USER` and `DRIVINE_DATABASE`. A `--profile` or a `default:` that names no profile is refused, as a bad invocation.

## Flags

| Flag | What it does |
|---|---|
| `-c CYPHER` | The Cypher to run, as the positional argument is: see [Running](#running). |
| `-f FILE`, `--file FILE` | The file to run: see [Files](#files). |
| `-a ADDRESS`, `--address ADDRESS` | The store's address: see [The address](#the-address). |
| `--type TYPE` | The store's type, where the address leaves it open. |
| `-d DATABASE`, `--database DATABASE` | The database: see [The database and the graph](#the-database-and-the-graph). |
| `-g GRAPH`, `--graph GRAPH` | The graph: see [The database and the graph](#the-database-and-the-graph). |
| `-u USER`, `--user USER`, `--username USER` | The user: see [The user and the password](#the-user-and-the-password). |
| `--profile NAME` | The profile to connect with: see [Profiles](#profiles). |
| `-P PARAM`, `--param PARAM` | A parameter: see [Parameters](#parameters). It may be given more than once. With `--export`, it binds a `$name` in `--export-where`. |
| `--format FORMAT` | `auto`, `table`, `plain`, `json` or `csv`. The default is `auto`. See [Output](#output). With `--export`, a bad invocation: see [Exporting](#exporting). |
| `--sample-rows N` | For `table`, the number of rows sampled to size its columns: see [Output](#output). The default is 1000. N is a whole number, 1 or more: any other is a bad value. |
| `--wrap {true,false}` | For `table`, whether a value wider than its column wraps onto lines of its own, or is cut: see [Output](#output). The default is `true`. Any value but `true` or `false` is a bad value. |
| `--continue` | Keeps going past a failed statement or command: see [Failures and exit codes](#failures-and-exit-codes). With `--export`, a bad invocation: see [Exporting](#exporting). |
| `--explain`, `--explain=sql`, `--explain=plan` | Prints what each statement would run, and runs none: see [Explaining](#explaining). |
| `--export` | Writes the graph as Cypher, as `apoc.export.cypher` does, and runs no statement: see [Exporting](#exporting). |
| `--export-where PREDICATE` | With `--export`, the nodes to write: those `n` for which the Cypher predicate is true. An empty value, or one of spaces alone, is a bad value. |
| `-o FILE`, `--output FILE` | With `--export`, the file to write it to, in place of stdout. An empty value is a bad value. |
| `--non-interactive` | No REPL, even on a terminal: see [The REPL](#the-repl). |
| `--history FILE` | The REPL's history file, or `in-memory` or `disable`. The default is `~/.drivine/history`. Outside the REPL it is taken and does nothing. An empty value is a bad value. |
| `--idle-timeout T` | Leaves the REPL after T without input (later: see [The REPL](#the-repl)), given as `<hours>h<minutes>m<seconds>s`, as in `1h30m`. |
| `--transaction-timeout T` | Times out a transaction after T, given as `--idle-timeout` gives it, where the store can time out a transaction. |
| `--log`, `--log=FILE` | Logs to stderr, or with `=FILE` to the file. The argument after `--log` is never its file. |
| `-v`, `--version` | Prints `drivine <version>` and exits with 0. |
| `--driver-version` | Prints the drivers' versions, one per line, and exits with 0. |
| `-h`, `--help` | Prints the usage and exits with 0. |

`-p` and `--password` are refused, as [The user and the password](#the-user-and-the-password) says. Any other flag is unknown, and so is a cypher-shell flag that isn't in this table, until the [compatibility mode](#cypher-shell-compatibility-later) takes it. A refused or unknown flag is a bad invocation. The message names the flag and points to `--help`, except for `-p` and `--password`, whose message is the one line that section gives.

## Files

A file, stdin and the positional argument are read alike, but for a byte-order mark, as below.

**Statements.** The text is split into statements on `;`. A `;` doesn't split inside these:
- a string in `'…'` or `"…"`, where `\` escapes the character after it;
- a name in backticks;
- a `//` comment, to the end of its line;
- a `/* … */` comment.

A line may end in `\r\n` as well as `\n`: the `\r` is not part of a command. One UTF-8 byte-order mark (U+FEFF) at the very start of a `-f` file, stdin or a `:source` file is not part of the text, as an editor on Windows may write one: so a command on the first line is still a command. A U+FEFF anywhere else, at the start of the positional argument or `-c` too, is a character of the text, as any other is. A statement that is only spaces and comments isn't run. The text after the last `;` is run too, as long as it is more than spaces and comments.

**Commands.** A line whose first character after any spaces is `:` is a command, where a statement would start: not inside a string, a comment, or a statement that no `;` has ended yet. It runs on its own, and needs no `;`:

| Command | What it does |
|---|---|
| `:begin` | Opens a transaction, which the statements after it run in. Inside one, it fails as a command does. |
| `:commit` | Commits it. With no transaction open, it fails as a command does. |
| `:rollback` | Rolls it back. With no transaction open, it fails as a command does. |
| `:param NAME => EXPRESSION` | Sets a parameter, as `-P` does. |
| `:param {NAME: EXPRESSION, …}` | Sets the parameters named. |
| `:params` | Prints the parameters to stdout as a map over several lines: `{`, then each `name: value` on a line of its own, indented two spaces, with `,` after each but the last, then `}`. A text is in `'…'`, not `"…"` as `plain` prints it. A map's parameters print in the order the store gives its keys, as **Order** in [Output](#output) says. |
| `:params clear` | Clears them. |
| `:use DATABASE` | Moves to another database, as `--database` names one in [the table](#the-database-and-the-graph), but over a database or a service the address names: see [Moving to another database](#moving-to-another-database). Where `--database` is refused, it fails as a command does. |
| `:use` | Moves to the store's default database, as connecting with none named, in the address or with `-d`, would. |
| `:source FILE` | Runs a file's statements in place. A relative path is read from the working directory. A file that can't be read fails as a statement does, with exit code 1. |
| `:exit`, `:quit` | Stops reading. |
| `:help` | Lists the commands. |

Any other command fails as a statement fails, and prints `Could not find command :nope, use :help to see available commands` to stderr, `:nope` being the command, as cypher-shell does.

If the input ends inside a transaction, the transaction is rolled back, as cypher-shell does. The run doesn't fail for it.

FalkorDB has no multi-statement transactions, so no transaction is ever open there. There `:begin` prints one line to stderr, `FalkorDB has no multi-statement transactions; each statement runs and commits on its own`, and the run goes on, each statement committing as it runs. A `:begin` after another, as in an `apoc.export.cypher` file's batches, warns again and doesn't fail. `:commit` does nothing. `:rollback` fails as a command does, with a message on stderr and exit code 1, since nothing can be rolled back. An input that ends after `:begin` with no `:commit` rolls nothing back there, and doesn't fail.

A schema command, as `CREATE INDEX`, `CREATE CONSTRAINT`, `DROP CONSTRAINT` or `CALL db.awaitIndexes(…)`, may come inside a transaction, as the first batch of an `apoc.export.cypher` file does. Neo4j runs it in the transaction. Postgres, Oracle and SQLite can't, since Drivine applies a schema command on connections of its own. There, a schema command between `:begin` and `:commit` that comes before any statement of that transaction that isn't a schema command, a `:param` and an `EXPLAIN` statement being ones, runs and commits on its own as it comes, and `:rollback` doesn't undo it. The first such command in a run prints one line to stderr, `Postgres can't run a schema command in a transaction; it runs and commits on its own`, with the store's name. A schema command after another statement of the same transaction fails as a statement does, as Neo4j fails a schema command after a write: stderr gets `Postgres can't run a schema command after another statement of a transaction`, with the store's name. A schema command that runs on its own leaves the transaction open, unless it fails, as [Failures and exit codes](#failures-and-exit-codes) says of a statement, and the statements after it run in it.

Memgraph and FalkorDB take few of Neo4j's schema commands as Neo4j writes them, so the CLI translates those an `apoc.export.cypher` file writes into each store's own form, as Drivine's schema API makes an index or a constraint there:

| Neo4j's form | Memgraph | FalkorDB |
|---|---|---|
| `CREATE [RANGE] INDEX [name] [IF NOT EXISTS] FOR (n:L) ON (n.p)`, and Neo4j 4's `CREATE INDEX ON :L(p)` | `CREATE INDEX ON :L(p)` | `CREATE INDEX FOR (n:L) ON (n.p)` |
| `CREATE CONSTRAINT [name] [IF NOT EXISTS] FOR (n:L) REQUIRE (n.p) IS UNIQUE`, APOC's `UNIQUE IMPORT` one among them, and Neo4j 4's `CREATE CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE` | `CREATE CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE` | the index above, then `GRAPH.CONSTRAINT CREATE <graph> UNIQUE NODE L PROPERTIES 1 p` |
| `DROP INDEX name [IF EXISTS]` | `DROP INDEX ON :L(p)` | `DROP INDEX FOR (n:L) ON (n.p)` |
| `DROP CONSTRAINT name [IF EXISTS]` | `DROP CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE` | `GRAPH.CONSTRAINT DROP <graph> UNIQUE NODE L PROPERTIES 1 p`, then the index under it |
| `CALL db.awaitIndexes(…)`, `CALL db.awaitIndex(…)` | nothing | nothing |

- **Several properties.** An index or a uniqueness constraint on several properties, as `FOR (n:L) ON (n.a, n.b)` and `REQUIRE (n.a, n.b) IS UNIQUE`, is translated alike, to `CREATE INDEX ON :L(a, b)` and `ASSERT n.a, n.b IS UNIQUE` on Memgraph, and to an index on each property and `PROPERTIES 2 a b` on FalkorDB.
- **On its own.** Each runs on its own, outside any transaction, and commits as it runs: on Memgraph inside `:begin` by the rule above. An index is built before its command ends, so `db.awaitIndexes` has nothing to wait for.
- **Names.** Neither store keeps an index's or a constraint's name, so a `DROP` by name finds the item it names, where the store has it, as: the item a `CREATE` of this run made under that name, the name it gave or, where it gave none, the schema API's; APOC's `UNIQUE_IMPORT_NAME`, its constraint on `` `UNIQUE IMPORT LABEL`.`UNIQUE IMPORT ID` ``; or one whose schema API name it is, as `Person_name_unique` for a uniqueness constraint on `Person(name)` and `Movie_title_range` for an index on `Movie(title)`, which is how [Exporting](#exporting) names one. Where it finds none, the `DROP` does nothing with `IF EXISTS`, and is sent to the store as it is without it. A `DROP INDEX` that names a constraint, or a `DROP CONSTRAINT` that names an index, fails as a statement does.
- **Failures.** A `CREATE` of an index or a constraint the store has already, of the same kind on the same label and properties, does nothing with `IF NOT EXISTS`, and fails as a statement does without it, as on Neo4j; so does a `CREATE` under a name that this run gave another item the store still has. A name whose item is gone, dropped by any name or form, can be given again. A uniqueness constraint that nodes already break fails as a statement does. None of these is skipped.
- **FalkorDB's constraint** stands on an index of its properties, which the CLI makes first and drops with it, as Neo4j drops a constraint's own index. `GRAPH.CONSTRAINT` names a property by a plain name alone, letters, digits and `_`, not starting with a digit (FalkorDB/FalkorDB#551). A uniqueness constraint on any other property is made as its index alone, and stderr gets `FalkorDB can't make a uniqueness constraint on a property whose name isn't a plain name, so only its index is made: ` and its label and properties, as `on Odd(a key)`. APOC's `UNIQUE IMPORT` constraint is one, on `UNIQUE IMPORT ID`, and is made as its index alone with no line on stderr: the export gives each node an id of its own, so its index, which the replay's lookups read, is all the replay needs. Its `DROP CONSTRAINT UNIQUE_IMPORT_NAME` drops that index.

So an export replays onto Memgraph and FalkorDB with its indexes and uniqueness constraints in force, and with nothing skipped.

Any other schema command in Neo4j's form, as a full-text, vector, text or point index, an existence or a key constraint, one on a relationship, and Neo4j 4's `DROP … ON` on FalkorDB, is sent to the store as it is: on Memgraph, which can't run one in a transaction either, by the rule above. So on Memgraph one after another statement of a transaction fails, and isn't skipped. Where the store refuses it, but for the user's permission, which fails as a statement does, it is skipped, and the run goes on as though it had run: stderr gets `Memgraph refused a schema command, which is skipped: ` with the store's name and its message, and the exit code isn't changed by it. Memgraph's own forms, as `DROP INDEX ON :L(p)`, are Neo4j's older ones, which the CLI reads as schema commands too, so on Memgraph they run on its own by the rule above. A statement the CLI doesn't read as a schema command runs as any statement does.

### Moving to another database

`:use NAME` moves the run to the database `NAME`, or on Oracle to the service `NAME`, on the same store, with the same user, password and graph, as cypher-shell's `:use` does. The name may be in backticks, where a doubled backtick stands for one, as Cypher reads a name (`` `a``b` `` is `` a`b ``), and one trailing `;` is ignored. The parameters set so far stay set. It prints nothing.

The CLI runs a statement that reads nothing on the database before it moves, so a database that isn't there, or that the user can't reach, fails `:use` as a statement fails, with the store's message and exit code 1, and the run stays on the database it was on. A database that is there but refuses that statement, as Neo4j's `system` database refuses a plain `RETURN 1`, still moves. On a SQL store, that statement makes Drivine's tables in a database that has none, as the first statement on any database does.

`:use` with no name moves to the store's default database, as connecting with none named, in the address or with `-d`, would: Neo4j's home database, Memgraph's, or the user's database on Postgres. Oracle has no default service, so there it fails as a command does.

Inside a transaction, `:use` fails as a command does, with `There is an open transaction. You need to close it before you can switch database.` on stderr, as cypher-shell says it, and the transaction stays open. On FalkorDB and SQLite, which name no database, it fails as a command does.

## Parameters

`-P` and `:param` take cypher-shell's two forms:
- `NAME => EXPRESSION`, as in `-P 'limit => 10'`;
- a map, as in `-P '{limit: 10, since: date("2024-01-01")}'`.

`-P NAME=EXPRESSION` is taken too, where the text doesn't start with `{` and the first `=` isn't the start of a `=>`: a text that starts with `{` is a map, even one holding a `=`, as `{url: 'a?b=c'}` does. Spaces around the `=`, as around a `=>`, are part of neither the name nor the expression, so `-P 'limit = 10'` is `limit`. A `-P` of none of these forms is a bad value, and so a bad invocation.

The expression is Cypher. It's evaluated by running `RETURN expression` on the store, so a parameter holds what the store gives for it. A parameter set later replaces an earlier one of the same name. A statement that uses a parameter that isn't set fails, on every store, as it does on Neo4j. A `-P` whose expression fails on the store fails as a statement does, with exit code 1, and no statement runs, with `--continue` too: the statements would run without the parameter.

## Output

`--format` takes five formats:

| Format | What it prints |
|---|---|
| `auto` | `table` when stdout is a terminal, `plain` when it isn't. This is the default. |
| `table` | Each result as a table, then its count of rows and how long it took, then the store's counts of what it wrote, as cypher-shell's `verbose` prints them. A result with no columns, such as a write with no `RETURN`, prints no table. |
| `plain` | Each result's columns, `, ` between them, then a line per row, with the values printed as cypher-shell prints them. A result with no rows prints nothing. |
| `json` | One line per statement, compact: `{"columns":[...],"rows":[[...],...]}`. Values are written as the spec's files write them, with NaN and the infinities as `{"$float":"NaN"}` and the others, and a float as `plain` prints it: `2.0`, not `2`, and `1.0E10`. A whole number is written exactly, past 2^53 too. A text's characters are written as they are, escaped only where JSON requires it: `\"`, `\\`, `\b`, `\f`, `\n`, `\r` and `\t` in their short forms, and any other control character as `\u00XX`. A temporal value is its ISO 8601 text, as `plain` prints it, as a JSON string. A node is `{"$t":"node","labels":[…],"properties":{…}}`, with its labels sorted, a relationship `{"$t":"relationship","type":…,"properties":{…}}`, and a path `{"$t":"path","nodes":[…],"relationships":[…],"forward":[…]}`, its nodes and relationships in the order it walks them, and `forward[i]` true where `relationships[i]` goes from `nodes[i]` to `nodes[i + 1]`, false where it goes the other way, one for each relationship. None holds the store's ids. `$t` is the kind, in the words of the spec's typed output (liberation-data/drivine-cypher-spec#161), so a program tells a node from a map without guessing: a map of the user's own that has a `$t` key is written inside one, `{"$t":"map","v":{…}}`, in a list or a map too, and so are a node's or a relationship's `properties` that have one; any other map is written as it is. That is the output's own form: `results.yaml` writes the same map as `{$map: {…}}`, the spec's notation for its cases. |
| `csv` | Each result as RFC 4180 CSV, with a header row, and lines that end in `\n`. A text and a temporal value are their own characters, null is an empty field, and any other value is its compact JSON, as `json` writes it, so `2.0` is `2.0`. A field is in `"…"` only when it holds a `,`, a `"` or a line break. Results are separated by one empty line. A result with no columns, such as a write with no `RETURN`, prints nothing, not even its separator. |

**How `plain` and `table` print a value**, as cypher-shell does:

| Value | Printed |
|---|---|
| null | `NULL` |
| a boolean | `TRUE` or `FALSE` |
| a float | as Java's `Double.toString` writes it: always with a fraction, `2.0`, not `2`, which is a whole number; the fewest digits that read back as the same double; an exponent below 10^-3 and from 10^7, as in `1.0E10` and `1.0E-4`; and `-0.0` with its sign, where the store keeps it |
| a whole number | exactly, past 2^53 too |
| a text | in `"…"`, with each `"` escaped as `\"`. A `\` and a line break are printed as they are: `'a"b\\c'` prints as `"a\"b\c"`. |
| a list | `[1, "b"]` |
| a map | `{k: 2}` |
| a node | `(:Label {key: value})` |
| a relationship | `[:TYPE {key: value}]` |
| a temporal value | its ISO 8601 text, unquoted, as cypher-shell prints it: a date or a time as Java writes it, with a time's zero seconds left out (`01:02`, `2024-02-29T12:00`), and a duration as Neo4j writes one. A duration's months are written as years and months, its days as days, and its seconds as hours, minutes and seconds, each part with its own sign, a part that is zero left out, and `PT0S` for none: `P14M` is `P1Y2M`, `P2W` is `P14D`, `PT36H` stays `PT36H`, `-P1Y` is `P-1Y`, `PT-1.5S` stays `PT-1.5S`. A SQL store gives a temporal value from its tag, as a graph engine's driver gives one (drivine-cypher-spec#483), so it prints alike there. Memgraph and FalkorDB hold durations in forms of their own, which no case records. |
| a path | its nodes and relationships, as in `(:A)-[:R]->(:B)<-[:S]-(:C)`: `-[…]->` for a relationship walked along its direction, `<-[…]-` for one walked against it |

**Order.** A map's keys, and a node's or a relationship's properties, print in the order the store gives them, in every format, as cypher-shell prints them. Neo4j gives `{b: 1, a: 2, aa: 3}` as `{aa: 3, a: 2, b: 1}`, where the SQL stores keep a map's keys in the order they were written (the spec's "Map key order"), so no case compares two keys' order but `:params`' `a` before `b`, which every store gives in that order.

**Text and lines.** Every format writes UTF-8 and ends each line with `\n`, on Windows too.

**Labels.** A node's labels print sorted, in every format, as `results.yaml` writes them, so a node reads the same on every store. On a SQL store, the CLI reads a node's labels and a relationship's type along with their properties, through a library's call that gives a result's typed values (see `results.yaml`) rather than `PersistenceManager.query`, which gives only the properties, and prints them as it would on Neo4j. A SQL store refuses a path (liberation-data/drivine-cypher-spec#163).

**`table`'s timing line**, `ready to start consuming query after N ms, results consumed after another M ms`, varies from run to run. Cases don't compare it.

**`table`'s tables.** A column is as wide as the widest of its name and its values, in the first `--sample-rows` rows, each value as `plain` prints it, and each cell has a space either side and `|` between it and the next. A width counts Unicode code points, so `é` is one, and a value that holds a line break is as wide as its widest line. Where the result has more rows than were sampled, a column whose sampled values are all numbers is at least 19 wide, as cypher-shell makes it, to leave room for the numbers it didn't sample. The lines above and below the header and below the last row are one `+`, then `-` across the whole row, then one `+`, with no `+` between columns: `+-----------+` over `| x   | s   |`. An empty line follows the table, then its count of rows, `1 row` or `3 rows`.

A value wider than its column, as one in a row after the sample may be, or one that holds a line break, is shown as `--wrap` says. With `--wrap true`, the default, it is cut into pieces as wide as the column, a line break ending a piece too, and each piece after the first goes on a line of its own, where that cell starts with `\` in place of `|` and a cell of the row with no piece left is blank. With `--wrap false` it is its first line, cut to the column's width less one, then `…`, on one line. No width limits a table where stdout isn't a terminal. These are cypher-shell's `verbose` tables, as cypher-shell 2026.10.1 was recorded giving them.

**Counts.** `table` prints the store's counts of what a statement wrote where the store gives them, on one line after its count of rows: each kind that isn't zero, `, ` between them and the line's first letter in upper case, nodes created, nodes deleted, relationships created, relationships deleted, properties set, labels added and labels removed in that order, as in `Created 2 nodes, deleted 2 nodes, created 1 relationship, deleted 1 relationship, set 1 property, added 2 labels` and `Created 1 node, set 2 properties, added 2 labels, removed 1 label`. An index or a constraint is one per statement: `Added 1 index`, `Removed 1 index`, `Added 1 constraint`, `Removed 1 constraint`. These are the wordings cypher-shell was recorded giving; its plurals of relationships, labels removed, indexes and constraints, and its order for indexes and constraints beside the other kinds, aren't recorded. A SQL store that gives none prints none.

**Errors** go to stderr. Each is the store's message, or Drivine's own: a refusal by the compiler, a failure to connect, a bad flag. A case compares Drivine's own messages, but not the store's.

## Explaining

`--explain` prints, for each statement, what the store would run, and runs none. It prints the same in every format. It still connects: to evaluate each `-P` and `:param` expression, as [Parameters](#parameters) says, and to ask the store for a plan. Each statement's explanation ends in one line, `-- parameters: ` and the Cypher parameters the statement uses, by their names, in the order it first uses them, as compact JSON, written as `json` writes values. A parameter that is set but not used isn't printed, nor one that is used but not set, which has no value, and a statement that uses none prints `{}`. These are the statement's own parameters, not the values the SQL binds.

`--explain` takes a value after `=`, and only there, as `--explain plan` would read `plan` as the statement:

| | On a SQL store | On a graph engine |
|---|---|---|
| `--explain`, `--explain=sql` | The SQL the statement compiles to, which may run over several lines, then the parameters' line. | The store's plan, then the parameters' line. |
| `--explain=plan` | The SQL, then the store's plan of it, then the parameters' line. | As `--explain`: the plan is all there is. |

Any other value is a bad value, and a bad invocation.

**The SQL** is what an application's query compiles to; the CLI's own output adds typed reads (#162). The SQL is the compiler's, and cases don't compare it.

**The plan** is one line, `-- plan:`, then each line of the plan as the store gives it, each after `-- ` and with no space at its end, so a blank line of the plan is `--`, so that a SQL store's whole explanation is still SQL a client can run:

| Store | The plan |
|---|---|
| Neo4j | The driver's plan: one operator a line, its name without the planner's `@neo4j`, then its details where it has them, after two spaces, indented by two spaces for each level below the first. |
| Memgraph | The rows of its `EXPLAIN`. |
| FalkorDB | The lines of its `GRAPH.EXPLAIN`. |
| Postgres | The rows of its `EXPLAIN`. |
| Oracle | The lines `DBMS_XPLAN.DISPLAY` gives after `EXPLAIN PLAN`. |
| SQLite | The `detail` of each row of its `EXPLAIN QUERY PLAN`, indented by two spaces for each level below the first. |

A plan's text is the store's, and changes with its version and its data, so cases check only its shape. A statement has one plan, of all the SQL it compiles to. Where the store can't plan that, as Oracle can't plan a PL/SQL block and no store plans more than one statement at once, the plan is one line, `-- plan: none (` and why `)`, and the run goes on.

**A statement that starts with `EXPLAIN`**, in any case and as a word of its own, after any spaces and comments, is explained as `--explain=plan` explains it, without the word, whatever the flags, and isn't run: the statements around it run as they would, but that between `:begin` and `:commit` it is a statement of the transaction, as [Files](#files) says of a schema command after one. On a graph engine, the CLI asks the store for the plan, as it does for `--explain`, and doesn't print the store's empty result.

**`PROFILE`**, which runs a statement and gives its plan with what each step did, comes later. Until then a statement that starts with `PROFILE` runs as the store runs it, and prints what the store gives.

## Exporting

`--export` writes the graph, or part of it, as Cypher in the shape `apoc.export.cypher` writes with `format: 'cypher-shell'`, `batchSize: 1000` and `useOptimizations: {type: 'UNWIND_BATCH', unwindBatchSize: 100}`, so `drivine -f` replays it onto any store, and cypher-shell onto Neo4j. It runs no statement: given with a statement, `-c`, `-f` or `--explain`, it is a bad invocation, and stdin isn't read. Given with `--format`, whatever its value, it is a bad invocation, with one line on stderr, `drivine: --format can't be given with --export, which always writes Cypher text.`; given with `--continue`, likewise, with `drivine: --continue can't be given with --export, which runs no statements.` `-P` and `--param` are taken, as [Parameters](#parameters) says: each is evaluated before the export, a `$name` in `--export-where` is bound to the parameter of that name as in a statement, and one that isn't set fails the predicate as it fails a statement. A `-P` whose expression fails fails the export, with exit code 1, whether or not `--export-where` uses it. The export goes to stdout, or with `-o FILE` (`--output FILE`) to the file, made or replaced; `-o` and `--export-where` without `--export` are bad invocations, and so is an `-o` file that can't be written, as one in a directory that doesn't exist.

The shape below was recorded from APOC 2026.10.1 on Neo4j 2026.10.1, and the export differs from APOC's only where APOC's text depends on the store's own order or ids, loses an index or a name, or holds what only Neo4j reads: see [Where it differs from APOC](#where-it-differs-from-apoc).

**What it holds.** Every node, or with `--export-where PREDICATE` each node `n` for which the Cypher predicate `PREDICATE` is true, as `n:Person AND n.managedBy = 'embabel'`; then each relationship both of whose ends it holds. Drivine's own nodes, the schema marker (`_DrivineSchema`) and the store's stamp (`DrivineStore`), are never held, nor is an index or a constraint on their labels or on `UNIQUE IMPORT LABEL`, nor a node that still carries `UNIQUE IMPORT LABEL`, as a replay cut short leaves them. A node's stamp (`__drivine.stamp`) is held as its properties hold it, so a replay writes it back and the graph comes back as it was. An export that holds no node and no index or constraint, as an empty graph's with none, is empty: nothing at all is written, and an `-o` file is made or replaced empty.

**Its order.** Texts are compared by their UTF-16 code units, here and wherever the export sorts. The nodes are ordered by their labels, sorted, compared as lists, name by name, a list before a longer one it begins, so a node with no labels comes first; then by the text of all their properties, the key (below) among them, written as one map as **Its values** says. Two nodes of the same labels and properties are ordered by the store's own ids, so where such nodes differ in their relationships, as two `:Tag` nodes with no properties tagging different nodes, which of them comes first, and so their places and the relationships' order, can differ from store to store and from one export to the next: the text then differs only in those places and that order, and replays to the same graph. A total order that no store's ids decide would need a canonical form of the graph, which costs far more than an export should; a node with a property of its own that no other node of its labels shares, as an id, never ties. A node's place is its index in that order, from 0. The relationships are ordered by their start's place, their type, their end's place and the text of their properties written as a map.

**Its shape.** Four parts, in that order, their statements in transactions that `:begin` and `:commit` open and close, each on a line of its own, and every line ending in `\n`:

1. **The schema.** One `:begin`, then a line for each item, then `:commit`:
   - first, for each full-text and vector index the store has (on a label a held node carries, with `--export-where`), a comment on its own line, `// not exported: full-text index doc_text on Doc(text); make it again after the import` or `// not exported: vector index doc_embedding on Doc(embedding); make it again after the import`, the index's name (see **Its names**), its labels joined by `|` and its properties by `, `, in the order the index lists them, each as it is, with no backticks; the comments are sorted by their text. APOC writes these indexes as `CREATE FULLTEXT INDEX …` and `CREATE VECTOR INDEX …`, the latter with no dimensions or similarity function, and a store's own DDL for them doesn't replay through Neo4j's, so the export names them rather than write them, and the import loses no index unknowingly;
   - then each range index on one property of a label, with no name, as `CREATE RANGE INDEX FOR (n:Movie) ON (n.title);`, sorted by their text, but for one on the label and property of a uniqueness constraint, as Neo4j makes for each, which the constraint makes again;
   - then each uniqueness constraint on one property of a label, with its name (see **Its names**), as `CREATE CONSTRAINT person_name FOR (node:Person) REQUIRE (node.name) IS UNIQUE;`, sorted by their text;
   - last, where any node is written by its place, ``CREATE CONSTRAINT UNIQUE_IMPORT_NAME FOR (node:`UNIQUE IMPORT LABEL`) REQUIRE (node.`UNIQUE IMPORT ID`) IS UNIQUE;``.

   A whole graph's export holds every such index and constraint the store has; `--export-where`'s, those on a label a held node carries. Other indexes and constraints, as those on a relationship type or on two properties, aren't written. A store that lists no such item gives the import constraint alone. After the part's `:commit`, outside any transaction, comes `CALL db.awaitIndexes(300);`: always for a whole graph, and for `--export-where` only where the part holds a comment, an index or a constraint besides the import constraint. A part with nothing to hold isn't written.
2. **The nodes.** Taken in their order, in transactions of up to 1000 nodes, each its own `:begin` and `:commit`. Within one, the nodes are gathered into groups of the same labels and the same key property (below), or none, the groups in the order of their first node, and each group is written in `UNWIND` statements of up to 100 nodes, over two lines:

   ```
   UNWIND [{_id:0, properties:{born:1964, name:"Bob"}}, {_id:1, properties:{}}] AS row
   CREATE (n:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row._id}) SET n += row.properties SET n:Actor:Person;
   ```

   `_id` is the node's place. A node with no labels has no ` SET n:…`. A node that carries a label with a uniqueness constraint on one property, and has that property, is written by that property, its key, instead of its place, as APOC writes it, and the key is left out of its `properties`. Where it carries two such labels, which no case holds, the first of them, sorted, gives the key, for its row, its `CREATE` and its relationships' `MATCH`; where one label has two such constraints, the one on the first property, sorted, gives it. Its other labels, sorted, follow `SET n:`:

   ```
   UNWIND [{name:"Ada", properties:{}}, {name:"Bob", properties:{}}] AS row
   CREATE (n:Person{name: row.name}) SET n += row.properties;
   ```
3. **The relationships.** Likewise in transactions of up to 1000, gathered into groups of the same type and, at each end, the same labels, the node's own and not those it is matched by, and the same key, or none, in `UNWIND` statements of up to 100, over four lines, each end matched as it was written:

   ```
   UNWIND [{start: {_id:3}, end: {_id:1}, properties:{stars:5}}] AS row
   MATCH (start:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row.start._id})
   MATCH (end:`UNIQUE IMPORT LABEL`{`UNIQUE IMPORT ID`: row.end._id})
   CREATE (start)-[r:LIKES]->(end) SET r += row.properties;
   ```

   An end written by its key is `{name:"Ada"}` in the row, matched by `MATCH (start:Person{name: row.start.name})`.
4. **The cleanup**, where any node is written by its place: ``MATCH (n:`UNIQUE IMPORT LABEL`)  WITH n LIMIT 1000 REMOVE n:`UNIQUE IMPORT LABEL` REMOVE n.`UNIQUE IMPORT ID`;``, with two spaces before `WITH`, as APOC writes it, in a transaction of its own, once for each 1000 such nodes or part of 1000; then `DROP CONSTRAINT UNIQUE_IMPORT_NAME;` in a transaction of its own.

**Its names.** An index or a constraint is written with the name it was made with. On Neo4j that is its name, but for one Neo4j made itself, as it does for a statement that gives none: `constraint_` or `index_` and hex digits, as `constraint_43bf92ef`. On a SQL store, whose record of the item has the schema API's name, it is the first of the record's aliases, the names its statements gave it (see `schema.yaml`), sorted, or the record's name where it has none. Memgraph keeps no name for a constraint. An item with no such name is written with the name the schema API gives it, its label, its properties and its kind's `unique`, `fulltext` or `vector` joined by `_`, as `Person_name_unique` and `` `Odd Label_a key_unique` ``, so a constraint made with no name is written alike from every store. Two such names can be the same, as label `A_b` with property `c` and label `A` with property `b_c` both give `A_b_c_unique`; what the export writes and replays then is undefined, and no case holds it. APOC writes the name Neo4j made.

**Its values.** A map is written `{key:value, …}`, with no space after a key's `:` and `, ` between entries, but for a relationship's row, whose `start: ` and `end: ` have one, as above. A node's and a relationship's properties are written sorted by their keys, by their UTF-16 code units. A map value, where a store holds one, is written with its keys sorted likewise; a row's own keys, `_id` or the key, `start`, `end` and `properties`, keep the order shown above. A key, a label, a type and a constraint's name are written as they are where they are a Java identifier with no `$` in it, as Java 21's `SourceVersion.isIdentifier` reads one, so `born`, `_under`, `ünï` and a keyword as `class` are, and in backticks otherwise, as `` `__drivine.stamp` ``, `` `key with space` `` and `` `1digit` ``, each backtick in one doubled and nothing else changed. A value is written as a Cypher literal, as APOC writes it:

- a text in `"…"`, `""` when empty, with only `\` written `\\`, `"` written `\"`, and a line feed, a carriage return and a tab written `\n`, `\r` and `\t`: every other character is written as it is, `'`, U+2028 and other control characters among them;
- a whole number as it is, past 2^53 too;
- a float as Java's `Double.toString` writes it, as `plain` prints one (`2.0`, `1.0E10`, `1.0E-7`, `0.30000000000000004`, `-0.0`), and NaN and the infinities as `NaN`, `Infinity` and `-Infinity`, which Neo4j's Cypher reads as floats;
- a truth value as `true` or `false`, and a list as `[1.5, 2.0]`, `, ` between its items, each written as its own kind is, a list of mixed kinds too, as `[1, "a", 2.0]`, and `[]` when empty;
- a temporal value as its function of its ISO 8601 text in `'…'`: `date('2024-02-29')`, `localtime('01:02:03.5')`, `time('12:34:56+01:00')`, `localdatetime('2024-02-29T12:00:00')`, `datetime('2024-02-29T12:34:56.789+05:30')`, `datetime('2024-02-29T12:00:00Z')` and `duration('P1Y2M')`. Unlike `plain`, a time's seconds are always written, `00` too, and its fraction with as few digits as hold it; a year before 1 or past 9999 is written with its sign, as `date('-0001-01-01')` and `date('+10000-01-01')`; a datetime of a named zone is written with its offset and its zone, as `datetime('2024-02-29T12:00:00+01:00[Europe/Berlin]')`; and a duration is written as `plain` prints one (`P1Y2M`, `P14D`, `P-1Y`, `P1DT12H`, `PT0S`).

**The same on every store.** The export of a graph is the same text, byte for byte, from every store that holds it. What a store holds differently stays different: Neo4j keeps `-0.0` where the SQL stores hold `0.0`; NaN and the infinities are held only where `writes.yaml` ("NaN and the infinities written") says, so not on Postgres, and not NaN on SQLite; Neo4j keeps a datetime of a named zone, which a SQL store refuses to replay; Memgraph and FalkorDB hold fewer temporal kinds and less of a second (see `results.yaml`). An export of such a value replays onto the stores that hold it.

### Where it differs from APOC

APOC's text holds things that depend on the store, so two exports of one graph from two stores, or from one store before and after a replay, would differ. Where they do, the export writes one order instead; where APOC's text loses a name or an index, or holds what only Neo4j reads, the export writes what the table says; and it is otherwise APOC's text:

| APOC writes | The export writes |
|---|---|
| A node's internal id as its `_id`. | Its place, so the ids are 0, 1, 2… on every store, with gaps only where a node is written by its key. |
| A transaction's groups in a hash map's order. | The groups in the order of their first node or relationship. |
| A node's and a relationship's properties in the order the store gives them. | Sorted by their keys. |
| A node's labels after `SET n:` in a hash set's order. | Sorted. |
| Constraints in the order the store gives them. | Sorted by their text, as APOC sorts the indexes. |
| The name Neo4j made for an index or a constraint made with none, as `constraint_43bf92ef`. | The schema API's name, as **Its names** says, which every store gives alike. |
| Full-text and vector indexes as statements. | A comment naming each, as **The schema** says. |
| Every other index and constraint but the token lookup indexes, and a node of a label with a node key or a uniqueness constraint on two properties written by those. | Range indexes and uniqueness constraints on one property of a label alone, and such a node written by its place, unless another label gives it a key. |
| For a node of two labels with uniqueness constraints, both keys in its row, and the label from a hash map's order in its `CREATE` and its relationships' `MATCH`. | The first of the labels, sorted, and its key alone, everywhere. |
| A name in backticks with `\n`, `\t`, `\u0060` and other escapes in it turned into what they stand for, a pair of backticks left as it is and `\\` made `\`, so it comes back changed. | Each backtick doubled and nothing else changed, so the name comes back as it was. |

Replayed onto Neo4j with cypher-shell, an export gives the same graph, and an export of that gives the same text again, but for the comments, since the indexes they name weren't made. That was recorded with APOC's own export of the replayed graph, ordered as this table says.

**Failures.** A predicate that fails, a `-P` whose expression fails, or a store that fails a read, fails the export as a statement fails, with exit code 1, and leaves `-o`'s file as it was; a store that can't be reached exits with 3.

## Failures and exit codes

**Stopping.** By default, the CLI stops at the first statement or command that fails. With `--continue`, it runs everything and reports each failure as it comes.

**A failure inside a transaction**, with `--continue`: a statement that fails between `:begin` and `:commit`, or a `:param` whose expression fails there, rolls the transaction back and closes it, since a store's transaction may be unusable after a failed statement, as Postgres's is. The statements after it run on their own, each in its own transaction, so the `:commit` that would have ended it fails, as no transaction is open. A command that fails there without reaching the store, as `:nope`, a second `:begin`, a `:use` or a `:source` of a file that can't be read does, leaves the transaction open: an unknown command and such a `:source`, which [Files](#files) says fail as a statement does, fail so in what they print and in their exit code, not in this. Without `--continue`, the first failure stops the run, and the transaction is rolled back, as at an input's end. FalkorDB opens no transaction, so none of this applies there.

| Exit code | When |
|---|---|
| 0 | Everything ran. |
| 1 | A statement or a command failed. |
| 2 | The invocation is wrong: an unknown or refused flag, a bad value, two inputs, two flags that can't be given together, as `--export` with `--format`, `--continue` or a statement, no address, a `-f` file that can't be read, an `-o` file that can't be written, a bad profile. Nothing ran. The invocation is checked before the CLI connects, so it exits with 2, not 3, where the store can't be reached too. |
| 3 | The store can't be reached, or it refused the user and password. Nothing ran. |

Once connected, the REPL exits as [The REPL](#the-repl) says, not by this table, except that a `-P` whose expression fails exits with 1, as [Parameters](#parameters) says, before the REPL prints its starting lines.

The flags are read first, in the order given, and the first that ends the run ends it with nothing else checked: an unknown or refused flag, or a flag's missing or bad value, exits with 2, and `-h`, `--help`, `-v`, `--version` or `--driver-version` exits with 0. Only then are the rest checked, such as two inputs, the address and the profile, so `drivine --nope` names `--nope`, not the missing address.

A script that tests for non-zero works with these codes as with cypher-shell's, which exits with 1 for every failure.

## The REPL

The REPL starts when stdin is a terminal, no input was given, and `--non-interactive` wasn't set.

- **On starting**, it connects, so a store that can't be reached ends the run with exit code 3, printing its failure to stderr, with nothing else shown but a password's prompt, and then it prints three lines to stderr, as cypher-shell prints them to its terminal: `Connected to STORE at ADDRESS as user USER.`, with the store's name as [the address's table](#the-address) gives it, as `Postgres`, the address with any password and user left out, as `postgresql://host:5432/db` for `postgresql://user:secret@host:5432/db`, and ` as user USER` left out where there is no user, then `Type :help for a list of available commands or :exit to leave.`, then `Note that Cypher statements must end with a semicolon.`
- **The prompt** is `drivine@NAME> `, shown on the terminal, not on stdout, so that a piped stdout holds results alone, where NAME is the profile, or else the store's type. Inside a transaction it is `drivine@NAME# `. FalkorDB, which never has a transaction open, never shows `#`. A statement that runs over several lines shows `  > ` on each line after the first.
- **A statement** runs once a `;` ends it, outside a string, a name in backticks or a comment, as [Files](#files) splits them, and its result prints as it would from a file. Commands run at once. A failure prints its message and the REPL goes on, as a run does with `--continue`: a statement that fails inside a transaction rolls it back and closes it.
- **History** goes to `--history`'s file, `~/.drivine/history` by default, a relative path being the working directory's, made with its folder where they aren't there, and made readable by its owner alone (mode 0600), a file already there too, as a statement may hold what others shouldn't read. On Windows, where a file has no such modes, this is skipped, as for a profile. Where the file isn't a regular file of UTF-8 lines in the `MILLIS:TEXT` form below, such as a folder or a file of Cypher, or can't be made, made 0600, read or written, the history is kept for the session alone, with one line on stderr saying so. Each statement and each command is an entry, so a line of two statements makes two, though two in a row that are the same may be kept as one, as cypher-shell keeps them. Each entry is a line of its own, `MILLIS:TEXT`, the time it was entered in milliseconds since 1970, then the statement with its `;`, or the command, as typed, whether it runs or fails, with a backslash inside it written `\\`, a line break `\n` and a carriage return `\r`, as cypher-shell writes its history. Up and down step through it. `in-memory` keeps it for the session alone, and `disable` keeps none.
- **Leaving:** `:exit`, `:quit` or Ctrl-D leaves, printing an empty line and `Bye!` to stderr, and rolls back a transaction left open, as at an input's end. Ctrl-D with a statement half typed drops it and leaves. The exit code is 0, whatever failed in the session, as cypher-shell's is, except where a statement or command finds the store can't be reached: that prints its failure and ends the REPL with 3, with no try to connect again.
- **Ctrl-C** drops the statement being typed, prints `Interrupted (Note that Cypher statements must end with a semicolon. Type :exit to leave.)` to stderr, and shows the prompt again. While a statement runs, Ctrl-C ends the CLI, after the run's own cleanup, such as deleting `sqlite::memory:`'s file, with exit code 130 (128 and SIGINT's 2); cancelling a running statement and staying comes later.
- **`--idle-timeout`** comes later: until then it is refused, with the REPL or without it, as a bad invocation.

With no `--format`, the REPL's output is `auto`'s, which tests stdout, not stdin: `table` when stdout is a terminal, `plain` when it is piped or a file.

On Windows, where a pipe can look like a terminal, `--non-interactive` makes the CLI read stdin, as in cypher-shell.

A case can't drive the REPL, since a runner gives no terminal ([Cases](#cases)), so each implementation tests its REPL itself, on a terminal of its own making.

## cypher-shell compatibility (later)

The CLI reads cypher-shell's files and prints values as cypher-shell does, but its flags, environment variables and exit codes are Drivine's own. A mode that takes cypher-shell's, so that `alias cypher-shell=drivine` works and a script written for cypher-shell runs unchanged, is a later issue, [liberation-data/drivine4j#720](https://github.com/liberation-data/drivine4j/issues/720). What differs today:

- **Flag names.** `drivine` takes `--user` beside `--username`, and has `--graph`, `--type`, `--profile`, `--continue` and `--explain`, which cypher-shell doesn't. cypher-shell's `--uri`, `--debug`, `--encryption`, `--access-mode`, `--impersonate`, `--notifications`, `--enable-autocompletions`, `--error-format` and `--change-password` are unknown flags.
- **`-p` and `--password`.** cypher-shell takes a password on the command line. `drivine` refuses it.
- **Environment variables.** `drivine` reads `DRIVINE_ADDRESS`, `DRIVINE_USER`, `DRIVINE_PASSWORD`, `DRIVINE_DATABASE` and `DRIVINE_GRAPH`. It doesn't read cypher-shell's `NEO4J_ADDRESS`, `NEO4J_URI`, `NEO4J_USERNAME`, `NEO4J_PASSWORD`, `NEO4J_DATABASE` or `NEO4J_CYPHER_SHELL_HISTORY`.
- **The address.** With no address, cypher-shell connects to `neo4j://localhost:7687`. `drivine` refuses the invocation.
- **`--fail-fast` and `--fail-at-end`.** `drivine` stops at the first failure with no flag, as `--fail-fast` does, and `--continue` does what `--fail-at-end` does. `--fail-fast` and `--fail-at-end` are unknown flags.
- **`verbose`.** `drivine`'s `table` is cypher-shell's `verbose`, and prints the same. `auto` picks `table` where cypher-shell picks `verbose`, so it prints the same too.
- **Exit codes.** cypher-shell exits with 1 for every failure. `drivine` exits with 2 for a bad invocation and 3 for a store it can't connect to.
- **A node's labels.** cypher-shell prints them in the order Neo4j gives them. `drivine` prints them sorted, so `(:Q:P)` there may be `(:P:Q)` here. No case marked `cypherShell: true` holds a node of two labels.
- **`EXPLAIN`.** cypher-shell prints an `EXPLAIN`'s plan in its own form, which isn't recorded here. `drivine` prints it as [Explaining](#explaining) says, on every store, so no case marked `cypherShell: true` holds one.
- **The REPL.** `drivine` prints its starting lines, `Bye!` and Ctrl-C's line to stderr, where cypher-shell prints them to its terminal. Its starting line leaves out cypher-shell's `using Bolt protocol version …`, and its lines say "statements" and "leave" where cypher-shell's say "queries" and "exit the shell". Its history is in `~/.drivine/history`, not `~/.neo4j/.cypher_shell_history`.
- **`-d`, `:use` and `--graph`.** cypher-shell's `-d` and `:use` name a Neo4j database. `drivine`'s name the database or the service, and are refused on FalkorDB and SQLite. A graph is named with `--graph`, which cypher-shell doesn't have.

The cases marked `mode: cypher-shell` are the mode's tests. Each also marked `cypherShell: true` keeps its expected output, its exit code among it, as cypher-shell gives it. The runner gives them the store's user and password in `DRIVINE_USER` and `DRIVINE_PASSWORD`, as it gives every case, so the mode reads those before `NEO4J_USERNAME` and `NEO4J_PASSWORD`. `record-cypher-shell.py` checks every case marked `cypherShell: true` against cypher-shell, in either mode.

## Cases

`cli.yaml` holds the cases each build runs. A runner runs each one against every store the case names, giving the CLI that store's address and credentials. The address goes in `-a`, in its store's own scheme, as `memgraph://` for Memgraph, since a `bolt://` one with no `--type` is Neo4j, and the credentials in `DRIVINE_USER` and `DRIVINE_PASSWORD`, each unless the case gives that variable itself, even as null. In `args`, `env` and the texts of `files`, `$user` and `$password` stand for the store's. The runner empties the graph before each case, and its indexes and constraints with it, so a case's `before` runs start from an empty store, and runs each case in an empty directory of its own, with `HOME` another empty directory, and with no `DRIVINE_` or `NEO4J_` variable set but those it gives. It skips a case marked `mode: cypher-shell` until the [compatibility mode](#cypher-shell-compatibility-later) exists.

A store in `only` and `except` is `neo4j`, `memgraph`, `falkordb`, `postgres`, `oracle` or `sqlite`: the CLI doesn't reach Neptune. `graph` names the first three, and `sql` the last three.

```yaml
- name: "plain prints each value as cypher-shell does"
  cypherShell: true
  args: ["--format", "plain", "RETURN 1 AS n, 'a' AS s"]
  stdout: "n, s\n1, \"a\"\n"
  exit: 0
```

| Key | What it is |
|---|---|
| `name` | Unique in the file. |
| `description` | What the case checks, where its name doesn't say it. Optional. |
| `args` | The arguments, after the address the runner gives. |
| `stdin` | Text fed to stdin. With no `stdin`, stdin is empty. Either way it isn't a terminal. |
| `files` | Files written into the run's own empty directory before the CLI runs, by name. Each is its text, or a map of its `text` and its `mode`, in octal, as in `{text: "…", mode: "600"}`. A file is written with mode 0644, which others can read, unless it gives a `mode`. |
| `env` | Environment variables set for the run. A variable the case gives as null is unset. |
| `before` | Runs of the CLI before the case's own, in order, each a list of its arguments as `args` is, against the same store, in the same directory and with the same `env`, and with empty stdin. Each must exit with 0, and what it prints isn't checked. A case seeds the graph that it reads so, as an `--export` case does with `["-f", "seed.cypher"]`. |
| `stdout` | What stdout must be, exactly. A case with neither `stdout` nor `stdoutLines` doesn't check stdout. |
| `stdoutLines` | Regular expressions that stdout's lines must match in order, each found anywhere in its line unless `^` and `$` anchor it, each a line after the one the expression before it matched. The lines between them aren't checked. |
| `stderr` | Text stderr must contain. |
| `written` | Files the run must leave in its directory, by name, each its text exactly, as `-o` writes one. |
| `exit` | The exit code. |
| `store` | `false` for a case that runs with no store, where the runner gives no address. |
| `only`, `except` | The stores it runs on, or doesn't, as in the spec's other files. |
| `os` | The operating systems it runs on, of `linux`, `macos` and `windows`. Every one where it isn't given. |
| `cypherShell` | `true` where the expected output is cypher-shell 2026.10.1's for the same invocation on Neo4j, as `record-cypher-shell.py` checks. A case of the default mode that has it is one where drivine already gives what cypher-shell gives. |
| `mode` | `cypher-shell` for a case that runs only in the [compatibility mode](#cypher-shell-compatibility-later), which a runner skips until that mode exists. A case with no `mode` runs in the default mode. |
| `note` | Why the case is there. It is not read. |

Lines of `table`'s timing line are taken out of stdout before it is compared.

`.github/scripts/cli-cases-check.py`, which CI runs on every change to `cli/`, checks the cases against this section without a CLI or a store. The file must be YAML, with no key twice in one map, whose `cases` each have a unique `name`, their `args` and an `exit`, and only the keys the table above names. `only`, `except` and `os` must name what they're allowed to. `stdin`, `stdout`, `stderr`, `description` and `note` must be texts, and `stdoutLines` a list of texts. `before` must be a list of lists of texts, and `written` a map of names to texts. The keys whose values the table gives exactly, as `files`, `env`, `store`, `cypherShell` and `mode`, must have them. Where a case runs with `--format json`, and with no `--explain` in any of its forms, `--help`, `--version` or `--driver-version`, and no `:params`, `:help` or statement that starts with `EXPLAIN` in its Cypher, stdin or files, which print something else to stdout, each line of its `stdout` must be one JSON object of `columns` and `rows`, and its `stdout` must end in a line break.
