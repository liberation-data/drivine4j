package org.drivine.cli

import org.drivine.schema.RecordedItem
import org.drivine.schema.SchemaItemInfo
import org.drivine.schema.SchemaItemKind
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.Period
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `--export`'s writing of names and values, its order and its sort, with no store, and its transactions and `UNWIND`s,
 * past one of each, on SQLite: the contract's cases ("Exporting") hold a few nodes each.
 */
class ExportTest {

    @Test
    fun `a name is written as it is where it's a Java identifier with no dollar, and in backticks otherwise`() {
        listOf("born", "_under", "ünï", "class", "Upper", "a1").forEach { assertEquals(it, ExportText.name(it)) }
        assertEquals("`__drivine.stamp`", ExportText.name("__drivine.stamp"))
        assertEquals("`key with space`", ExportText.name("key with space"))
        assertEquals("`1digit`", ExportText.name("1digit"))
        assertEquals("`with-dash`", ExportText.name("with-dash"))
        assertEquals("`a\$b`", ExportText.name("a\$b"))
        assertEquals("`back``tick`", ExportText.name("back`tick"))
        assertEquals("``", ExportText.name(""))
        // Nothing but a backtick is changed: a line break stays one.
        assertEquals("`a\nb`", ExportText.name("a\nb"))
    }

    @Test
    fun `a text escapes only a backslash, a quote, a line feed, a carriage return and a tab`() {
        assertEquals("\"\"", ExportText.value(""))
        assertEquals("\"say \\\"x\\\" a\\\\b\\n\\r\\t\"", ExportText.value("say \"x\" a\\b\n\r\t"))
        assertEquals("\"it's \u2028 \u0001 é😀\"", ExportText.value("it's \u2028 \u0001 é😀"))
    }

    @Test
    fun `numbers, truth values and lists are written as Cypher literals`() {
        assertEquals("9007199254740993", ExportText.value(9007199254740993L))
        assertEquals("-42", ExportText.value(-42))
        listOf(2.0 to "2.0", 1.0E10 to "1.0E10", 1.0E-7 to "1.0E-7", 0.1 + 0.2 to "0.30000000000000004", -0.0 to "-0.0", 0.001 to "0.001")
            .forEach { (value, text) -> assertEquals(text, ExportText.value(value)) }
        assertEquals("NaN", ExportText.value(Double.NaN))
        assertEquals("Infinity", ExportText.value(Double.POSITIVE_INFINITY))
        assertEquals("-Infinity", ExportText.value(Double.NEGATIVE_INFINITY))
        assertEquals("true", ExportText.value(true))
        assertEquals("[]", ExportText.value(emptyList<Any>()))
        assertEquals("[1, \"a\", 2.0, null, [false]]", ExportText.value(listOf(1L, "a", 2.0, null, listOf(false))))
    }

    @Test
    fun `a map's keys are sorted by their UTF-16 code units, a map value's too`() {
        assertEquals(
            "{`1digit`:5, Upper:7, _under:8, a:2, aa:3, b:{y:1, z:2}, `back``tick`:4, ünï:9}",
            ExportText.properties(linkedMapOf("b" to linkedMapOf("z" to 2L, "y" to 1L), "a" to 2L, "aa" to 3L, "back`tick" to 4L, "1digit" to 5L, "Upper" to 7L, "_under" to 8L, "ünï" to 9L)),
        )
        // A surrogate pair sorts by its code units, before U+FFFD, as UTF-16 compares them.
        assertEquals("{`😀`:1, `\uFFFD`:2}", ExportText.properties(mapOf("\uFFFD" to 2L, "😀" to 1L)))
    }

    @Test
    fun `a temporal value is its function of its ISO text, with its seconds, and a year past four digits with its sign`() {
        assertEquals("date('2024-02-29')", ExportText.value(LocalDate.of(2024, 2, 29)))
        assertEquals("date('-0001-01-01')", ExportText.value(LocalDate.of(-1, 1, 1)))
        assertEquals("date('+10000-01-01')", ExportText.value(LocalDate.of(10000, 1, 1)))
        assertEquals("localtime('01:02:03.5')", ExportText.value(LocalTime.of(1, 2, 3, 500_000_000)))
        assertEquals("localtime('12:00:00')", ExportText.value(LocalTime.NOON))
        assertEquals("localtime('00:00:00.000000001')", ExportText.value(LocalTime.of(0, 0, 0, 1)))
        assertEquals("time('12:34:56+01:00')", ExportText.value(OffsetTime.of(12, 34, 56, 0, ZoneOffset.ofHours(1))))
        assertEquals("localdatetime('2024-02-29T12:00:00')", ExportText.value(LocalDateTime.of(2024, 2, 29, 12, 0)))
        assertEquals(
            "datetime('2024-02-29T12:34:56.789+05:30')",
            ExportText.value(ZonedDateTime.of(2024, 2, 29, 12, 34, 56, 789_000_000, ZoneOffset.ofHoursMinutes(5, 30))),
        )
        assertEquals("datetime('2024-02-29T12:00:00Z')", ExportText.value(OffsetDateTime.of(2024, 2, 29, 12, 0, 0, 0, ZoneOffset.UTC)))
        assertEquals(
            "datetime('2024-02-29T12:00:00+01:00[Europe/Berlin]')",
            ExportText.value(ZonedDateTime.of(2024, 2, 29, 12, 0, 0, 0, ZoneId.of("Europe/Berlin"))),
        )
        assertEquals("duration('P1Y2M')", ExportText.value(Period.ofMonths(14)))
        assertEquals("duration('P14D')", ExportText.value(Period.ofWeeks(2)))
        assertEquals("duration('PT36H')", ExportText.value(Duration.ofHours(36)))
        assertEquals("duration('PT0S')", ExportText.value(Duration.ZERO))
    }

    @Test
    fun `nodes are ordered by their labels as lists, then their properties' text, then the store's ids`() {
        fun node(labels: List<String>, text: String, id: Any) = Exporter.Node(labels, text, id, null, null, null, null)
        val ordered = listOf(
            node(emptyList(), "{x:1}", 9L),
            node(listOf("Has Space", "X", "Y"), "{k:\"labels\"}", 1L),
            node(listOf("X"), "{`1digit`:5}", 3L),
            node(listOf("X"), "{bs:\"a\"}", 2L),
            node(listOf("X"), "{k:1}", 4L),
            node(listOf("X"), "{k:1}", 10L),
            node(listOf("X", "Y"), "{}", 0L),
        )
        assertEquals(ordered, ordered.reversed().sortedWith(Exporter.NODE_ORDER))
        // Ids that are texts, as Neo4j's elementId, compare as texts.
        assertTrue(Exporter.NODE_ORDER.compare(node(emptyList(), "{}", "4:a:10"), node(emptyList(), "{}", "4:a:9")) < 0)
    }

    @Test
    fun `relationships are ordered by their start's place, their type, their end's place and their properties' text`() {
        val ordered = listOf(
            Exporter.Relationship(0, "ACTED_IN", 1, "{}"),
            Exporter.Relationship(3, "KNOWS", 4, "{}"),
            Exporter.Relationship(3, "LIKES", 1, "{stars:5}"),
            Exporter.Relationship(4, "KNOWS", 0, "{since:2001}"),
            Exporter.Relationship(4, "KNOWS", 0, "{since:2002}"),
        )
        assertEquals(ordered, ordered.reversed().sortedWith(Exporter.RELATIONSHIP_ORDER))
    }

    @Test
    fun `a sort past its budget spills to files and merges them, and can be read again`() {
        val codec = object : ExternalSort.Codec<String> {
            override fun write(item: String, out: DataOutputStream) = out.writeUTF(item)
            override fun read(input: DataInputStream): String = input.readUTF()
        }
        val items = (0 until 5000).map { "item ${(it * 7919) % 5000}" }
        ExternalSort(naturalOrder(), codec, budget = 1000) { it.length.toLong() }.use { sort ->
            items.forEach(sort::add)
            assertEquals(items.sorted(), sort.sorted().toList())
            assertTrue(sort.spilled > 1, "spilled ${sort.spilled}")
            assertEquals(items.sorted(), sort.sorted().toList())
        }
    }

    @Test
    fun `a sort's spill files are deleted on close, where a read was left part way too`() {
        val codec = object : ExternalSort.Codec<String> {
            override fun write(item: String, out: DataOutputStream) = out.writeUTF(item)
            override fun read(input: DataInputStream): String = input.readUTF()
        }
        val sort = ExternalSort(naturalOrder(), codec, budget = 100) { it.length.toLong() }
        val dir = sort.use {
            (0 until 500).forEach { i -> sort.add("item $i") }
            assertEquals("item 0", sort.sorted().first())
            sort.spillDir!!.also { assertTrue(java.nio.file.Files.isDirectory(it)) }
        }
        assertTrue(!java.nio.file.Files.exists(dir), "$dir is left")
    }

    @Test
    fun `a range item on two properties is one index on each where the store bundles a label's indexes, and not written where it is a composite (#960)`() {
        fun item(kind: SchemaItemKind, label: String, vararg properties: String) =
            RecordedItem(SchemaItemInfo(kind = kind, label = label, properties = properties.toList(), name = null), emptyList())
        val items = listOf(
            item(SchemaItemKind.RANGE_INDEX, "Person", "name", "born", "email"),
            item(SchemaItemKind.RANGE_INDEX, "Movie", "title"),
            // The same property listed again, as a second row for the label could: written once.
            item(SchemaItemKind.RANGE_INDEX, "Person", "born"),
            item(SchemaItemKind.FULLTEXT_INDEX, "Doc", "text"),
        )
        val constrained = setOf("Person" to listOf("email"))
        assertEquals(
            listOf(
                "CREATE RANGE INDEX FOR (n:Movie) ON (n.title);",
                "CREATE RANGE INDEX FOR (n:Person) ON (n.born);",
                "CREATE RANGE INDEX FOR (n:Person) ON (n.name);",
            ),
            Exporter.rangeIndexes(items, constrained, perLabel = true),
        )
        // Elsewhere Person(name, born, email) is one composite index, which the contract's "The schema" doesn't write.
        assertEquals(
            listOf("CREATE RANGE INDEX FOR (n:Movie) ON (n.title);", "CREATE RANGE INDEX FOR (n:Person) ON (n.born);"),
            Exporter.rangeIndexes(items, constrained, perLabel = false),
        )
        assertEquals(
            listOf("CREATE RANGE INDEX FOR (n:`Odd Label`) ON (n.`a key`);"),
            Exporter.rangeIndexes(listOf(item(SchemaItemKind.RANGE_INDEX, "Odd Label", "a key", "b")), setOf("Odd Label" to listOf("b")), perLabel = true),
        )
    }

    @Test
    fun `of two uniqueness constraints on one label, the one on the first property, sorted, gives the key`() {
        val dir = createTempDirectory("drivine-export-").toFile()
        try {
            val store = "sqlite:${File(dir, "a.db")}"
            listOf(
                "CREATE CONSTRAINT a_person_name FOR (n:Person) REQUIRE n.name IS UNIQUE",
                "CREATE CONSTRAINT b_person_email FOR (n:Person) REQUIRE n.email IS UNIQUE",
                "CREATE (:Person {name: 'Ada', email: 'ada@example.com'})",
            ).forEach { assertEquals(0, runCli(listOf("-a", store, it)).exit) }
            val exported = runCli(listOf("-a", store, "--export"))
            assertEquals(0, exported.exit, exported.stderr)
            assertTrue("UNWIND [{email:\"ada@example.com\", properties:{name:\"Ada\"}}] AS row\nCREATE (n:Person{email: row.email})" in exported.stdout, exported.stdout)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an export-where predicate ending in a comment is read to its line's end, and pages after it`() {
        val dir = createTempDirectory("drivine-export-").toFile()
        try {
            val store = "sqlite:${File(dir, "a.db")}"
            assertEquals(0, runCli(listOf("-a", store, "UNWIND range(0, 1204) AS i CREATE (:P {i: i, odd: i % 2 = 1})")).exit)
            val exported = runCli(listOf("-a", store, "--export", "--export-where", "n.odd // the odd ones"))
            assertEquals(0, exported.exit, exported.stderr)
            assertEquals(602, Regex("\\{_id:").findAll(exported.stdout).count())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `an export past 1000 nodes and relationships is written in transactions of 1000 and UNWINDs of 100, and replays`() {
        val dir = createTempDirectory("drivine-export-").toFile()
        try {
            val first = "sqlite:${File(dir, "a.db")}"
            assertEquals(0, runCli(listOf("-a", first, "UNWIND range(0, 1204) AS i CREATE (:P {i: i})")).exit)
            assertEquals(0, runCli(listOf("-a", first, "MATCH (a:P), (b:P) WHERE b.i = a.i + 1 CREATE (a)-[:NEXT {at: a.i}]->(b)")).exit)
            val exported = runCli(listOf("-a", first, "--export"))
            assertEquals(0, exported.exit, exported.stderr)
            val lines = exported.stdout.lines()
            // The schema, two of nodes, two of relationships, two cleanups (1205 nodes by their place) and the drop.
            assertEquals(8, lines.count { it == ":begin" })
            assertEquals(lines.count { it == ":begin" }, lines.count { it == ":commit" })
            val unwinds = lines.filter { it.startsWith("UNWIND [") }.map { it.split("}}, {").size }
            // Nodes: 1000 then 205, relationships: 1000 then 204, each in UNWINDs of up to 100.
            assertEquals(List(10) { 100 } + listOf(100, 100, 5) + List(10) { 100 } + listOf(100, 100, 4), unwinds)
            assertEquals(2, lines.count { it.startsWith("MATCH (n:`UNIQUE IMPORT LABEL`)  WITH n LIMIT 1000") })
            // Places follow the properties' text, compared as texts, so `}` after a digit sorts after `0`: {i:0}, {i:1000} …
            val places = (0 until 1205).map { "{i:$it}" }.sorted()
            assertEquals(listOf("{i:0}", "{i:1000}", "{i:1001}"), places.take(3))
            val rows = lines.filter { it.startsWith("UNWIND [{_id:") }.joinToString(", ")
            places.forEachIndexed { place, text -> assertTrue("{_id:$place, properties:$text}" in rows, "node $text at $place") }

            // The same text where the sorts spill to files.
            val plan = Invocation(address = first, inputs = listOf("RETURN 1")).check(emptyMap())
            Store.open(plan).use { store ->
                Exporter(store, emptyMap(), null, budget = 4096).use { exporter ->
                    exporter.read()
                    assertEquals(exported.stdout, StringBuilder().also(exporter::write).toString())
                }
            }

            // Replayed onto an empty store, it exports the same text again.
            File(dir, "export.cypher").writeText(exported.stdout)
            val second = "sqlite:${File(dir, "b.db")}"
            val replayed = runCli(listOf("-a", second, "-f", "export.cypher"), dir = dir)
            assertEquals(0, replayed.exit, replayed.stderr)
            assertEquals(exported.stdout, runCli(listOf("-a", second, "--export")).stdout)
        } finally {
            dir.deleteRecursively()
        }
    }
}
