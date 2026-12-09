package org.drivine.cypher

import org.drivine.cypher.sql.OracleCypherCompiler
import org.drivine.cypher.sql.Patterns
import org.drivine.cypher.sql.PostgresCypherCompiler
import org.drivine.cypher.sql.SqliteCypherCompiler
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * #227: under `(?m)`, Java's `^` matches at no end of the text, and Postgres's does, so Postgres is given each `^` that anchors
 * with a lookahead past it. What each store gives is the spec's, in `queries.yaml` ("A regular expression over the empty
 * text"): this is what Postgres is given, and that a pattern which can't have one costs it nothing.
 */
class RegexLineStartsTest {

    private fun postgres(cypher: String, parameters: Map<String, Any?> = emptyMap()) = PostgresCypherCompiler("g").compile(cypher, parameters).sql

    @Test
    fun `a pattern has an anchor to write only where it opens with the flag m and has a caret`() {
        listOf("(?m)^", "(?ms)a\\n^b", "(?im)[^a]", "(?m)\\^").forEach { assertTrue(Patterns.mayAnchorLines(it), it) }
        listOf("^", "(?m)a", "(?i)^", "a(?m)^", "(?i-m)^", "(?m:^)", "").forEach { assertFalse(Patterns.mayAnchorLines(it), it) }
    }

    @Test
    fun `Postgres reads a pattern over only where it may have one, written, bound or worked out`() {
        listOf("RETURN 'a' =~ '(?m)^a'" to emptyMap(), "RETURN 'a' =~ \$p" to mapOf("p" to "(?m)^a"), "MATCH (n:A) RETURN n.x =~ n.p" to emptyMap<String, Any?>())
            .forEach { (cypher, parameters) -> assertTrue("regexp_matches(" in postgres(cypher, parameters), cypher) }
        listOf("RETURN 'a' =~ '^a'" to emptyMap(), "RETURN 'a' =~ \$p" to mapOf("p" to "(?m)a$"), "RETURN 'a' =~ \$p" to mapOf("p" to "(?i)^a"))
            .forEach { (cypher, parameters) -> assertFalse("regexp_matches(" in postgres(cypher, parameters), cypher) }
    }

    @Test
    fun `no other store's statement reads it over`() {
        assertEquals(
            listOf(false, false),
            listOf(OracleCypherCompiler("g"), SqliteCypherCompiler("g")).map { "regexp_matches(" in it.compile("RETURN 'a' =~ '(?m)^a'", emptyMap()).sql },
        )
    }
}
