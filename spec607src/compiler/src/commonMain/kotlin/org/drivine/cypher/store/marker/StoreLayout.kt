package org.drivine.cypher.store.marker

import org.drivine.DrivineInternalApi
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.jvmDoubleText
import org.drivine.cypher.store.OracleSql
import org.drivine.cypher.store.PostgresSql
import org.drivine.cypher.store.SqliteSql
import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.store.ddl.OracleDdl
import org.drivine.cypher.store.ddl.PostgresDdl
import org.drivine.cypher.store.ddl.SqlStoreDdl
import org.drivine.cypher.store.ddl.SqliteDdl
import org.drivine.cypher.store.ddl.StoreDdl

/**
 * The store layout a graph is held in, and what a library does about it on its first connection, before any statement runs:
 * the module decides, and the library runs the reads and the writes it names and throws its refusal (liberation-data/drivine-cypher-spec#161).
 *
 * The layout is the store stamp's `layout` ([StoreStamp]): how values are held in it ([ValueLayout]), and so how its indexes
 * are made. A SQL store holds [ValueLayout.LAYOUT]; a graph engine holds 1, its own values, and a stamp with no `layout` is 1.
 * A library reads the stamps ([StoreStampStatements.readStamps]) and whether the graph holds a node other than Drivine's own,
 * the stamp and the schema marker ([StoreStampStatements.foreignNodes]), and asks [verdict]:
 *
 * The verdict is the first row of this table that the graph meets, every graph meeting one (the module's `StoreLayoutTableTest`
 * runs every combination of stamps, values, objects and [verdict]'s `ddl` through it). The stamps are those read; the values,
 * whether the graph holds a node other than Drivine's own; the objects, those of the graph the store lists, known by the
 * names a layout generates only where the library gives the store's DDL, and none on a graph engine:
 *
 * | # | Stamps | Values | Objects | Verdict |
 * |---|---|---|---|---|
 * | 0 | one whose `layout` is no layout | any | any | [Verdict.Refuse]: names the layout as stored; something other than Drivine wrote it |
 * | 1 | of two layouts or more | any | any | [Verdict.Refuse]: stamped by two versions at once |
 * | 2 | of a later layout | any | any | [Verdict.Refuse]: written by a later Drivine, to be upgraded |
 * | 3 | any | any | a later layout's (`g_ix3_…`, `g_lock3`) | [Verdict.Refuse]: made by a later Drivine, to be upgraded |
 * | 4 | any | any | a migration's checkpoint (`g_migrate2`, [SqlStoreDdl.migrate]), on a SQL store | [Verdict.Refuse]: a migration to this layout is under way, to be resumed |
 * | 5 | of this layout | any | any else | [Verdict.Current] |
 * | 6 | of an earlier layout, on a SQL store | none | any else | [Verdict.Stamp]: the earlier layout's objects dropped, then [StoreStampStatements.restampLayout]. Nothing is migrated |
 * | 7 | of an earlier layout, on a SQL store | some | any else | [Verdict.Refuse]: names its layout and this one, and the reload |
 * | 8 | none or of an earlier layout, on a graph engine | any | any | [Verdict.Current]: a graph engine holds layout 1, its own, with a stamp or without, and lists no objects |
 * | 9 | none | none | none of an earlier layout's | [Verdict.Current]: new, or cleared; the stamp is assigned as ever |
 * | 10 | none | none | an earlier layout's, whatever of this one's beside | [Verdict.Stamp]: those dropped, then asked again (the restamp finds no stamp, and changes nothing) |
 * | 11 | none | some | this layout's and an earlier one's | [Verdict.Refuse]: naming both |
 * | 12 | none | some | this layout's only | [Verdict.Stamp] with [Verdict.Stamp.assign]: a graph of this layout whose stamp a clear deleted (`MATCH (n) DETACH DELETE n` deletes Drivine's own nodes too), stamped again |
 * | 13 | none | some | an earlier layout's only, or none | [Verdict.Refuse]: as layout 1's, as row 7 |
 *
 * A stamp with no `layout` is of layout 1, as a library from before layouts stamps. One whose `layout` is no whole number from 1,
 * as a number or its text (`"two"`, `2.7`, `0`, `2^32 + 2`), is of no layout: it is refused (row 0), never read as another
 * layout and the graph changed on the guess ([layoutOf], liberation-data/drivine-cypher-spec#479). DDL of another store than [verdict]'s `engine`
 * is the library's error, thrown. Without the store's DDL no object is known as any layout's, and the rows read so: none is new where empty (9), and refused
 * as layout 1's holding values (13). An earlier layout's objects beside a stamp of this layout (5) are the schema plan's: a
 * record it holds of another form is made again by it, and none is the verdict's.
 *
 * This layout's objects are its lock table ([SqlStoreDdl.lock]), which only this layout makes, and the names it generates
 * ([SqlStoreDdl.objectName], `g_ix2_…`); an earlier layout's, the names it generated (`g_ix_…`, [oldObjects]).
 *
 * After a [Verdict.Stamp]'s statements the library reads the stamps back, lists the objects again (a graph with no stamp
 * is judged by them, and the objects asked of first are those it dropped), and asks again, and refuses anything but
 * [Verdict.Current]: two processes may stamp an empty graph at once, one of them a library from before layouts that stamps
 * with none, and the store is never used on a guess. A drop that fails leaves the graph refused, never used half re-stamped.
 */
@DrivineInternalApi
object StoreLayout {

    /** What a library does with a graph: see [StoreLayout]. */
    sealed interface Verdict {
        /** The graph is in this library's layout, or new, with no stamp yet and nothing of an earlier layout's: use it. */
        data object Current : Verdict

        /**
         * The graph holds no value of its own, and is in an older layout or none, or, where [assign], holds values of this layout
         * and no stamp: run [drops], each a statement of the store's,
         * then [StoreStampStatements.restampLayout] with [parameters], then read the stamps back, list the objects again, and ask [verdict] again. Where
         * [assign], the graph has no stamp to give the layout, a graph of this layout whose stamp a clear deleted: run
         * [StoreStampStatements.assignIfAbsent] with [StoreStamp.assignParameters] (the library's own id and moment) in place of
         * the re-stamp, then ask again.
         */
        data class Stamp(val drops: List<String>, val parameters: Map<String, Any?>, val assign: Boolean = false) : Verdict

        /**
         * The graph is not to be used: throw [message]. Where [from] is given, the graph holds values of that earlier layout,
         * which a migration moves to this one ([org.drivine.cypher.store.migrate.LayoutMigrator]); a library that doesn't
         * migrate throws the message alike. [inProgress] where the graph holds a migration's checkpoint (row 4), which the
         * migration resumes.
         */
        data class Refuse(val message: String, val from: Int? = null, val inProgress: Boolean = false) : Verdict
    }

    /** The layout this module holds values in on the store whose stamp names [engine] (`POSTGRES`, `NEO4J` …): see [StoreStamp.engine]. */
    fun current(engine: String): Int = if (engine in SQL_ENGINES) ValueLayout.LAYOUT else GRAPH_ENGINE_LAYOUT

    /**
     * The verdict on the graph [graph] of the store [engine] names, whose stamps [stampRows] read (each a map with `layout`, as
     * [StoreStampStatements.readStamps] gives it), and which holds a node other than Drivine's own where [foreignNodes]. [objects]
     * are the names the store's [StoreStampStatements.layoutObjects] lists, each `{name, type}`, whose old layout's a [Verdict.Stamp]
     * drops, and which, where no stamp was read, tell a graph of this layout whose stamp a clear deleted from an earlier one's
     * ([ownObjects], [oldObjects]): on a store of [ddl], the one the library made the graph with, where it has one; without it,
     * no object is known as either layout's.
     */
    fun verdict(
        engine: String,
        graph: String,
        stampRows: List<Map<String, Any?>>,
        foreignNodes: Boolean,
        objects: List<Map<String, Any?>> = emptyList(),
        ddl: StoreDdl? = null,
    ): Verdict {
        require(ddl == null || (ddl is SqlStoreDdl) == (engine in SQL_ENGINES) && (ddl !is SqlStoreDdl || StoreStamp.engine(ddl) == engine)) {
            "The DDL of ${ddl?.engine} given for a graph on $engine: a library gives the DDL of the store the graph is on, or none."
        }
        val own = current(engine)
        val store = ENGINE_NAMES[engine] ?: engine
        // Row 0: a stamp whose layout this reads as none, refused before it is taken for any layout and the graph changed on it.
        stampRows.map { it["layout"] }.firstOrNull { layoutOf(it) == null }?.let {
            return Verdict.Refuse(
                "The graph '$graph' on $store has a store stamp whose layout is ${shownLayout(it)}, which is no layout Drivine writes: a layout is a whole number from 1, " +
                    "and something other than Drivine wrote this one. This version of Drivine reads layout $own. Correct the stamp's layout to the one the graph was written in, " +
                    "or reload the graph; see the upgrade notes.",
            )
        }
        val layouts = stampRows.map { layoutOf(it["layout"])!! }.distinct().sorted()
        if (layouts.size > 1) {
            return Verdict.Refuse(
                "The graph '$graph' on $store has store stamps of layouts ${layouts.joinToString(" and ")}: two versions of Drivine stamped it at once. " +
                    "This version of Drivine reads layout $own only. Reload it: export it with the Drivine version that wrote it and import it with this one; see the upgrade notes.",
            )
        }
        val sql = ddl as? SqlStoreDdl
        val names = objects.mapNotNull { it["name"] as? String }
        // What the objects say, by the names each layout generates: known only on a store of [ddl], none on a graph engine.
        val old = sql?.let { oldObjects(it, objects) }.orEmpty()
        val ours = sql?.let { ownObjects(it, objects) }.orEmpty()
        val later = sql?.let { s -> names.mapNotNull { generatedLayout(generated(s), it) ?: lockLayout(s, it) } }.orEmpty().filter { it > own }.maxOrNull()
        val stamped = layouts.singleOrNull()
        fun upgrade(layout: Int) = Verdict.Refuse(
            "The graph '$graph' on $store was written in store layout $layout by a later version of Drivine, and this version reads layout $own only: upgrade Drivine to use it.",
        )
        fun reload(layout: Int) = Verdict.Refuse(
            "The graph '$graph' on $store was written in store layout $layout, and this version of Drivine reads layout $own only, which holds values otherwise. " +
                "Reload it: export it with the Drivine version that wrote it and import it with this one; see the upgrade notes.",
            from = layout,
        )
        // A migration's checkpoint: the graph is part way from an earlier layout to this one, its values of both.
        val migrating = sql != null && names.any { it.equals(sql.migrate, ignoreCase = true) }
        // The rows of the table above, in its order: the first the graph meets is its verdict.
        return when {
            stamped != null && stamped > own -> upgrade(stamped)
            later != null -> upgrade(later)
            migrating -> Verdict.Refuse(
                "The graph '$graph' on $store is part way through a migration to store layout $own, which holds some of its values in its earlier layout: " +
                    "resume the migration, with the same declarations, to finish it; see the upgrade notes.",
                inProgress = true,
            )
            stamped == own -> Verdict.Current
            stamped != null && engine in SQL_ENGINES && !foreignNodes -> Verdict.Stamp(sql?.let { drops(it, objects) }.orEmpty(), StoreStamp.restampParameters(engine))
            stamped != null && engine in SQL_ENGINES -> reload(stamped)
            engine !in SQL_ENGINES -> Verdict.Current
            !foreignNodes && old.isEmpty() -> Verdict.Current
            !foreignNodes -> Verdict.Stamp(drops(sql!!, objects), StoreStamp.restampParameters(engine))
            ours.isNotEmpty() && old.isNotEmpty() -> Verdict.Refuse(
                "The graph '$graph' on $store has no store stamp, and holds objects of store layout $own (${ours.joinToString()}) and of an earlier layout " +
                    "(${old.joinToString { it.first }}): two versions of Drivine made it. This version of Drivine reads layout $own only. " +
                    "Reload it: export it with the Drivine version that wrote it and import it with this one; see the upgrade notes.",
            )
            ours.isNotEmpty() -> Verdict.Stamp(emptyList(), StoreStamp.restampParameters(engine), assign = true)
            else -> reload(GRAPH_ENGINE_LAYOUT)
        }
    }

    /**
     * The layout a stamp's `layout` names, read exactly: none is 1, as a library from before layouts stamps; a whole number
     * from 1 to an Int's greatest, as a number or its text, is that layout; and anything else, null here, is no layout Drivine
     * writes, which [verdict] refuses (liberation-data/drivine-cypher-spec#479). Never cut to fit, so 2^32 + 2 isn't read as 2,
     * nor 2.7 as 2, and never guessed, so "two" isn't read as 1: a stamp read as an earlier layout is dropped and restamped.
     */
    internal fun layoutOf(value: Any?): Int? = when (value) {
        null -> GRAPH_ENGINE_LAYOUT
        is String -> value.toIntOrNull()?.takeIf { it >= 1 }
        // Exact within an Int's range, every target's numbers alike: a whole double there is the whole number it holds.
        is Number -> value.toDouble().takeIf { it == kotlin.math.floor(it) && it >= 1.0 && it <= Int.MAX_VALUE }?.toInt()
        else -> null
    }

    /**
     * A stamp's unreadable `layout` as a message names it, alike on every target: a text quoted, a whole number written whole,
     * any other double as the JVM writes it, and a map or a list as its JSON, as a host's reader and [org.drivine.cypher.api.LayoutJson] give it.
     */
    internal fun shownLayout(value: Any?): String = when (value) {
        is String -> "'$value'"
        is Map<*, *>, is Iterable<*>, is JsonNode -> CypherJson.writeValueAsString(value)
        is Int, is Long, is Short, is Byte -> value.toString()
        is Number -> value.toDouble().let {
            if (it == kotlin.math.floor(it) && kotlin.math.abs(it) < 1e18) it.toLong().toString()
            // A double past that, or with a fraction, as the JVM writes it: Kotlin/Wasm and Kotlin/Native write some otherwise.
            else if (value is Double) jvmDoubleText(value) else value.toString()
        }
        else -> value.toString()
    }

    /**
     * Of [objects], as the store [ddl] lists them, those an earlier layout made: each generated name whose kind carries no
     * layout or an older one (`g_ix_…`, where this layout makes `g_ix2_…`), its index, table or trigger. The whole name is
     * matched, its readable part and its hash and what is made beside it ([SqlStoreDdl.objectName]): Oracle lists every object
     * whose name begins with the graph's, and another graph's, `g_t`'s table `g_t_node` among them, is never dropped.
     */
    fun oldObjects(ddl: SqlStoreDdl, objects: List<Map<String, Any?>>): List<Pair<String, String>> {
        val generated = generated(ddl)
        return objects.mapNotNull { row ->
            val name = row["name"] as? String ?: return@mapNotNull null
            val type = (row["type"] as? String)?.uppercase() ?: "INDEX"
            val layout = generatedLayout(generated, name) ?: return@mapNotNull null
            if (layout < ValueLayout.LAYOUT) name to type else null
        }
    }

    /**
     * Of [objects], as the store [ddl] lists them, those only this layout makes: its lock table ([SqlStoreDdl.lock]), and each
     * generated name whose kind carries this layout (`g_ix2_…`): the evidence that this layout made the graph, where its stamp
     * is gone.
     */
    fun ownObjects(ddl: SqlStoreDdl, objects: List<Map<String, Any?>>): List<String> {
        val generated = generated(ddl)
        return objects.mapNotNull { row ->
            val name = row["name"] as? String ?: return@mapNotNull null
            if (name.equals(ddl.lock, ignoreCase = true) || generatedLayout(generated, name) == ValueLayout.LAYOUT) name else null
        }
    }

    /**
     * A whole name the store [ddl] generates for the graph ([SqlStoreDdl.objectName]), its readable part, its hash and what is
     * made beside it, so that another graph's, whose name begins with this one's, is never taken for it.
     */
    private fun generated(ddl: SqlStoreDdl) =
        Regex("^${Regex.escape(ddl.name)}_(ix|lx|uq|t|v)([0-9]*)_[a-z0-9]*_[0-9a-f]{1,8}(_t|_i)?$", RegexOption.IGNORE_CASE)

    /** The layout the lock table [name] of the store [ddl] carries (`g_lock2`, a later layout's `g_lock3`); null where [name] is no lock table. */
    private fun lockLayout(ddl: SqlStoreDdl, name: String): Int? =
        Regex("^${Regex.escape(ddl.name)}_lock([0-9]+)$", RegexOption.IGNORE_CASE).find(name)?.groupValues?.get(1)?.toIntOrNull()

    /** The layout the [generated] name [name] carries: none is 1; null where the name is no generated one. */
    private fun generatedLayout(generated: Regex, name: String): Int? =
        generated.find(name)?.groupValues?.get(2)?.let { it.toIntOrNull() ?: GRAPH_ENGINE_LAYOUT }

    /**
     * The statements that drop the [oldObjects] of [objects] on the store [ddl], and the records of the catalog that name
     * them, so the items they were made for are made again in this layout. Run on a graph that holds no value but Drivine's
     * own, where each costs nothing and loses nothing.
     */
    fun drops(ddl: SqlStoreDdl, objects: List<Map<String, Any?>>): List<String> {
        val old = oldObjects(ddl, objects)
        if (old.isEmpty()) return emptyList()
        fun literal(text: String) = "'${text.replace("'", "''")}'"
        val names = old.joinToString(", ") { literal(it.first.lowercase()) }
        return when (ddl) {
            is OracleDdl -> old.sortedBy { listOf("TRIGGER", "INDEX", "TABLE").indexOf(it.second) }.map { (name, type) ->
                when (type) {
                    "TRIGGER" -> "DROP TRIGGER IF EXISTS $name"
                    "TABLE" -> "DROP TABLE IF EXISTS $name PURGE"
                    else -> "DROP INDEX IF EXISTS $name"
                }
            } + "DELETE FROM ${ddl.catalog} WHERE LOWER(object_name) IN ($names) OR LOWER(JSON_VALUE(details, '$.labelled')) IN ($names)"
            else -> old.map { (name, _) -> "DROP INDEX IF EXISTS $name" } + "DELETE FROM ${ddl.catalog} WHERE LOWER(object_name) IN ($names)"
        }
    }

    /** The layout of a graph engine's store, which holds its own values: a stamp with no `layout` holds it. */
    const val GRAPH_ENGINE_LAYOUT = 1

    /** The engines, as a stamp names them, whose store layout this module defines ([ValueLayout.LAYOUT]). */
    val SQL_ENGINES = setOf("POSTGRES", "ORACLE", "SQLITE")

    /** How a message names each engine, by the name its stamp gives it. */
    internal val ENGINE_NAMES = mapOf(
        "POSTGRES" to PostgresDdl.ENGINE, "ORACLE" to "Oracle", "SQLITE" to "SQLite",
        "NEO4J" to "Neo4j", "MEMGRAPH" to "Memgraph", "FALKORDB" to "FalkorDB",
    )

    /** Drivine's own nodes, which a graph that holds no value of its own holds alone: the store's stamp and the schema marker. */
    internal val OWN_LABELS = listOf(StoreStamp.LABEL, SchemaMarker.LABEL)

    /** On Postgres, whether the node [alias] is one of Drivine's own ([OWN_LABELS]). */
    internal fun postgresOwn(alias: String) = OWN_LABELS.joinToString(" OR ", "(", ")") { PostgresSql.hasLabel(alias, it) }

    /** On Oracle, whether the node [alias] is one of Drivine's own ([OWN_LABELS]). */
    internal fun oracleOwn(alias: String) = OWN_LABELS.joinToString(" OR ", "(", ")") { OracleSql.carriesLabel(alias, it) }

    /** On SQLite, whether the node [alias] is one of Drivine's own ([OWN_LABELS]). */
    internal fun sqliteOwn(alias: String) = OWN_LABELS.joinToString(" OR ", "(", ")") { SqliteSql.hasLabel(alias, it) }
}
