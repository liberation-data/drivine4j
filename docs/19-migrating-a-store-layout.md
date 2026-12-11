## Migrating a graph from store layout 1 to layout 2

Drivine 0.8.0 holds a graph on Postgres, Oracle and SQLite in **store layout 2**:
- a temporal value is held as a tagged map of its ISO 8601 text and the key it orders by, so it compares and sorts as its kind;
- a float stays a float;
- a property whose name begins with `$` is held under one more `$`.

Every drivine4j before 0.8.0, Drivine for TypeScript before 6 and drivine-python before 0.9.0 wrote **layout 1**. Layout 1 held each value as the store's JSON alone: a date as its text, a whole-number float as a whole number.

A graph that still holds your nodes in layout 1 is refused on its first connection, with a `StoreLayoutException` that names the graph. There are two ways forward:
- **Export and import.** Export the graph with the Drivine version that wrote it, and import it with this one.
- **Migrate it in place**, as this page describes. `StoreLayoutMigration` rewrites every row once, in batches, and can be stopped and resumed at any point.

Neo4j, Memgraph and FalkorDB hold values natively and have no store layout: nothing on this page applies to them.

### Which graphs it migrates

It migrates graphs on Postgres, Oracle and SQLite written by drivine4j 0.7.0, Drivine for TypeScript 5.0.0 or drivine-python 0.8.0, the last releases of layout 1. Each library's tests write a graph with its own last layout-1 release and migrate it, on each store. A graph an earlier release wrote is in the same layout and is migrated the same way, but those releases aren't tested.

The shared compiler decides every step, so all three libraries migrate a graph alike, into the layout 2 each of them reads.

### Before you start

1. **Stop everything that writes to the graph.** A migration runs while nothing else uses the graph. A resume refuses a graph whose size or schema marker changed since the migration began, and a write made during the run of a value it didn't expect stops it as `invalid`.
2. **Take a backup.** The migration has no down-migration: a graph changed under it, or one you want back as it was, is restored from the backup.
   - **Postgres:** `pg_dump -t '<graph>_*'`.
   - **Oracle:** Data Pump (`expdp`) of the graph's tables.
   - **SQLite:** a copy of the file, taken while nothing has it open, or `sqlite3 <file> ".backup <copy>"`.
3. **Run it outside any transaction of your application's.** It runs on connections of its own, and is refused on a connection of a Spring or JTA transaction, which would hold all its writes until the transaction ended. On Postgres and Oracle it takes two connections at once (one holds the lock), so a pool needs room for two.

### 1. Declare what layout 1 can't tell

Layout 1 can't tell which texts are dates or moments, which whole numbers are floats, and which lists of numbers or texts are bytes. Tell the migration, label by label and property by property:

```kotlin
import org.drivine.migration.Declaration
import org.drivine.migration.Kind
import org.drivine.migration.MigrationReport.Status
import org.drivine.migration.StoreLayoutMigration

val declarations = StoreLayoutMigration.declarationsOf(Person::class.java) +
    StoreLayoutMigration.declarationsOf("KNOWS", Knows::class.java) +
    listOf(Declaration("Event", "at", Kind.DATE_TIME))
```

`declarationsOf` reads a fragment's fields:
- a temporal type (a `java.util.Date` is a moment), a float, bytes, or a list, set or array of a temporal type or a float;
- for each of the fragment's labels, inherited ones too.

`declarationsOf("KNOWS", Knows::class.java)` does the same for a relationship fragment.

Some fields layout 1 saved in another form than their kind's, and these get no declaration, so they are kept as they are:
- a `java.time.Duration`, saved as its seconds, a number;
- a field that is `@JsonPacked`, saved as JSON text;
- a field that carries `@JsonSerialize` or `@JsonFormat`, saved as it says.

A property nobody declares is kept as layout 1 held it: a date-looking text stays a text.

### 2. Dry run

```kotlin
val migration = StoreLayoutMigration(provider)
val report = migration.migrate(declarations, dryRun = true)
```

A dry run writes nothing. Its `MigrationReport` gives:

- **`tables`:** the rows of nodes and of relationships, and how many would change.
- **`properties`:** for each label and property a rewrite changes, the count of each change, and each value that is no value of its declared kind, with why.
- **`candidates`:** properties you didn't declare whose values all read as one kind. Declare them if they are that kind. They are never applied otherwise.
- **`collisions`:** the uniqueness constraints' keys that may collide.

**What a dry run's collisions cover.** A dry run checks each uniqueness constraint over the values as layout 1 holds them. Some keys are distinct in layout 1 but one value in layout 2, and the dry run doesn't report those. For example, two spellings of one moment, `2024-03-15T10:30:00.5Z` and `2024-03-15T10:30:00.500Z`, declared `DATE_TIME` under a unique key. Such a collision is found after the writes: the migration stops at `COLLISIONS`, and once corrected it resumes (see [Collisions](#collisions)). Checking rewritten values in the dry run is tracked in [drivine-cypher-spec#429](https://github.com/liberation-data/drivine-cypher-spec/issues/429).

### 3. Migrate

```kotlin
val report = migration.migrate(declarations)
when (report.status) {
    Status.MIGRATED -> println("Migrated: ${report.tables}")
    else -> println("${report.status}: ${report.message}")
}
```

The migration drops layout 1's indexes first, then reads and rewrites the nodes, then the relationships, 1000 rows at a time (`batchSize`). Each batch's rows are written with the migration's checkpoint in one transaction, so each row is rewritten exactly once. Then it checks the uniqueness constraints, stamps the graph layout 2 and drops its checkpoint.

How a migration ends (`MigrationReport.Status`):

| Status | Meaning | What to do |
|---|---|---|
| `MIGRATED` | The graph is in layout 2. | Start the application (see [After](#after-the-migration)). |
| `CURRENT` | The graph is in layout 2 already. | Nothing, unless a client of layout 1 wrote to it since: then [repair it](#repairing-what-a-client-of-layout-1-wrote-after-the-migration). |
| `EMPTY` | The graph holds no nodes of yours. | Nothing. A first connection stamps it. |
| `DRY_RUN` | A dry run's report. Nothing was written. | Read it, then migrate. |
| `INVALID` | A declared property holds a value that isn't of its kind. Nothing was written, unless the value was written to the graph during the migration: then the batches before its own are written, and the graph keeps its checkpoint. | Declare it otherwise, correct the value, or keep such values (below). |
| `COLLISIONS` | Keys a uniqueness constraint holds are one value in layout 2. Every row is written, and the graph keeps its checkpoint. | Correct the rows, and run it again. |
| `IN_PROGRESS` | A dry run of a graph part way through its migration. | Run the migration again to resume it. |
| `REFUSED` | A graph of another layout, one changed since its migration began, a resume with other declarations, or another migration running. | Read the message. |
| `FAILED` | A statement failed, and the message is the store's. | Fix the cause, and run it again to resume. |

`MigrationReport.Status` also has `REPAIRED`, the end of a layout repair (re-encoding rows a client of layout 1 wrote to a graph already of layout 2, [liberation-data/drivine-cypher-spec#623](https://github.com/liberation-data/drivine-cypher-spec/issues/623)). A migration never gives it.

**Values not of their kind.** Pass `keepInvalid = true` to keep each such value as it is, named in the report, rather than refuse the graph. A dry run that finds such a value ends `INVALID`, every one listed, before it checks the collisions; with `keepInvalid = true` it goes on to check them too. Resume a migration with the same `keepInvalid` it began with.

### Collisions

The `COLLISIONS` report lists each constraint's label and properties, with a sample of the keys that collide. Correct the rows with the store's own tools, keeping their values as layout 2 holds them: delete the duplicate, or change its key. Then run the migration again. The rows are written already, so it checks the constraints again and finishes.

### Stopping and resuming

A migration stopped at any moment can be resumed: by `FAILED`, by `COLLISIONS`, by a killed session, or by the process ending. Run `migrate` again with the same declarations. A resume carries on after the last batch committed, and never rewrites a row twice.

Until every row is written, a resume is refused in these cases:
- the declarations or `keepInvalid` differ from those the migration began with;
- the graph's size, stamp or schema marker changed since it began, which means something wrote to it.

Restore such a graph from the backup.

While a migration is part way through, the graph is refused to the application's connections, and a dry run of it reports `IN_PROGRESS`.

### After the migration

- **Indexes and constraints:** the migration makes none. It drops layout 1's, which index values as layout 1 held them. Your application's schema plan makes the ones it declares at its next start, as it does on a new store (see [Schema Management](10-schema-management.md)). Until then a query that would read one scans, and no uniqueness constraint is enforced, so start the application, or ensure its schema, before anything else writes.
- **The count store** (`<graph>_count2`) is left empty, as a new store has it. Nothing reads it in this release ([drivine-cypher-spec#349](https://github.com/liberation-data/drivine-cypher-spec/issues/349)).
- **The rest is unchanged:** the graph's nodes and relationships keep their ids, and its stamp, its `DrivineStore` node, is kept and given layout 2.

### Repairing what a client of layout 1 wrote after the migration

A migrated graph is in layout 2 from then on. But a client still on a release of layout 1, such as a service not yet upgraded, or an old revision brought back by a rollback, goes on writing layout 1's shape:
- a date or a moment as its text;
- a whole-number float as a whole number;
- bytes as base64 text, or as a list of numbers from 0 to 255;
- `$x` under one `$`.

Those values are read wrong afterwards, and nothing reports an error: `WHERE p.born < date('1850-01-01')` passes over a `born` held as text. `StoreLayoutRepair` finds such values and re-encodes them as layout 2 holds them, using the same declarations the migration was given:

```kotlin
val report = StoreLayoutRepair(provider).repair(declarations)
println("${report.status}: ${report.message}")
```

Unlike a migration, a repair is safe to run at any time, while the application runs, and as often as you like:
- **It reads few rows.** It reads only the rows that may hold a value in layout 1's shape, so on a graph layout 2 wrote alone it reads none.
- **It writes only what it changes.** It writes a row only where it changes it, and only where the row still holds what it read. A row your application writes meanwhile is left as it is, for the next repair.
- **It never touches layout 2's values.** It never changes a value layout 2 wrote, so a second repair changes nothing.
- **It leaves the graph's state alone.** It holds no lock, keeps no checkpoint and changes no layout.

`dryRun = true` reports what would change and writes nothing.

How a repair ends:

| Status | Meaning |
|---|---|
| `REPAIRED` | Each value in layout 1's shape that it read is re-encoded. `tables` gives the rows read and changed. |
| `DRY_RUN` | A dry run's report. Nothing was written. |
| `EMPTY` | The graph holds no nodes of yours. |
| `REFUSED` | The graph isn't in layout 2: one in layout 1 is migrated, not repaired. The message says why. |
| `FAILED` | A statement failed, and the message is the store's. Run it again. |

What a repair can't tell, it keeps:
- **A user's own `$$x`.** A key a layout-1 client wrote as `$$x` reads as layout 2's escape of `$x`.
- **Undeclared values.** A date-shaped text in an undeclared property stays text, and a whole-number float stays whole.
- **An undeclared fractional `NUMBER` on Oracle.** It keeps every digit.

Declare the property to bring it under the repair.

The report lists, and keeps, a declared value that is neither of its kind nor in layout 1's shape (a boolean in a property declared a date, say), but only in the rows it reads. To list every value that isn't of its declared kind, run the migration's dry run, which reads every row.
