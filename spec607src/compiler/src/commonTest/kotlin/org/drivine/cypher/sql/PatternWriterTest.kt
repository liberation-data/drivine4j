package org.drivine.cypher.sql

import org.drivine.cypher.CompilerException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #504, #506: a pattern of `=~` the statement gives, as Postgres and Oracle are given it. What each store then answers is the
 * spec's, in `queries.yaml` ("A regular expression's escapes and classes").
 */
class PatternWriterTest {

    private fun written(pattern: String, store: PatternWriter.Dialect) = PatternWriter.written(pattern, store).also { assertNull(it.refusal, pattern) }.pattern

    private fun postgres(pattern: String) = written(pattern, PatternWriter.Dialect.POSTGRES)

    private fun oracle(pattern: String) = written(pattern, PatternWriter.Dialect.ORACLE)

    @Test
    fun aPatternBothReadAsJavaDoesIsLeft() {
        for (pattern in listOf("", "a", "(?s).*", "(?s)a.*?b", "(?i)ab", "(a)\\1", "^a$", "\\d+\\.\\d*", "\\w\\s\\S", "[a-z]+", "[[:alpha:]_]", "(?:a|b)+", "a{2}", "\\\\", "\\[a\\]", "(?x)a", "[]a]", "a\\z", "\\Aa", "\n", "x$")) {
            assertNull(postgres(pattern), pattern)
            assertNull(oracle(pattern), pattern)
        }
        for (pattern in listOf("[\\w.-]+", "[\\d]", "\\n\\t", "[\\]^]", "(?s)[^a]", "[^\\n]", "[^\\s]", "[^a\n]", "(?m)a\\n^b", "\\p")) assertNull(postgres(pattern), pattern)
        for (pattern in listOf("[^a]", "a$", "(a$)|b", "a\\Z", "(?m)^a", "a\\?+", "(\\(?)+", "(?:a)+", "a}+", "a??b", "[*+]+", "\\\\+", "\\{2}")) assertNull(oracle(pattern), pattern)
    }

    @Test
    fun oneNeitherJavaNorTheWriterReadsIsLeft() {
        for (pattern in listOf("[a", "a\\", "\\x", "\\xg1", "\\u12", "\\0", "\\x{", "\\p{Alpha", "[z-a\\x61]", "[a-\\d]", "\\c")) {
            assertNull(PatternWriter.written(pattern, PatternWriter.Dialect.POSTGRES).pattern, pattern)
            assertNull(PatternWriter.written(pattern, PatternWriter.Dialect.ORACLE).pattern, pattern)
        }
    }

    /** What Java's `$` without the flag `m` and its `\\Z` are written as on Postgres: the end, or before a line terminator that ends it (#505). */
    private val END = "(?:(?=(?:\r\n|[\r\u0085\u2028\u2029])?\\Z)|(?<!\r)(?=\n\\Z))"

    @Test
    fun aDotMatchesNoLineTerminatorOfJavasButUnderS() {
        // Java's line terminators are \n, \r, \r\n, U+0085, U+2028 and U+2029; the stores' . matches all but \n (#505).
        assertEquals("[^\n\r\u0085\u2028-\u2029]*", postgres(".*"))
        assertEquals("a[^\n\r\u0085\u2028-\u2029]*?b", postgres("a.*?b"))
        assertEquals("[^\u2028-\u2029\n\r\u0085]*", oracle(".*"))
        assertEquals("(?m)^[^\n\r\u0085\u2028-\u2029]$", postgres("(?m)^.$"))
        // An escaped dot, and one in a class, are themselves.
        assertNull(postgres("\\."))
        assertNull(postgres("[a.]"))
        assertNull(oracle("[a.]"))
    }

    @Test
    fun oracleRefusesADollarThatMoreOfAnAlternativeFollows() {
        // Java's matches before a line terminator that ends the text too, which what follows may read: Oracle has no lookahead (#505).
        // What follows a group that an alternative of ends with it follows it too; and \Z, which Oracle's matches before a \n alone, is as $ is.
        for (pattern in listOf("a$\\n", "a$\\\\", "(a$)b", "a$(?:\\n)?", "((a$)|b)\\r", "(?:a$|[)|](b))\r", "(?x)a$ # c\n\\r", "a\\Z\\n", "(a\\Z|b)\\r", "((a$|b)|c)\\n", "(a$)*\\r", "(a$|b\\|c)d", "(a$|\\Q)\\E)\\r")) {
            val written = PatternWriter.written(pattern, PatternWriter.Dialect.ORACLE)
            assertNull(written.pattern, pattern)
            assertTrue(written.refusal.orEmpty().contains("with more of the pattern after it"), pattern)
        }
        for (pattern in listOf("a$", "(a$)", "a$|b", "(?m)a$", "(a$|b)", "((a$)|b(c))", "(a$|[)\\]](b))", "(?x)a$ # c", "a\\Z", "a\\Z|b", "(a$|b\\|c)", "(a$|[^)])", "(a$|\\Q)\\E)", "(?x)(a$ # ) x\n)")) assertNull(PatternWriter.written(pattern, PatternWriter.Dialect.ORACLE).refusal, pattern)
    }

    @Test
    fun postgres() {
        mapOf(
            "[^a]" to "(?:[^a]|\\n)", "(?i)[^a]+" to "(?i)(?:[^a]|\\n)+", "(?m)[^a]" to "(?m)(?:[^a]|\\n)", "\\bab\\b" to "\\yab\\y", "\\B" to "\\Y",
            "a$\\n" to "a$END\\n", "a\\Z\\n" to "a$END\\n", "\\x61b" to "ab", "\\x{1F600}" to "😀", "\\uD83D\\uDE00" to "😀", "\\x2e" to "\\.",
            "\\0141" to "a", "\\cI" to "\t", "\\e" to "\u001b", "\\v" to "[\n-\r\u0085 - ]", "\\P{Digit}" to "(?:[^0-9]|\\n)", "(?s)\\P{Digit}" to "(?s)[^0-9]",
            "\\p{Alpha}" to "[a-zA-Z]", "\\R" to "(?:\r\n|[\n-\r\u0085 - ])", "\\Qa.\\E" to "a\\.", "\\Qa." to "a\\.", "\\Q\\E" to "()",
            "[a[bc]]" to "[abc]", "[\\Q]^\\E]" to "[\\]\\^]", "[\\x61-c]" to "[a-c]", "[\\P{Alpha}.]" to "(?:(?:[^a-zA-Z]|\\n)|[.])", "[0-9-z]" to "[0-9\\-z]", "[\\v-]" to "[\u000b\\-]",
            "(?x) a \\. b # c" to "a\\.b", "(?ix)[ a ]" to "(?i)[a]",
            // What is quoted is read as Java reads it: in a range, in a comment, and beside a backreference.
            "[\\Qa\\E-c]" to "[a-c]", "[a-\\Qc\\E]" to "[a-c]", "[\\Qa-c\\E]" to "[a\\-c]", "(?x)a#\\Q\n\\Eb" to "ab", "(?x)a#\\Q\n" to "a", "(?x)\\Q #\\E" to " #", "\\Qab\\E+" to "ab+", "(a)\\1\\Q2\\E" to "(a)\\1[2]", "(a)\\1\\Q\\E2" to "(a)\\1[2]", "(a)\\1\\x32" to "(a)\\1[2]", "(a)\\1\\062" to "(a)\\1[2]", "(a)\\1\\x62" to "(a)\\1b", "(a)\\1b\\x32" to "(a)\\1b2", "(\\R)?\\n" to "((?:\r\n|[\n-\r\u0085\u2028-\u2029]))?\\n", "(\\R){0,1}\\n" to "((?:\r\n|[\n-\r\u0085\u2028-\u2029])){0,1}\\n",
            "\\R+" to "(?:\r\n|(?!\r\n)[\n-\r\u0085\u2028-\u2029])+", "(\\R){2}" to "((?:\r\n|(?!\r\n)[\n-\r\u0085\u2028-\u2029])){2}", "(\\R)\\n" to "((?:\r\n|[\n-\r\u0085\u2028-\u2029]))\\n",
            "[\\t-\\v]" to "[\t-\u000b]", "(?x)\\x28 ?" to "\\(?",
        ).forEach { (pattern, expected) -> assertEquals(expected, postgres(pattern), pattern) }
    }

    @Test
    fun oracle() {
        mapOf(
            "[\\w.-]+" to "[.[:alnum:]_-]+", "[^\\s]" to "[^[:space:]]", "[\\d]" to "[[:digit:]]", "[\\D]" to "\\D", "[^\\D]" to "\\d", "[\\s\\S]" to "(?:\\S|[[:space:]])",
            "[^\\W_]" to "[[:alnum:]]", "[\\]^]" to "[]^]", "[\\^]" to "\\^", "[^\\^]" to "[^^]", "[\\^-]" to "[-^]", "[a\\-z]" to "[az-]", "[\\[]" to "[[]", "[\\\\]" to "[\\]", "[\\]a\\\\]" to "[]a\\]",
            "[!-\\]]" to "[]!-Z\\[]", "\\n" to "\n", "[\\t]" to "[\t]", "\\x61" to "a", "\\x2e" to "\\.", "\\p{Upper}" to "[A-Z]", "\\P{Upper}" to "[^A-Z]", "\\Qa.b\\E" to "a\\.b", "\\Q\\E" to "()",
            "[a[bc]]" to "[abc]", "[]a\\d]" to "[]a[:digit:]]", "(?x)a # b" to "a", "(?mx)^a#b" to "(?m)^a", "(?m)a$" to "(?m)a", "(?m)$" to "(?m)()", "(a)[\\D]\\1" to "(a)\\D\\1",
        ).forEach { (pattern, expected) -> assertEquals(expected, oracle(pattern), pattern) }
    }

    @Test
    fun whatAStoreHasNothingForIsRefusedByName() {
        fun refused(pattern: String, store: PatternWriter.Dialect) = PatternWriter.written(pattern, store).also { assertNull(it.pattern, pattern) }.refusal.orEmpty()
        mapOf(
            "[a&&b]" to "&& in a class", "[a[^b]]" to "a negated class within a class", "[^\\P{Alpha}b]" to "a negated class that holds a negated one", "\\p{L}" to "\\p{L}", "\\pL" to "\\p{L}",
            "\\X" to "\\X", "\\G" to "\\G", "\\N{DIGIT ONE}" to "\\N", "\\x00" to "U+0000", "\\uD83D" to "half of a surrogate pair", "\\b{g}" to "\\b{",
            "(?x)[& -~]" to "& before a space", "(?x)( ?:a)" to "a space between ( and ?", "(?x)\\x6 1" to "under the flag x",
        ).forEach { (pattern, named) ->
            for (store in PatternWriter.Dialect.entries) refused(pattern, store).let { assertTrue("'$pattern'" in it && named in it && "#506" in it, it) }
        }
        mapOf("\\ba" to "\\b", "a\\B" to "\\B", "(?m)a\\n^b" to "^ under the flag m", "(?m)a$\\n" to "$ under the flag m", "(?m)^a|b" to "^ under the flag m", "a?+" to "possessive", "\\(?+\\(" to "possessive", "a*+b" to "possessive", "[a]++" to "possessive", "(a){2,}+" to "possessive", "(?x)a* +" to "possessive", "(a)[\\s\\S]\\1" to "beside a backreference", "[^\\Wa]" to "a negated class that holds", "\\R{2}" to "\\R repeated", "(?x)\\R +" to "\\R repeated")
            .forEach { (pattern, named) -> refused(pattern, PatternWriter.Dialect.ORACLE).let { assertTrue(named in it && "Oracle" in it, it) } }
    }

    private val statement = "MATCH (n:A) WHERE n.x =~ \$p RETURN n.x"

    @Test
    fun aBoundPatternWrittenOverIsBoundBesideTheParameterAndALiteralWritten() {
        for ((compiler, expected) in listOf(OracleCypherCompiler("g") to "[[:digit:]]+x", PostgresCypherCompiler("g") to null)) {
            val compiled = compiler.compile(statement, mapOf("p" to "[\\d]+x"))
            assertEquals(expected, compiled.parameters["_cyp_p"])
            assertEquals(expected == null, "\$_cy_p" in compiled.sql.replace("_cyp_p", ""), compiled.sql)
            assertEquals(if (expected == null) setOf("_cy_p") else setOf("_cyp_p"), compiled.parameters.keys)
        }
        val literal = OracleCypherCompiler("g").compile("MATCH (n:A) WHERE n.x =~ '[\\\\d]+' RETURN n.x", emptyMap())
        assertTrue("[[:digit:]]+" in literal.sql && literal.parameters.isEmpty(), literal.sql)
        // Bound as it is too where the statement reads it elsewhere.
        assertEquals(setOf("_cy_p", "_cyp_p"), OracleCypherCompiler("g").compile("$statement, \$p AS p", mapOf("p" to "[\\d]")).parameters.keys)
        // A statement that writes binds every parameter as one object, which holds only the caller's: the pattern is written in it.
        val write = OracleCypherCompiler("g").compile("MATCH (n:A) WHERE n.x =~ \$p SET n.y = 1", mapOf("p" to "[\\d]"))
        assertTrue("[[:digit:]]" in write.sql, write.sql)
        assertFalse("_cyp_" in SqliteCypherCompiler("g").compile(statement, mapOf("p" to "[\\d]\\b")).sql)
    }

    @Test
    fun aLineBreakWrittenIsNoneOfTheSqlsLinesWhichAreIndented() {
        for (compiler in listOf(OracleCypherCompiler("g"), PostgresCypherCompiler("g"))) {
            for ((statement, parameters) in listOf(
                "MATCH (n:A) WHERE n.x =~ '\\\\R' WITH n.x AS x RETURN x LIMIT 3" to emptyMap(), "MATCH (n:A) WHERE n.x =~ '\\\\R' RETURN n.x UNION MATCH (n:B) RETURN n.x" to emptyMap(),
                "MATCH (n:A) WHERE n.x =~ \$p SET n.y = 1" to mapOf("p" to "\\R"), "MATCH (n:A) WHERE n.x =~ \$p SET n.y = 1" to mapOf("p" to "[\\x0a-\\x0d]"),
            )) {
                val sql = compiler.compile(statement, parameters).sql
                assertFalse('\r' in sql, sql)
                assertTrue("\\n-\\r" in sql, sql)
            }
        }
    }

    @Test
    fun aLongPatternOrADeepOneIsReadInItsLength() {
        val long = "[^a]+".repeat(20_000)
        assertNull(oracle(long))
        assertEquals("(?:[^a]|\\n)+".repeat(20_000), postgres(long))
        assertEquals("[a]", postgres("[".repeat(100) + "a" + "]".repeat(100)))
        for (store in PatternWriter.Dialect.entries) {
            assertTrue("more than 100 classes" in PatternWriter.written("[".repeat(50_000) + "a" + "]".repeat(50_000), store).refusal.orEmpty())
        }
    }

    @Test
    fun aRefusedPatternIsRefusedAsTheStatementIsCompiled() {
        for (compiler in listOf(PostgresCypherCompiler("g"), OracleCypherCompiler("g"))) {
            assertTrue("[a&&b]" in assertFailsWith<CompilerException> { compiler.compile(statement, mapOf("p" to "[a&&b]")) }.message.orEmpty())
        }
        SqliteCypherCompiler("g").compile(statement, mapOf("p" to "[a&&b]"))
    }

    @Test
    fun whatARunTimeRefusalFinds() {
        fun misread(pattern: String, of: String) = Regex(of.replace("[^[\\\\]", "[^\\[\\\\]").replace("m[a-z]*\\)(.*", "m[a-z]*\\)((.|\n)*")).containsMatchIn(pattern.replace("\n", " "))
        for (pattern in listOf("\\ba", "a\\B", "\\\\\\b", "\\v", "\\H", "\\x61b", "\\0141", "a\\Zb", "[a[^b]]", "[a[b]]", "[^[b]]", "[a&&b]", "[a\\][b]]", "[[:alpha:][b]]", "\\ca", "\\uD83D\\uDE00")) assertTrue(misread(pattern, Patterns.POSTGRES_MISREAD), pattern)
        for (pattern in listOf("\\\\b", "\\x61", "\\x61z", "a\\Z", "[\\w.]", "[^a]", "\\n", "\\d", "[a][^b]", "a&&b", "[[:alpha:]]", "\\[^a", "[\\[a]", "[\\]\\[.]", "\\cA", "")) assertFalse(misread(pattern, Patterns.POSTGRES_MISREAD), pattern)
        for (pattern in listOf("\\b", "\\n", "[\\w]", "[^\\s]+", "a[b\\]]", "[\\\\\\d]", "\\p{Alpha}", "\\Qa\\E", "[a&&b]", "[a[^b]]", "[[:alpha:]\\.]")) assertTrue(misread(pattern, Patterns.ORACLE_MISREAD), pattern)
        for (pattern in listOf("\\d+", "\\w\\s", "\\.", "\\\\", "\\[a\\]", "[a]\\.", "[a-z]+\\d", "[\\\\]", "[a\\\\b]", "[[:alpha:]]\\d", "\\(a\\)", "(a)\\\\n", "")) assertFalse(misread(pattern, Patterns.ORACLE_MISREAD), pattern)
        for (pattern in listOf("(?m)a\n^b", "(?im)a$\nb", "(?m)(^a)", "(?m)$\na")) assertTrue(misread(pattern, Patterns.ORACLE_LINES), pattern)
        for (pattern in listOf("(?m)^a", "(?m)a$", "(?i)a^", "(?m)[^a]", "(?m)a\\^", "a^b")) assertFalse(misread(pattern, Patterns.ORACLE_LINES), pattern)
    }
}
