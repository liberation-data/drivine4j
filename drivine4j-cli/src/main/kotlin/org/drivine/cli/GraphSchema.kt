package org.drivine.cli

import org.drivine.DrivineException
import org.drivine.schema.ConstraintManager
import org.drivine.schema.ConstraintSpec
import org.drivine.schema.EnsureResult
import org.drivine.schema.IndexManager
import org.drivine.schema.IndexSpec
import org.drivine.schema.RangeIndexSpec
import org.drivine.schema.SchemaItemInfo
import org.drivine.schema.SchemaItemKind
import org.drivine.schema.SchemaGrammar
import org.drivine.schema.SchemaItemSpec
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.ddl.SchemaDdl
import org.drivine.schema.ddl.SchemaDdlResult

/**
 * One of Neo4j's schema commands, as an `apoc.export.cypher` file writes them, that the CLI translates for Memgraph and
 * FalkorDB, which take few of them as Neo4j writes them (#928): a range index or a uniqueness constraint on one label,
 * a `DROP` of one by name, and `CALL db.awaitIndexes`. [SchemaDdl] reads it, as Drivine reads it on a SQL store; any
 * other command, as a full-text or a vector index, is sent to the store as it is. See the contract's "Files".
 */
internal sealed interface GraphSchemaCommand {

    /** `CREATE [RANGE] INDEX` or `CREATE CONSTRAINT … IS UNIQUE`: [spec], under [name], the command's or the schema API's. */
    data class Create(val spec: SchemaItemSpec, val name: String, val ifNotExists: Boolean) : GraphSchemaCommand

    /** `DROP INDEX` or, where [constraint], `DROP CONSTRAINT`, of the item [name]s. */
    data class Drop(val constraint: Boolean, val name: String, val ifExists: Boolean) : GraphSchemaCommand

    /** `CALL db.awaitIndexes(…)` or `CALL db.awaitIndex(…)`: each index is built before its command ends, so nothing is waited for. */
    data object Await : GraphSchemaCommand

    companion object {
        /** APOC's own constraint, which an export makes for the nodes it writes by their place, and drops at its end. */
        val IMPORT = UniquenessConstraintSpec("UNIQUE IMPORT LABEL", "UNIQUE IMPORT ID")

        /** The name APOC gives [IMPORT]. */
        const val IMPORT_NAME = "UNIQUE_IMPORT_NAME"

        /** The command [cypher] is, where the CLI translates it: null where it is sent to the store as it is. */
        fun of(cypher: String): GraphSchemaCommand? = when (val ddl = SchemaDdl.translate(cypher)) {
            is SchemaDdlResult.Create -> when (ddl.spec) {
                is RangeIndexSpec, is UniquenessConstraintSpec -> Create(ddl.spec, ddl.alias ?: ddl.spec.effectiveName, ddl.ifNotExists)
                else -> null
            }
            is SchemaDdlResult.Drop -> Drop(ddl.kind == SchemaDdlResult.Drop.Kind.CONSTRAINT, ddl.name, ddl.ifExists)
            is SchemaDdlResult.AwaitIndexes -> Await
            else -> null
        }
    }
}

/**
 * Runs a [GraphSchemaCommand] on Memgraph or FalkorDB through Drivine's schema API, [indexes] and [constraints], which
 * know each store's own form: on Memgraph `CREATE INDEX ON :L(p)` and `CREATE CONSTRAINT ON (n:L) ASSERT n.p IS UNIQUE`,
 * on FalkorDB `CREATE INDEX FOR (n:L) ON (n.p)` and, over that index, `GRAPH.CONSTRAINT CREATE`. Each runs on its own,
 * committed as it goes, and an index is built before it returns.
 *
 * Neither store keeps a name for an item, so the names this run's commands gave are kept here, for a `DROP` by one.
 *
 * @param store the store's name, as a message names it
 * @param falkorDb whether the store is FalkorDB, whose `GRAPH.CONSTRAINT` names a property only by a plain name, and
 *   needs an index under a constraint, which is dropped with it
 */
internal class GraphSchema(
    private val store: String,
    private val falkorDb: Boolean,
    private val indexes: IndexManager,
    private val constraints: ConstraintManager,
) {

    /** The item each name this run's `CREATE`s gave goes by: the spec the command asked for. */
    private val names = mutableMapOf<String, SchemaItemSpec>()

    /** Runs [command]: what it gave, or null where it is to be sent to the store as it is, a `DROP` of a name nothing goes by. */
    fun run(command: GraphSchemaCommand): Result? = when (command) {
        is GraphSchemaCommand.Await -> Result(emptyList(), emptyList())
        is GraphSchemaCommand.Create -> create(command)
        is GraphSchemaCommand.Drop -> drop(command)
    }

    private fun made(spec: SchemaItemSpec): SchemaItemSpec = made(spec, constraints.grammar)

    private fun create(command: GraphSchemaCommand.Create): Result {
        val spec = command.spec
        // A name whose item is gone, dropped by another name or in the store's own form, is free again.
        names[command.name]?.takeIf { !same(it, spec) && find(made(it)) != null }?.let { namesake ->
            throw DrivineException("There is already ${if (namesake is ConstraintSpec) "a constraint" else "an index"} named '${command.name}' on $store, ${describe(namesake)}: the ${what(spec)} ${describe(spec)} isn't made under that name.")
        }
        val made = made(spec)
        val existing = find(made)
        if (existing != null) {
            if (!command.ifNotExists) throw DrivineException("An equivalent ${what(made)} ${describe(made)} already exists on $store.")
            names[command.name] = spec
            return Result(emptyList(), emptyList())
        }
        when (val result = if (made is ConstraintSpec) constraints.ensure(made) else indexes.ensure(made as IndexSpec)) {
            is EnsureResult.Created, is EnsureResult.AlreadyMatching, is EnsureResult.Recreated -> Unit
            is EnsureResult.Violation -> throw DrivineException(
                "$store can't make the uniqueness constraint ${describe(made)}: nodes of the label share a value of it" +
                    (result.conflictingSample.firstOrNull()?.let { ", as $it" } ?: "") + ".",
            )
            is EnsureResult.Drift -> throw DrivineException("$store has ${if (made is ConstraintSpec) "a constraint" else "an index"} ${describe(made)} of another shape already.")
            is EnsureResult.BlockedByIndex -> throw DrivineException("$store can't make the uniqueness constraint ${describe(made)}: an index is in the way of it.")
        }
        names[command.name] = spec
        val warnings = if (made !== spec && !same(spec, GraphSchemaCommand.IMPORT)) {
            listOf("$store can't make a uniqueness constraint on a property whose name isn't a plain name, so only its index is made: ${describe(spec)}")
        } else {
            emptyList()
        }
        return Result(emptyList(), emptyList(), mapOf((if (made is ConstraintSpec) "constraintsAdded" else "indexesAdded") to 1), warnings = warnings)
    }

    private fun drop(command: GraphSchemaCommand.Drop): Result? {
        val spec = candidates(command.name).firstOrNull { find(made(it)) != null }
        if (spec == null) {
            names.remove(command.name)
            return if (command.ifExists) Result(emptyList(), emptyList()) else null
        }
        val constraint = spec is ConstraintSpec
        if (constraint != command.constraint) {
            val (other, drop) = if (constraint) "a constraint" to "CONSTRAINT" else "an index" to "INDEX"
            throw DrivineException("'${command.name}' is $other on $store, ${describe(spec)}: DROP ${if (command.constraint) "CONSTRAINT" else "INDEX"} doesn't drop it, and DROP $drop does.")
        }
        when (val made = made(spec)) {
            is ConstraintSpec -> {
                constraints.drop(made)
                // FalkorDB's constraint stands on an index of its properties, which goes with it, as Neo4j drops a constraint's own index.
                if (falkorDb) indexes.drop(RangeIndexSpec(made.label, made.properties))
            }
            else -> indexes.drop(made as IndexSpec)
        }
        names.remove(command.name)
        return Result(emptyList(), emptyList(), mapOf((if (constraint) "constraintsRemoved" else "indexesRemoved") to 1))
    }

    /**
     * The items [name] may name, in the order they are looked for: the one this run's `CREATE` gave it, APOC's
     * constraint by its name, and each range index and uniqueness constraint the store has whose schema API name it is,
     * as `Person_name_unique`, which is how `--export` names one made with no name.
     */
    private fun candidates(name: String): Sequence<SchemaItemSpec> = sequence {
        names[name]?.let { yield(it) }
        if (name == GraphSchemaCommand.IMPORT_NAME) yield(GraphSchemaCommand.IMPORT)
        yieldAll((constraints.list() + indexes.list()).asSequence().flatMap { specsOf(it, falkorDb) }.filter { it.defaultName() == name })
    }

    private fun find(spec: SchemaItemSpec): SchemaItemInfo? = when (spec) {
        is ConstraintSpec -> constraints.find(spec)
        is IndexSpec -> indexes.find(spec)
        else -> null
    }

    internal companion object {
        /**
         * What makes [spec] on the store [grammar] is of: itself, or, on FalkorDB, for a uniqueness constraint whose
         * property `GRAPH.CONSTRAINT` can't name (FalkorDB/FalkorDB#551), as APOC's [GraphSchemaCommand.IMPORT]'s
         * `UNIQUE IMPORT ID`, its index alone.
         */
        fun made(spec: SchemaItemSpec, grammar: SchemaGrammar): SchemaItemSpec =
            if (spec is UniquenessConstraintSpec && !constrainable(spec, grammar)) RangeIndexSpec(spec.label, spec.properties) else spec

        private fun constrainable(spec: ConstraintSpec, grammar: SchemaGrammar): Boolean = try {
            grammar.requireConstrainable(spec)
            true
        } catch (e: DrivineException) {
            false
        }

        /**
         * The specs of a range index or a uniqueness constraint the store lists, with no name, as neither store keeps
         * one: on FalkorDB, which lists a label's range indexes as one item over all their properties, as `:L(a, b)`
         * for an index on `a` and one on `b`, also the index on each property alone, so `L_a_range` finds the one on `a`.
         */
        internal fun specsOf(info: SchemaItemInfo, falkorDb: Boolean): List<SchemaItemSpec> = when (info.kind) {
            SchemaItemKind.RANGE_INDEX -> listOf(RangeIndexSpec(info.label, info.properties)) +
                if (falkorDb && info.properties.size > 1) info.properties.map { RangeIndexSpec(info.label, listOf(it)) } else emptyList()
            SchemaItemKind.UNIQUENESS_CONSTRAINT -> listOf(UniquenessConstraintSpec(info.label, info.properties))
            else -> emptyList()
        }

        private fun same(a: SchemaItemSpec, b: SchemaItemSpec) = a.kind == b.kind && a.label == b.label && a.properties == b.properties

        private fun what(spec: SchemaItemSpec) = if (spec is ConstraintSpec) "constraint" else "index"

        private fun describe(spec: SchemaItemSpec) = "on ${spec.label}(${spec.properties.joinToString(", ")})"
    }
}
