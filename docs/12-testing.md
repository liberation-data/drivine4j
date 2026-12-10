## Testing

```kotlin
@SpringBootTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PersonRepositoryTest @Autowired constructor(
    private val repository: PersonRepository
) {
    @Test
    fun `should find person by city`() {
        val results = repository.findByCity("New York")
        assertThat(results).isNotEmpty
    }
}
```

### Automated Test Configuration (Testcontainers + Local Dev)

Drivine provides `@EnableDrivineTestConfig` for seamless test setup that works in both local development and CI:

**1. Define datasource in `application-test.yml`:**

```yaml
database:
  datasources:
    neo:
      host: localhost
      port: 7687
      user-name: neo4j
      password: password
      type: NEO4J
      database-name: neo4j
```

**2. Use `@EnableDrivineTestConfig` in your test configuration:**

```kotlin
@Configuration
@EnableDrivine
@EnableDrivineTestConfig
class TestConfig
```

**3. Control behavior with environment variable:**

```bash
# Use local Neo4j (for development - fast, inspectable)
export USE_LOCAL_NEO4J=true
./gradlew test

# Use Testcontainers (for CI - isolated, default)
./gradlew test  # USE_LOCAL_NEO4J defaults to false
```

**What happens automatically:**

- **Local Mode** (`USE_LOCAL_NEO4J=true`): Uses your application-test.yml settings as-is, connects to your local Neo4j
- **CI Mode** (default): Starts a Neo4j Testcontainer automatically and overrides host/port/password from your properties

The Testcontainer runs `neo4j:latest` (`DrivineTestContainer.DEFAULT_IMAGE`), so a new Neo4j release reaches your tests as soon as it is out. Choose another with `NEO4J_TEST_IMAGE` or `-Dtest.neo4j.image`, but not Neo4j 5.26.0 to 5.26.3, 2025.01 or 2025.02, which write the wrong relationship type for a dynamic relationship type ([neo4j/neo4j#13597](https://github.com/neo4j/neo4j/issues/13597)), fixed in 2025.03 and 5.26.4. See [TEST_CONTAINERS.md](../TEST_CONTAINERS.md#neo4j).

**Benefits:**
- ✅ One configuration works for both local dev and CI
- ✅ Zero boilerplate - no manual container setup
- ✅ Fast local development with real Neo4j
- ✅ Reliable CI with Testcontainers
- ✅ Easy debugging - set `@Rollback(false)` and inspect your local DB

### Manual TestContainers Setup

If you need more control, you can still configure Testcontainers manually:

```kotlin
@Configuration
@EnableDrivine
class TestConfig {
    @Bean
    fun dataSourceMap(): DataSourceMap {
        val props = ConnectionProperties(
            host = extractHost(DrivineTestContainer.getConnectionUrl()),
            port = extractPort(DrivineTestContainer.getConnectionUrl()),
            userName = DrivineTestContainer.getConnectionUsername(),
            password = DrivineTestContainer.getConnectionPassword(),
            type = DatabaseType.NEO4J,
            databaseName = "neo4j"
        )
        return DataSourceMap(mapOf("neo" to props))
    }

    private fun extractHost(boltUrl: String): String =
        boltUrl.substringAfter("bolt://").substringBefore(":")

    private fun extractPort(boltUrl: String): Int =
        boltUrl.substringAfter("bolt://").substringAfter(":").toIntOrNull() ?: 7687
}
```


### Holding a store to the Cypher spec

[drivine-cypher-spec](https://github.com/liberation-data/drivine-cypher-spec) says what each Cypher statement gives on
each store. drivine4j publishes its runner beside the library, as its test-jar (classifier `tests`). A store you
reach through a `ConnectionProvider` of your own can then be held to the same cases.

The jar holds `CypherSpec`, which reads a spec file, and `CypherSpecHarness`, which runs one on a store. It also holds the
spec files any Cypher store can be held to (`CypherSpecHarness.FILES`): `queries.yaml`, `writes.yaml`, `temporal.yaml`
and `results.yaml`, at the spec tag this version of drivine4j runs. It doesn't hold the files that belong to a SQL store
or are run through Drivine's own API, such as refusals, tables, plans, search and the schema marker.

The jar declares no dependencies of its own, so add what it uses beside it:

```xml
<dependency>
    <groupId>org.drivine</groupId>
    <artifactId>drivine4j</artifactId>
    <version>${drivine.version}</version>
    <classifier>tests</classifier>
    <scope>test</scope>
</dependency>
<!-- What the runner uses: JUnit Jupiter's API, kotlin-test, and Jackson's YAML format and Kotlin module -->
<dependency>
    <groupId>org.junit.jupiter</groupId>
    <artifactId>junit-jupiter</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>org.jetbrains.kotlin</groupId>
    <artifactId>kotlin-test</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>com.fasterxml.jackson.dataformat</groupId>
    <artifactId>jackson-dataformat-yaml</artifactId>
    <scope>test</scope>
</dependency>
<dependency>
    <groupId>com.fasterxml.jackson.module</groupId>
    <artifactId>jackson-module-kotlin</artifactId>
    <scope>test</scope>
</dependency>
```

In Gradle, `testImplementation("org.drivine:drivine4j:<version>:tests")` and the same four.

Run it from a JUnit 5 `@TestFactory`. You get a container for each file and a test for each case:

```kotlin
class MyStoreSpecTest {
    private val provider: ConnectionProvider = myStoreProvider()

    @TestFactory
    fun spec() = CypherSpecHarness(
        provider,
        holds = mapOf(
            "temporal.yaml" to mapOf(
                "A case's name" to listOf(CypherSpec.Hold("no duration arithmetic yet", on = listOf("neo4j"), steps = listOf(2, 3))),
            ),
        ),
    ).tests()
}
```

- **Expected rows.** Each step is chosen, and its rows expected, as for the store the harness is told. That's `neo4j` by
  default, so a store meant to answer as Neo4j does is held to Neo4j's rows. Hold to Neo4j's answers by keeping the default.
- **Holds.** A step the store can't pass yet is held, by file and case, with why: a tracked issue or a capability the
  store lacks. A hold's `on` names the store the harness runs as (`neo4j` by default) or a group (`graph`, `sql`); a
  hold for any other store doesn't apply to this run.
  - A held step is still run and must still fail. When a fix makes it pass, the case fails and says so, so the hold
    comes out.
  - `skip = true` runs neither that step nor the rest of its case, for a step that would harm what follows.
  - A hold that names a case, a step or a file the run doesn't have fails at once.
- **Clearing and seeding.** Before each case the harness removes every node (`MATCH (n) DETACH DELETE n`). For
  `queries.yaml` and `results.yaml` it then writes the file's graph. Pass `clear` and `seed` to the constructor that
  takes a `PersistenceManager` where your store needs them done otherwise.
