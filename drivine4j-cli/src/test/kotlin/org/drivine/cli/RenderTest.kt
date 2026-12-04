package org.drivine.cli

import org.drivine.query.GraphNode
import org.drivine.query.GraphPath
import org.drivine.query.GraphRelationship
import org.junit.jupiter.api.Test
import java.math.BigInteger
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.test.assertEquals

class RenderTest {

    private fun json(result: Result) = StringBuilder().also { JsonRenderer.render(result, it) }.toString()

    private fun plain(result: Result) = StringBuilder().also { PlainRenderer.render(result, it) }.toString()

    private fun json(value: Any?) = StringBuilder().also { JsonRenderer.write(value, it) }.toString()

    private fun plain(value: Any?) = StringBuilder().also { PlainRenderer.write(value, it) }.toString()

    @Test
    fun `json is one compact line per statement`() {
        assertEquals("{\"columns\":[\"n\"],\"rows\":[[1]]}\n", json(Result(listOf("n"), listOf(listOf(1L)))))
        assertEquals("{\"columns\":[\"x\"],\"rows\":[[1],[2]]}\n", json(Result(listOf("x"), listOf(listOf(1L), listOf(2L)))))
        assertEquals("{\"columns\":[\"n\"],\"rows\":[]}\n", json(Result(listOf("n"), emptyList())))
        assertEquals("{\"columns\":[],\"rows\":[]}\n", json(Result(emptyList(), emptyList())))
    }

    @Test
    fun `json writes a float as Double's toString does, and NaN and the infinities as the spec does`() {
        assertEquals("2.0", json(2.0))
        assertEquals("1.0E10", json(1.0E10))
        assertEquals("1.0E-4", json(0.0001))
        assertEquals("12345.678", json(12345.678))
        assertEquals("-0.0", json(-0.0))
        assertEquals("1.5", json(1.5f))
        assertEquals("{\"\$float\":\"NaN\"}", json(Double.NaN))
        assertEquals("{\"\$float\":\"Infinity\"}", json(Double.POSITIVE_INFINITY))
        assertEquals("{\"\$float\":\"-Infinity\"}", json(Double.NEGATIVE_INFINITY))
        assertEquals("{\"\$float\":\"NaN\"}", json(Float.NaN))
    }

    @Test
    fun `json writes a whole number exactly, past 2^53 too`() {
        assertEquals("9007199254740993", json(9007199254740993L))
        assertEquals("-1", json(-1))
        assertEquals("123456789012345678901234567890", json(BigInteger("123456789012345678901234567890")))
    }

    @Test
    fun `json escapes a text only where JSON needs it`() {
        assertEquals("\"é😀\"", json("é😀"))
        assertEquals("\"a\\\"b\\\\c\"", json("a\"b\\c"))
        assertEquals("\"\\b\\f\\n\\r\\t\"", json("\b\u000C\n\r\t"))
        assertEquals("\"\\u0000\\u001f\"", json("\u0000\u001F"))
        assertEquals("\"/\u007f\"", json("/\u007F"))
    }

    @Test
    fun `json writes lists, maps in their order, booleans, null and temporal values`() {
        assertEquals("[1.5,true,null]", json(listOf(1.5, true, null)))
        assertEquals("{\"b\":1,\"a\":[\"x\"]}", json(linkedMapOf("b" to 1L, "a" to listOf("x"))))
        assertEquals("\"2024-01-01\"", json(LocalDate.of(2024, 1, 1)))
        assertEquals("\"2024-01-01T10:00Z\"", json(OffsetDateTime.of(2024, 1, 1, 10, 0, 0, 0, ZoneOffset.UTC)))
    }

    @Test
    fun `plain prints the columns, then a line per row, and nothing for no rows`() {
        assertEquals("n, s\n1, \"a\"\n2, NULL\n", plain(Result(listOf("n", "s"), listOf(listOf(1L, "a"), listOf(2L, null)))))
        assertEquals("", plain(Result(listOf("n"), emptyList())))
    }

    @Test
    fun `plain prints each value as cypher-shell does`() {
        assertEquals("NULL", plain(null))
        assertEquals("TRUE", plain(true))
        assertEquals("FALSE", plain(false))
        assertEquals("2.0", plain(2.0))
        assertEquals("1.0E10", plain(1.0E10))
        assertEquals("1.0E-4", plain(0.0001))
        assertEquals("-0.0", plain(-0.0))
        assertEquals("NaN", plain(Double.NaN))
        assertEquals("9007199254740993", plain(9007199254740993L))
        assertEquals("[1, \"b\"]", plain(listOf(1L, "b")))
        assertEquals("{k: 2, j: [TRUE]}", plain(linkedMapOf("k" to 2L, "j" to listOf(true))))
        assertEquals("2024-01-01", plain(LocalDate.of(2024, 1, 1)))
    }

    @Test
    fun `plain escapes a quote in a text, and prints a backslash and a line break as they are`() {
        assertEquals("\"a\\\"b\\c\"", plain("a\"b\\c"))
        assertEquals("\"a\n:exit\nb\"", plain("a\n:exit\nb"))
        assertEquals("\"é😀\"", plain("é😀"))
    }

    private val a = GraphNode(listOf("B", "A"), linkedMapOf("name" to "x", "n" to 1L))
    private val b = GraphNode(listOf("B"), emptyMap())
    private val c = GraphNode(listOf("C"), emptyMap())
    private val r = GraphRelationship("R", mapOf("w" to 1L))
    private val s = GraphRelationship("S", emptyMap())

    @Test
    fun `plain prints a node and a relationship as cypher-shell does, and no braces for no properties`() {
        assertEquals("(:A:B {name: \"x\", n: 1})", plain(a))
        assertEquals("(:B)", plain(b))
        assertEquals("()", plain(GraphNode(emptyList(), emptyMap())))
        assertEquals("({k: [1, {m: 2}]})", plain(GraphNode(emptyList(), mapOf("k" to listOf(1L, mapOf("m" to 2L))))))
        assertEquals("[:R {w: 1}]", plain(r))
        assertEquals("[:S]", plain(s))
        assertEquals("[(:B), {k: [:S]}]", plain(listOf(b, mapOf("k" to s))))
    }

    @Test
    fun `plain prints a path along and against each relationship's direction`() {
        assertEquals("(:B)-[:R {w: 1}]->(:C)<-[:S]-(:B)", plain(GraphPath(listOf(b, c, b), listOf(r, s), listOf(true, false))))
        assertEquals("(:B)<-[:S]-(:C)", plain(GraphPath(listOf(b, c), listOf(s), listOf(false))))
        assertEquals("(:B)", plain(GraphPath(listOf(b), emptyList(), emptyList())))
    }

    @Test
    fun `json writes a node, a relationship and a path as objects tagged with their kind, with no ids`() {
        assertEquals("{\"\$t\":\"node\",\"labels\":[\"A\",\"B\"],\"properties\":{\"name\":\"x\",\"n\":1}}", json(a))
        assertEquals("{\"\$t\":\"relationship\",\"type\":\"S\",\"properties\":{}}", json(s))
        assertEquals(
            "{\"\$t\":\"path\",\"nodes\":[{\"\$t\":\"node\",\"labels\":[\"B\"],\"properties\":{}},{\"\$t\":\"node\",\"labels\":[\"C\"],\"properties\":{}}]," +
                "\"relationships\":[{\"\$t\":\"relationship\",\"type\":\"S\",\"properties\":{}}],\"forward\":[false]}",
            json(GraphPath(listOf(b, c), listOf(s), listOf(false))),
        )
        assertEquals("{\"columns\":[\"n\"],\"rows\":[[{\"\$t\":\"node\",\"labels\":[\"B\"],\"properties\":{}}]]}\n", json(Result(listOf("n"), listOf(listOf(b)))))
    }

    @Test
    fun `json writes a map with a key of $t inside a map tagged so, at any depth, and any other map as it is`() {
        assertEquals("{\"\$t\":\"map\",\"v\":{\"\$t\":\"node\",\"labels\":[]}}", json(linkedMapOf("\$t" to "node", "labels" to emptyList<String>())))
        assertEquals("[{\"k\":{\"\$t\":\"map\",\"v\":{\"\$t\":1,\"m\":{\"\$t\":\"map\",\"v\":{\"\$t\":2}}}}}]", json(listOf(mapOf("k" to linkedMapOf("\$t" to 1L, "m" to mapOf("\$t" to 2L))))))
        assertEquals("{\"\$x\":1,\"t\":2}", json(linkedMapOf("\$x" to 1L, "t" to 2L)))
        // A node's properties with a $t key are a map of the user's own too.
        assertEquals("{\"\$t\":\"node\",\"labels\":[],\"properties\":{\"\$t\":\"map\",\"v\":{\"\$t\":1}}}", json(GraphNode(emptyList(), mapOf("\$t" to 1L))))
        // So are a relationship's, and a map in a list in a path's node.
        assertEquals("{\"\$t\":\"relationship\",\"type\":\"S\",\"properties\":{\"\$t\":\"map\",\"v\":{\"\$t\":1}}}", json(GraphRelationship("S", mapOf("\$t" to 1L))))
        assertEquals(
            "{\"\$t\":\"path\",\"nodes\":[{\"\$t\":\"node\",\"labels\":[],\"properties\":{\"l\":[{\"\$t\":\"map\",\"v\":{\"\$t\":\"node\"}}]}}]," +
                "\"relationships\":[],\"forward\":[]}",
            json(GraphPath(listOf(GraphNode(emptyList(), mapOf("l" to listOf(mapOf("\$t" to "node"))))), emptyList(), emptyList())),
        )
    }

    @Test
    fun `json escapes a map by the keys it writes, so a key that isn't a String escapes it when it is written as $t, and no other`() {
        assertEquals("{\"\$t\":\"map\",\"v\":{\"\$t\":1}}", json(mapOf(StringBuilder("\$t") to 1L)))
        assertEquals("{\"1\":2}", json(sortedMapOf(1L to 2L)))
    }

    private fun table(result: Result, table: Table = Table()) = StringBuilder().also { TableRenderer(table).render(result, it) }.toString()

    /** [result]'s table without its count of rows and timing line. */
    private fun grid(result: Result, table: Table) = table(result, table).substringBefore("\n\n") + "\n"

    @Test
    fun `table counts a character outside the BMP as one wide, and never cuts it in two`() {
        val wrapped = grid(Result(listOf("s"), listOf(listOf("ab"), listOf("😀😀😀😀"))), Table(sampleRows = 1))
        assertEquals("+------+\n| s    |\n+------+\n| \"ab\" |\n| \"😀😀😀 |\n\\ 😀\"   |\n+------+\n", wrapped)
        val cut = grid(Result(listOf("s"), listOf(listOf("ab"), listOf("😀😀😀😀"))), Table(sampleRows = 1, wrap = false))
        assertEquals("+------+\n| s    |\n+------+\n| \"ab\" |\n| \"😀😀… |\n+------+\n", cut)
    }

    @Test
    fun `table widens a column of numbers only where rows came after the sample, and not one with a null or a text in it`() {
        val numbers = Result(listOf("i", "f", "z"), listOf(listOf(1L, 1.5, null), listOf(2L, 2.5, 1L)))
        assertEquals(
            "+--------------------------------------------------+\n| i                   | f                   | z    |\n+--------------------------------------------------+\n",
            grid(numbers, Table(sampleRows = 1)).lines().take(3).joinToString("\n", postfix = "\n"),
        )
        assertEquals("+----------------+\n| i | f   | z    |\n", grid(numbers, Table(sampleRows = 2)).lines().take(2).joinToString("\n", postfix = "\n"))
    }

    @Test
    fun `table cuts a width-1 column's value to just the ellipsis, and wraps it a code point a line`() {
        // `"\n"` prints as `"`, a line break, `"`: one wide.
        val newline = Result(listOf("s"), listOf(listOf("\n")))
        assertEquals("+---+\n| s |\n+---+\n| … |\n+---+\n", grid(newline, Table(wrap = false)))
        assertEquals("+---+\n| s |\n+---+\n| \" |\n\\ \" |\n+---+\n", grid(newline, Table()))
    }

    @Test
    fun `table gives a column no narrower than one, where its name and sampled values print as nothing`() {
        val nothing = object { override fun toString() = "" }
        val result = Result(listOf(""), listOf(listOf(nothing), listOf("ab")))
        assertEquals("+---+\n|   |\n+---+\n|   |\n| \" |\n\\ a |\n\\ b |\n\\ \" |\n+---+\n", grid(result, Table(sampleRows = 1)))
        assertEquals("+---+\n|   |\n+---+\n|   |\n| … |\n+---+\n", grid(result, Table(sampleRows = 1, wrap = false)))
    }

    @Test
    fun `table sizes a column by its name where that is wider, an empty text as its quotes, and every row where the sample is larger`() {
        val result = Result(listOf("name"), listOf(listOf(""), listOf("abcdefgh")))
        val whole = "+------------+\n| name       |\n+------------+\n| \"\"         |\n| \"abcdefgh\" |\n+------------+\n"
        assertEquals(whole, grid(result, Table(sampleRows = Int.MAX_VALUE)))
        assertEquals(whole, grid(result, Table(sampleRows = 2)))
        assertEquals("+------+\n| name |\n+------+\n| \"\"   |\n| \"ab… |\n+------+\n", grid(result, Table(sampleRows = 1, wrap = false)))
    }

    @Test
    fun `auto on a terminal and table both size and wrap as the table options say`() {
        val result = Result(listOf("s"), listOf(listOf("ab"), listOf("abcd")))
        val cut = "+------+\n| s    |\n+------+\n| \"ab\" |\n| \"ab… |\n+------+\n"
        for (renderer in listOf(Renderer.of(Format.AUTO, terminal = true, Table(1, false)), Renderer.of(Format.TABLE, table = Table(1, false)))) {
            assertEquals(cut, StringBuilder().also { renderer.render(result, it) }.toString().substringBefore("\n\n") + "\n")
        }
    }

    @Test
    fun `table prints a border as wide as its header, each column as wide as its widest value, and the count of rows`() {
        assertEquals(
            "+------------+\n" +
                "| x   | s    |\n" +
                "+------------+\n" +
                "| 1   | \"a\"  |\n" +
                "| 333 | NULL |\n" +
                "+------------+\n" +
                "\n" +
                "2 rows\n" +
                "ready to start consuming query after 7 ms, results consumed after another 0 ms\n",
            table(Result(listOf("x", "s"), listOf(listOf(1L, "a"), listOf(333L, null)), millis = 7)),
        )
        // No rows: the columns' names between borders. No columns, as a write with no RETURN: no table at all.
        assertEquals("+---+\n| n |\n+---+\n+---+\n\n0 rows\nready to start consuming query after 0 ms, results consumed after another 0 ms\n", table(Result(listOf("n"), emptyList())))
        assertEquals("0 rows\nready to start consuming query after 0 ms, results consumed after another 0 ms\nCreated 2 nodes, set 1 property\n",
            table(Result(emptyList(), emptyList(), linkedMapOf("nodesCreated" to 2, "propertiesSet" to 1))))
    }

    @Test
    fun `table words each count as cypher-shell does, one and many, the first capitalised, and none where there are none`() {
        assertEquals(null, TableRenderer.counts(emptyMap()))
        assertEquals("Created 1 node, deleted 2 nodes, created 1 relationship, deleted 2 relationships, set 3 properties, added 1 label, removed 2 labels, added 1 index, removed 2 indexes, added 1 constraint, removed 2 constraints",
            TableRenderer.counts(linkedMapOf(
                "nodesCreated" to 1, "nodesDeleted" to 2, "relationshipsCreated" to 1, "relationshipsDeleted" to 2, "propertiesSet" to 3,
                "labelsAdded" to 1, "labelsRemoved" to 2, "indexesAdded" to 1, "indexesRemoved" to 2, "constraintsAdded" to 1, "constraintsRemoved" to 2,
            )))
        assertEquals("Removed 1 label", TableRenderer.counts(mapOf("labelsRemoved" to 1)))
        // In the contract's order, and only those that aren't 0, whatever the order and the zeros of the map it's given.
        assertEquals("Created 1 node, added 1 label", TableRenderer.counts(linkedMapOf("labelsAdded" to 1, "nodesDeleted" to 0, "nodesCreated" to 1)))
    }

    @Test
    fun `csv quotes a field only where it needs it, writes texts and temporals as they are, and parts results by one empty line`() {
        val csv = CsvRenderer()
        val out = StringBuilder()
        csv.render(Result(listOf("t", "d", "l", "z", "q", "r"), listOf(listOf("a\nb", LocalDate.of(2024, 1, 2), listOf(1L, "x"), null, "it's", "a\rb"))), out)
        // A result with no columns prints nothing, not even its separator.
        csv.render(Result(emptyList(), emptyList()), out)
        csv.render(Result(listOf("n"), listOf(listOf(2.0))), out)
        assertEquals("t,d,l,z,q,r\n\"a\nb\",2024-01-02,\"[1,\"\"x\"\"]\",,it's,\"a\rb\"\n\nn\n2.0\n", out.toString())
        // A run's own: another run starts with no separator.
        assertEquals("n\n1\n", StringBuilder().also { CsvRenderer().render(Result(listOf("n"), listOf(listOf(1L))), it) }.toString())
    }

    @Test
    fun `a duration prints as cypher-shell 2026_10_1 was recorded printing it, from the driver's months, days, seconds and nanoseconds`() {
        // (months, days, seconds, nanoseconds) as the Neo4j driver normalises each, its seconds floored and its nanoseconds from 0 up.
        val recorded = listOf(
            listOf(14L, 3L, 14706L, 700_000_000L) to "P1Y2M3DT4H5M6.7S",
            listOf(0L, 0L, 0L, 0L) to "PT0S",
            listOf(14L, 0L, 0L, 0L) to "P1Y2M",
            listOf(0L, 0L, 129600L, 0L) to "PT36H",
            listOf(0L, 0L, -2L, 500_000_000L) to "PT-1.5S",
            listOf(0L, 1L, -1L, 0L) to "P1DT-1S",
            listOf(0L, 0L, 0L, 1L) to "PT0.000000001S",
            listOf(0L, 14L, 0L, 0L) to "P14D",
            listOf(-12L, 0L, 0L, 0L) to "P-1Y",
            listOf(0L, 1L, 43200L, 0L) to "P1DT12H",
        )
        for ((parts, text) in recorded) assertEquals(text, Durations.text(parts[0], parts[1], parts[2], parts[3].toInt()), "$parts")
        // A fraction of a second below zero keeps its sign where no whole second is left; minutes and hours keep theirs.
        assertEquals("PT-0.5S", Durations.text(0, 0, -1, 500_000_000))
        assertEquals("PT-1H-1M-1.25S", Durations.text(0, 0, -3662, 750_000_000))
        assertEquals("P-1Y-1M", Durations.text(-13, 0, 0, 0))
        // Read through TemporalAmount, as the CLI is given the driver's IsoDuration: java.time's Duration has the same units.
        assertEquals("PT36H", Durations.text(java.time.Duration.ofHours(36)))
        assertEquals("P1Y2M3D", Durations.text(java.time.Period.of(1, 2, 3)))
        // Each part keeps its own sign; minutes below zero with a fraction; the widest seconds.
        assertEquals("P-1MT1S", Durations.text(-1, 0, 1, 0))
        assertEquals("PT-1M-0.5S", Durations.text(0, 0, -61, 500_000_000))
        assertEquals("PT-2562047788015215H-30M-8S", Durations.text(0, 0, Long.MIN_VALUE, 0))
        assertEquals("PT-2562047788015215H-30M-7.999999999S", Durations.text(0, 0, Long.MIN_VALUE, 1))
        // An amount in units a driver's duration doesn't have prints as its own toString, not as PT0S.
        val hours = object : java.time.temporal.TemporalAmount {
            override fun get(unit: java.time.temporal.TemporalUnit) = if (unit == java.time.temporal.ChronoUnit.HOURS) 2L else throw java.time.temporal.UnsupportedTemporalTypeException("$unit")
            override fun getUnits() = listOf<java.time.temporal.TemporalUnit>(java.time.temporal.ChronoUnit.HOURS)
            override fun addTo(temporal: java.time.temporal.Temporal) = temporal.plus(2, java.time.temporal.ChronoUnit.HOURS)
            override fun subtractFrom(temporal: java.time.temporal.Temporal) = temporal.minus(2, java.time.temporal.ChronoUnit.HOURS)
            override fun toString() = "PT2H"
        }
        assertEquals("PT2H", Durations.text(hours))
    }

    @Test
    fun `plain, table, json and csv each print a duration as Neo4j writes one`() {
        val duration = java.time.Period.ofMonths(14)
        assertEquals("P1Y2M", plain(duration))
        assertEquals("[P1Y2M]", plain(listOf(duration)))
        assertEquals("\"P1Y2M\"", json(duration))
        assertEquals("{\"d\":\"P1Y2M\"}", json(mapOf("d" to duration)))
        assertEquals("d,l\nP1Y2M,\"[\"\"P1Y2M\"\"]\"\n", StringBuilder().also { CsvRenderer().render(Result(listOf("d", "l"), listOf(listOf(duration, listOf(duration)))), it) }.toString())
        assertEquals(true, "| P1Y2M |" in table(Result(listOf("d"), listOf(listOf(duration)))))
    }
}
