package org.drivine.schema

import com.fasterxml.jackson.databind.ObjectMapper
import org.drivine.backend.GraphBackends
import org.drivine.manager.PersistenceManager
import org.drivine.manager.SaveExecutor
import org.drivine.mapper.Neo4jObjectMapper
import org.drivine.model.LowerCopies
import org.drivine.cypher.store.LowerCopies as SharedLowerCopies
import org.drivine.model.Stamps
import org.drivine.query.CasingStatement
import org.drivine.query.QuerySpecification
import org.drivine.query.transform
import org.drivine.store.StoreIdentityResolver
import org.drivine.connection.statementOf
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The statements that fill in the lowercased copies of a property (see [LowerCopies]) and record that
 * every node of a label has its copy, in the store's own language. The graph engines keep the record
 * on the store's `DrivineStore` node, Oracle, Postgres and SQLite in the graph's catalog table: see
 * [CypherLowerCopies] and the grammars of the SQL stores.
 *
 * On the graph engines a record names a label and a property as the JSON array
 * `["<label>","<property>"]`, written as [entry] writes it; Oracle, Postgres and SQLite keep the two in
 * columns of a catalog row, with the lowering the copies were filled in by ([stamped]), and [entries] reads them back
 * as a [RecordedCopy].
 */
interface LowerCopyStatements : ReservedNodeStatements {

    /**
     * Whether the copies are lowered by the module's lowering, so that each record holds the lowering it was filled in by,
     * [SharedLowerCopies.LOWERING], and only one that holds it counts as filled in: the module's
     * `StoreDdl.copiesLoweredByModule`, true on SQLite, Postgres and Oracle (liberation-data/drivine-cypher-spec#960,
     * #953). A record that holds another, or none, was lowered otherwise, and is filled in again. False on the graph
     * engines, whose record holds no lowering.
     */
    val stamped: Boolean get() = false

    /**
     * Writes the copy of [property] on at most `$batch` nodes of [label] whose copy is not the
     * property lowercased, and removes it from those whose property has no value. Returns one row:
     * the number of nodes it wrote. Run until it writes fewer than `$batch`.
     */
    fun fill(label: String, property: String): String

    /**
     * [fill] as written for a session that may not call the graph's functions of casing, which [fill] calls: on Oracle, the
     * lowering of each copy written out rather than a call of `<graph>_lower` (drivine-cypher-spec#919). The session runs
     * the one it may, as it finds when the fill runs. Null where [fill] calls none.
     */
    fun fillCasingInline(label: String, property: String): String? = null

    /**
     * Records that every node of a label has the copy of a property: binds `$label`, `$properties`, the
     * property as [json] writes a list of it, and `$entry`, the two as [entry] writes them. Run again,
     * it records it once. Where [stamped], it writes the lowering, [SharedLowerCopies.LOWERING], over a record there
     * already, so a copy filled in again for a stale record is read as current.
     */
    val record: String

    /** Reads every record, binding nothing: each row is one, as [entries] reads it. */
    val read: String

    /** The label, property and lowering of each record among [rows], as [read] gives them. */
    fun entries(rows: List<Any?>): Set<RecordedCopy> = rows.mapNotNull { row ->
        (row as? String)?.let { parsed(it) }?.let { (label, property) -> RecordedCopy(label, property) }
    }.toSet()

    /** Whether [copy] counts as filled in: on a store that is [stamped], only where it holds the module's lowering. */
    fun current(copy: RecordedCopy): Boolean = !stamped || copy.lowering == SharedLowerCopies.LOWERING

    companion object {
        private val mapper = ObjectMapper()

        /**
         * [values] as a JSON array of strings, with nothing between its parts, and in each only a
         * backslash and a quote escaped: written so, byte for byte the same each time, it can be a key.
         */
        fun json(values: List<String>): String =
            values.joinToString(",", "[", "]") { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"") + "\"" }

        /** The record of [label] and [property]: the JSON array of the two, as [json] writes it. */
        fun entry(label: String, property: String): String = json(listOf(label, property))

        /** The label and property of [entry]; null for text that is not one. */
        fun parsed(entry: String): Pair<String, String>? = runCatching {
            val (label, property) = mapper.readValue(entry, List::class.java).map { it as String }
            label to property
        }.getOrNull()
    }
}

/**
 * A record of the lowercased copies of [property] on the nodes of [label]: [lowering], the version of the lowering they
 * were filled in by, where the record holds it (see [LowerCopyStatements.stamped]); null where it holds none.
 */
data class RecordedCopy(val label: String, val property: String, val lowering: String? = null)

/**
 * The copies' statements in Cypher, for the graph engines. The record is a list of entries on the
 * store's `(:DrivineStore {key: 'singleton'})` node, under `lowered`.
 */
class CypherLowerCopies(
    private val label: String = StoreIdentityResolver.KEY_CONSTRAINT.label,
    private val key: String = StoreIdentityResolver.KEY_CONSTRAINT.properties.single(),
    private val singleton: String = StoreIdentityResolver.SINGLETON_KEY,
) : LowerCopyStatements {

    override fun fill(label: String, property: String): String {
        val copy = "n.${SchemaGrammar.quoted(LowerCopies.of(property))}"
        val value = "n.${SchemaGrammar.identifier(property)}"
        return """
            MATCH (n:${SchemaGrammar.identifier(label)})
            WHERE NOT coalesce($copy = toLower($value), $copy IS NULL AND $value IS NULL)
            WITH n LIMIT ${'$'}batch
            SET ${LowerCopies.setClause("n", property)}
            RETURN count(n)
        """.trimIndent()
    }

    /** The node's lock is taken before its list is read, so two processes recording at once both keep theirs: see [Stamps.lock]. */
    override val record: String = """
        MATCH (s:${SchemaGrammar.identifier(label)} {${SchemaGrammar.identifier(key)}: '$singleton'})
        ${Stamps.lock("s")}
        SET s.$LIST = [e IN coalesce(s.$LIST, []) WHERE e <> ${'$'}entry] + ${'$'}entry
    """.trimIndent()

    override val read: String = "MATCH (s:${SchemaGrammar.identifier(label)}) UNWIND coalesce(s.$LIST, []) AS e RETURN DISTINCT e"

    companion object {
        /** The property of the store's node that holds the records. */
        const val LIST = "lowered"
    }
}

/**
 * The store's record of which lowercased copies every node of a label has, as the schema planner's actions read it
 * ([org.drivine.cypher.store.plan.PlanAction.ReadLowerCopies]) and fill it in
 * ([org.drivine.cypher.store.plan.PlanAction.FillLowerCopies]): [LowerCopyCatalog], whose statements stay drivine4j's.
 */
internal interface LowerCopyRecord {

    /**
     * What the store records as filled in, read now: each a label, a property and the lowering it holds, but for those to
     * fill in again though recorded (see [LowerCopyCatalog]'s heal, and a record of a stale lowering), which the schema
     * planner then fills in.
     */
    fun stored(): Set<RecordedCopy>

    /** Fills in the copy of each of [properties] on the nodes of [label] and records it; one recorded already only where [again]. */
    fun fillIn(label: String, properties: List<String>, again: Boolean)
}

/**
 * Which `@CaseInsensitive` properties have their lowercased copy (see [LowerCopies]) on every node of
 * a label, so that the query DSL may compare with the copy: those an `ensure` of an index or a
 * constraint that ignores case has filled in, as the store records them.
 *
 * What this process has recorded is known at once. What another process recorded is read from the
 * store as Oracle's labelled indexes are: never on the caller's thread, at least every [maxAge]
 * milliseconds while a property is asked after, on a schema connection of its own (see [CatalogReads]). Until a
 * read has come back, a property counts as not filled in, and the DSL lowercases the property itself,
 * which gives the same answer without the index. A record is never taken back: every save keeps the
 * copy in step, and `recreate`, or an `ensure` that makes the item anew, fills it in again where
 * Cypher or SQL of your own, which keeps no copy, or a save made while the field was not
 * `@CaseInsensitive`, left it out of step. On Oracle, Postgres and SQLite every `ensure` fills in again the copy of a
 * property named with a `$`, though recorded: see [healed]. There too a record counts only where it holds the module's
 * lowering ([LowerCopyStatements.stamped]): one written by an earlier lowering, the JVM's or the database's own, is taken
 * as not filled in, so a lookup lowers the property itself until an `ensure` fills it in again and stamps it
 * (liberation-data/drivine-cypher-spec#960, #953).
 *
 * @param owner the auto-commit manager the copies are filled in and recorded through
 * @param query runs a statement on a schema connection of its own, binding nothing
 */
internal class LowerCopyCatalog(
    private val owner: PersistenceManager,
    private val query: (String) -> List<Any?>,
    private val maxAge: Long = 60_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val refresh: Executor = CatalogReads.BACKGROUND,
) : LowerCopyRecord {
    private class Read(val entries: Set<Pair<String, String>>, val at: Long)

    private val statements: LowerCopyStatements by lazy {
        owner.reservedNode("the record of lowercased copies", { lowerCopies() }) { CypherLowerCopies() }
    }

    /** Runs the record again when the store turns it away as contended. */
    private val recording: SaveExecutor by lazy { SaveExecutor(owner, GraphBackends.of(owner, Neo4jObjectMapper.instance)) }

    /** What this process has recorded. */
    private val recorded = ConcurrentHashMap.newKeySet<Pair<String, String>>()

    @Volatile
    private var read: Read? = null

    private val reading = AtomicBoolean(false)

    /** Whether every node of [label] is known to have the copy of [property]. Never waits for the store. */
    fun filledIn(label: String, property: String): Boolean {
        if (label to property in recorded) return true
        val last = read
        if (last == null || clock() - last.at >= maxAge) readAgain()
        return read?.entries?.contains(label to property) == true
    }

    /**
     * Fills in the copy of each of [properties] on the nodes of [label], [BATCH] at a time, and records
     * that they all have it; one recorded already is left as it is, unless [again].
     */
    override fun fillIn(label: String, properties: List<String>, again: Boolean) {
        if (properties.isEmpty()) return
        val stored = if (again) emptySet() else filledInStore()
        properties.filter { again || healed(it) || label to it !in stored }.forEach { property ->
            var filled = 0L
            // Both forms where the fill calls the graph's functions of casing: the session runs the one it may.
            val text = statements.fill(label, property)
            val statement = statements.fillCasingInline(label, property)?.let { CasingStatement(text, lazyOf(it)) } ?: owner.type.statementOf(text)
            do {
                val fill = QuerySpecification.withStatement(statement).bind(mapOf("batch" to BATCH)).transform(Number::class.java)
                val written = SchemaStatementTrace.traced(owner, fill) { owner.getOne(fill) }.toLong()
                filled += written
            } while (written >= BATCH)
            // The graph engines keep the record on the store's own node, which is made when it is not there.
            // The SQL stores keep it in their catalog, and need no store node.
            if (statements is CypherLowerCopies) StoreIdentityResolver(owner).resolve()
            // Memgraph turns away the second of two processes recording at once rather than wait for the
            // node's lock; recording again is harmless, so it is run again, as a contended save is.
            recording.whenNotContended {
                val record = QuerySpecification.withStatement(owner.type.statementOf(statements.record))
                    .bind(mapOf("label" to label, "properties" to LowerCopyStatements.json(listOf(property)), "entry" to LowerCopyStatements.entry(label, property)))
                SchemaStatementTrace.traced(owner, record) { owner.execute(record) }
            }
            recorded += label to property
            val message = "Filled in the lowercased copy of {}.{} on {} node(s), and recorded every node has it"
            // A $-named property is filled in again on every ensure (see healed): one that wrote nothing is no news.
            if (filled == 0L && healed(property)) logger.debug(message, label, property, filled)
            else logger.info(message, label, property, filled)
        }
    }

    /**
     * What the store records as filled in, read now, but for the properties to fill in again though recorded ([healed]):
     * what the schema planner reads, and fills in what it leaves out. A lookup reads every record that counts
     * ([filledInStore]).
     */
    override fun stored(): Set<RecordedCopy> =
        statements.entries(query(statements.read)).filter { statements.current(it) && !healed(it.property) }.toSet()

    /** What the store records as filled in, read now: every record that counts ([LowerCopyStatements.current]). */
    private fun filledInStore(): Set<Pair<String, String>> =
        statements.entries(query(statements.read)).filter(statements::current).map { it.label to it.property }.toSet()

    /**
     * Whether [property] is filled in again though recorded: on Oracle, Postgres and SQLite, one named with a `$`. A version
     * before #950 wrote its copy under the name the store holds the property by (`__drivine.lower.$$mail`), which no lookup
     * or index reads, or wrote none, though it recorded the copy filled in; so every `ensure` fills it in again. The fill
     * writes only the nodes whose copy is out of step, and recording again is harmless. The graph engines always named it
     * right.
     */
    private fun healed(property: String): Boolean = statements !is CypherLowerCopies && property.startsWith('$')

    /** [fillIn] of the copies not recorded already. */
    fun fillIn(label: String, properties: List<String>) = fillIn(label, properties, again = false)

    private fun readAgain() {
        if (!reading.compareAndSet(false, true)) return
        try {
            refresh.execute {
                try {
                    val at = clock()
                    read = Read(fetch() ?: read?.entries.orEmpty(), at)
                } finally {
                    reading.set(false)
                }
            }
        } catch (e: Throwable) {
            reading.set(false)
            if (e !is RejectedExecutionException) throw e
        }
    }

    private fun fetch(): Set<Pair<String, String>>? = try {
        filledInStore()
    } catch (e: Exception) {
        // A store whose record cannot be read is compared without the copies: slower, and the same answers.
        logger.debug("The record of lowercased copies could not be read, so they are not compared with: {}", e.message)
        null
    }

    companion object {
        private val logger = LoggerFactory.getLogger(LowerCopyCatalog::class.java)

        /** How many nodes one statement fills in. */
        const val BATCH = 10_000
    }
}
