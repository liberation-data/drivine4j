package org.drivine.cypher.api

import com.ionspin.kotlin.bignum.decimal.BigDecimal
import com.ionspin.kotlin.bignum.integer.BigInteger
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.MAX_DEPTH
import org.drivine.cypher.json.TemporalValue
import org.drivine.cypher.sql.Temporal
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The tagged JSON a host without Kotlin's types reads and writes: see [CompileJson]. */
class CompileJsonTest {

    private fun written(value: Any?) = StringBuilder().also { TypedJson.write(value, it) }.toString()

    private fun read(json: String) = TypedJson.value(CypherJson.readTree(json))

    @Test
    fun everyBoundFloatIsTaggedWholeOrNot() {
        assertEquals("{\"\$float\":\"2.0\"}", written(2.0))
        assertEquals("{\"\$float\":\"2.5\"}", written(2.5))
        assertEquals("{\"\$float\":\"1.0E23\"}", written(1e23))
        assertEquals("{\"\$float\":\"-0.0\"}", written(-0.0))
        assertEquals("{\"\$float\":\"NaN\"}", written(Double.NaN))
        assertEquals("{\"\$float\":\"-Infinity\"}", written(Double.NEGATIVE_INFINITY))
        assertEquals(
            "{\"a\":[{\"\$float\":\"1.0\"},2],\"m\":{\"\$map\":{\"\$k\":{\"\$float\":\"3.0\"},\"n\":null}}}",
            written(linkedMapOf("a" to listOf(1.0, 2L), "m" to linkedMapOf("\$k" to 3.0, "n" to null))),
        )
    }

    @Test
    fun wholeNumbersAndOtherValuesAreWrittenPlain() {
        assertEquals("2", written(2L))
        assertEquals("\"2.0\"", written("2.0"))
        assertEquals("true", written(true))
        assertEquals("123456789012345678901234567890", written(BigInteger.parseString("123456789012345678901234567890")))
        assertEquals("{\"\$bytes\":\"AAEC\"}", written(byteArrayOf(0, 1, 2)))
        assertEquals("{\"\$temporal\":\"DATE\",\"text\":\"2026-11-07\"}", written(TemporalValue(Temporal.DATE, "2026-11-07")))
    }

    @Test
    fun aRequestsFloatIsTaggedOrWrittenWithAFractionOrAnExponent() {
        for (json in listOf("{\"\$float\": 2}", "{\"\$float\": \"2.0\"}", "{\"\$float\": \"2\"}", "2.0", "2e0", "2E0")) {
            val value = read(json)
            assertTrue(value is Double && value == 2.0, "$json is the float 2.0, not $value")
        }
        assertTrue((read("{\"\$float\": \"NaN\"}") as Double).isNaN())
        assertEquals(2L, read("2"))
        assertEquals(BigInteger.parseString("9223372036854775808"), read("9223372036854775808"))
        assertEquals(mapOf("\$float" to 1L, "x" to 2L), read("{\"\$map\": {\"\$float\": 1, \"x\": 2}}"))
        assertEquals(mapOf("\$float" to 1L, "x" to 2L), read("{\"\$float\": 1, \"x\": 2}"))
        assertContentEquals(byteArrayOf(0, 1, 2), read("{\"\$bytes\": \"AAEC\"}") as ByteArray)
        assertEquals(TemporalValue(Temporal.TIME, "12:00+01:00"), read("{\"\$temporal\": \"TIME\", \"text\": \"12:00+01:00\"}"))
    }

    @Test
    fun aRefusalIsNoError() {
        val refused = CompileJson.compile("{\"store\": \"postgres\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"MATCH\"}")
        assertTrue(refused.startsWith("{\"refusal\":\"The statement is not Cypher"), refused)
        for (request in listOf("", "[]", "{\"store\": \"neo4j\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\"}", "{\"store\": \"postgres\", \"cypher\": \"RETURN 1\"}")) {
            val answer = CompileJson.compile(request)
            assertTrue(answer.startsWith("{\"error\":"), "$request: $answer")
        }
    }

    @Test
    fun aRequestThatIsNoRequestSaysWhatItLacks() {
        val cases = mapOf(
            "{\"store\": 1, \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\"}" to "A request names its store: postgres, oracle or sqlite.",
            "{\"store\": \"sqlite\", \"graph\": {}, \"cypher\": \"RETURN 1\"}" to "A request's graph has a name.",
            "{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}}" to "A request gives its statement as cypher.",
            "{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\", \"parameters\": [1]}" to "A request's parameters are a JSON object.",
        )
        for ((request, message) in cases) assertEquals("{\"error\":\"$message\"}", CompileJson.compile(request), request)
        val none = CompileJson.compile("{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\"}")
        assertEquals(none, CompileJson.compile("{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN 1\", \"parameters\": null}"))
    }

    @Test
    fun aWholeFloatGivenTaggedIsCompiledAsAFloat() {
        fun compiled(x: String) = CompileJson.compile("{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\"}, \"cypher\": \"RETURN \$x\", \"parameters\": {\"x\": $x}}")
        assertEquals(compiled("2.0"), compiled("{\"\$float\": 2}"))
        assertTrue(compiled("2.0") != compiled("2"), "the float 2.0 and the integer 2 compile alike")
    }

    @Test
    fun aGivenListsWholeNumberPastALongIsWrittenWholeNotAsItsLow64Bits() {
        // A given list that holds a null is written into the statement item by item: 2^64 + 3 not as 3 (#462).
        for (store in listOf("postgres", "oracle")) {
            fun sql(q: String) = CompileJson.compile("{\"store\": \"$store\", \"graph\": {\"name\": \"g\"}, " +
                "\"cypher\": \"MATCH (n:T) WHERE [n.x, n.y] = \$q RETURN n\", \"parameters\": {\"q\": [$q, null]}}").substringBefore("\"parameters\"")
            assertTrue("18446744073709551619" in sql("18446744073709551619"), "on $store: ${sql("18446744073709551619")}")
            assertTrue(sql("18446744073709551619") != sql("3"), "on $store, 2^64 + 3 compiles as 3")
        }
    }

    private fun request(parameters: String, graph: String = "{\"name\": \"g\"}", store: String = "sqlite") =
        CompileJson.compile("{\"store\": \"$store\", \"graph\": $graph, \"cypher\": \"RETURN \$x\", \"parameters\": {\"x\": $parameters}}")

    @Test
    fun aBytesParameterIsBoundAsTheListOfItsSignedValuesOnEachStore() {
        // As a graph engine holds bytes, and as a save writes them (liberation-data/drivine-cypher-spec#329): not base64 text.
        for (store in listOf("postgres", "oracle", "sqlite")) {
            val answer = CypherJson.readTree(request("{\"\$bytes\": \"AQL/\"}", store = store))
            assertEquals("[1,2,-1]", answer["parameters"]!!["_cy_x"]?.textValue(), "$store: $answer")
            val nested = CypherJson.readTree(request("{\"b\": [{\"\$bytes\": \"AQL/\"}]}", store = store))
            assertEquals("{\"b\":[[1,2,-1]]}", nested["parameters"]!!["_cy_x"]?.textValue(), "$store: $nested")
        }
    }

    @Test
    fun aRequestsNumberIsJsonsAlone() {
        // kotlinx.serialization takes these unquoted; a JSON number is none of them.
        for (number in listOf("1.5f", "0x1.8p1", ".5", "5.", "01", "-", "NaN", "Infinity", "1d", "tru")) {
            assertEquals("{\"error\":\"$number is no JSON value.\"}", request(number), number)
        }
        for (number in listOf("0", "-0", "1.5", "-1.5e-7", "1E+2", "123456789012345678901234567890")) {
            assertTrue(request(number).startsWith("{\"sql\":"), number)
        }
    }

    @Test
    fun aMalformedTagIsAnErrorAlikeOnEveryTarget() {
        assertEquals(
            "{\"error\":\"No temporal kind date: DATE, LOCAL_TIME, TIME, LOCAL_DATE_TIME, DATE_TIME, DURATION.\"}",
            request("{\"\$temporal\": \"date\", \"text\": \"2026-11-07\"}"),
        )
        assertEquals("{\"error\":\"For input string: \\\"two\\\"\"}", request("{\"\$float\": \"two\"}"))
        assertTrue(request("{\"\$bytes\": \"!!\"}").startsWith("{\"error\":"))
        assertTrue(request("{\"\$map\": 1}").startsWith("{\"error\":"))
        // A tag's text is a JSON string: a number or a null is not read as its text.
        assertEquals("{\"error\":\"{\\\"\$bytes\\\": …} holds base64 text.\"}", request("{\"\$bytes\": 1234}"))
        // A float is a number or its text: a boolean, a null or a container is not read as the text "true", "null" or "".
        for (float in listOf("{\"\$float\": true}", "{\"\$float\": null}", "{\"\$float\": {}}", "{\"\$float\": [2]}")) {
            assertEquals("{\"error\":\"{\\\"\$float\\\": …} holds a number or its text.\"}", request(float), float)
        }
        for (temporal in listOf("{\"\$temporal\": \"DATE\", \"text\": 20261107}", "{\"\$temporal\": \"DATE\", \"text\": null}", "{\"\$temporal\": 1, \"text\": \"2026-11-07\"}")) {
            assertEquals("{\"error\":\"{\\\"\$temporal\\\": <kind>, \\\"text\\\": …} holds text.\"}", request(temporal), temporal)
        }
    }

    @Test
    fun aGraphsOptionIsABooleanOrLeftOut() {
        assertEquals(
            "{\"error\":\"A request's graph gives nullsEqualStored as true or false.\"}",
            request("1", "{\"name\": \"g\", \"nullsEqualStored\": \"false\"}", "oracle"),
        )
        assertEquals(
            "{\"error\":\"A request's indexedProperties are [[label, property] or [label, property, kind], …].\"}",
            request("1", "{\"name\": \"g\", \"indexedProperties\": {\"Person\": \"name\"}}", "oracle"),
        )
        for (pairs in listOf("[[\"Person\"]]", "[[\"Person\", 1]]", "[\"Person\"]", "[[\"Person\", \"name\", \"range\", \"x\"]]")) {
            assertEquals(
                "{\"error\":\"An indexed property is [label, property] or [label, property, kind].\"}",
                request("1", "{\"name\": \"g\", \"indexedProperties\": $pairs}", "oracle"),
                pairs,
            )
        }
        assertEquals(
            "{\"error\":\"An indexed property's kind is \\\"range\\\" or \\\"unique\\\", not \\\"x\\\".\"}",
            request("1", "{\"name\": \"g\", \"indexedProperties\": [[\"Person\", \"name\", \"x\"]]}", "oracle"),
        )
        assertEquals(
            request("1", "{\"name\": \"g\"}", "oracle"),
            request("1", "{\"name\": \"g\", \"nullsEqualStored\": null, \"eraStored\": true, \"indexedProperties\": null}", "oracle"),
        )
    }

    @Test
    fun temporalArithmeticStoredIsTrueWhereLeftOutAndStoredFunctionsSaysTheStatementCallsIt() {
        // drivine4j#418: arithmetic of two values read from the store calls the store's function, where it keeps one.
        fun compile(graph: String) = CompileJson.compile("{\"store\": \"oracle\", \"graph\": $graph, \"cypher\": \"MATCH (n:T) RETURN n.a - n.b\"}")
        val stored = compile("{\"name\": \"g\"}")
        assertEquals(stored, compile("{\"name\": \"g\", \"temporalArithmeticStored\": null}"))
        assertEquals(stored, compile("{\"name\": \"g\", \"temporalArithmeticStored\": true}"))
        assertTrue("g_temporal_arith('-', " in stored, stored)
        assertTrue("\"storedFunctions\":{\"nullsEqual\":false,\"era\":false,\"temporalArithmetic\":true}" in stored, stored)
        val without = compile("{\"name\": \"g\", \"temporalArithmeticStored\": false}")
        assertTrue("_temporal_arith(" !in without && "(drivine4j#418)" in without, without)
        assertTrue("\"storedFunctions\":{\"nullsEqual\":false,\"era\":false,\"temporalArithmetic\":false}" in without, without)
        assertEquals(
            "{\"error\":\"A request's graph gives temporalArithmeticStored as true or false.\"}",
            compile("{\"name\": \"g\", \"temporalArithmeticStored\": \"false\"}"),
        )
    }

    @Test
    fun aGraphsVectorIndexesAreWhatAVectorSearchFindsByName() {
        // liberation-data/drivine-cypher-spec#160: a SQL store keeps no index a statement can name, so the request gives them.
        fun compile(graph: String, store: String = "postgres") = CompileJson.compile(
            "{\"store\": \"$store\", \"graph\": $graph, " +
                "\"cypher\": \"CALL db.index.vector.queryNodes('chunk_cos', 2, [1.0, 0.0, 0.0]) YIELD node, score RETURN node.id, score\"}",
        )
        val chunk = "{\"name\": \"chunk_cos\", \"label\": \"Chunk\", \"property\": \"embedding\", \"dimensions\": 3, \"similarity\": \"COSINE\"}"
        for (store in listOf("postgres", "oracle", "sqlite")) {
            val answer = compile("{\"name\": \"g\", \"vectorIndexes\": [$chunk]}", store)
            assertTrue(answer.startsWith("{\"sql\":"), "$store: $answer")
        }
        val unknown = "{\"refusal\":\"The index 'chunk_cos' does not exist, as Neo4j says of a vector index the graph has not made.\"}"
        assertEquals(unknown, compile("{\"name\": \"g\"}"))
        assertEquals(unknown, compile("{\"name\": \"g\", \"vectorIndexes\": null}"))
        // An index whose name is left out is found by the one the schema API gives it, <label>_<property>_vector.
        val unnamed = chunk.replace("\"name\": \"chunk_cos\", ", "").replace("chunk_cos", "Chunk_embedding_vector")
        assertTrue(
            CompileJson.compile(
                "{\"store\": \"sqlite\", \"graph\": {\"name\": \"g\", \"vectorIndexes\": [$unnamed]}, " +
                    "\"cypher\": \"CALL db.index.vector.queryNodes('Chunk_embedding_vector', 2, [1.0, 0.0, 0.0]) YIELD node RETURN node\"}",
            ).startsWith("{\"sql\":"),
        )
        val errors = mapOf(
            "{\"Chunk\": 3}" to "A request's vectorIndexes are [{name, label, property, dimensions, similarity}, …].",
            "[1]" to "A vector index is {name, label, property, dimensions, similarity}.",
            "[${chunk.replace("\"label\": \"Chunk\", ", "")}]" to "A vector index names its label.",
            "[${chunk.replace("\"property\": \"embedding\", ", "")}]" to "A vector index names its property.",
            "[${chunk.replace("\"dimensions\": 3", "\"dimensions\": 3.0")}]" to "A vector index gives its dimensions as a whole number.",
            "[${chunk.replace("\"dimensions\": 3", "\"dimensions\": 0")}]" to "A vector index gives its dimensions as a whole number.",
            // 2^64 + 3: past a long's range, not read as its low 64 bits, 3 (#462).
            "[${chunk.replace("\"dimensions\": 3", "\"dimensions\": 18446744073709551619")}]" to "A vector index gives its dimensions as a whole number.",
            "[${chunk.replace("\"COSINE\"", "\"cosine\"")}]" to "A vector index gives its similarity as COSINE or EUCLIDEAN.",
            "[${chunk.replace("\"chunk_cos\"", "1")}]" to "A vector index's name is a string, or left out.",
        )
        for ((indexes, message) in errors) {
            assertEquals("{\"error\":\"$message\"}", compile("{\"name\": \"g\", \"vectorIndexes\": $indexes}"), indexes)
        }
    }

    @Test
    fun oraclesRowsAsTextIsABooleanFalseWhereLeftOut() {
        fun write(graph: String, store: String = "oracle") =
            CompileJson.compile("{\"store\": \"$store\", \"graph\": $graph, \"cypher\": \"UNWIND [1, 2, 3] AS i CREATE (n:N {i: i}) RETURN n.i\"}")
        assertEquals(
            "{\"error\":\"A request's graph gives oracleRowsAsText as true or false.\"}",
            write("{\"name\": \"g\", \"oracleRowsAsText\": \"true\"}"),
        )
        val json = write("{\"name\": \"g\"}")
        assertEquals(json, write("{\"name\": \"g\", \"oracleRowsAsText\": false}"))
        assertEquals(json, write("{\"name\": \"g\", \"oracleRowsAsText\": null}"))
        assertTrue("DBMS_SQL.RETURN_RESULT(cy_cursor)" in json && "rows:json" !in json, json)
        val text = write("{\"name\": \"g\", \"oracleRowsAsText\": true}")
        assertTrue("RETURNING CLOB EXTENDED) AS \\\"rows:json\\\" FROM DUAL;" in text, text)
        // Meaningful on Oracle only: the other stores compile alike either way.
        for (store in listOf("postgres", "sqlite")) {
            assertEquals(write("{\"name\": \"g\"}", store), write("{\"name\": \"g\", \"oracleRowsAsText\": true}", store), store)
        }
    }

    @Test
    fun oraclesReencodeJsonIsABooleanFalseWhereLeftOutAndWrapsEachReturnedValue() {
        fun compile(graph: String, cypher: String, store: String = "oracle") =
            CompileJson.compile("{\"store\": \"$store\", \"graph\": $graph, \"cypher\": \"$cypher\"}")
        val read = "MATCH (n:N) RETURN n"
        val write = "MERGE (t:N {id: 1}) SET t.x = 2 RETURN properties(t)"
        assertEquals(
            "{\"error\":\"A request's graph gives oracleReencodeJson as true or false.\"}",
            compile("{\"name\": \"g\", \"oracleReencodeJson\": 1}", read),
        )
        for (cypher in listOf(read, write)) {
            val plain = compile("{\"name\": \"g\"}", cypher)
            assertEquals(plain, compile("{\"name\": \"g\", \"oracleReencodeJson\": false}", cypher))
            assertEquals(plain, compile("{\"name\": \"g\", \"oracleReencodeJson\": null}", cypher))
            assertTrue("KEEP '$')" !in plain, plain)
            val again = compile("{\"name\": \"g\", \"oracleReencodeJson\": true}", cypher)
            assertTrue("SELECT JSON_TRANSFORM(" in again && ", KEEP '$') AS result" in again, again)
            // Meaningful on Oracle only: the other stores compile alike either way.
            for (store in listOf("postgres", "sqlite")) {
                assertEquals(compile("{\"name\": \"g\"}", cypher, store), compile("{\"name\": \"g\", \"oracleReencodeJson\": true}", cypher, store), store)
            }
        }
    }

    @Test
    fun oraclesReadsAsTextIsABooleanFalseWhereLeftOutAndServesReadsOnly() {
        fun compile(graph: String, cypher: String, store: String = "oracle") =
            CompileJson.compile("{\"store\": \"$store\", \"graph\": $graph, \"cypher\": \"$cypher\"}")
        val read = "MATCH (n:N) RETURN n.i ORDER BY n.i DESC"
        val write = "MERGE (t:N {id: 1}) SET t.x = 2 RETURN properties(t)"
        assertEquals(
            "{\"error\":\"A request's graph gives oracleReadsAsText as true or false.\"}",
            compile("{\"name\": \"g\", \"oracleReadsAsText\": \"true\"}", read),
        )
        val plain = compile("{\"name\": \"g\"}", read)
        assertEquals(plain, compile("{\"name\": \"g\", \"oracleReadsAsText\": false}", read))
        assertEquals(plain, compile("{\"name\": \"g\", \"oracleReadsAsText\": null}", read))
        assertTrue("cy_r.cy_n" !in plain, plain)
        val text = compile("{\"name\": \"g\", \"oracleReadsAsText\": true}", read)
        assertTrue("JSON_SERIALIZE(cy_r.result RETURNING CLOB EXTENDED) AS result FROM (" in text && "ORDER BY cy_r.cy_n\"" in text, text)
        // A write is compiled alike, with rows as text or without; its rows as text are oracleRowsAsText's.
        for (rows in listOf("", ", \"oracleRowsAsText\": true")) {
            assertEquals(compile("{\"name\": \"g\"$rows}", write), compile("{\"name\": \"g\", \"oracleReadsAsText\": true$rows}", write), rows)
        }
        // With oracleReencodeJson too, the value encoded again is the one serialized.
        val both = compile("{\"name\": \"g\", \"oracleReadsAsText\": true, \"oracleReencodeJson\": true}", read)
        assertTrue("JSON_SERIALIZE(cy_r.result RETURNING CLOB EXTENDED)" in both && ", KEEP '$') AS result" in both, both)
        // Meaningful on Oracle only: the other stores compile alike either way.
        for (store in listOf("postgres", "sqlite")) {
            assertEquals(compile("{\"name\": \"g\"}", read, store), compile("{\"name\": \"g\", \"oracleReadsAsText\": true}", read, store), store)
        }
    }

    @Test
    fun anAnswersTextEscapesNulAndALoneSurrogate() {
        assertEquals("\"a\\u0000\\u001Fb\\\"\\\\\u2028\uD83D\uDE00\"", written("a\u0000\u001Fb\"\\\u2028\uD83D\uDE00"))
        assertEquals("\"a\\uD800b\\uDFFF\"", written("a\uD800b\uDFFF"))
        // A lone surrogate given comes back escaped, and so ASCII, in the text bound.
        val answer = request("\"a\\ud800b\"")
        assertTrue("\"_cy_x\":\"\\\"a\\uD800b\\\"\"" in answer, answer)
    }

    @Test
    fun aRequestNestedPastTheLimitIsAnErrorNotAnOverflow() {
        // The request's object and its parameters are two levels, so a value may nest 62 more.
        fun list(levels: Int) = "[".repeat(levels) + "1" + "]".repeat(levels)
        fun map(levels: Int) = "{\"a\":".repeat(levels) + "1" + "}".repeat(levels)
        for (store in listOf("postgres", "oracle", "sqlite")) {
            for (deepest in listOf(list(62), map(62))) {
                val answer = request(deepest, store = store)
                assertTrue(answer.startsWith("{\"sql\":"), "$store: ${answer.take(200)}")
            }
        }
        val refused = "{\"error\":\"A request nests its arrays and objects at most 64 deep.\"}"
        assertEquals(refused, request(list(63)))
        assertEquals(refused, request(map(63)))
        assertEquals(refused, request(list(100_000)))
        assertEquals(refused, CompileJson.compile("[".repeat(100_000) + "]".repeat(100_000)))
        // Brackets in a string, an escaped quote's too, are no nesting.
        val text = "\"\\\"" + "[{".repeat(1000) + "\""
        assertTrue(request(text).startsWith("{\"sql\":"), request(text).take(200))
        // An escaped backslash ends no string early or late: the brackets after it count, and those in a key don't.
        assertEquals(refused, request("[\"a\\\\\", " + list(62) + "]"))
        assertTrue(request("{\"" + "[{".repeat(1000) + "\": 1}").startsWith("{\"sql\":"))
    }

    @Test
    fun aValueNestedPastTheLimitIsRefusedReadOrWritten() {
        var deep: Any? = 1L
        repeat(MAX_DEPTH + 1) { deep = listOf(deep) }
        assertEquals("A value nests its lists and maps at most 64 deep.", assertFailsWith<IllegalArgumentException> { written(deep) }.message)
        val tree = CypherJson.valueToTree(deep)
        assertEquals("A value nests its lists and maps at most 64 deep.", assertFailsWith<IllegalArgumentException> { TypedJson.value(tree) }.message)
        assertEquals("[".repeat(MAX_DEPTH) + "1" + "]".repeat(MAX_DEPTH), written((deep as List<*>).single()))
    }

    @Test
    fun aDecimalIsTaggedAsNoNumberInTheAnswerIsUntaggedAndNotWhole() {
        assertEquals("{\"\$decimal\":\"2.5\"}", written(BigDecimal.parseString("2.5")))
        assertEquals("{\"\$decimal\":\"2\"}", written(BigDecimal.parseString("2")))
        // bignum's decimal keeps no scale, on any target: java.math's, on the JVM, does (TypedJsonJvmTest).
        assertEquals("{\"\$decimal\":\"2.5\"}", written(BigDecimal.parseString("2.50")))
        assertEquals("{\"\$decimal\":\"12345678901234567890.123456789\"}", written(BigDecimal.parseString("12345678901234567890.123456789")))
        assertEquals("[{\"\$decimal\":\"0.1\"}]", written(listOf(BigDecimal.parseString("0.1"))))
    }

    @Test
    fun aSettingsRequestIsRefusedWhereItGivesNoSettingAsItIs() {
        val cap = CypherCompiler.parserCacheStates
        try {
            for ((request, error) in listOf(
                "{\"settings\": {\"parserCacheStates\": 0}}" to "parserCacheStates as a whole number, 1 or more",
                "{\"settings\": {\"parserCacheStates\": -5}}" to "parserCacheStates as a whole number, 1 or more",
                "{\"settings\": {\"parserCacheStates\": 1.5}}" to "parserCacheStates as a whole number, 1 or more",
                "{\"settings\": {\"parserCacheStates\": 2147483648}}" to "parserCacheStates as a whole number, 1 or more",
                "{\"settings\": {\"parserCacheStates\": 99999999999999999999}}" to "parserCacheStates as a whole number, 1 or more",
                "{\"settings\": {\"parserCacheStates\": \"300\"}}" to "parserCacheStates as a whole number, 1 or more",
                "{\"settings\": {\"parserCacheStates\": null}}" to "parserCacheStates as a whole number, 1 or more",
                "{\"settings\": {\"other\": 1}}" to "give no other",
                "{\"settings\": 3}" to "settings are a JSON object",
                "{\"settings\": null}" to "settings are a JSON object",
                "{\"settings\": {}, \"cypher\": \"RETURN 1\"}" to "one of cypher, search, searchIndex, vector, settings, fragment, read, temporalKey, layout, expand, write, rewrite, storeStatements, schemaPlan, idSql, migrate and bulkStatements",
                "{\"settings\": {}, \"search\": {}}" to "one of cypher, search, searchIndex, vector, settings, fragment, read, temporalKey, layout, expand, write, rewrite, storeStatements, schemaPlan, idSql, migrate and bulkStatements",
            )) {
                val answer = CompileJson.compile(request)
                assertTrue(answer.startsWith("{\"error\":") && error in answer, "$request: $answer")
            }
            assertEquals(cap, CypherCompiler.parserCacheStates, "a refused setting leaves the cap as it was")
            assertFailsWith<IllegalArgumentException> { CypherCompiler.parserCacheStates = 0 }
            assertTrue(CompileJson.compile("{\"settings\": {\"parserCacheStates\": 2147483647}}").startsWith("{\"settings\":{\"parserCacheStates\":2147483647,"))
            assertEquals(Int.MAX_VALUE, CypherCompiler.parserCacheStates)
        } finally {
            CypherCompiler.parserCacheStates = cap
        }
    }
}
