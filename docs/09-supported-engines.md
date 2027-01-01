## Supported Engines

Drivine4j supports multiple graph database engines from the same codebase. Switch engines with a one-line YAML change — your models, queries, and DSL code stay the same.

| Engine | Type | Transactions | Collection Sort | Auth |
|--------|------|-------------|----------------|------|
| Neo4j 5.x | `NEO4J` | Full ACID | APOC (default) or CALL subquery | Basic (user/pass) |
| Neo4j 4.x | `NEO4J` | Full ACID | APOC (required) | Basic (user/pass) |
| FalkorDB | `FALKORDB` | Passthrough (no multi-statement) | CALL subquery | None |
| Amazon Neptune | `NEPTUNE` | Full ACID | CALL subquery | IAM SigV4 or None (tunnel) |
| Memgraph | `MEMGRAPH` | Full ACID | CALL subquery | Basic (user/pass) or None |
| Oracle 23.9+ | `ORACLE` | Full ACID | In the statement | User and password |
| Postgres 14+ | `POSTGRES` | Full ACID | In the statement | User and password |
| SQLite 3.53.2+ | `SQLITE` | Full ACID, one writer at a time | In the statement | None (a file) |

### Neo4j

The default engine. Works out of the box with Testcontainers or a local instance:

```yaml
database:
  datasources:
    graph:
      type: NEO4J
      host: localhost
      port: 7687
      user-name: neo4j
      password: your-password
      database-name: neo4j
```

### FalkorDB

FalkorDB is an in-memory graph database built on Redis. It offers extremely fast query execution but does not support multi-statement transactions.

```yaml
database:
  datasources:
    graph:
      type: FALKORDB
      host: localhost
      port: 6379
      database-name: mygraph
```

**Transactions:** FalkorDB does not support multi-statement transactions. `@Transactional` methods work but each query executes and commits independently. An object-manager `save` is one statement and so still atomic, and so is a `saveAll` of fragments alone that fits in one; an `update` is two and a `saveAll` that holds a view several, and what ran before a failure or a refused save stays applied. By default, `startTransaction()` logs a debug message, `rollbackTransaction()` logs a warning, and the first batch of more than one statement logs a warning that it is not applied whole. To enforce strict no-transaction usage (throw on `@Transactional`, and refuse a batch of more than one statement with `NonAtomicBatchException` before any of it runs), set:

```yaml
      falkor-db-transaction-mode: STRICT   # default: WARN
```

**Jedis:** the FalkorDB client needs Jedis 8. Spring Boot's dependency management sets an older one (6.0.0 on Boot 3.5, 7.4.1 on Boot 4.1), and a managed version in your build wins over the one Drivine declares, so a FalkorDB datasource fails at start-up with `NoSuchMethodError` on `DefaultJedisClientConfig.Builder.autoNegotiateProtocol`. Set it yourself:

```xml
<!-- Maven, with the Spring Boot parent -->
<properties>
    <jedis.version>8.0.1</jedis.version>
</properties>

<!-- Maven, importing a BOM: declare it BEFORE the import -->
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>redis.clients</groupId>
            <artifactId>jedis</artifactId>
            <version>8.0.1</version>
        </dependency>
    </dependencies>
</dependencyManagement>
```

```groovy
// Gradle, with the Spring Boot plugin
ext['jedis.version'] = '8.0.1'
```

**Known limitations:**
- Nested pattern comprehensions returned NULL before [FalkorDB#1888](https://github.com/FalkorDB/FalkorDB/issues/1888) was fixed — Drivine projects a nested view with a CALL subquery prolog, one level of its relationships deep. A nested view that holds views of its own, itself among them, is projected inline with nested comprehensions, which current FalkorDB reads
- FalkorDB 6 empties a pattern comprehension that follows one nesting another in the same projection ([FalkorDB#3004](https://github.com/FalkorDB/FalkorDB/issues/3004); 4.x reads it right) — a recursive view whose levels hold a nested view loads its first level only there, until the fix is released
- `collect()` on null includes null maps ([FalkorDB#1889](https://github.com/FalkorDB/FalkorDB/issues/1889)) — Drivine filters with `CASE WHEN IS NOT NULL`
- FalkorDB 6 plans an `OPTIONAL MATCH` of several hops from the labelled node it ends at, and reads every relationship into that label ([FalkorDB#3332](https://github.com/FalkorDB/FalkorDB/issues/3332)) — a `@GraphPath` field leaves the label out of its pattern there and tests it on the node reached
- FalkorDB 6 scans a label for a `WHERE` in parentheses, where it would have used an index ([FalkorDB#3331](https://github.com/FalkorDB/FalkorDB/issues/3331)) — a load writes none around its conditions or around a keyset cursor (`seek`), and a load or a count of a fragment writes none around an `anyOf` that is its whole filter. An `anyOf` keeps its parentheses everywhere else, and FalkorDB 6 scans for it where nothing else in the filter has an index: beside another condition, nested in another `anyOf`, in a view, and in a `deleteAll`

CASCADE `DELETE_ORPHAN` is supported on current FalkorDB ([FalkorDB#1890](https://github.com/FalkorDB/FalkorDB/issues/1890) is fixed in the graph module Drivine tracks); older builds lacking that fix are not supported for orphan delete.

### Amazon Neptune

Neptune is AWS's managed graph database. Drivine connects via the Bolt protocol with two authentication modes.

`StatelessGraphObjectManager`, `@NodeStamp` and the stamps `edges` writes have not been run against Neptune as of 0.1.0, and neither have [grouped reads](06-object-manager.md#grouped-reads-groups). Loading and querying are as before.

**IAM SigV4 authentication (recommended for production):**

```yaml
database:
  datasources:
    graph:
      type: NEPTUNE
      host: your-cluster.us-east-1.neptune.amazonaws.com
      port: 8182
      region: us-east-1
      neptune-auth: IAM
```

Requires AWS credentials available via the standard AWS credential chain (`~/.aws/credentials`, environment variables, IAM role, etc.) and the AWS SDK on the classpath:

```gradle
implementation 'software.amazon.awssdk:auth:2.31.3'
implementation 'software.amazon.awssdk:regions:2.31.3'
implementation 'software.amazon.awssdk:http-client-spi:2.31.3'
```

Tokens are automatically refreshed before expiry.

**No authentication (SSH tunnel for development):**

```yaml
database:
  datasources:
    graph:
      type: NEPTUNE
      host: localhost
      port: 8182
      neptune-auth: NONE
```

Use with an SSH tunnel to a Neptune cluster that has IAM auth disabled:
```bash
ssh -N -o ServerAliveInterval=60 -L 8182:your-cluster.neptune.amazonaws.com:8182 ec2-user@bastion-ip
```

**Known limitations:**
- No `date()` function — use string dates or `datetime()` for temporal properties
- No list/array property values — annotate collection fields with `@JsonPacked` to store as JSON strings
- `collSortMaps` uses `{key: 'prop', order: 'asc'}` syntax (differs from APOC)

### Memgraph

Memgraph is an in-memory, Bolt-compatible graph database with Neo4j-compatible Cypher. Drivine reuses the Neo4j driver stack — only the Cypher dialect differs (no APOC; collection sorting via `CALL` subqueries).

```yaml
database:
  datasources:
    graph:
      type: MEMGRAPH
      host: localhost
      port: 7687
      user-name: ""        # Memgraph accepts empty credentials by default
      password: ""
```

**Notes:**
- Full ACID transactions (`startTransaction` / `commit` / `rollback` all work as expected)
- `EXISTS { pattern }` and nested pattern comprehensions are supported, so `@GraphView` queries use the same inline projector as Neo4j
- No APOC — use MAGE for procedures; collection sorting uses CALL subqueries by default
- No `CascadeType.DELETE_ORPHAN`: Memgraph cannot use `EXISTS` inside `WITH`, so a save or delete that asks for it throws `UnsupportedOperationException`. On `StatelessGraphObjectManager`, `Replace(field, removedTargets = DELETE_UNREFERENCED)` works on Memgraph
- For MAGE algorithms or Memgraph Lab, switch the image to `memgraph/memgraph-platform`

### Oracle

Oracle Database 23.9 or later, over JDBC. Oracle does not speak Cypher: Drivine reads a graph with
SQL/PGQ (`GRAPH_TABLE`) and writes it as rows, since Oracle refuses data manipulation through a
property graph. Models, the query DSL and `StatelessGraphObjectManager` are the same as on the graph
engines. Add the driver yourself: `com.oracle.database.jdbc:ojdbc11`.

Drivine needs 23.9 because Cypher's `randomUUID()` is Oracle's `UUID()`, a random version 4 UUID,
which Oracle added in 23.9. A provider reads the version from its first connection's metadata, which
needs no grant. On an older Oracle, plain SQL still runs, and a Cypher statement is refused with the
version found.

```yaml
database:
  datasources:
    graph:
      type: ORACLE
      host: localhost
      port: 1521
      database-name: FREEPDB1     # the service to connect to
      user-name: app
      password: secret
      default-graph-path: drivine # names the property graph and its tables; this is the default
```

`user-name` and `database-name` are required, and `port` is 1521 unless given. A `cypher-dialect` or a
`protocol` means nothing here and is ignored with a warning. The graph's name names tables, so it is
letters, digits and underscores, begins with a letter, and is at most 114 characters.

Drivine makes a connection pool (HikariCP) for the datasource: `pool-max` connections at most (40
unless given), `connection-timeout` milliseconds to wait for one (5,000 unless given), and
`idle-timeout` milliseconds before an idle one is closed (the pool's own default unless given). The
pool asks the database for a connection as it is made, so a service that cannot be reached or a user
that is turned away fails at startup. Each connection keeps 64 statements prepared
(`oracle.jdbc.implicitStatementCacheSize`): a save is the same block each time, and is neither sent
nor parsed again. A Cypher statement compiled to SQL is not kept: Oracle holds a kept statement's memory
for as long as the driver keeps it, from about 4 MB for a compiled statement to over 20 MB for one that
reads a long text, and a few dozen of them ran the instance out of memory (ORA-04036, #313). So it is
prepared again each time it runs: about 0.3 ms more for a short statement (Oracle reuses its plan; it
doesn't parse it again from scratch). The object manager's statements are kept, so where the object
manager does what you need, it is the faster way to Oracle.

To use a `DataSource` the application already has, register a provider in code:
`registry.register(JdbcConnectionProvider("graph", DatabaseType.ORACLE, dataSource, graphName = "drivine"))`.
Drivine does not close a `DataSource` it was given, and does not configure it: turn the driver's
statement cache on there yourself. A Cypher statement compiled to SQL is kept out of that cache too. It does set each of its sessions, the first time it connects with one, to make no
adaptive plan and to compare text by its code points, unless you ask it not to (see the notes below). For a pool of Drivine's own (HikariCP) without the YAML:

```kotlin
val provider = JdbcConnectionProvider.pooled(
    "graph", DatabaseType.ORACLE, JdbcConnectionProvider.oracleUrl("localhost", 1521, "FREEPDB1"), "app", "secret",
    graphName = "drivine",
)
```

**How a graph is stored.** Two tables and the property graph over them, made, where they are not
there yet, before the datasource's first connection: `<graph>_node (nid, labels, props, stamp)` and
`<graph>_edge (eid, src, dst, type, props)`, with `labels` and `props` as JSON. A save and a `CREATE` hold a
value alike: every float as a binary double, `2.0` as a float and not the number 2, and a `ByteArray` as the list of its
signed bytes, `[1, 2, -1]`, as on Postgres and SQLite (a release before this one saved a float as a number, and bytes,
on every SQL store, as base64 text; such a node loads as before). Labels, property
names and relationship types are data, so `@NodeLabels`, `@PropertyBag` and `edges.relate` work as
they do elsewhere. To SQL written by hand the graph has one vertex label, `node`, and one edge label,
`edge`; a Cypher label is a test on `labels` and a relationship type a test on `type`. A node's stamp is
the `stamp` column, and a load returns it as `__drivine.stamp`. Deleting a node's row deletes its
relationships with it. A third table, `<graph>_schema`, records the indexes and constraints Drivine
made: see [Schema Management](10-schema-management.md#schema-management-indexes--constraints). Beside the tables the graph is made with
these functions: `<graph>_nulls_equal`, which a compiled Cypher statement compares two lists or maps that may hold a null
by (see the notes below), `<graph>_era` and `<graph>_era_date`, which renumber a year before 1 between Cypher's
numbering and Oracle's as a date or a moment is read and written, `<graph>_temporal_key`, which works out the key a
temporal value sorts by, `<graph>_temporal_arith`, which works out `+`, `-`, `*` and `/` of a temporal value read
from the store, and `<graph>_list_text`, which writes `toString()` of a list whose items' kinds the statement doesn't
know, as a property's, as Neo4j writes it, `[1, a]`, `<graph>_key_text`, which writes each key of a map's text,
`<graph>_lower`, `<graph>_lower_short`, `<graph>_upper` and `<graph>_upper_short`, which `toLower()` and `toUpper()` call
and which lower each lowercased copy of a `@CaseInsensitive` field, `<graph>_text_float`, which reads a text for `toFloat()` as Neo4j
does (`'1_000'`, `'0x10'`, `'1.5F'`), and `<graph>_fail`, which fails a statement refused only as a row reaches the
refusal (`keys()` of a list, arithmetic of a truth value, a read of a node the statement deleted) with `ORA-20419` and the
refusal's own message. Making them takes `CREATE PROCEDURE`, which the `RESOURCE` role grants, as well as the
`CREATE TABLE` the tables take. A store an earlier version made gains those it lacks before the datasource's first connection, as a new one gains its tables, and has one made again where it is not of the version this Drivine makes: each function's first line names its version, a digest of what makes it. Where the
user that makes the graph may not make a function, the graph is made without them, and Drivine logs a warning once
for the graph when a statement would call one, and looks for it again a minute later. Without `<graph>_nulls_equal`, a statement that writes, or the step of a `reduce`, compares two
lists or maps that hold a null and differ as JSON as false, where Cypher may give null (`[null] = [1]`), and a read
declares the function itself. `<graph>_text_float` is asked of with it, as the compiler calls both or neither: without one
of them, a read declares those it calls, and a statement that writes, or a `reduce`'s step, reads `'1_000'` or `'0x10'`
in `toFloat()` as null. The object manager's own SQL can't be written without them: a query DSL condition that
compares such a list or map, as `n.meta = {a: null}`, or an order by `div()`, which calls `<graph>_text_float`, is refused
before it runs, naming the functions the session may not call. Without the era functions or `<graph>_temporal_key`, a statement calls none of the three
and gives the same rows, renumbering a year and working out a key inline, but Oracle takes longer to plan one of temporal
arithmetic: seconds, and over a minute for a moment two `CALL`s deep. Without `<graph>_temporal_arith`, which calls the
other three and so is not valid without them, `+`, `-`, `*` or `/` of a temporal value read from the store fails by name
as the statement runs. `<graph>_list_text` is asked of with it, as the compiler calls both or neither: without either, a
statement writes a list's text inline, the same text. Without the functions of casing, `toLower()` and `toUpper()`
write the casing out, the same text, which Oracle may take past `PGA_AGGREGATE_LIMIT` to parse (`ORA-04036`) where a
statement groups and orders by one, and the object manager writes each lowercased copy by that SQL written out
([drivine-cypher-spec#919](https://github.com/liberation-data/drivine-cypher-spec/issues/919)). Without `<graph>_fail`, such a refusal fails the same statements at
the same rows by reading its message as a number: `ORA-01722`, which names only the message's first character, the
message itself only in the `ORA-03302` detail that recent Oracle releases add
([drivine-cypher-spec#400](https://github.com/liberation-data/drivine-cypher-spec/issues/400)): ensure the graph once to
have the message.

**A graph an earlier Drivine wrote.** Oracle, Postgres and SQLite hold each value in store layout 2, as the shared
compiler writes it: a temporal value as a tagged map of its ISO 8601 text and the key it orders by, and a property whose
name begins with `$` under one more `$`. The graph's stamp, its `DrivineStore` node, names its layout, and the provider
reads it on its first connection, before anything is made. A graph an earlier Drivine wrote in layout 1 that holds no
node but Drivine's own, its stamp and its schema marker, has that layout's indexes dropped and is stamped layout 2.
One that holds the application's nodes is refused, on that connection and every one after it, with a
`StoreLayoutException` that names the graph and says what to do: export it with the Drivine version that wrote it, and
import it with this one, or migrate it in place (below). A graph a later Drivine stamped with a later layout is refused too.

**Migrating a graph from layout 1 to layout 2.** `org.drivine.migration.StoreLayoutMigration` moves a graph on Oracle,
Postgres or SQLite from layout 1 to layout 2 in place, by the shared compiler's migrator, which every Drivine runs alike.
[Migrating a graph from store layout 1 to layout 2](19-migrating-a-store-layout.md) gives the steps. Run it
while nothing else uses the graph, outside any transaction of the application's, with a backup taken first. Layout 1 can't tell which texts are
dates or moments, which whole numbers are floats and which texts are bytes, so it is told by declarations, a label's
property and its kind each; `StoreLayoutMigration.declarationsOf(Person::class.java)` derives them from a node
fragment's fields of a temporal type (a `java.util.Date` is a moment), a float or bytes, or a list, a set or an array
of a temporal type or a float (each of its labels, inherited ones too), and `declarationsOf("KNOWS", Knows::class.java)`
from a relationship fragment's. A field layout 1 saved in another form than its kind's is not declared, as the migration
would read it as no value of its kind and refuse the graph, and is kept as it is: a `java.time.Duration`, saved as its
seconds, a number, and one that is `@JsonPacked`, saved as a JSON text, or carries `@JsonSerialize` or `@JsonFormat`,
saved as it says. `migrate(declarations, dryRun = true)` writes nothing, and reports what would change, the values
that are no value of their declared kind, the properties whose values all read as one kind (candidates to declare), and
the uniqueness constraints' keys that may collide. A migration ends with a `MigrationReport` whose status says how:
`migrated`, `current` or `empty` (nothing to do), `dryRun` (a dry run's), `inProgress` (a dry run of a graph part way
through a migration, which only resuming it goes on with), `invalid` (a value not of its kind: declare it otherwise, or
pass `keepInvalid = true`; or one written during the migration, its batch not written), `collisions` (keys a uniqueness constraint holds once that layout 2 reads as one: correct
them with plain SQL and run it again), `refused` (a graph of another layout, or one changed since its migration began,
or resumed, before every row is written, with other declarations or `keepInvalid`, or another migration of it began or
finished meanwhile), or `failed` (the store's error, or a finished graph not judged of layout 2). One stopped at any moment, or by `collisions`, is
resumed by running it again with the same declarations. It makes no index or constraint, which the application's schema
plan makes at its next start, and leaves the count store unseeded.

**Repairing what a client of layout 1 wrote after the migration.** `org.drivine.migration.StoreLayoutRepair`
re-encodes, in a graph already of layout 2, each value a client still on a release of layout 1 wrote to it since: a
date or a moment held as text, a whole-number float held as a whole number, bytes held as base64 text or as numbers
from 0 to 255, and a `$x` held under one `$`, each read
wrong otherwise, with no error. It takes the migration's declarations, reads only the rows that may hold such a value,
writes only those it changes, where they still hold what it read, and changes nothing a second time, so it is safe to
run at any time, while the application runs. It ends `repaired`, `dryRun`, `empty`, `refused` (a graph not of layout
2) or `failed`. [Repairing what a client of layout 1 wrote](19-migrating-a-store-layout.md#repairing-what-a-client-of-layout-1-wrote-after-the-migration)
gives the steps.

**Importing a graph in bulk.** On Postgres, `org.drivine.bulk.BulkImport` writes many nodes and relationships at once,
in one transaction, through `COPY`, with the rows a save writes. [Importing a graph in bulk](20-bulk-import.md) gives
the steps. Oracle and SQLite have none yet.

**Hand-written SQL and the indexes.** In layout 2, the index Drivine makes for a range index or a uniqueness
constraint holds a property as layout 2 holds it, not as its text:

- **Postgres:** the JSON value, `(props -> 'id')`. A test of `props ->> 'id'`, the text, reads no index.
- **Oracle and SQLite:** two columns, the value's class and its key (`CASE JSON_VALUE(props, '$.id.type()' …) …` on
  Oracle). A plain `JSON_VALUE(props, '$.id')` reads no index. On SQLite the index holds the label's nodes alone; on
  Oracle one does, beside one over the property of every node, both in that form.

So a hand-written statement, or a raw `whereClause`, that finds a node by its id the layout-1 way now reads every node
of the label. Graph Bench's hand-written 1-hop walk, at 100,000 people, went from 0.25 ms to 23 ms on Postgres and from
0.42 ms to 238 ms on Oracle. Cypher, and the query DSL, write the indexed form: write the lookup in Cypher, or test
`props -> 'id'` against a JSON value on Postgres.

**Notes:**
- Each Oracle session Drivine uses makes no adaptive plan (`ALTER SESSION SET OPTIMIZER_ADAPTIVE_PLANS = FALSE`).
  Drivine's pool runs it as it opens a session, and drops a session it fails in; a session of a `DataSource` you gave
  Drivine is set when Drivine first connects with it. Once a graph's tables had grown and shrunk without statistics,
  Oracle's adaptive join plan gave no rows for a read that filters a node by a label and a property, where the same
  plan, fixed, gave them all ([#289](https://github.com/liberation-data/drivine4j/issues/289)). A statement of yours
  that relies on an adaptive plan can ask for one with the hint `/*+ OPT_PARAM('optimizer_adaptive_plans' 'true') */`.
  To have Drivine leave the sessions of your `DataSource` as you set them, pass `setsNoAdaptivePlans = false` to
  `JdbcConnectionProvider`. It is on by default because, without it, a read can come back with no rows and no error;
  if you turn it off, run that statement in each session yourself (HikariCP's `connectionInitSql`, say).
  Drivine's own pool sets its sessions either way.
- Each Oracle session Drivine uses also compares and sorts text by its code points, as Cypher does
  (`ALTER SESSION SET NLS_COMP = BINARY NLS_SORT = BINARY`), whatever the database's or your session's NLS settings.
  Under `NLS_COMP = LINGUISTIC` with a sort such as `BINARY_CI`, a compiled statement's `=`, `<`, `ORDER BY`, grouping,
  `DISTINCT`, `IN`, a `MERGE`'s find and an index's lookup of text would ignore case or take another order, with no
  error ([drivine-cypher-spec#372](https://github.com/liberation-data/drivine-cypher-spec/issues/372)). Oracle's
  default, `NLS_COMP = BINARY`, is not enough on its own: an `ORDER BY` still sorts as `NLS_SORT` says, which follows
  the session's `NLS_LANGUAGE`, and Oracle's thin driver takes that from the JVM's locale (`GERMAN` puts `a` before
  `B`). A session of your `DataSource` stays so once Drivine gives it back, so
  your own statements on it compare text by its code points too: one that should ignore case can say so itself, as
  `NLSSORT(name, 'NLS_SORT = BINARY_CI')` does. It is set as the statement above is, and `setsNoAdaptivePlans = false`
  leaves it unset too: then set both in each session yourself, or give HikariCP's `connectionInitSql`
  `JdbcConnectionProvider.ORACLE_SESSION_INIT`, the block that runs both, and Drivine sets no session of that pool.
- A statement written by hand is Cypher, compiled as below, unless it is marked SQL with `sqlStatement(...)`, or the
  datasource is registered with `defaultLanguage: SQL` (see
  [Cypher on a relational database](05-cypher-on-a-relational-database.md#a-write-and-a-read)). In SQL, parameters are
  named `$name` as in Cypher. A collection is bound as JSON, for `JSON_TABLE` to read. A column of the JSON type comes back as a map, so
  `SELECT JSON_OBJECT(… RETURNING JSON)` hydrates with `.transform(MyView::class.java)`.
- A `CypherStatement` is compiled to SQL over the graph's tables (see
  [Cypher on a relational database](05-cypher-on-a-relational-database.md#cypher-on-a-relational-database)) and gives the rows a graph engine
  gives: a read is a query, and a write (`CREATE`, `MERGE`, `SET`, `REMOVE`, `DELETE`) an anonymous
  PL/SQL block, applied whole or not at all. A `RETURN` of several items gives a list of them for
  each row. A text read out of JSON past 4,000 bytes is read whole where it is measured, cut, changed, searched,
  reversed or compared (`=`, `<>`, `<`, `IN` …), but not in a statement that writes or the step of a `reduce`, where a
  comparison of one past 32 KB is refused, as is one of a list or a map that holds it anywhere. A text written in the
  statement past 4,000 bytes is written as `CLOB` pieces put together, and is read whole so too
  ([#419](https://github.com/liberation-data/drivine4j/issues/419)). `size()` of a text past 4,000 bytes counts a
  character past U+FFFF, an emoji say, as 2 ([#729](https://github.com/liberation-data/drivine4j/issues/729)). A text function that gives an empty text gives it, as
  Neo4j does; `STARTS WITH`, `ENDS WITH`, `CONTAINS`, `=~`, `split()`, `replace()`, `size()` and `isEmpty()` of one give what Neo4j gives. `reduce` is a function the
  query declares, and does not run in a statement that writes, in the step of a `reduce`, or where its step reads a path.
  Two lists ordered with `<`, `<=`, `>` or `>=` are walked item by item by a function the query declares too, so such a
  comparison is refused in a statement that writes and in the step of a `reduce`.
  Two lists or maps that may hold a null are compared item by item, as Cypher compares them: where one holds a null, two
  written as the same JSON are null at once, and any other two are walked by the graph's function `<graph>_nulls_equal` (see above), in a statement that
  writes and the step of a `reduce` too. `list[i]` reads an item where an expression gives
  the index, and `map[key]` the entry where an expression gives the key, but none where the key is a parameter given
  the empty text (`m[$k]`, `$k` `''`), as Oracle's paths read no empty key.
  What is not compiled yet (a path returned whole, `SKIP` of an expression…) is refused by
  name before anything is sent. What the grammar does not read is refused as not Cypher, with the
  place in the statement it stands at. `UNION`, `CALL { … }` (one that writes too), `EXISTS { … }`, `COUNT { … }`,
  `FOREACH`, `=~`, `shortestPath` and `allShortestPaths` compile, as do quantified relationships (`-[:R]->{1,3}`) and
  quantified path patterns (`(a) ((x)-[r:R]->(y) WHERE x.v < y.v){1,3} (b)`), whose variables are lists of what each
  repetition matched. A quantified path pattern's `WHERE` and properties read no variable from outside it on Oracle,
  whose recursive queries read nothing of the row they are in, and hold a subquery only where no variable of its
  `MATCH` or before it is named, and that walks no variable-length relationship or quantified path pattern of its own;
  on Postgres they may. A `rand()` or `randomUUID()` in a variable-length relationship's or a quantified path
  pattern's map or `WHERE` is drawn once for each relationship of each row on Postgres and SQLite, so two paths of one
  row that step over the same relationship share its draw, where Neo4j may draw it for each path: each path matches
  as often as in Neo4j, but two such paths matching together can differ
  ([drivine-cypher-spec#867](https://github.com/liberation-data/drivine-cypher-spec/issues/867)). Oracle refuses
  such a statement. `CALL { … } IN TRANSACTIONS` is one statement here, applied whole, where a graph
  engine commits each batch as it goes. A list of nodes or relationships (`collect(n)`, `nodes(p)`, `[(a)-->(m) | m]`) is given as
  their properties, and unwound to the nodes themselves, so `FOREACH (n IN nodes(p) | SET …)` writes to them; compared,
  indexed, searched with `IN` or iterated, its items are the nodes themselves too, so two with equal properties differ.
  `CALL db.labels()` and `CALL db.relationshipTypes()` compile, alone or within a query with `YIELD`, and give each
  label and type something has now, read from the nodes and relationships; any other procedure is refused. A parameter
  or a variable may be named by a keyword (`$limit`, `MATCH (end)`), as in Neo4j. Functions of numbers (`exp`, `log`, `sin`, `atan2`, `round` by a
  mode …) give the floats Neo4j gives, but where Neo4j gives NaN or an infinity (`log(0)`, `sqrt(-1)`, `exp(1000)`) the
  statement fails. NaN and the infinities given as parameters, or worked out by dividing a float by zero (`0.0 / 0.0`),
  are the floats they are, and are stored as them, as in Neo4j, by a statement and a save alike; but `^` and functions of numbers given one give null,
  where Neo4j gives NaN or an infinity. `%` gives what Neo4j gives: a finite number taken `%` by an infinity is that
  number, as a float, any other `%` of NaN or an infinity is NaN, and so is one by a float zero, not the number taken
  that Oracle's `MOD` gives. An integer divided or taken `%` by an integer zero fails, as in Neo4j, but a float divided
  or taken `%` by one is as by a float zero (`1.0 / 0` is an infinity), as Neo4j 2026.11.0 gives it. `toFloat` reads NaN and the infinities by Java's names alone
  (`'NaN'`, `'-Infinity'`), as Neo4j does: `'nan'`, `'inf'` and `'INFINITY'` are null. A `MERGE` that would make a property NaN fails, as in Neo4j.
- A property that a `RETURN` or a `WITH` returns or passes on (`RETURN n.name`) is read through its text, which
  costs about 2.4 to 3.8 times a plain read: 100,000 rows of `RETURN n.name` take about 490 ms, against 150 ms.
  This works around an Oracle bug, seen on 23.26.3: a string past about 32 KB taken from JSON as JSON, returned or fed
  on into more SQL, crashes the session (ORA-03113, with ORA-00600 [17114] or ORA-07445 in the alert log) over two or more rows.
  A long text property that is a member of a list or a map (`RETURN [n.name]`, `collect(n.name)`, a map projection of
  chosen properties, `n {.name}`) is read through its text too ([#670](https://github.com/liberation-data/drivine4j/issues/670)),
  and the list or map around it is read whole as JSON. A projection of all of them, `n {.*}`, reads the properties whole
  as JSON, as before. It goes once an Oracle release no longer crashes on the repro in
  [docs/oracle-long-json-string-crash.md](../docs/oracle-long-json-string-crash.md). Such a text still can't be sorted
  by, grouped by or made `DISTINCT`: Oracle sorts and groups JSON only up to about 32 KB, and refuses the statement
  (ORA-40180), leaving the session open.
- Writes are worked around for the same bug: a text that a write takes from an unwound parameter's item, or from
  another value of its rows, to write it (`UNWIND $rows AS r MATCH (n {id: r.id}) SET n.a = r.a`, `CREATE (:X {a:
  r.a})`, `MERGE … SET n.a = r.a`) is read from the row's text, at no cost measured: 1,000 rows set by one statement
  take as long as before. Any other value, a map set whole by `SET n += r` among them, is read as before. So is a
  value that a `UNION` in a `CALL { … }` takes from different values of the row in its queries, or that an `OPTIONAL
  CALL` returns, which may be null.
- So are reads of an unwound item's value: a text that a `RETURN` or a `WITH` gives from an unwound parameter's item,
  or from another unwound list's (`UNWIND $rows AS r RETURN r.a`, `WITH r.a AS a`, `SET n.a = r.a RETURN r.a`), is
  read from the item's text, at about 1.3 times a plain read: 100,000 rows of `RETURN r.a` take about 870 ms, against
  660 ms. Any other value is read as before, and a value of a map made of a node's properties and not unwound (`WITH n
  {.a} AS m RETURN m.a`) as the item on #531 below has it; after a write, which carries its rows on, such a value is
  read from the item's text too. A pattern that matches on such a text (`MERGE (n:X {a: r.a})`) compares it as JSON, which Oracle
  refuses past about 32 KB (ORA-40180), leaving the session open.
- So are reads of a list's item by its place ([#388](https://github.com/liberation-data/drivine4j/issues/388)): an item
  read by index, by `head()` or `last()`, or after a slice, of a list `split` makes, a stored list, or one a `WITH`
  passes on (`split(n.bio, 'x')[0]`, `head(n.tags)`), is read from the list's text where it is a text, at about 1.4 to
  2.5 times a plain read, and the list is written out whole for it. Any other item is read as before, and so is an
  unwound item. A list made of a long property (`[n.bio, 'y']`) takes the property out through its text, as above
  ([#670](https://github.com/liberation-data/drivine4j/issues/670)).
- So are reads of an argument of `coalesce()` that is a property of a node or a relationship
  ([#459](https://github.com/liberation-data/drivine4j/issues/459)), wherever the `coalesce()` is (`coalesce($p.q,
  n.bio)`, `size(trim(coalesce(n.bio, '')))`, `SET n.a = coalesce(n.bio, '')`): a text of at most 4,000 bytes is read
  as a `VARCHAR2`, at no cost measured (20,000 rows take 72 ms either way), and a longer one through its text. Any
  other value is read as before. A value of a map (`coalesce(m.a, 'z')`) is read as the next item has it.
- So are reads of a property of a node or a relationship that a function or an index gives, or of a map
  ([#531](https://github.com/liberation-data/drivine4j/issues/531)): `head([n]).bio`, `last(ns).bio`, `[r][0].bio`,
  `properties(n).bio`, `WITH properties(n) AS m RETURN m.bio`, wherever they are read (returned, passed on, measured,
  searched, in a `WHERE` or an `ORDER BY`). They are read as JSON, as before, by a path that leaves out a text past
  4,000 characters, at no cost measured (20,000 rows of `WITH properties(n) AS m RETURN m.bio` take 77 to 83 ms,
  against 72 to 78 ms; 2,000 rows of `RETURN head([n]).bio` about 3.2 s either way), and such a text through its text.
  A property of a node or a relationship that a pattern binds, and a value of an unwound item, are read as above.
  A map made of a long property and then read (`head([n {.bio}]).bio`), `=` of a long property with a value that may
  hold a null (`head([n]).bio = n.bio`), and a long text in a map that is itself a property (`RETURN n.meta.bio`),
  which closed the session, are read by that path too ([#533](https://github.com/liberation-data/drivine4j/issues/533),
  [#534](https://github.com/liberation-data/drivine4j/issues/534),
  [#536](https://github.com/liberation-data/drivine4j/issues/536)).
- So are texts `reverse()` gives ([#538](https://github.com/liberation-data/drivine4j/issues/538)), wherever the
  `reverse()` is (returned, passed on, measured, searched, collected, in a `WHERE`, an `ORDER BY` or a write): a text
  past 4,000 bytes, reversed in pieces put together as a list, is taken out of that list through its text, and the kind
  of a property `reverse()` is given is read by the property's own path. A text of at most 4,000 bytes is reversed as
  before, a little faster, as its kind is read by its path too (20,000 rows of `RETURN reverse(n.bio)` take about 310 ms,
  against 335 to 340 ms).
- An `OPTIONAL CALL` or an `OPTIONAL MATCH` is joined `ON 1 = 1`, where Postgres joins `ON TRUE`. This works around
  an Oracle bug, seen on 23.26.3: in a scalar subquery, as a `COUNT { … }` is compiled, a join `ON TRUE` is refused
  (ORA-00907) or crashes the session (ORA-03113, with ORA-07445 in the alert log)
  ([#338](https://github.com/liberation-data/drivine4j/issues/338)). It goes once an Oracle release no longer fails
  the repro in [docs/oracle-on-true-in-scalar-subquery-crash.md](../docs/oracle-on-true-in-scalar-subquery-crash.md).
- A compiled query that reads the graph's node or relationship table twice or more, and each query of a write that
  does, carries the hint `NO_JSON_TABLE_TRANSFORM`. This works around an Oracle bug, seen on 23.26.3: Oracle's JSON
  table transformation reads several JSON values of one node's row by one `JSON_TABLE`, and so rewritten beside
  another node's table the query lost that node's label and property tests, giving rows its pattern doesn't have and
  values of the wrong node, or crashing the session (ORA-03113)
  ([#415](https://github.com/liberation-data/drivine4j/issues/415)). A query of one table carries no hint.
- A compiled node compared with a node (`c = q`, `c <> q`, `c IN [q]`), or an id with an id (`id(c) = id(q)`), compares
  their keys with `+ 0` on one side and again the other way round, `(n4.nid = n2.nid + 0 AND n2.nid = n4.nid + 0)`, so
  either node is still read by its key. This works around Oracle rewrites, seen on 23.26.3, of a key equal to a key:
  Oracle dropped the later node's join and tested its label in a form that misses a node with more than one label, or
  read the other node by the key of a node it had dropped, and gave no rows
  ([#575](https://github.com/liberation-data/drivine4j/issues/575), [#576](https://github.com/liberation-data/drivine4j/issues/576)).
- A compiled `DELETE` that reads the ids it deletes from its match (`DELETE FROM … WHERE nid IN (SELECT n1.nid + 0 …)`)
  reads the key with `+ 0`. This works around an Oracle rewrite of the same family, seen on 23.26: Oracle unnested
  `nid IN (SELECT n1.nid FROM <nodes> n1 WHERE <label test>)` into the table itself and found no rows, so
  `MATCH (g:Gone) DETACH DELETE g` deleted nothing ([#587](https://github.com/liberation-data/drivine4j/issues/587)).
  That subquery also tests each node's labels by their text, which the index over labels can't answer, in a `LATERAL`'s
  query too: planned with the index, Oracle crashed the session (ORA-03113, with ORA-07445 `[qjsnmvFindOpt()+16]` in the
  alert log) on `MATCH (a:X) OPTIONAL MATCH (a)-[r:R]->(:X {k: 2}) DELETE r`, and on the `DETACH DELETE` of an optional
  match's node, after transactions that deleted and read nodes of the label had rolled back. The hint `NO_ADAPTIVE_PLAN`
  did not prevent it. The subquery then reads the node table whole, once
  ([#595](https://github.com/liberation-data/drivine4j/issues/595), [drivine#612](https://github.com/liberation-data/drivine/issues/612)).
- A compiled node with a label whose key a `WHERE` sets equal to another node's (`a = b`, `id(b) = id(a)`, as a
  condition the row must pass, not under `NOT` or beside an `OR`) tests its labels by their text, which the index over
  labels can't answer, where the other node is found by a label, properties, a relationship or its id: Oracle then reads
  it by its primary key. With the index's form, Oracle 23.26.3 read that index again for each row of the other node,
  so `MATCH (a:Big) MATCH (b:Big) WHERE a = b` took 1.5 s over 4,000 nodes, growing with their square, and takes about
  4 ms now ([#578](https://github.com/liberation-data/drivine4j/issues/578)). A query that holds such a test carries
  the hint `OPT_PARAM('_optimizer_use_feedback' 'false')`: Oracle 23.26's statistics feedback otherwise planned the
  second and third runs of a new cursor again from what the first run found, and read the node the slow way, 1.5 s each
  over 4,000 nodes ([#585](https://github.com/liberation-data/drivine4j/issues/585)). The earlier of two such nodes keeps the
  index's form, and so does a node equal to one found by nothing else (`MATCH (a) MATCH (b:Rare) WHERE a = b`), where
  the index is the way in.
- The same text form, and the same hint, are written for a node with a label whose id a `WHERE` compares with a value
  (`id(n) = $id`, `id(n) IN $ids`, `UNWIND $ids AS i … WHERE id(n) = i`, `id(n) = x.k`), and for the later of the two
  labelled ends of a single relationship (`MATCH (x:A)-[:R]->(y:B)`; the earlier where only the later is given
  properties, as `(y:B)<-[:R]-(x:A {k: 1})`; both ends of one of either direction). With the
  index's form Oracle 23.26 read every node of the label, and the key only as a filter, once for each id or each edge:
  an `UNWIND` of 100 ids over 8,000 nodes took 183 ms, about 2 ms now
  ([#580](https://github.com/liberation-data/drivine4j/issues/580)), and `MATCH (x:A)-[:R]->(y:B)` 1.3 s over 8,000
  edges, about 7 ms now ([#581](https://github.com/liberation-data/drivine4j/issues/581)). The list of ids an `IN` reads,
  and an `UNWIND`'s whose item an id is set equal to, carries the hint `CARDINALITY(<alias> 10)`: Oracle estimates a list
  given as a value at 8,168 rows, and otherwise read every node once and hashed it to the ids.
- A node with a label that a pattern finds by a property (`MATCH (n:Person {id: $id})`, `UNWIND $rows AS row MATCH
  (n:Person {id: row.id})`) is read through the label's range index over the property, or a uniqueness constraint over
  the property alone, where the graph has one: the connection reads them from the graph's catalog, and reads it again
  after a minute or once this process has made or dropped an index of the graph
  ([#638](https://github.com/liberation-data/drivine4j/issues/638), [#805](https://github.com/liberation-data/drivine4j/issues/805)).
  It compares the node as JSON and, beside that, as that index reads it, so Oracle finds the node through the index;
  where there is none, as JSON alone, and Oracle reads the label's nodes to find it. Read through the index, its labels are tested by
  their text, and an `UNWIND` whose item is compared so carries the hint `CARDINALITY(<alias> 10)`. Compared as JSON
  alone, inside a `CASE`, even a parameter's value read every node of the label, once for each row of an `UNWIND`
  ([#617](https://github.com/liberation-data/drivine4j/issues/617)). A row's value that may be a list, such as one worked
  out, is let through to the JSON comparison too, which Oracle reads no index beside; one a parameter gives, or a list
  written of literals, maps, lists and parameters, as APOC's export writes its rows, is known to hold none where it
  holds none. An empty text, and one past 4,000 bytes, are compared as JSON alone, as the index holds no text for them.
  A node found after a `WITH` that groups is compared as JSON alone (below).
- A node a compiled `MATCH` finds after a `WITH` that groups its rows (one that aggregates or is `DISTINCT`, or a
  `WITH` after one) tests its labels by their text, which the index over labels can't answer, in its pattern and in a
  `WHERE` such as `WHERE m:Movie`. With the index's form, Oracle 23.26 sometimes crashed the session building the
  statement's cursor (ORA-03113, with ORA-00600 `[QJSNMV_GET_MVI_MD:2]` in the alert log, or ORA-07445
  `[qjsnmvFindOpt()+16]` after a rolled-back delete), on `MATCH (p:Person)-[r:ACTED_IN]->() WITH p, collect(DISTINCT
  [r]) AS l, count(DISTINCT [r]) AS n MATCH (p)-[r2:ACTED_IN]->(:Movie {title: 'The Matrix'}) RETURN …`
  ([#601](https://github.com/liberation-data/drivine4j/issues/601), [#320](https://github.com/liberation-data/drivine4j/issues/320),
  [drivine#620](https://github.com/liberation-data/drivine/issues/620)). Such a node is mostly found by its key, from a
  node the `WITH` passed on; one found by its label alone is read from the whole node table. The nodes before the
  `WITH`, a `WHERE`'s label test of a node the `WITH` passed on, and every other read keep the index.
- A list worked out on each row by a subquery (`keys(n)`, `[i IN range(1, k) | i]`, `[(p)-->(q) | q.name]`) is read
  from a derived table inside a lateral view. This works around an Oracle bug, seen on 23.26.3: a subquery that reads
  the row, in the select list of a lateral view that begins a subquery's `FROM`, was worked out once for the
  statement and not for each row, so `WHERE 'b' IN keys(n)` found nothing
  ([#433](https://github.com/liberation-data/drivine4j/issues/433)).
- A `WITH` that passes a path on (`MATCH p = (a)-->() WITH p, a RETURN nodes(p)`) is kept apart from the query that
  reads it, with the hint `NO_MERGE`. This works around an Oracle bug, seen on 23.26.3: merged into that query, the
  subqueries that read the path's nodes and relationships by the ids the `WITH` passes on read one row's path on every
  row ([#537](https://github.com/liberation-data/drivine4j/issues/537)). The plan gains a view and is otherwise the same,
  and an order the `WITH` sorts by is kept: 3,000 rows of `WITH p, a ORDER BY a.i RETURN nodes(p)` take about 90 ms.
- openCypher's temporal values are held as a tagged map of their ISO 8601 text and the key they order by, as the
  store keeps one (see [A graph an earlier Drivine wrote](#oracle)). `date`, `localtime`,
  `time`, `localdatetime`, `datetime` and `duration` make one of a text, of a map of its fields (a calendar
  date's and a clock's, not a week's or an ordinal day's), or of the moment the statement runs. Their fields
  read (`d.year`, `t.hour`, `dur.days`), a duration is added to a moment or to another duration,
  `duration.between` and `truncate` work them out, and two moments compare as the moments they are. `truncate`
  takes each unit Neo4j does, from `millennium` to `microsecond`, and a map of fields to set on the value cut short
  (`date.truncate('month', d, {day: 2})`), but not yet a nanosecond, a week's or a quarter's field, or a named zone. A zoned
  value the statement makes sorts as its moment (`ORDER BY datetime(n.at)`), and so does one read as a property,
  then by its offset: one instant at two offsets is two values. A list of them, or a list of lists of them, sorts item by item
  so in an `ORDER BY`, `min` and `max`. Oracle reads by their places, not with `JSON_TABLE`, the items of a
  list that holds temporal values the statement makes, at any depth: a list of them, a list of lists or of
  maps of them (`collect(DISTINCT [l, l])`), one a `CASE`, `coalesce` or `reduce` may give, or one taken back out
  of a map; and the keys of any map, which `keys` reads from a list Oracle makes of them. Oracle 23
  takes many seconds, or minutes, to parse a `JSON_TABLE` over a list worked out item by item with temporal
  arithmetic (`[i IN range(1, 10) | t + duration({minutes: i})]`), and neither a query timeout nor a kill ends
  the parse ([#331](https://github.com/liberation-data/drivine4j/issues/331), [#347](https://github.com/liberation-data/drivine4j/issues/347)).
  Other lists keep `JSON_TABLE`, which is about ten times as fast for a short list; read by their places,
  the keys are faster than `JSON_TABLE` gave them. A zoned value keeps the offset it was written
  with; a named zone, such as
  `Europe/Paris`, is not read. A graph engine's driver gives a temporal value as one of its own, and Oracle
  and Postgres give its text. A value read from a property is of the kind its tag tells, so
  `n.day + duration('P1D')` adds a day to a stored date; a text is a text, never equal to a temporal value. A year is numbered as Neo4j and ISO 8601
  number it, where Oracle and Postgres keep no year 0: `0000` is 1 BC and `-0044` is 45 BC, made, read, worked out,
  truncated, written and read back ([#469](https://github.com/liberation-data/drivine4j/issues/469)). A stored value
  whose year is 1000 or later is read as before; one of an earlier year is read by its era, so a statement that reads a
  stored date or moment takes two to three times as long to compile, and an aggregate of temporal arithmetic runs 8 to
  10% slower (a `truncate` on Postgres, about 16%). Oracle counts days before 1582-10-15 by the Julian calendar, so the
  day of the week, the ISO week, the day of the year and a leap day of such a date are not Neo4j's. Two values the statement makes
  neither of temporal (by a constructor, or a parameter of a `java.time` type) are not added, taken away,
  scaled or compared as moments.
- A statement that writes and returns rows is a PL/SQL block that hands them back with
  `DBMS_SQL.RETURN_RESULT`. A block is one statement: one that fails writes nothing.
- A raw `whereClause` is a SQL predicate. A property of the root may be written as Cypher writes it
  (`issue.state = 'open'`); anything more is SQL over `issue.props`, `issue.labels` and `issue.stamp`.
  A property so written is read as text, a date or a moment as its ISO 8601 text, which no range index
  holds: the query DSL's `where` is answered by one.
- A save is one statement and checks the stamp, as on the graph engines. Another writer that changes a
  node in SQL should give it a new stamp too: the first sixteen characters of `stamp` for its
  properties or labels, the last sixteen for its relationships. `Stamps.setClause` and
  `Stamps.linksClause` are Cypher and do not apply.
- A save the database turns away because another writer held a row it wanted, a deadlock (`ORA-00060`)
  or a serialization failure (`ORA-08177`), is run again, as on Neo4j and Memgraph.
- `saveAll` saves fragments 500 to a statement, and each view by a statement of its own. The batch is
  one transaction.
- `patchAll` writes 500 nodes to a statement, and 100 where a `@VectorIndex` field is written, in one transaction.
- `patch` is one block. Its predicate is run inside the block as a statement of its own, since Oracle Free 23.26
  takes no parameter inside a `GRAPH_TABLE` of a block's own SQL, which is how a predicate on a relationship is written.
- A delete can cascade with `DELETE_ALL` and with `DELETE_ORPHAN`.
- Index the id of each node type you save: `constraints.ensure(UniquenessConstraintSpec("Person", "id"))`
  makes a unique index and the index a node is found by. Without one a save reads the table.
- An order or a seek of a load sorts as Cypher does, every text before every number, and is not served
  by a range index, so an ordered or keyset-paged load is given no index advice.
- A range index is two indexes on Oracle: one over the property whatever the label, which a save and
  a load by id find a node by, and one over the property of the label's nodes alone. A `loadAll`, a
  `count`, a `deleteAll` or a `groups` whose `where` holds an `eq` of an indexed property that every
  node it gives must pass reads the second, and does not test the label on its own: the one index
  answers both, and holds each value's kind beside it, so an `eq` with a number is answered as one with
  a text is. What else the `where` holds is tested on the nodes it gives. `IN`, `neq`, a comparison
  that orders, a test of part of a text, and an `eq` inside an `or` or a `not` are read as before. A
  uniqueness constraint over one property already has an index over the label's nodes, its unique
  index, which reads the same value: a filter on that property is read through it, and no second
  one is made. A range index made by an earlier version is found, listed and dropped as it is, and
  the next `ensure` of it adds the index over the label's nodes. The backend reads which there are
  from `<graph>_schema` on a thread of its own, at most once a minute and again once this process
  has made or dropped an index or a constraint. A read never waits for it: until the first is done,
  and while another is under way, statements are written with what was read last.
- Oracle reads an empty string as null, so a stamp of `''` is no stamp. A comparison with `""` in the
  query DSL is written to find a property stored empty all the same; SQL of yours that compares
  `JSON_VALUE(…)` with `''` finds nothing.
- `matches` takes a regular expression in Java's dialect, matched against the whole value, as on the
  graph engines: the shared compiler writes its escapes, classes and `(?:…)` as Oracle reads them alike, and
  refuses by name what Oracle has nothing for, such as `\b`, a look-around, a Unicode property (`\p{L}`) or a
  possessive quantifier, rather than read it as something else. A leading `(?i)` ignores case. A
  backreference names the group the expression numbers it by, `\1` to `\8`; `\9` is refused, as the
  group that anchors the expression would make it the tenth, which POSIX does not have.
- A vector index (`indexes.ensure(VectorIndexSpec(...))`, or `@VectorIndex` through schema management)
  is a table of embeddings beside the nodes, kept in step by a trigger, with an Oracle vector index
  over it by neighbour partitions. The table holds the embeddings of the index's size; a node written
  with another size is left out, not refused. `loadNearest` goes through it and is approximate, as on
  the graph engines. With no index made, or one of another size than the vector's, it measures every
  node of the label whose embedding is of the vector's size, and is exact. Compiled Cypher's
  `db.index.vector.queryNodes` finds the index by its name or an alias in the catalog, such as the
  name Neo4j's `CREATE VECTOR INDEX` gave it, read for each statement that calls it, on the
  statement's connection; a graph with no catalog has no index to find. Of two records that answer
  to a name, a record's own name comes first, then the first by name. Each store reads the record's
  details as their JSON text, and Drivine reads that JSON by one rule on every store, as Drivine for
  TypeScript reads it: a size is a whole number above none, written as a number or as numeric text;
  a similarity is `COSINE` or `EUCLIDEAN` exactly, and none (no key, or null) is `COSINE`; aliases
  are the strings of a list. A record of no size, or whose similarity Drivine doesn't know, or whose
  details aren't JSON, is left out, so that index is refused as not made; of a similarity, a warning
  is logged once. A record left out still holds its name, or unnamed its default one, so another
  record's alias of that name doesn't answer for it.
- A full-text index is a table of the indexed text beside the nodes, with an Oracle Text index over
  it. `loadMatching` reads words, a `"phrase"`, `+must`, `-not` and a `prefix*`. A word is a run of
  letters as Unicode's Alphabetic holds them (with the vowel signs of Indic scripts), decimal digits
  and underscores, as the text's `[[:alnum:]_]` reads it: `m²x` is the phrase `m x`. In a phrase a `*`
  is text, as on Neo4j: `"of sou*"` is the phrase `of sou`. A backslash before punctuation or a
  space makes that character text: `prefix\*` is the word and `\-not` is not taken
  away. A backslash before a letter or a digit is a gap between two words, where Lucene drops it:
  `foo\bar` is the phrase `foo bar` here and the word `foobar` on Neo4j. The index holds what has
  been committed, so a search does not see its own transaction's writes. Oracle Text is in the
  regular Free image and not the slim one: without it, or with no index made, a search counts the
  words in the text of every node of the label, scores them by BM25 as Postgres does, and does see
  them. An `analyzer` is recorded with the index and not applied.
- A property over 4,000 bytes is stored and loaded whole, and a condition of the query DSL compares it whole:
  `eq`, `in`, `contains`, `startsWith`, `endsWith` and the operators that ignore case find it.
- The deprecated `GraphObjectManager.save` and `saveAll` throw `UnsupportedOperationException` on Oracle;
  that manager's loads, queries and deletes work. Cypher statements written by hand do not run, and
  neither do the migration tools `RelationshipDirectionRepair` and `PathRelationshipReport`, which are
  Cypher: they repair what saves before 0.1.0 wrote, and no graph on Oracle is that old.

**What a read looks like.** A load is one SQL/PGQ statement, written to be read beside the Cypher it
stands for. A row is called what the model calls it, with an underscore so that a field may be called
`user` or `order`, and the node of a `MATCH` has its row's name. `IS node` and `IS edge` stand where
Cypher has a label and a type, since both are data: a label is a test of `labels`, a type of `type`.
`doc` is the node as the map a load returns. Where Cypher loads a view with

```cypher
MATCH (claim:Claim) WHERE claim.id = $id
RETURN { claim: claim {.*}, people: [(claim)-[:MENTIONS]->(people:Human) | people {.*}] } AS result
```

Oracle is sent

```sql
SELECT JSON_OBJECT(
    'claim' VALUE claim_.doc,
    'people' VALUE COALESCE((
        SELECT JSON_ARRAYAGG(people_.doc ORDER BY people_.eid RETURNING JSON)
        FROM GRAPH_TABLE (drivine
            MATCH (claim_ IS node) -[e IS edge WHERE e.type = 'MENTIONS']-> (people_ IS node WHERE INSTR(',' || LTRIM(RTRIM(JSON_SERIALIZE(people_.labels), ']'), '[') || ',"', ',"Human","') > 0)
            COLUMNS (claim_.nid AS src, e.eid, people_.doc)) people_
        WHERE people_.src = claim_.nid), JSON('[]'))
    RETURNING JSON) AS result
FROM GRAPH_TABLE (drivine
    MATCH (claim_ IS node WHERE INSTR(',' || LTRIM(RTRIM(JSON_SERIALIZE(claim_.labels), ']'), '[') || ',"', ',"Claim","') > 0)
    COLUMNS (claim_.nid, claim_.props, claim_.doc)) claim_
WHERE CASE WHEN … THEN CASE JSON_VALUE(claim_.props, '$.id.type()' RETURNING VARCHAR2(16)) … END END = CASE WHEN … JSON($id) … END
  AND CASE JSON_VALUE(claim_.props, '$.id.type()' RETURNING VARCHAR2(16)) … END = CASE JSON_VALUE(JSON($id), '$.type()' RETURNING VARCHAR2(16)) … END
```

The root is found by its id's class and key, as the index over the property holds them (see
[Schema Management](10-schema-management.md#schema-management-indexes--constraints)), compared with those of the id's
JSON, bound as `$id`; the two expressions are cut short here.

A relationship field is a query of its own, under the field it fills: Oracle does not let a
`GRAPH_TABLE` name the row it is nested in, so each returns the node it starts from as `src` and is
joined to that row outside. `COLUMNS` names only what the statement reads of a row, and every column
of the root once a `whereClause` written by hand is in it. A second row for
one field is numbered (`people2_`), as when a condition on `people` is tested beside the field itself.
A label is tested with `JSON_EXISTS(… '$[*]?(@ == "Claim")')` where every node of the label is read,
which the index over labels answers, and with `INSTR` where the node is found by its id or at the end
of a relationship: the label, escaped as `JSON_SERIALIZE` escapes it, is looked for as one whole label
among the labels as `JSON_SERIALIZE` writes them, its brackets made commas. A `where`, an `orderBy` and a
seek are the Cypher the query DSL writes for Neo4j, compiled by the shared compiler as one condition or order
over the row, so they compare as Cypher does whatever kind a value is. Where a range index on the label answers
an `eq`, the condition reads the property as that index reads it, and the label is not tested on its own. The
statement then carries the compiler's hint, `SELECT /*+ NO_JSON_TABLE_TRANSFORM */`, in its outermost `SELECT`
or `DELETE`.

A `@GraphPath` field, and a list read to a depth, is the path's own rows grouped by the node reached,
so each node is there once however many ways lead to it:

```sql
'employers' VALUE COALESCE((
    SELECT JSON_ARRAYAGG(employers_.doc ORDER BY employers_.nid RETURNING JSON)
    FROM (
        SELECT reached_.src, reached_.nid, ANY_VALUE(reached_.doc) AS doc
        FROM GRAPH_TABLE (drivine
            MATCH (claim_ IS node)
                -[e1 IS edge WHERE e1.type = 'MENTIONS']-> (m1 IS node WHERE INSTR(',' || LTRIM(RTRIM(JSON_SERIALIZE(m1.labels), ']'), '[') || ',"', ',"Human","') > 0)
                -[e2 IS edge WHERE e2.type = 'WORKS_AT']-> (reached_ IS node WHERE INSTR(',' || LTRIM(RTRIM(JSON_SERIALIZE(reached_.labels), ']'), '[') || ',"', ',"Company","') > 0)
            COLUMNS (claim_.nid AS src, reached_.nid, reached_.doc)) reached_
        GROUP BY reached_.src, reached_.nid
    ) employers_
    WHERE employers_.src = claim_.nid), JSON('[]'))
```

**Testing.** `OracleTestContainer` starts Oracle Free (`gvenzl/oracle-free:23-faststart`; another with
`ORACLE_TEST_IMAGE` or `-Dtest.oracle.image`) and gives a user, `drivine`, in the service `FREEPDB1`.
`@EnableDrivineTestConfig` uses it for a datasource of type `ORACLE`, or a local instance with
`USE_LOCAL_ORACLE=true` (see [TEST_CONTAINERS.md](../TEST_CONTAINERS.md)). Add the JDBC driver to the test
classpath. Without Spring:

```kotlin
val provider = JdbcConnectionProvider.pooled(
    "graph", DatabaseType.ORACLE, OracleTestContainer.getJdbcUrl(),
    OracleTestContainer.getConnectionUsername(), OracleTestContainer.getConnectionPassword(),
)
```

A test written for the graph engines usually seeds its graph and reads it back in Cypher, in
statements of no language. Those are Cypher on Oracle too, compiled as any `CypherStatement` is, so the test's fixtures
stay as they are. `SqlCypherFixtures` adds the clear, and a run of one Cypher statement (it was `OracleCypherFixtures`,
which still works, before Postgres kept a graph the same way):

```kotlin
val fixtures = SqlCypherFixtures.over(persistenceManager)   // MATCH (n) DETACH DELETE n empties the tables, the rest as it is
fixtures.execute(QuerySpecification.withStatement("CREATE (:Person {id: 'ada'})-[:KNOWS]->(:Person {id: 'bob'})"))

SqlCypherFixtures.run(persistenceManager, "MATCH (p:Person) RETURN p.id ORDER BY p.id")   // ["ada", "bob"]
SqlCypherFixtures.clear(persistenceManager)                                               // every node and relationship
```

- Before 0.9.0 a statement of no language was SQL on Oracle, Postgres and SQLite, and `SqlCypherFixtures.over` told
  Cypher from SQL by what a statement opened with. It sends each statement as it is now: a fixture in SQL is marked
  with `sqlStatement(...)`.
- The manager must name its graph (`graphName`), as one over a `JdbcConnectionProvider` does.
- `TestCleanup.beforeEach(persistenceManager, "my-test")` deletes the nodes whose `createdBy` is the tag,
  in SQL on Oracle, as it does in Cypher elsewhere.
- `SqlCypherFixtures.forStore(persistenceManager)` is the manager itself on a graph engine and the
  fixtures over it on Oracle, Postgres or SQLite, so one test, or one `PersistenceManager` bean of a
  test's Spring context, serves every store. Drivine's sample app and its own Spring tests use it so.

Drivine's own Oracle tests are left out of a plain `./gradlew test`: the image is large and the
database wants two gigabytes. Run them with

```bash
ORACLE_TESTS=true ./gradlew :test --tests '*Oracle*'
```

Without it, each test task prints `Oracle tests skipped: set ORACLE_TESTS=true to run them`. CI runs
the same command, split over the jobs `test (Oracle, 1/2)` and `test (Oracle, 2/2)`.

### Postgres

Postgres 14 or later (tested on 17), over JDBC: plain SQL, with no extension beyond pgvector, which
vector search uses where the server has it. Drivine keeps a graph in the same tables as on Oracle, so
a node carries any number of labels (a label is data, not a table), and models, the query DSL and
`StatelessGraphObjectManager` are the same as on the graph engines. Add the driver yourself:
`org.postgresql:postgresql`.

```yaml
database:
  datasources:
    graph:
      type: POSTGRES
      host: localhost
      port: 5432
      database-name: app          # the database to connect to
      user-name: app
      password: secret
      default-graph-path: drivine # names the graph's tables; this is the default
```

`user-name` and `database-name` are required, and `port` is 5432 unless given. A `cypher-dialect` or a
`protocol` means nothing here and is ignored with a warning. The graph's name names tables, so it is
letters, digits and underscores, begins with a letter, and is at most 49 characters; Postgres folds
it to lower case, so `Contracts` and `contracts` are one graph. The pool is as on Oracle (HikariCP,
`pool-max`, `connection-timeout`, `idle-timeout`), and sends a string without a type, so a statement
casts it as it needs (`stringtype=unspecified`). To use a `DataSource` the application already has:
`registry.register(JdbcConnectionProvider("graph", DatabaseType.POSTGRES, dataSource, graphName = "drivine"))`.
Drivine does not configure a `DataSource` it is given beyond the JIT threshold below: set `stringtype=unspecified` on it yourself, as
statements written by hand and the test kit's fixtures bind JSON text where a column is `jsonb`. For a
pool of Drivine's own without the YAML:

```kotlin
val provider = JdbcConnectionProvider.pooled(
    "graph", DatabaseType.POSTGRES, JdbcConnectionProvider.postgresUrl("localhost", 5432, "app"), "app", "secret",
    graphName = "drivine",
)
```

**How a graph is stored.** The tables Oracle keeps, made, where they are not there yet, before the
datasource's first connection:
`<graph>_node (nid, labels, props, stamp)` and `<graph>_edge (eid, src, dst, type, props)`, with
`labels` (a JSON array) and `props` as `jsonb`, and `<graph>_schema` for what schema management made.
A GIN index over `labels` answers whether a node carries a label. Beside them are three functions,
`<graph>_write`, `<graph>_find` and `<graph>_owns`, which a save is carried out by, and those a compiled Cypher
statement calls, as `<graph>_list_text`, which writes `toString()` of a list whose items' kinds the statement doesn't
know as Neo4j writes it, `[1, a]`, `<graph>_key_text`, which writes each key of a map's text, `<graph>_lower`, which
`toLower()` calls and which lowers each lowercased copy of a `@CaseInsensitive` field as a save writes it, and
`<graph>_to_float`, which reads a text for `toFloat()` as Neo4j does. A statement
refused only as a row reaches the refusal (`keys()` of a list, arithmetic of a truth value, a read of a node the statement
deleted) fails with the refusal's own message once the store has `<graph>_fail`, which ensuring the graph makes where
the user may make a function; a store without it, made before it and not ensured since, or a user without `EXECUTE` on
it, fails the same statements at the same rows with `invalid input syntax for type integer: "<message> …"`, the message cast to a number
([drivine-cypher-spec#400](https://github.com/liberation-data/drivine-cypher-spec/issues/400)). A save and a `CREATE` hold a
`ByteArray` alike, as the list of its signed bytes, `[1, 2, -1]` (a release before this one saved it as base64 text;
such a node loads as before). A store that an
earlier version of Drivine made in this store layout is brought up to date on first use, and keeps its rows. Where the
datasource's user may not alter it, ensuring the graph fails saying it needs ensuring by a user with DDL rights, and so
does a statement that calls `<graph>_to_float`, `<graph>_key_text` or `<graph>_lower` on it, the object manager's own (an
order of the query DSL by `div()` calls `<graph>_to_float`) as well as Cypher, each naming the
[layout's page](https://drivine.org/store-layout/23/); ensure it once as its owner. `toString()` of a list is written out
where it is read, and needs no function of the store. One
in an earlier layout is judged as on [Oracle](#oracle). A node's stamp
is the `stamp` column, returned by a load as `__drivine.stamp`. Deleting a node's row deletes its
relationships with it.

**Notes:**
- Postgres JIT-compiles no statement of Drivine's (`jit_above_cost` at -1;
  [drivine-cypher-spec#697](https://github.com/liberation-data/drivine-cypher-spec/issues/697),
  [#841](https://github.com/liberation-data/drivine-cypher-spec/issues/841)): at Postgres's default, 100,000, it
  JIT-compiled the compiled statements over tens of thousands of rows for no gain, about 17 ms a call. No threshold is
  safe, as a compiled statement's planned cost says little of its work: one planned at 6.56e11 ran in 0.2 s without JIT
  and 39 s with it at a threshold of 10 million. A pool
  of Drivine's opens each connection with `-c jit_above_cost=-1` as a startup option, before the URL's own
  `options`, so a `jit_above_cost` there wins. Where the server or a pooler before it refuses startup options, as
  PgBouncer does unless its `ignore_startup_parameters` names `options`, the refusal is logged once and each connection
  is opened without it, and with no `SET` either, which a pooler in transaction mode would hand to another client: set
  it on the database instead, `ALTER ROLE <user> SET jit_above_cost = -1`. Naming `options` in PgBouncer's
  `ignore_startup_parameters` doesn't do it: PgBouncer then drops the option, so JIT stays on. On a `DataSource` of the application's,
  Drivine runs `SET jit_above_cost = -1` on each session the first time it takes it, and again each time it takes
  it inside a transaction of the application's, whose rollback would undo the `SET`. `sets-jit-threshold: false`
  (`setsJitThreshold(false)` on a `ConnectionProviderBuilder`, `setsJitThreshold = false` to `pooled` or to the
  provider's constructor) leaves the connections as the URL, the role and the database set them.
- A statement written by hand is Cypher, compiled as below, unless it is marked SQL with `sqlStatement(...)` or the
  datasource defaults to SQL, as on Oracle. In SQL, parameters are named `$name`; a collection is bound as JSON, for
  `CAST($list AS jsonb)` to read. A `json` or `jsonb` column comes back as a map, so
  `SELECT jsonb_build_object(…)` hydrates with `.transform(MyView::class.java)`. A function body in
  dollar quotes, `$fn$ … $fn$`, is left as it is.
- A `CypherStatement` is compiled to SQL over the graph's tables, as on Oracle: a read is a query,
  and a write a function made for the statement in `pg_temp`, applied whole or not at all. See
  [Cypher on a relational database](05-cypher-on-a-relational-database.md#cypher-on-a-relational-database).
- A write's loop over its rows that reads the node or edge table for each row, where it adds to that table or joins it to
  the rows of a `CALL { … }`, runs with `enable_seqscan`, `enable_hashjoin`, `enable_mergejoin` and `enable_material`
  off, set back after it to what they were ([#609](https://github.com/liberation-data/drivine4j/issues/609),
  [#631](https://github.com/liberation-data/drivine4j/issues/631)). Postgres kept a plan made while the table was empty,
  or took a `CALL`'s one row for 100, and read the whole table for each row: `MATCH (n) MERGE (n)-[:R]->(n)` took 28 s
  over 20,000 nodes where it now takes under 1 s. The settings are set for the transaction (`set_config(…, true)`), so a
  statement that fails leaves them as its transaction or savepoint had them.
- A statement's rows, a JSON list, read each row's node or relationship back from its table by its id through a probe
  of the table's key, `LEFT JOIN LATERAL (SELECT * FROM … WHERE nid = … OFFSET 0) … ON TRUE`, not a plain join
  ([#644](https://github.com/liberation-data/drivine4j/issues/644)). A plain join is planned by the table's
  statistics, and where they said the table was empty while it still had pages, as an `ANALYZE` just after a `DELETE`
  leaves them, each row was compared with every row of the table: a `FOREACH` over 20,000 nodes took 19 s where it now
  takes under 1 s. The probe is a scan of the key's index whatever the statistics say.
- After a graph is emptied by `DELETE` and loaded again, analyze its tables before reading it:

  ```sql
  ANALYZE <graph>_node, <graph>_edge;
  ```

  An `ANALYZE` (or an autoanalyze) that ran while the node table was empty leaves statistics that say it holds no rows
  over the pages its deleted rows left, and a read that joins it twice is then planned as a scan of every node for each
  node: `MATCH (:A)-[r:R]->(:A) RETURN count(r)` took 470 s over 20,000 nodes, and 18 ms once the table was analyzed
  ([#673](https://github.com/liberation-data/drivine4j/issues/673); the compiled read is
  [liberation-data/drivine#680](https://github.com/liberation-data/drivine/issues/680)). Autoanalyze puts it right on its
  own within about a minute with Postgres's default settings; a read planned before then is slow until it ends.
- A temporal value is held as a tagged map of its ISO 8601 text and the key it orders by (`{"$t": "datetime", "v": "…", "s": "…"}`), and a year before 1 is numbered, as on Oracle.
- Compiled Cypher works float arithmetic and `sum()` out in doubles (`float8`), as Neo4j does: `0.1 + 0.2` is
  `0.30000000000000004` ([drivine-cypher-spec#793](https://github.com/liberation-data/drivine-cypher-spec/issues/793)).
  Integers stay exact `numeric`, as Neo4j's longs are. A float's text carries no trailing zeros: `toString(4.0 / 2)`
  is `"2.0"`.
- `jsonb` holds no NaN or infinity. A statement given one as a parameter writes it as a number past any double's,
  and works with it as the float it is, as Neo4j does; the rows give it back as that float. A statement that writes
  and is given one is refused, rather than store that number, and so is a save of one, with the same message.
- A statement that reads and may work NaN or an infinity out is compiled the same way, decided as it is compiled: one
  that divides or takes `%` by anything but a number other than 0 written in it or given, or takes `toFloat` of anything
  but a number, or a text that names neither, written in it or given. So a number divided by a float zero is NaN or an
  infinity, as on Neo4j (`0.0 / 0.0`, `$x / 0.0`), where `numeric` fails, and `toFloat('NaN')` is NaN. Such a
  statement's SQL is longer (`RETURN n.x / n.y` about three times) and slower: over 20,000 nodes, `n.x / n.y` of the
  2,000 a filter keeps takes about 1.8 times as long (18 ms against 10), and three values worked out from each node
  about 3 times (226 ms against 75). Any other statement compiles exactly as before. A statement that writes and divides
  a float by zero fails with `division by zero`, rather than store that number, and `toFloat` of a text that names NaN
  or an infinity is null in it. An integer divided by an integer zero fails, as on Neo4j, but a float divided by one is
  as by a float zero, as Neo4j 2026.11.0 gives it: `1.0 / 0` is an infinity.
- A statement that writes and returns rows is one with `RETURNING`, or a data-modifying `WITH`: one
  statement, which writes nothing when it fails.
- A raw `whereClause` is a SQL predicate. A property of the root may be written as Cypher writes it
  (`issue.state = 'open'`); anything more is SQL over `issue.props`, `issue.labels` and `issue.stamp`
  (`issue.props ->> 'state'`). Postgres's `?` operators cannot be used: JDBC takes a `?` for a parameter.
  A property so written is read as text, a date or a moment as its ISO 8601 text, which no range index
  holds: the query DSL's `where` is answered by one.
- A save is a plan of steps, the same plan Oracle's block carries out, which `<graph>_write` carries
  out in one statement: applied whole or not at all, and stamped and checked as on the graph engines.
  A node is found by its id and its labels, then locked by its key and looked at again. Another writer
  that changes a node in SQL should give it a new stamp, as on Oracle.
- A save the database turns away for a serialization failure (`40001`) or a deadlock (`40P01`) is run
  again, as on Neo4j, Memgraph and Oracle.
- `saveAll` saves fragments 500 to a statement, and each view by a statement of its own, in one
  transaction; `patchAll` writes 500 nodes to a statement.
- A compiled walk of several hops over a large graph can be planned as a parallel hash join. That join can need more
  shared memory than Docker gives a container by default (64 MB of `/dev/shm`), and then Postgres fails with
  `could not resize shared memory segment … No space left on device`. Graph Bench's 4-hop walk over 1.5 million
  relationships does. Give the container more shared memory (`docker run --shm-size=1g`, or `shm_size` in Compose), or
  turn parallel query down for such statements (`max_parallel_workers_per_gather = 0`).
- A delete is one statement, and can cascade with `DELETE_ALL` and `DELETE_ORPHAN`.
- A compiled `MATCH` that compares a property by `=` with a value a row holds (`UNWIND $rows AS row MATCH (n:Person {id:
  row.id})`, `UNWIND $ids AS id MATCH (n:Person {id: id})`, or `WHERE n.id = row.id`) is read through the range index or the uniqueness constraint over the property,
  as one compared with a text given is: beside the comparison stands a test of the property's text among the texts the
  value can be stored as: a number's with no zeros after its point and with each count of them up to 16, since `numeric`
  keeps the scale a product makes (`0.25 * 10` is stored as `2.50`) ([#617](https://github.com/liberation-data/drivine4j/issues/617)).
  This holds where the rows are known to hold no list or map at the key: a parameter's, or a list written of literals,
  maps, lists and parameters, as APOC's export writes its rows. A list's numbers may be stored at any scale, so a row
  that may hold a list is compared as JSON alone, as before.
- A number is compared and ordered as a number only where one is stored: the text `'7'` is not `7`,
  as on the graph engines. Postgres keeps an empty string apart from null, so `""` is a value.
- A load's order and seek sort text by its code points, as Cypher does (`B, a, b`), not by the
  database's collation, and every text before every number. No range index serves them, so an ordered
  or keyset-paged load is given no index advice.
- Compiled Cypher compares and sorts text by its code points, as Cypher does (`B, a, b`), not by the
  database's collation: in the `C` collation, whose byte order is code point order in a UTF-8 database.
  In a list the statement makes, such as `ORDER BY [n.last, n.first]`, a text is ordered by its code
  points over its first 500 characters, and past them by the database's collation. A list read from
  a property, and a map, still order the texts in them by the database's collation (`ORDER BY n.tags`).
- Index the id of each node type you save, `constraints.ensure(UniquenessConstraintSpec("Person", "id"))`,
  or with a range index: without one a save reads the label's nodes to find the one it writes.
- `matches` takes a regular expression in Java's dialect, matched against the whole value, as on the
  graph engines: the shared compiler writes its escapes and classes as Postgres reads them alike, and refuses
  by name what Postgres has nothing for, such as a Unicode property (`\p{L}`) or an intersection of classes,
  rather than read it as something else. A leading `(?i)` ignores case.
- A vector index is a partial HNSW index of pgvector over the embeddings of the label's nodes that
  are of its size; a node written with another size is left out, not refused. `loadNearest` goes
  through it and is approximate; with no index made, it measures every node of the label whose
  embedding is of the vector's size, and is exact. pgvector is made with the graph where the server
  has it and the user may: without it, everything else works. Compiled Cypher's
  `db.index.vector.queryNodes` finds the index by its name or an alias in the catalog, such as the
  name Neo4j's `CREATE VECTOR INDEX` gave it, read for each statement that calls it, on the
  statement's connection, by the same rules as on Oracle. It reads the record as it is, so an index
  whose HNSW index was dropped is still found, and measures every node of the label. A graph with no
  catalog has no index to find, and inside a transaction the read runs in a savepoint, so one that
  fails fails the statement alone and the transaction goes on.
- Every label's nodes live in the graph's node table, `<graph>_node`, so the size that counts is that table's: when it
  is over `min_parallel_table_scan_size` (8 MB by default) and parallel maintenance is allowed, a vector index is built
  in parallel, even on a small label, and the build asks for nearly all of `maintenance_work_mem` (64 MB by default) as
  one segment in `/dev/shm`. In a container with Docker's default 64 MiB of `/dev/shm`, that segment of about 61 MiB
  leaves about 3 MiB for every other segment, and Postgres's own segments take about 1 MB of it, so the build fails once
  the other segments fill what is left, with `could not resize shared memory segment "/PostgreSQL.N" to 63999616 bytes:
  No space left on device`. Since v0.7.0 Drivine closes the session it builds an index on, or builds with no parallel
  workers ([#626](https://github.com/liberation-data/drivine4j/issues/626); see the Postgres "Index builds" row in
  [Schema Management: Per-engine notes](10-schema-management.md#per-engine-notes)). What is left is other index builds
  running at the same time on the same server, and other pooled sessions that ran parallel work, such as a parallel
  query, a `VACUUM` or an index build: a session that built an index in parallel keeps a segment of about 192 KB until
  it closes, so it takes about ten of them, other parallel work can keep more, and a pool keeps them open. Any one of
  these avoids it: more shared memory for the container (`--shm-size`, or `shm_size` in Compose), a lower
  `maintenance_work_mem` for the build, or `max_parallel_maintenance_workers = 0` for the build.
- `loadMatching` reads the full-text syntax Oracle reads, and counts each term in the text as Oracle
  does without Oracle Text. It scores by BM25, as Lucene and so Neo4j's full-text index do
  (`k1` 1.2, `b` 0.75): a term weighs as it is rare among the label's nodes, and a text's counts
  against its length, in characters, beside the label's average. A `prefix*` adds the same to every
  node that holds it, however often and however rare, as Lucene's prefix query does: in `kiw* melon`,
  a node with `kiwi` and no `melon` scores about 0.54 of one with both, as on Neo4j. Scored by the
  counts alone, a common word outweighed the word a query was about, and a long text won by holding
  more of everything: over
  Drivine's own docs, the top hit was Neo4j's for 6 of 21 queries, and is for 17. A full-text index
  is a GIN index of `pg_trgm` trigrams over the text, which narrows a search to the nodes that hold a
  term's words. Every node that holds a term is among them, so how rare each term is comes out the
  same; only the label's count of nodes and their average length are read from every node of it, and
  no term is matched in that read. A search sees its own transaction's writes. An `analyzer` is
  recorded with the index and not applied. A dotted name, as `org.example.models`, is words here,
  split at each dot, as it is on Oracle and SQLite: `example models` finds it, and the name itself
  is the phrase of its words. Neo4j's default analyzer keeps such a name one token, which the whole
  name finds and `example models` doesn't; `FullTextIndexSpec`'s `analyzer` picks another there.
- The deprecated `GraphObjectManager.save` and `saveAll`, and the Cypher migration tools, do not run
  on Postgres, as on Oracle; that manager's loads, queries and deletes work.

**What a read looks like.** A load is one statement, written to be read beside the Cypher it stands
for. A row is called what the model calls it, with an underscore so that a field may be called `user`
or `order`. A relationship field is a subquery over the nodes reached from the root's row: a path is
joins over the edge table, a step to a depth is a recursive query anchored at the node it starts from,
and each label is tested on its own, so that a partial index over the nodes of one is used. Where
Cypher loads a view with

```cypher
MATCH (claim:Claim) WHERE claim.id = $id
RETURN { claim: claim {.*},
         companies: [(claim)-[:MENTIONS]->(companies:Company) | companies {.*}],
         people: [(claim)-[:MENTIONS]->(people:Human) | people {.*}] } AS result
```

Postgres is sent

```sql
SELECT jsonb_build_object(
    'claim', (claim_.props || jsonb_build_object('labels', claim_.labels) || jsonb_strip_nulls(jsonb_build_object('__drivine.stamp', claim_.stamp))),
    'companies', COALESCE((
        SELECT jsonb_agg((companies_.props || jsonb_build_object('labels', companies_.labels) || jsonb_strip_nulls(jsonb_build_object('__drivine.stamp', companies_.stamp))) ORDER BY companies_.eid)
        FROM (
            SELECT e.src AS src, e.eid, e.props AS eprops, companies_.nid, companies_.labels, companies_.props, companies_.stamp
            FROM drivine_edge e
                JOIN drivine_node companies_ ON companies_.nid = e.dst
            WHERE e.src = claim_.nid
              AND e.type = 'MENTIONS'
              AND companies_.labels @> '["Company"]'
        ) companies_), '[]'::jsonb),
    'people', COALESCE((
        SELECT jsonb_agg((people_.props || jsonb_build_object('labels', people_.labels) || jsonb_strip_nulls(jsonb_build_object('__drivine.stamp', people_.stamp))) ORDER BY people_.eid)
        FROM (
            SELECT e.src AS src, e.eid, e.props AS eprops, people_.nid, people_.labels, people_.props, people_.stamp
            FROM drivine_edge e
                JOIN drivine_node people_ ON people_.nid = e.dst
            WHERE e.src = claim_.nid
              AND e.type = 'MENTIONS'
              AND people_.labels @> '["Human"]'
        ) people_), '[]'::jsonb)) AS result
FROM drivine_node claim_
WHERE claim_.labels @> '["Claim"]'
  AND (claim_.props -> 'id') = CAST($id AS jsonb)
```

The root is found by its id's JSON, bound as `$id`, as the range index or the uniqueness constraint over the property
holds it.

**Testing.** `PostgresTestContainer` starts Postgres with pgvector (`pgvector/pgvector:pg17`; another
with `POSTGRES_TEST_IMAGE` or `-Dtest.postgres.image`) and gives a user, `drivine`, and a database,
`drivine`. `@EnableDrivineTestConfig` uses it for a datasource of type `POSTGRES`, or a local
instance with `USE_LOCAL_POSTGRES=true` (see [TEST_CONTAINERS.md](../TEST_CONTAINERS.md)). Add the JDBC
driver to the test classpath. A test that seeds its graph in Cypher keeps its fixtures with
`SqlCypherFixtures`, as on Oracle, and `TestCleanup.beforeEach` works on Postgres too. Without Spring:

```kotlin
val provider = JdbcConnectionProvider.pooled(
    "graph", DatabaseType.POSTGRES, PostgresTestContainer.getJdbcUrl(),
    PostgresTestContainer.getConnectionUsername(), PostgresTestContainer.getConnectionPassword(),
)
```

Drivine's own Postgres tests run with

```bash
./gradlew :test --tests '*Postgres*'
```

They run by default, in a plain `./gradlew test`. `POSTGRES_TESTS=false` skips them. CI runs them in the
main job. A job of its own (`test (Postgres)`) runs the sample app's stateless tests and the root
module's stateless Spring tests on a Postgres datasource
(`DATABASE_DATASOURCES_GRAPH_TYPE=POSTGRES`, `DATABASE_DATASOURCES_NEO_TYPE=POSTGRES`).

### SQLite

SQLite 3.53.2 or later, over JDBC with xerial's driver: a graph in a file, with no server to run. Drivine
keeps it in the same two tables as on Oracle and Postgres, so models, the query DSL and
`StatelessGraphObjectManager` are the same as on the other stores. Add the driver yourself:
`org.xerial:sqlite-jdbc`, 3.53.2.0 or later.

Compiled Cypher needs SQLite 3.53.2. Before it, a compiled statement writes a float to 15 digits, so `0.1 + 0.2`
comes back as `0.3` (`sqlite-jdbc` 3.53.0.0 and 3.53.1.0 still do); SQLite 3.49 refuses a
`CALL` subquery that groups by a variable it imports; and a SQLite before 3.47 refuses the `-> -1` that `last()` and a
negative list index compile to (#565). So on an older `sqlite-jdbc` a Cypher statement is refused, saying which SQLite
it found and that `sqlite-jdbc` is to be upgraded. Plain SQL and the schema manager are not refused there, and neither
are the object managers, but their conditions and orders are the compiler's SQL too, and a least or greatest value of a
grouped read, and a path's order, are an ordered aggregate (`json_group_array(… ORDER BY …)`), which SQLite before
3.44 refuses: run them on 3.53.2 or later.

```yaml
database:
  datasources:
    graph:
      type: SQLITE
      database-name: /var/data/app.db  # the file, made if it is not there
      default-graph-path: drivine      # names the graph's tables; this is the default
```

`database-name` is required, and names a file: an in-memory database is refused, as each pooled
connection would open one of its own. A `host`, a `protocol` or a `cypher-dialect` means nothing here and is
ignored with a warning; a port, a user and a password are not read. The pool is HikariCP with
`pool-max`. Each connection is opened with a write-ahead log, foreign keys enforced, a wait of 30
seconds for a locked file, and the functions Drivine's statements call registered on it, so make the
provider with `JdbcConnectionProvider.sqlite`, not over a `DataSource` of your own:

```kotlin
val provider = JdbcConnectionProvider.sqlite("graph", "/var/data/app.db", graphName = "drivine")
```

**How a graph is stored.** `<graph>_node (nid, labels, props, stamp)` and
`<graph>_edge (eid, src, dst, type, props)`, made, where they are not there yet, before the datasource's
first connection, with `labels` and `props` as JSON text (not SQLite's binary
`jsonb`, so Drivine for TypeScript and for Python read the same file), and `<graph>_schema` for what
schema management made. A save is the plan of steps the other stores carry out, carried out by the
function `drivine_write` that Drivine registers on each connection: applied whole or not at all, and
stamped and checked as elsewhere. A save and a `CREATE` hold a `ByteArray` alike, as the list of its signed bytes,
`[1, 2, -1]` (a release before this one saved it as base64 text; such a node loads as before). Deleting a node's row
deletes its relationships with it.

`nid` and `eid` are `INTEGER PRIMARY KEY AUTOINCREMENT`, so the id of a node or relationship that is deleted is
never given to another, within a statement, a transaction or after it, as on Oracle and Postgres: an element id an
application holds names the element it was read from or nothing. SQLite keeps the greatest id each table has given in
its own table `sqlite_sequence`; deleting every row, as a test's cleanup does, leaves it, so ids go on from there.
A file whose graph tables an earlier Drivine made, with `INTEGER PRIMARY KEY` alone, which gives a new row the id of
the last one deleted, is refused on the provider's first connection and every one after it, with a
`ReusedIdsException` that names the graph and the file:

```
The SQLite graph 'drivine' in /data/app.db was made by an earlier Drivine, whose node and relationship ids could be reused after a delete. Make a new file and save the graph into it again.
```

There is no migration, as SQLite cannot change a table's key in place.

**Notes:**
- A statement written by hand is Cypher, compiled as below, unless it is marked SQL with `sqlStatement(...)` or the
  datasource defaults to SQL, as on Oracle. SQLite has no JSON type, so JSON a SQL statement of your own returns is
  text; one that opens with `/* drivine:json */` has each of its text values read as the JSON it is.
- A `CypherStatement` is compiled to SQL over the graph's tables, as on Oracle and Postgres (see
  [Cypher on a relational database](05-cypher-on-a-relational-database.md#cypher-on-a-relational-database)), and gives the rows a graph engine gives. A read is a query; a write is a procedure of steps, as on the other stores,
  which the function `drivine_cypher` carries out on the statement's connection under a savepoint, so it is
  applied whole or not at all. A value is JSON text: two compare as Cypher compares them (`1` equal to `1.0`,
  a map to a map of the same entries in any order) by functions Drivine registers, which also add lists and
  texts and work out temporal values with `java.time`. A query that reads the row it is in (`OPTIONAL MATCH`,
  `CALL { … }`, a variable-length walk, a shortest path) is gathered as JSON and joined with `json_each`, as
  SQLite joins no lateral query. Text compares and sorts by SQLite's `BINARY` collation; `toLower` and
  `toUpper` change the case of any letter, where SQLite's own `lower` and `upper` change ASCII alone.
- `sum()` and `avg()` add floats as doubles, as Neo4j does, so `0.1 + 0.2` sums to `0.30000000000000004` here
  too. SQLite also corrects for rounding as it adds (Kahan–Babuška summation), so a long sum of floats, or one that
  mixes an integer past 2^53 with a float, can be more accurate than Neo4j's in its last digit: `9007199254740993`
  and `0.5` sum to `9.007199254740994E15`, where Neo4j gives `9.007199254740992E15`. A result still comes back as a
  float. A `sum()` of integers whose total passes a long's range is a float, as on Neo4j
  ([drivine-cypher-spec#843](https://github.com/liberation-data/drivine-cypher-spec/issues/843)).
- An infinity is the number SQLite's JSON writes for one, and is stored, by a statement and a save alike. Its JSON holds no NaN: a statement given one as
  a parameter writes it as `{"$numberDouble": "NaN"}`, works with it as the float it is, as Neo4j does, and gives it
  back as NaN. A statement that writes and is given NaN is refused, rather than store that map, as is a save of NaN, and one that writes NaN
  it works out from an infinity (`$i - $i`, `n.inf + n.negative`) fails. A statement that may work NaN or an infinity
  out, as on [Postgres](#postgres) (dividing or taking `%` by anything but a number other than 0, `toFloat` of a text),
  is compiled as one given one: a number divided by a float zero is NaN or an infinity, as on Neo4j, and so is a float
  by an integer zero (`1.0 / 0`), as Neo4j 2026.11.0 gives it; an infinity it works out is stored. An integer divided or
  taken `%` by an integer zero fails, as on Neo4j, where SQLite's own `/` and `%` give null. NaN
  worked out from a stored infinity by any other statement (`n.inf - n.inf`, `n.inf * 0`, `n.inf % 2`, `sum()` of both
  infinities) is NaN too, as on Neo4j.
- A raw `whereClause` is a SQL predicate, as on Postgres: `n.note = 'unverified'`, or SQL over
  `n.props`, `n.labels` and `n.stamp`. SQLite's `->>` gives a JSON value as the SQL value it is (`true`
  as 1), where Postgres gives its text.
- A temporal value is held as a tagged map of its ISO 8601 text and the key it orders by, as on Postgres, and a
  moment is compared and ordered by its instant, whatever offset it was written with; one instant written at two
  offsets is still two values, which a grouped read's key keeps apart. A year before 1 is numbered as Neo4j numbers it: `0000` is 1 BC and
  `-0044` is 45 BC.
- SQLite has one writer at a time, and transactions are serializable:
  - A transaction takes the file's write lock as it begins (`BEGIN IMMEDIATE`), so no write in it is
    turned away part of the way through. Another writer, and another transaction even if it only reads,
    waits for it to end: a Drivine connection for up to `busyTimeoutMillis` (30 seconds unless you set
    it), and then fails as busy. Keep transactions short: one that holds the lock for more than 5 seconds
    is logged as a warning when it ends.
  - A read outside a transaction does not wait for a writer. The file is in WAL mode: a read sees what was committed
    when it started, and nothing of a transaction still open.
  - Outside a transaction, each statement is a transaction of its own. A save, a patch, a delete or a
    relationship write runs in one that takes the write lock as it begins, as a transaction does, so it
    waits for another writer rather than being turned away for what that writer committed. One the file
    stays locked against for longer than the wait fails, as a `DrivineException`, and is not run again: it has waited.
    One turned away without the wait is run again, as a contended save is on the other stores.
    A statement of your own that reads and then writes, run with `query` or `execute`, takes the lock only
    as it writes: run it in a transaction, or with `executeBatch`, if other connections write at the same time.
  - Each statement Drivine writes applies whole or not at all, in a transaction or outside one: a
    statement that fails part of the way undoes what it wrote.
  - SQLite rolls a whole transaction back itself on some failures: a full disk, an I/O error, running
    out of memory, an interrupted statement, or a trigger's `RAISE(ROLLBACK, …)`. After one, each later
    statement of the transaction, and its commit, fails with a `DrivineException` that says SQLite rolled
    it back and names the failure, until you roll it back: nothing after the failure is committed by
    itself. The connection asks SQLite whether a transaction is open after a statement fails, and as it is
    given back. A transaction still open then is rolled back, one your own `BEGIN` or `SAVEPOINT` began too, and a
    connection whose rollback fails is closed rather than pooled: no connection is handed out inside a
    transaction. A Spring or JTA transaction that Drivine joins is its transaction manager's to begin and end, and
    none of this is checked on it.
  - A `DataSource` of your own is opened with none of this: `JdbcConnectionProvider.sqlite(…)` makes
    the connections, with their write lock, WAL mode and the functions Drivine's statements call.
- Index the id of each node type you save, with a uniqueness constraint or a range index: each is a
  partial index over the property for the nodes of one label.
- Drivine's own two nodes, the store's stamp and the schema marker, are each found through an index of its label, so
  opening a store doesn't read every node (liberation-data/drivine-cypher-spec#936). A store made by an earlier release
  gains them when a connection that may write opens it; one that may only read opens it as before, without them.
- `matches` takes a regular expression in Java's dialect, matched against the whole value. A leading
  `(?i)` ignores case.
- A vector index is a side table of each node's embedding, packed, with a queue of the nodes written since it was last
  caught up, which the node table's triggers keep, SQL alone (liberation-data/drivine-cypher-spec#834). A vector index an
  earlier release made, a record alone, gains its table at the next `ensure`, in place, reported `AlreadyMatching`.
  `loadNearest` measures every node of the label that holds an embedding of the vector's size, so it is exact: the nodes
  the table holds by their packed embeddings, the query vector packed once, and each node written since by its JSON, so it
  is right whatever the queue holds. It first catches the table up, as a full-text search does (below), and where it
  can't, it runs as it is, only slower. A vector of another size than the index's, a record alone, or a table dropped by
  hand measures every node's JSON. Compiled Cypher's `db.index.vector.queryNodes` finds the index by its name or an alias
  in the catalog, and reads its table the same way, catching nothing up. The record is read by the same rules as on
  Oracle, from its details' text: details that aren't JSON, or details or properties kept as a blob, not text, which only
  SQLite keeps, leave the record out, not fail the search, and a name kept as a blob is read as none. A record left out
  still holds its name, or unnamed its default one, so another record's alias of that name doesn't answer for it. A
  search among ids (`loadNearestAmong`) still reads each root's JSON. `loadMatching` scores by BM25, as Postgres does. A full-text index is an FTS5
  table of each node's words, which the node table's triggers keep, SQL alone, so a store a plain
  `sqlite3` writes is kept too (SQLite 3.43 or later, built with FTS5, for every library and tool
  that writes the store). A search through it reads each word's counts from the table, and scores
  each node as it would without it, to the last bit. It first catches the table up with the nodes
  written since, in one snapshot of the store with its read: in a transaction of its own (`BEGIN
  DEFERRED`), or a savepoint inside the caller's. The catch-up asks for the write lock without
  waiting for it: on a connection that can't write, or while another connection holds the lock, the
  search reads every node of the label instead, at once, and finds and scores the same nodes. After a
  bulk load, run one search (or `ensure`) before serving: the first search catches the table up with
  every node written since, at about 37 µs a node. The same holds where an earlier release, or any
  tool that never searches, writes the store: its writes fire the triggers too, so the queue grows
  until a search of this release catches it up, once, at that cost; searches stay right throughout.
  A full-text index made by an earlier release is
  a record alone, with no FTS5 table: it is kept, and a search of it reads every node of the label as
  before, until it is made again (`indexes.recreate(spec)` or `SchemaManager.recreateAll`, see
  [Schema management](10-schema-management.md)).
- The test kit's Cypher fixtures (`SqlCypherFixtures`) work here as on Oracle and Postgres, and so does
  `TestCleanup.beforeEach`. SQLite's tests need no container.

### @JsonPacked Annotation

For engines that don't support list property values (Neptune), annotate collection fields to transparently serialize as JSON strings:

```kotlin
@RelationshipFragment
data class WorkHistory(
    val role: String,
    @JsonPacked val tags: List<String>? = null,
    val target: Organization
)
```

On write: `["backend", "senior"]` is stored as the string `'["backend","senior"]'`. On read: the JSON string is deserialized back to `List<String>`. Works across all engines.

### @GraphProperty Annotation

Overrides the **on-disk property name** for a fragment field, decoupling the stored graph property from
the Kotlin/Java field name:

```kotlin
@NodeFragment(labels = ["Chunk"])
data class ChunkNode(
    @NodeId val id: String,
    @GraphProperty("container_section_id") val containerSectionId: String? = null,
)
```

The field is `containerSectionId` everywhere in your code and the DSL (`query.containerSectionId`), but
it's stored/matched as `container_section_id` in the graph. The mapping is applied on save, load, the
generated query DSL, and index creation. It also feeds model-aware key resolution — `field("containerSectionId")`
and `field("container_section_id")` both resolve to the on-disk name.

### @PropertyBag Annotation

Maps an open `Map<String, *>` field to a set of **flat, prefixed node properties** — round-tripped on
save and load. Unlike `@JsonPacked` (one opaque JSON string), each entry becomes a real property, so
it's visible, filterable, and indexable. Mirrors Spring Data Neo4j's `@CompositeProperty` (available
as an alias).

```kotlin
@NodeFragment(labels = ["Proposition"])
data class PropositionNode(
    @NodeId val id: String,
    val text: String,
    @PropertyBag val metadata: Map<String, Any?> = emptyMap(),   // -> metadata.<key> properties
)
```

`metadata = {"source": "wiki", "score": 3}` persists as `metadata.source = "wiki"`,
`metadata.score = 3` alongside `id`/`text`. Use `prefix` to decouple the graph namespace from the
field name and `delimiter` to change the separator; a fragment may carry several bags.

- **Values** must be storable Neo4j primitives or homogeneous arrays (String, Number, Boolean,
  temporal, or arrays/lists thereof) — a nested map/object throws an `IllegalArgumentException`
  naming the key.
- **Stale keys** (removing an entry then saving) are removed under `NullPolicy.CLEAR`: the keys the
  node holds are read, and those the map no longer has are removed. The default `IGNORE` is a
  merge-patch and leaves them.
- **Read asymmetry**: `Map<String, Any?>` reads back driver-mapped types (an `Int` written returns as
  `Long`).
- **Filter by key** in the type-safe DSL — composes on the load path and inside `loadNearest` /
  `loadMatching`:

```kotlin
loadAll<PropositionView> { where { proposition.metadata.key("source") eq "wiki" } }
// -> WHERE proposition.`metadata.source` = $p
```

For a **runtime** key (not known at compile time), use the dynamic
[`property(path)` / `field(key)`](06-object-manager.md#dynamic--runtime-key-predicates) predicates instead of `.key(...)`.

Works across Neo4j, FalkorDB, and Memgraph.

**A flat bag** has no prefix: each entry is stored under its bare key, and the bag reads back every
property that no declared field and no other bag accounts for. It fits a node whose properties are
open-ended and were never namespaced. A fragment may have one, and an entry whose key is a declared
field's property, or a declared field's name, is rejected at save: a load hands those to their fields,
the `@NodeStamp` field among them.

```kotlin
@NodeFragment(labels = ["Thing"])
data class ThingNode(
    @NodeId val id: String,
    val name: String,
    @PropertyBag(flat = true) val properties: Map<String, Any?> = emptyMap(),   // -> <key> properties
)
```

### @NodeLabels Annotation

Maps a set-valued field to the node's **labels**, beyond the fixed ones the fragment declares. The
field is filled from the node's labels on load and written as real labels on save, so
`MATCH (n:Admin)` finds a node whose field holds `Admin`.

```kotlin
enum class Role { Admin, Reviewer, Author }

@NodeFragment(labels = ["Person"])
data class PersonNode(
    @NodeId val id: String,
    @NodeLabels val roles: Set<Role>,       // a closed set: only these labels are the field's
)

@NodeFragment(labels = ["Thing"])
data class ThingNode(
    @NodeId val id: String,
    @NodeLabels val labels: Set<String>,    // an open set: any label
)
```

Saving follows `NullPolicy`, as every field does:

| | `IGNORE` (default) | `CLEAR` |
|---|---|---|
| Labels in the field | added | added |
| Labels that are the field's and not in it | left | removed |

Which labels are the field's depends on its element type:

- **An enum**: its members. It reads only those, and a label outside the enum is ignored, never an
  error. An enum may not name one of the fragment's own labels.
- **`String`**: the labels it has itself written, which it records on the node in the list property
  `__drivine.labels.<fieldName>`. Because the record is on the node, a `CLEAR` save removes the same
  labels whichever process loaded the object, or if none did. It reads every label the node carries,
  so an object loaded and then saved under `CLEAR` takes on all the labels it read.

A label that is not the field's — the fragment's own, another fragment's, one written by other code —
is never removed. Names beginning `__drivine.` are reserved: a field or bag may not use them.

A fragment may carry one `@NodeLabels` field. `saveAll` saves such a fragment one statement per
object. On a relationship target in a `@GraphView`, a `String` field adds and does not remove.

### @CaseInsensitive: lookups that ignore case

`eqIgnoreCase` and `containsIgnoreCase` lowercase the property and the value in the statement (`toLower(n.email) = toLower($p)`), and an engine cannot read a property wrapped in a function from an index: a lookup by email alone reads every node of the label. Declare the field `@CaseInsensitive`, and an index that ignores case over it, and the lookup is read from the index:

```kotlin
@NodeFragment(labels = ["Account"])
data class Account(
    @NodeId val id: String,
    @CaseInsensitive @Unique(ignoreCase = true) val email: String,
)

accounts.loadAll(Account::class.java, AccountQueryDsl.INSTANCE) { where { query.email eqIgnoreCase "Ann@Example.com" } }
```

- **The copy.** Every save of the node also writes a lowercased copy of the property, under `__drivine.lower.<property>` (the property's stored name, so a `@GraphProperty` name is the one copied), beside the stamp. On Oracle, Postgres and SQLite, which hold a property named `$mail` as `$$mail`, the copy is still `__drivine.lower.$mail`. The database lowercases it, from the property as the save left it: `SET n.`__drivine.lower.email` = toLower(n.email)` on the graph engines, and on Oracle, Postgres and SQLite the lowering of compiled `toLower()`, the Cypher compiler's, which lowercases as Java's `toLowerCase(Locale.ROOT)` does on the JDK the compiler is built with, whichever JVM runs Drivine: the store's `<graph>_lower` on Oracle and Postgres, never the database's own `LOWER` or `lower`, which lower `İ`, a final sigma and the later letters otherwise, and `drivine_lower` on SQLite, whose own `lower` lowers only ASCII (liberation-data/drivine-cypher-spec#953, #960). On Oracle, a session whose user may not call the graph's functions of casing, which a user without `CREATE PROCEDURE` made no functions for, writes the same lowering out in the statement. A copy an earlier version wrote, by the database's own lowering on Oracle and Postgres or by the JVM it ran on with SQLite, is filled in again by the next `ensure`: see [filling the copy in](#filling-the-copy-in). A property with no value has no copy, and on Oracle neither has an empty text. `save`, `saveAll` (with `only` or `except` too), `create`, `patch`, `patchAll`, the save of a view and the deprecated `GraphObjectManager` all keep it in step. Cypher you send yourself does not: see [below](#cypher-of-your-own). The copy is no part of whether a save changed the node: a save that leaves the property as it was gives no new stamp, and the Neo4j check of `update` and `save(edited, from)` does not compare it.
- **Hidden.** A load does not read the copy, and a flat `@PropertyBag` never holds it: names beginning `__drivine.` are Drivine's.
- **The index.** `@RangeIndex(ignoreCase = true)`, `@Unique(ignoreCase = true)` and Neo4j's `@TextIndex(ignoreCase = true)`, or `RangeIndexSpec(…, ignoreCase = true)`, `UniquenessConstraintSpec(…, ignoreCase = true)` and `TextIndexSpec(…, ignoreCase = true)`, are made over the copy and named `<Label>_<property>_ci_range` and so on, apart from an item over the property itself. A uniqueness constraint that ignores case refuses `A@x.com` beside `a@x.com`. The annotations are refused on a field that is not `@CaseInsensitive`, since no save would keep its copy. A spec of your own that ignores case should be over a `@CaseInsensitive` field for the same reason.
- <a id="filling-the-copy-in"></a>**Filling the copy in.** A node saved before the field was `@CaseInsensitive` has no copy. `ensure` of an item that ignores case first fills the copy in on every node of the label, ten thousand at a time, then records that it has: on the store's `DrivineStore` node on the graph engines (the list `lowered`, each entry `["<Label>","<property>"]`), and as a row of kind `LOWER_COPY` in `<graph>_schema` on Oracle, Postgres and SQLite. A recorded copy is not filled in again by an `ensure` that finds the item there; `recreate`, or an `ensure` that makes the item anew, fills it in again. On Oracle, Postgres and SQLite the record holds the version of the lowering it was filled in by, and only a record of the current one counts: one an earlier version wrote, with none, is filled in again by the next `ensure`, which writes only the nodes whose copy differs, and until then a lookup lowercases the property itself. There too every `ensure` fills in again the copy of a property named with a `$`, though recorded: an earlier version wrote none, or wrote it under the held name, `__drivine.lower.$$mail`, which no lookup reads, so a node it saved is missed by a lookup until an `ensure` has run.
- **The lookup.** Once the copy of a property is recorded for a label of the fragment, `eqIgnoreCase` and `containsIgnoreCase` on it compare with the copy, the value lowercased by the database too: `n.`__drivine.lower.email` = toLower($p)` (compiled `toLower()`'s lowering on Oracle, Postgres and SQLite, as the copy is lowered). Until then they lowercase the property itself, and the value, as for any other field, and find the nodes saved before there were copies. A process learns of a copy another process recorded within a minute. This is a load's, a count's, a `deleteAll`'s, a grouped read's and a patch's condition on the root; a condition on a related node and the filter of a vector or full-text search lowercase the property itself, as does an empty value.
- **Which index serves what.** On Neo4j a RANGE index over the copy serves equality and a prefix, and a TEXT index `CONTAINS`. On Memgraph and FalkorDB the index serves equality. On Oracle and Postgres the copy is in the range index over the label's nodes, as any property is, and on SQLite in a partial index of its own, as any property's range index is; an equality is read from it.
- **A long text.** On Oracle the copy is written whole, as a `CLOB`, however long the text, but an index over it holds no copy past 4,000 bytes. So a lookup by a value that may lowercase past that, one of more than 1,333 characters, compares the copy as a `CLOB` on every node of the label instead of reading the index. Neo4j refuses to save a text too large for its range index over the copy.
- **FalkorDB makes no uniqueness constraint over the copy.** `GRAPH.CONSTRAINT` takes a property only by a plain name, and refuses one with a dot in it ([FalkorDB/FalkorDB#551](https://github.com/FalkorDB/FalkorDB/issues/551)). `ensure` of a constraint that ignores case throws a `DrivineException` there, before anything is filled in or made. A range index over the copy is made, and serves the lookup.
- <a id="cypher-of-your-own"></a>**Cypher of your own keeps no copy, on any store.** Drivine runs a statement you send as written on the graph engines, and on Oracle, Postgres and SQLite translates it to SQL and adds nothing to it. So a `SET`, `CREATE`, `MERGE` or `REMOVE` of the property leaves the copy as it was, or leaves the node without one, and so does SQL of your own. Once the copy is recorded, a lookup misses a node so written, or finds it by its old value. A node saved by a process whose fragment is not yet `@CaseInsensitive`, as while an upgrade rolls out, is missed the same way. Set the copy in the same statement, in a `SET` of its own after the one that writes the property, since an engine may read every value of one `SET` before it writes any. The same `SET` after a `REMOVE` of the property removes the copy.

  ```cypher
  MATCH (a:Account {id: $id})
  SET a.email = $email
  SET a.`__drivine.lower.email` = toLower(a.email)
  ```

  `LowerCopies.setClause("a", "email")` gives that last item. Or, after the writes, `recreate` the item that ignores case, which fills the copy in again on every node of the label:

  ```kotlin
  persistenceManager.indexes.recreate(RangeIndexSpec("Account", "email", ignoreCase = true))
  persistenceManager.constraints.recreate(UniquenessConstraintSpec("Account", "email", ignoreCase = true))
  ```
- **A field that is no longer `@CaseInsensitive`** keeps its copies and its record. Nothing reads them: a lookup on the field lowercases the property itself again, and the copies are left as they were, harmless, and out of step once the property changes. Drop the index that ignored case, which the annotations no longer allow. Should the field be made `@CaseInsensitive` again, `ensure` its index before a lookup runs: the index is made anew, so the copies are filled in again. The record is still there, so a lookup reads the copies at once, stale until then.

### Relationships of a Runtime Type

A `@GraphView` declares its relationships, type included. When the type is data — a graph whose
relationship types are not known when the model is written — use `graphObjectManager.edges`:

```kotlin
val lyre = nodeRef<ThingNode>("lyre")
val ada = nodeRef<PersonNode>("ada", "Author")       // must also carry the label Author

graphObjectManager.edges.relate(lyre, ada, type = "OWNED_BY", properties = mapOf("since" to 1990))
graphObjectManager.edges.relate(lyre, ada, type = "PLAYED_BY", mode = RelateMode.CREATE)

val owners: List<PersonNode> = graphObjectManager.edges.loadRelated(lyre, "OWNED_BY", Direction.OUTGOING)

graphObjectManager.edges.unrelate(lyre, ada, "PLAYED_BY")     // every PLAYED_BY from lyre to ada
graphObjectManager.edges.unrelateAll(lyre, "OWNED_BY")        // every OWNED_BY that leaves lyre
```

- A `NodeRef` names a stored node by fragment class and id. Both ends are matched, never created:
  if either is absent, or lacks a label the reference names, nothing is written and `relate`
  returns false. Neither node is loaded and neither's properties are touched.
- `RelateMode.MERGE` (the default) keeps at most one relationship of the type between the two nodes
  in that direction and sets its properties; `CREATE` makes another each time.
- `loadRelated` returns each related node once, as the target fragment.
- `unrelate` and `unrelateAll` remove relationships and return how many. No node is deleted.
- `relate`, `unrelate` and `unrelateAll` give the nodes at both ends a new relationship token in
  their stamp when they change something, so a `Replace` from an object loaded before is refused. A
  `relate` that merges takes both nodes' write locks before it looks for the relationship, so two
  of them on the same node run one after the other, or one is turned away by the engine and run again.
  A `relate` that finds the relationship there as it is, and an `unrelate` that finds none, mark neither.

### Cypher Dialect

Each engine uses a Cypher dialect that controls query generation. The dialect is auto-detected from the database type but can be overridden:

```yaml
      cypher-dialect: NEO4J_5    # NEO4J_5, NEO4J_4, FALKORDB, NEPTUNE, MEMGRAPH
```

