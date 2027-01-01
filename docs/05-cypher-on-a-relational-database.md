## Cypher on a relational database

Write a statement in Cypher once, and run it on any store Drivine supports. Neo4j, FalkorDB, Memgraph and Neptune run
it as written. On Postgres, Oracle and SQLite, Drivine compiles it to SQL over the node and edge tables it keeps the
graph in, and it gives the rows a graph engine gives.

### Configuration

SQLite is the quickest to try: the graph is a file, with no server to run. Add `org.xerial:sqlite-jdbc`, 3.53.2.0 or
later (an older SQLite refuses Cypher: see [Supported engines](09-supported-engines.md#sqlite)), and name the file:

```yaml
database:
  datasources:
    graph:
      type: SQLITE
      database-name: /var/data/app.db  # the file, made if it is not there
```

On Postgres, add `org.postgresql:postgresql`:

```yaml
database:
  datasources:
    graph:
      type: POSTGRES
      host: localhost
      port: 5432
      database-name: app
      user-name: app
      password: secret
```

Oracle takes `type: ORACLE` and the properties in [Oracle](09-supported-engines.md#oracle). Without Spring, give `Drivine` the same
properties:

```kotlin
val drivine = Drivine(DataSourceMap(mapOf(
    "graph" to ConnectionProperties(type = DatabaseType.SQLITE, databaseName = "/var/data/app.db")
)))
val manager = drivine.persistenceManager("graph")
```

The graph's tables are made, where they are not there yet, before the datasource's first connection, so the first
statement sent to a new store finds them, with no object manager made first. A user who may read the tables but not make
them works with a store where they are there. The tables are made committing each statement, also on a datasource whose
connections start with `autoCommit = false`. So is a statement run outside a transaction, through a
`NonTransactionalPersistenceManager` or a connection on which no transaction is begun: Drivine turns such a connection
to commit each statement as it has it, and back as it gives it back. It leaves alone a connection that is a
transaction's of the application's own, which Spring's `TransactionAwareDataSourceProxy` hands out inside a Spring
transaction (also in a wrapper that unwraps to it), and a distributed (JTA) transaction's: a statement run on it is
committed, or rolled back, with that transaction. A Drivine transaction on such a connection joins the application's,
as a `@Transactional` method joins one it is called in ([#724](https://github.com/liberation-data/drivine4j/issues/724)):
it commits nothing itself, and what it ran is committed or rolled back with the rest of the application's transaction.
One that rolls back marks the application's transaction to roll back at its end, so Spring's
`DataSourceTransactionManager` then rolls it back and throws `UnexpectedRollbackException` where it was to commit; a JTA
transaction, `JtaTransactionManager`'s too, is marked through the `TransactionSynchronizationRegistry` at
`java:comp/TransactionSynchronizationRegistry`. `JpaTransactionManager`, Hibernate's and other managers that read
only their own mark don't read the `ConnectionHolder`'s, so in a Spring transaction a Drivine rollback also registers a
transaction synchronization whose `beforeCommit` fails the commit: such a manager then rolls the transaction back and
throws that `UnexpectedRollbackException`, which says a Drivine transaction that joined it rolled back. (A JPA
transaction's connection reaches Drivine only where its `JpaDialect` gives the JDBC connection, as
`HibernateJpaDialect` does.) Under `DataSourceTransactionManager` the mark is read first, and Spring's own
`UnexpectedRollbackException` is thrown. In earlier versions a Drivine
transaction there committed the application's work so far as it ended, and left the connection committing each statement
after it. Nor are the graph's tables made on a Spring transaction's connection,
which would commit it partway: they are made on the first connection had outside one, so on a new store a Cypher
statement in the application's transaction fails until then, with a `DrivineException` that says so. A graph name that
can't name tables, such as `my-graph`, makes no tables: plain SQL still works, a Cypher statement fails with a
`DrivineException`, naming the graph and saying why, and an object manager over the graph is refused with an
`IllegalArgumentException` that says the same. A schema catalog for every database skips the datasource, and one that
names it fails.

### A write and a read

A statement is Cypher on every store unless it says otherwise, so a plain string runs on Postgres, Oracle and SQLite
as it runs on a graph engine: compiled to the store's SQL. A `CypherStatement`, as below, says so explicitly, and is
Cypher whatever the connection's default. SQL of your own is marked with `sqlStatement(...)` (a `SqlStatement`), and
runs as it is:

```kotlin
manager.query(QuerySpecification.withStatement("MATCH (p:Person) RETURN p.name"))               // Cypher, compiled
manager.query(QuerySpecification.withStatement(sqlStatement("SELECT COUNT(*) FROM graph_node"))) // SQL, as it is
```

A datasource whose statements are mostly SQL can make SQL its default instead: `defaultLanguage = QueryLanguage.SQL` in
its `ConnectionProperties`, `defaultLanguage(QueryLanguage.SQL)` on a `ConnectionProviderBuilder`, or
`database.datasources.<name>.default-language: SQL` with the Spring Boot starter. A plain string is then SQL on it, and a
`CypherStatement` is still compiled. A graph engine runs no SQL, so `SQL` as the default of a Neo4j, FalkorDB, Memgraph,
Neptune or Embabel datasource is refused as its provider is built. Before 0.9.0 a plain string was SQL on Postgres,
Oracle and SQLite, and Cypher on the graph engines: see [Cypher by default](0.9.0-cypher-by-default.md) to migrate.

```kotlin
data class Person(val name: String, val city: String)

manager.execute(
    QuerySpecification
        .withStatement(CypherStatement(
            "MERGE (p:Person {name: \$name}) SET p.city = \$city " +
            "MERGE (c:City {name: \$city}) " +
            "MERGE (p)-[:LIVES_IN]->(c)"
        ))
        .bind(mapOf("name" to "Ada", "city" to "London"))
)

val londoners: List<Person> = manager.query(
    QuerySpecification
        .withStatement(CypherStatement(
            "MATCH (p:Person)-[:LIVES_IN]->(:City {name: \$city}) " +
            "RETURN properties(p) AS person ORDER BY person.name"
        ))
        .bind(mapOf("city" to "London"))
        .transform(Person::class.java)
)   // [Person(name=Ada, city=London)]
```

The write is applied whole or not at all on each SQL store. The same read from Java:

```java
List<Person> londoners = manager.query(
    QuerySpecification
        .withStatement(new CypherStatement(
            "MATCH (p:Person)-[:LIVES_IN]->(:City {name: $city}) " +
            "RETURN properties(p) AS person ORDER BY person.name"))
        .bind(Map.of("city", "London"))
        .transform(Person.class));
```

Return one map or one value, as [RETURN Clause Best Practices](04-quick-start.md#important-return-clause-best-practices) says: a
`RETURN` of several items gives a list of them for each row.

### What is compiled

What each statement gives on each store is set out in
[drivine-cypher-spec](https://github.com/liberation-data/drivine-cypher-spec), which all three Drivine libraries run in
their tests. Each release of drivine4j passes the version of it named in that release's
`src/test/resources/cypher/VERSION`, as does each checkout. It covers reads and writes (`CREATE`, `MERGE`, `SET`,
`REMOVE`, `DELETE`), `OPTIONAL MATCH`, aggregation, `UNION`, `CALL { … }`, `EXISTS { … }`, `FOREACH`,
variable-length relationships, quantified path patterns, `shortestPath`, list comprehensions and openCypher's temporal
values.

Cypher the compiler doesn't take is refused by name before anything is sent, with a `DrivineException` such as
`SKIP or LIMIT of an expression is Cypher, and is not compiled to SQL yet.` Text that isn't Cypher is refused with the
place in the statement it stands at.

Neo4j's schema DDL (`CREATE INDEX`, `CREATE CONSTRAINT`, `DROP INDEX`, `DROP CONSTRAINT`, `CALL db.awaitIndexes`) is no
query: given to a `PersistenceManager`, it is applied to the store's schema, as
[Neo4j schema DDL on the SQL stores](10-schema-management.md#neo4j-schema-ddl-on-the-sql-stores) describes, and the
compiler alone refuses it.

A statement is translated as written, and nothing is added to it. So a write of a
[`@CaseInsensitive`](09-supported-engines.md#caseinsensitive-lookups-that-ignore-case) property leaves the lowercased
copy the object managers keep beside it as it was, on these stores as on the graph engines: set the copy in the same
statement, or refill it afterwards ([how](09-supported-engines.md#cypher-of-your-own)).

A node's id, `id(n)` or `elementId(n)`, is the key of its row, and a relationship's is the key of its own. Where the
row must pass a comparison of one by `=` or `IN`, as a `WHERE` or one of its conditions joined by `AND` must be passed,
the store reads the row by that key: `MATCH (n) WHERE id(n) = $id`, `MATCH (n) WHERE id(n) IN $ids` and
`UNWIND $ids AS i MATCH (n) WHERE id(n) = i` read a row for each id, not every node for each. The comparison is still
Cypher's, so `5.0` is the id `5`, and a text, a list or null is no id. Under `NOT`, beside an `OR`, or as a value
(`RETURN id(n) = $id`), it reads every row it compares, as an expression of a property does. On Oracle a node of a
label the pattern names (`MATCH (n:Person) WHERE id(n) = $id`) found so tests its labels in a form the index over labels
can't answer, so Oracle reads it by the key too, not every node of the label
([details](09-supported-engines.md#oracle)).

A `DELETE` deletes the nodes and relationships of all its rows at once, a statement for each table, not one for each
row: the relationships first, then the nodes, a node's relationships going with it where it is `DETACH`. One that ends
the statement and deletes one variable, a node with `DETACH` or a relationship, of a match that binds only nodes and
relationships, reads the ids from the match itself, so `MATCH (n) DETACH DELETE n` is one SQL `DELETE`. In a `FOREACH`
or a `CALL { … }` that writes, each row is still written alone, as in Cypher.

Any other write, a `CREATE`, `MERGE`, `SET` or `REMOVE`, and a `CALL { … }` that writes and returns, is a loop over its
rows, and keeps each row it leaves in a list of the store's own that grows in place: an array of `jsonb` in PL/pgSQL, a
`JSON_ARRAY_T` in PL/SQL, a list in Drivine's function on SQLite. It is read as one JSON list once the loop is done, so
the loop takes time in proportion to its rows. Appended to a JSON list, each row copied the list, and ten times the rows
took about a hundred times as long ([#588](https://github.com/liberation-data/drivine4j/issues/588)). On Oracle, a query
that reads the row a `FOREACH` or a `CALL { … }` is written for is planned for one row (`CARDINALITY`): planned for the
8,168 rows Oracle guesses a `JSON_TABLE` of a variable holds, it read every node for each row, by a hash join.

A value whose kind the statement fixes (a literal, a list or a map written, a function that gives a float such as
`toFloat()` or `round()`, arithmetic of such numbers, a `CASE` whose values are of one such kind, an item an `UNWIND`
takes from a list written of them, or a variable a `WITH` binds to one) is refused where an operator or a function takes
another kind, as Neo4j refuses it when it plans the statement: `RETURN 123 AND true` fails with
`AND takes a truth value, not an integer, as in Neo4j.`, and so do `WITH 123 AS x RETURN x.num`, `RETURN 1 IN 'foo'` and
`RETURN left('hello', toFloat(2))`. A step of 0 in `range()`, written or given, a parameter given as
the index of a list or a map written that isn't indexed by its kind, as in `WITH [1] AS l RETURN l[$k]` given a text,
and a map, or a list of maps or of lists, written in `SET`, are refused too, though Neo4j fails on them only when a row
reaches them: such a statement is refused even where it would match nothing. A statement is compiled for each call,
with the parameters it is given, so a value given refuses that call alone: a parameter given a value of another kind
than `AND`, `OR`, `XOR`, `NOT`, `IN` or a property takes, null and a temporal value aside, is refused too, as in
`RETURN $p AND true`, `RETURN 1 IN $p` and `RETURN $p.num` with `p` 1. So are a list or a map given to `AND`, `OR`,
`XOR` or `NOT`, a map given to `IN`, and a list whose property is read. A parameter a `WITH` names again is not
(`WITH $p AS q RETURN q AND true`).

A value whose kind is known only when the row is read, such as a property or an unwound item, is compiled. Read as a
predicate (a `WHERE`, `NOT`, `XOR`, a `CASE`'s `WHEN`, or a list's or a quantifier's filter) where it turns out no truth
value, it is null, so a `WHERE` keeps no row for it, and so is a parameter read so by a `WHERE`, a `WHEN` or a filter.
Neo4j fails there on a number, a text or a temporal value, reads a list as whether it holds an item, and a map as true
([#420](https://github.com/liberation-data/drivine4j/issues/420)). A SQL store can't fail as Neo4j does: it may read the
value for a row the statement's other conditions exclude
([drivine-cypher-spec#453](https://github.com/liberation-data/drivine-cypher-spec/issues/453)). Elsewhere, where it is
of the wrong kind, the statement may give null or a truth value where Neo4j fails or gives another value, as `n.v AND
true` gives null of a number, or, as the list of an `IN`, fail as the store reads it.

A variable used as two kinds is refused too, as Neo4j refuses it: `MATCH (a)-[a]->()` or `WITH true AS n MATCH (n)`
fails with `a is a node, and is used as a relationship: a variable is of one kind, as in Neo4j.` So is one a pattern
makes where it is bound already: `MATCH (a) CREATE (a)`, a path variable bound before its `MATCH`, or a relationship
variable bound as something else. A pattern used as an expression, which tests for a match and binds nothing, is
refused where it names a variable not bound before it, as Neo4j refuses it: `MATCH (n) WHERE (n)-[r]->() RETURN n`
fails with `r is not defined: a pattern used as an expression binds no new variable, as in Neo4j. …`, where
`EXISTS { (n)-[r]->() }` may bind one. So is `size()` of a pattern, `size((a)-->())`: `COUNT { … }` counts its matches.

A `MERGE` fails where it would make a node or a relationship whose pattern gives a property that is null, as Neo4j
fails it, since no `MERGE` would find it again: `MERGE (n:X {a: null})` fails with `Cannot merge the following node
because of null property value for 'a'.`, wrapped as each store raises an error, and writes nothing. It fails only as
a row makes it, so not over no rows. On Oracle, which stores NaN, so does one whose property is NaN. On
[Postgres](09-supported-engines.md#postgres) and [SQLite](09-supported-engines.md#sqlite), which store no NaN, such a
`MERGE` fails too, as any write of NaN does there, with other words.

### How complete is it?

The [openCypher TCK](https://github.com/opencypher/openCypher/tree/main/tck) is openCypher's own test suite: 3,896
scenarios, each a graph, a query, and the rows or the error the query must give. drivine4j runs all of them through its
compiler on each SQL store, and through Neo4j itself as the reference, with the same harness. The scores below are
drivine4j with the compiler of drivine-cypher-spec v0.72.0, on 1 January 2027.

| store | lenient | strict | refused on purpose |
|---|---:|---:|---:|
| Neo4j | 3,823 (98.1%) | 3,823 (98.1%) | none |
| SQLite | 3,657 (93.9%) | 3,656 (93.8%) | 72 |
| Postgres | 3,635 (93.3%) | 3,634 (93.3%) | 188 |
| Oracle | 3,634 (93.3%) | 3,633 (93.2%) | 189 |

Neo4j's own score is the ceiling: it misses 59 scenarios the harness can't run through Drivine, such as a test procedure
or a CSV file, and 14 where Neo4j itself gives another answer than the TCK. The SQL stores miss the same 59.

**Lenient and strict.** Drivine's results are shaped differently from the TCK's, so the comparison is lenient in places:
a node is compared by its properties, and any error meets an expected one. The strict score counts an expected error only
where Drivine raised it: before the database, or as the error Neo4j raises, for a failure its compiled SQL carries Neo4j's
code for, or for a store's error Drivine maps to one ([drivine-cypher-spec#1019](https://github.com/liberation-data/drivine-cypher-spec/issues/1019)). One expected
error on each SQL store still comes from the database: a nested aggregate, `count(count(*))`.

**Refused on purpose** is Cypher the compiler doesn't take yet, refused by name with a clear error rather than answered
wrongly. On Postgres and Oracle, 116 are a moment in a time zone by name, which those stores don't hold yet
([drivine-cypher-spec#255](https://github.com/liberation-data/drivine-cypher-spec/issues/255)); on every SQL store, 54 are a
path, as a value or written in `CREATE` or `MERGE`, 10 are statements the TCK expects an error from, refused as not compiled
yet (Neo4j raises the expected error for 9 of them), 4 are an offset with seconds or a zone's local mean time, and 4 are
others, with one more on Oracle, a `SKIP` or `LIMIT` worked out from an expression.

**The rest.** On each SQL store 12 run where the TCK expects an error, or fail where it expects rows: Neo4j misses 10 of them too,
and 2 are paths. SQLite gives 96 of its time zone scenarios the right moment and offset without the zone's name, as
drivine4j reads a zone stored on SQLite back at its offset for now
([#1041](https://github.com/liberation-data/drivine4j/issues/1041)). On Postgres and Oracle, 2 durations between dates
at years -999,999,999 and +999,999,999 fail in the database.

Every night the build holds each store to the scenarios it passed, one by one, so none can slip back unnoticed.
[TCK.md](../TCK.md) has the method and how to run it.

### Where the stores differ

- A temporal value comes back as its ISO 8601 text, where a graph engine's driver gives a value of its own.
- A moment in a time zone by name, as Neo4j holds one, is stored with its zone on [SQLite](09-supported-engines.md#sqlite),
  though drivine4j reads it back at its offset for now ([#1041](https://github.com/liberation-data/drivine4j/issues/1041)),
  and refused on Postgres and Oracle, which hold no zone by name yet
  ([drivine-cypher-spec#255](https://github.com/liberation-data/drivine-cypher-spec/issues/255)): a `ZonedDateTime` in a
  zone by name, as `ZonedDateTime.now()` and `atZone(ZoneId.of("UTC"))` make one, given as a parameter or saved. Pass an
  `OffsetDateTime`, or the value's `withZoneSameInstant(ZoneOffset.UTC)`, to store it at its offset. drivine4j 12.3.0 and before
  stored such a value at its offset, its zone lost. The first write of one to a SQLite store raises the store's write floor,
  so an earlier Drivine, which would write the value back with its zone lost, is refused its updates there; its reads,
  inserts and deletes go on.
- A statement compiled from Cypher that fails as it runs, where Neo4j fails the same statement, fails on each SQL store
  with the error Neo4j's driver raises, the cause of the persistence manager's `DrivineException` as on Neo4j: a
  `ClientException` with Neo4j's GQLSTATE (`gqlStatus()`), its causes
  (`gqlCause()`) and its error code (`code()`), as `1 / 0` gives `22012` and `Neo.ClientError.Statement.ArithmeticError`
  ([drivine-cypher-spec#1019](https://github.com/liberation-data/drivine-cypher-spec/issues/1019)). Where Neo4j answers a
  statement and the store can't hold the answer, it fails with a `DrivineException` that says so.
- [Postgres](09-supported-engines.md#postgres) works float arithmetic and `sum()` out in doubles, as Neo4j does: `0.1 + 0.2`
  is `0.30000000000000004` there too ([drivine-cypher-spec#793](https://github.com/liberation-data/drivine-cypher-spec/issues/793)).
  Integers stay exact.
- [SQLite](09-supported-engines.md#sqlite) adds floats in `sum()` and `avg()` as doubles, as Neo4j does, but corrects for rounding as it
  adds, so a long sum of floats can be more accurate than Neo4j's in its last digit.
- [Oracle](09-supported-engines.md#oracle) reads an empty text as the other stores do, though its own is null: in `STARTS WITH`,
  `ENDS WITH`, `CONTAINS` and `=~`, in `size()`, `isEmpty()`, `split()` and `replace()`, and as what a text function gives. `size()` of a text past 4,000 bytes counts a
  character past U+FFFF, an emoji say, as 2 ([#729](https://github.com/liberation-data/drivine4j/issues/729)).
- A `sum()` of integers past a long's range is a float on each SQL store, as on Neo4j
  ([drivine-cypher-spec#843](https://github.com/liberation-data/drivine-cypher-spec/issues/843)). Neo4j goes on as a
  double from the row where a long would overflow, so a sum that passes the range on the way and comes back into it,
  `[9223372036854775807, 1, -1]`, is a float there and a long on each SQL store, which keeps no order and tells the
  total alone.
- Where Neo4j gives NaN or an infinity from a function (`log(0)`, `sqrt(-1)`), the statement fails on each SQL store. A
  number divided by a float zero is the NaN or infinity Neo4j gives on each (`0.0 / 0.0` is NaN, `$x / 0.0` an
  infinity), and taken `%` by one is NaN. An integer divided or taken `%` by an integer zero fails, as on Neo4j, while a
  float, NaN or an infinity divided or taken `%` by one is as by a float zero, as Java has it and Neo4j 2026.11.0 gives it:
  `1.0 / 0`, `WITH 0 AS z RETURN 1.0 / z` and `$x / 0` given a float are an infinity there and on each SQL store, `5.0 %
  $z` given `0` is NaN, and `1 / 0` fails. Neo4j 2026.10.1 failed a float divided by an integer zero, but where both
  numbers were written in the statement ([drivine-cypher-spec#899](https://github.com/liberation-data/drivine-cypher-spec/issues/899)). On Postgres, a statement that writes and divides a float by zero fails, as
  its `jsonb` holds neither. `toFloat` reads a text that names NaN or an infinity as Java does (`'NaN'`, `'-Infinity'`)
  on each SQL store, but is null in a statement that writes on Postgres. Other spellings (`'nan'`, `'inf'`,
  `'INFINITY'`) are null, as on Neo4j.
- NaN and the infinities given as parameters are the floats they are on each SQL store, as on Neo4j: NaN is equal to
  nothing and ordered with nothing, and `+`, `-`, `*` and `/` keep it. Where Neo4j gives NaN or an infinity from `^` or
  a function of numbers (`abs`, `sqrt` …) given one, Oracle gives null. So does SQLite for NaN from `^` and a function
  of numbers, and for an infinity it gives the infinity from `^`, `abs`, `round` and `floor`, and fails from `sqrt`,
  `log` and `exp`. `%` given one gives what Neo4j gives on each SQL store. Oracle stores them too. SQLite stores an
  infinity, and refuses a statement that writes and is given NaN; Postgres refuses one given either, as its `jsonb`
  holds neither. A save writes them as a statement does, and is refused where it is, with the same message. `DISTINCT`, a grouping key and a statement's `UNION` without `ALL` keep each NaN apart on each SQL
  store, which can't tell one NaN from another: `UNWIND [$p, $p] AS x RETURN count(DISTINCT x)` given NaN is 2, where
  Neo4j, keeping a NaN given once and read twice once, gives 1. A `UNION` without `ALL` in `CALL { … }` keeps rows
  that are NaN once on each SQL store, where Neo4j gives each. `DISTINCT` keeps once two lists or maps holding NaN
  that two items of one list make (`UNWIND [[0.0/0.0], [0.0/0.0]] AS r`) on each SQL store, and two stored NaNs on
  Oracle where the statement works out none, where Neo4j keeps each apart.
- A float's negative zero is kept by Neo4j and lost by each SQL store. `-0.0` comes back as `0.0`, and `toString()` of it
  is `'0.0'`, on Oracle and Postgres, whose stores hold no negative zero. On SQLite it does so where the statement writes
  it or works it out; one given as a parameter keeps its sign. It is still equal to `0.0` and `0`, and grouped with them,
  on every store, but isn't ordered before them as Neo4j orders it
  ([drivine-cypher-spec#314](https://github.com/liberation-data/drivine-cypher-spec/issues/314)).
- `<`, `<=`, `>` and `>=` order two lists item by item where the statement makes one of them a list (`n.tags < ['b']`).
  Two values whose kind it leaves open, such as two parameters or two properties, compare as null where they hold
  lists. Two maps compare as null, and two that differ do in a list too, where Neo4j orders them.
- Text is ordered by the database's collation on [Postgres](09-supported-engines.md#postgres), and by `BINARY` on [SQLite](09-supported-engines.md#sqlite).
- `CALL { … } IN TRANSACTIONS` is one statement, applied whole, where a graph engine commits each batch as it goes.
- On Oracle, a quantified path pattern's `WHERE` reads no variable from outside it.

The store sections ([Oracle](09-supported-engines.md#oracle), [Postgres](09-supported-engines.md#postgres), [SQLite](09-supported-engines.md#sqlite)) give the rest.

### Or no Cypher at all

The object manager, `StatelessGraphObjectManager`, loads, saves and queries annotated models on every store with no
Cypher to write. Use it where it does what you need, and keep Cypher for the queries it doesn't: see
[Object Manager](06-object-manager.md#object-manager---type-safe-graph-mapping).

On Postgres and Oracle it is also the faster way. It runs SQL of its own, written for the store's
tables, where a Cypher statement is compiled to SQL first; and on Oracle its statements stay prepared,
where a compiled one is prepared again each time it runs (see [Oracle](09-supported-engines.md#oracle)).

