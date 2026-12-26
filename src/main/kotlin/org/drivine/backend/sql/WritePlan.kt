package org.drivine.backend.sql

import org.drivine.annotation.Direction
import org.drivine.connection.CypherCompile
import org.drivine.cypher.api.Store
import org.drivine.cypher.store.ValueLayout
import org.drivine.model.Stamps
import org.drivine.query.RootMode
import org.drivine.query.Statement
import org.drivine.query.sqlStatement

/** What a statement that carries out a plan gives back: see [WriteBlocks]. */
internal enum class WriteReturns {
    /**
     * One row: the stamps a save hands back, the root's first, then `index/found=stamp` for each node
     * whose stamp is handed back. No row when a checked root is stale.
     */
    STAMPS,

    /** A row for each node whose stamp is handed back, `index/found=stamp`: what a batch of fragments returns. */
    EACH_STAMP,

    /** One row: the number of relationships the steps counted. */
    COUNT,
}

/**
 * How a store carries out a [WritePlan]: Oracle by a PL/SQL block written for the plan's shapes,
 * Postgres by a function the store keeps. Each reads the plan, a JSON array of steps bound as
 * [WritePlan.PLAN], and the mark bound as [WritePlan.MARK], and does what each step says.
 */
internal interface WriteBlocks {

    /** The store whose layout the plan's values are written in: see [WritePlan.bindings]. */
    val store: Store

    /**
     * The statement that carries out a plan whose steps name [shapes] by their number, and gives back
     * what [returns] says. With [patchedIf], its `patch` steps write only to a node that meets a
     * predicate: the query counts the node whose `nid` it is given, if the node meets it.
     */
    fun statement(shapes: List<NodeShape>, returns: WriteReturns, patchedIf: String?): String

    /**
     * [statement] as written for a session that may not call the graph's functions of casing, which it calls: on Oracle the
     * block that writes the lowering of each copy out (drivine-cypher-spec#919), built only where it is run. Null where the
     * statement calls none. See [org.drivine.query.CasingStatement].
     */
    fun casingInline(shapes: List<NodeShape>, returns: WriteReturns, patchedIf: String?): Lazy<String>? = null

    /** The values of the statement's parameters beyond the plan and the mark. */
    fun bindings(shapes: List<NodeShape>, patchedIf: String?): Map<String, Any?> = emptyMap()
}

/** How a block finds a node: the labels it carries and the property its id is stored under. */
internal data class NodeShape(val labels: List<String>, val key: String)

/**
 * What a `node` step writes to a node, beyond its properties: see [WritePlan.node].
 *
 * @param set the properties to write, by the names they are stored under, and [unset] those to remove
 * @param addLabels the labels to give the node, and [dropLabels] those to take from it
 * @param bags the property bags whose stale stored keys the block clears, for a root saved under `CLEAR` without a digest
 * @param owned how the labels an open `@NodeLabels` field holds are recorded on the node, when it has one
 * @param lower the properties whose lowercased copy the block writes, from what the node holds once
 *   the step's writes are done: see `LowerCopies`
 */
internal class NodeWrites(
    val set: Map<String, Any?> = emptyMap(),
    val unset: List<String> = emptyList(),
    val bags: List<BagClearing> = emptyList(),
    val addLabels: List<String> = emptyList(),
    val dropLabels: List<String> = emptyList(),
    val owned: OwnedLabels? = null,
    val lower: List<String> = emptyList(),
)

/** A property bag whose stored keys the block clears when the object no longer holds them: see the store's `owns`. */
internal class BagClearing(val prefix: String?, val flat: Boolean, val keep: List<String>, val reservedKeys: List<String>, val reservedPrefixes: List<String>) {
    /**
     * The bag as a `node` step names it, under the names `owns` reads. The block compares these with the keys the node
     * holds, so each is escaped as a key is held ([ValueLayout.escape]): a `$` name, held with one more `$`, is otherwise
     * not kept, or not reserved, and cleared (#892).
     */
    fun toMap(): Map<String, Any?> = mapOf(
        "prefix" to prefix?.let(ValueLayout::escape), "flat" to flat, "keep" to keep.map(ValueLayout::escape),
        "reservedKeys" to reservedKeys.map(ValueLayout::escape), "reservedPrefixes" to reservedPrefixes.map(ValueLayout::escape),
    )
}

/**
 * The labels an open `@NodeLabels` field owns, recorded on the node under [property]. With [clear],
 * the block drops those recorded and no longer held, keeping the [base] labels of the class.
 */
internal class OwnedLabels(val property: String, val clear: Boolean = false, val base: List<String> = emptyList()) {
    /** The record as a `node` step names it: the property alone, unless the step clears. */
    fun toMap(): Map<String, Any?> = if (clear) mapOf("prop" to property, "clear" to true, "base" to base) else mapOf("prop" to property)
}

/**
 * What a `node` step says about the save's root, and about no other node.
 *
 * @param carried the stamp the object carries, which the stamp handed back is composed from
 * @param expect the stamp, or its node token, the node must carry for the save to go ahead
 * @param whole whether [expect] is the whole stamp rather than its node token
 * @param mode whether the step makes the node when it is not there, and writes it when it is; where
 *   it does not, the block gives no row
 */
internal class RootStep(val carried: String?, val expect: String?, val whole: Boolean, val mode: RootMode)

/**
 * The kinds of step a plan holds. A step says its kind under `op`, and the block carries each kind out
 * by a procedure of its own: the block's dispatch is written from these, so a kind the plan can add
 * is one the block knows.
 */
internal enum class StepKind(val op: String, val procedure: String) {
    NODE("node", "save_node"),
    REF("ref", "find_node"),
    LINK("link", "link"),
    UNLINK("unlink", "unlink"),
    CUT("cut", "cut"),
    PATCH("patch", "patch_node"),
}

/**
 * The steps a write block carries out, gathered as they are decided. A node a step saves or finds is
 * known to later steps by the number it is given here. Each kind of step is a method, and the names
 * the block reads a step's fields by are spelt in this file and, where a store reads them, in its
 * block: `OracleWriteBlock`, `PostgresWriteFunctions`.
 */
internal class WritePlan(private val blocks: WriteBlocks) {
    /** The steps in the order they were added, which is the order the block carries them out in. */
    private val steps = mutableListOf<Map<String, Any?>>()

    /** The shapes the steps name, each with its number: the block has an arm for each, and no more text than that. */
    private val shapes = linkedMapOf<NodeShape, Int>()

    /** How many nodes the steps have saved or found, which is the number the next is given. */
    private var nodes = 0

    /** The stamp the plan's steps take the relationship token from. */
    val mark: String = Stamps.fresh()

    /** [mark], then the stamp of each node step as it is added. */
    private val stamps = mutableListOf(mark)

    /** The stamps the plan offers the nodes it changes: [mark], and the one each node step carries. */
    val offered: List<String> get() = stamps

    /**
     * The number of the shape a node of [labels], found by the property [key], has: one number for one shape. The shape
     * holds the key as the store does ([ValueLayout.escape]).
     */
    fun shape(labels: List<String>, key: String): Int = shapes.getOrPut(NodeShape(labels, ValueLayout.escape(key))) { shapes.size }

    /**
     * The names of properties a step removes ([NodeWrites.unset], a patch's `unset`), a relationship must not have (a
     * `link` step's `clear`) or a node keeps the lowercased copy of ([NodeWrites.lower], a patch's `lower`), as the store
     * holds them ([ValueLayout.escape]), or null where there are none: the plan's text escapes only the keys of the maps it
     * writes, so `$score`, held as `$$score`, would be removed as a key the store doesn't hold, and its old value kept
     * (#892), and the copy of `$mail` read from a key the node doesn't hold, so none would be written (#950). Each store's
     * block reads the property where it is held and names the copy for the user's name ([ValueLayout.unescape]).
     */
    private fun held(names: List<String>): List<String>? = names.takeIf { it.isNotEmpty() }?.map(ValueLayout::escape)

    /**
     * The step that saves the node of [shape] whose id is [id], stored under [key], and keyed within the plan by the text
     * [storedId]: found by [id] as the node holds it, as JSON (see [NodeIds]), and locked, or made with [labels]. The key
     * is written as the store holds it ([ValueLayout.escape]). Gives the number later steps know the node by.
     *
     * @param index the index the node's stamp is returned under, when it is
     * @param root what the step says about the save's root; null for any other node
     */
    fun node(shape: Int, key: String, id: Any, storedId: String, labels: List<String>, writes: NodeWrites, index: String? = null, root: RootStep? = null): Int {
        val node = nodes++
        add(
            StepKind.NODE, "r" to node, "s" to shape, "k" to storedId, "key" to ValueLayout.escape(key), "id" to id, "labels" to labels.sorted(), "fresh" to fresh(),
            "set" to writes.set.takeIf { it.isNotEmpty() }, "unset" to held(writes.unset),
            "bags" to writes.bags.map { it.toMap() }.takeIf { it.isNotEmpty() },
            "add" to writes.addLabels.takeIf { it.isNotEmpty() }, "drop" to writes.dropLabels.takeIf { it.isNotEmpty() }, "owned" to writes.owned?.toMap(),
            "lower" to held(writes.lower),
            "i" to index,
            "root" to root?.let { true }, "carried" to root?.carried, "expect" to root?.expect,
            "whole" to root?.whole?.takeIf { it }, "create" to false.takeIf { root?.mode == RootMode.FOUND },
            "absent" to true.takeIf { root?.mode == RootMode.ABSENT },
        )
        return node
    }

    /**
     * The step that finds the node of [shape] whose id is [id], as a save writes it, keyed within the plan by the text
     * [storedId], which must be there. A null [id] finds no node: it is sent as JSON's null, as a step that finds a node
     * always names its id. Gives the number later steps know it by.
     */
    fun ref(shape: Int, storedId: String, id: Any?): Int {
        val node = nodes++
        add(StepKind.REF, "r" to node, "s" to shape, "k" to storedId, keep = listOf("id" to id))
        return node
    }

    /**
     * The step that joins [from] to [to] with a relationship of [type] in [direction], as it says and
     * once, unless [always] makes one more. [clear] names the properties the relationship must not have.
     */
    fun link(from: Int, to: Int, type: String, direction: Direction, properties: Map<String, Any?>, clear: List<String> = emptyList(), always: Boolean = false) =
        add(
            StepKind.LINK, "from" to from, "to" to to, "type" to type, "dir" to direction.code,
            "props" to properties.takeIf { it.isNotEmpty() }, "clear" to held(clear), "always" to always.takeIf { it },
        )

    /**
     * The step that removes the relationships of [type] in [direction] from [from] to the nodes of
     * [shape] whose stored ids are [ids], or with [keep] to every one but those. With [delete], a node
     * left with no relationship on the field's side goes too, unless its id is among [held].
     */
    fun unlink(from: Int, type: String, direction: Direction, shape: Int, ids: List<String>, keep: Boolean, delete: Boolean, held: List<String>) =
        add(
            StepKind.UNLINK, "from" to from, "type" to type, "dir" to direction.code, "s" to shape, "ids" to ids,
            "keep" to keep.takeIf { it }, "delete" to delete.takeIf { it }, "held" to held.takeIf { it.isNotEmpty() },
        )

    /** The step that removes the relationships of [type] in [direction] from [from] to [to], or with no [to] to every node. */
    fun cut(from: Int, to: Int?, type: String, direction: Direction) =
        add(StepKind.CUT, "from" to from, "to" to to, "type" to type, "dir" to direction.code)

    /**
     * The step that writes [set] to the node of [shape] whose id is [id], as a save writes it, keyed by the text
     * [storedId], and removes [unset] from it, if the node is there. A null [id] finds no node, and is sent as JSON's null,
     * as a step that finds a node always names its id. It makes no node: one that
     * is not there is left out of what the block hands back. The node is returned under [index], with whether the step
     * changed it. It writes the lowercased copy of each of [lower] on a node it changed, as a `node` step does.
     */
    fun patch(shape: Int, storedId: String, id: Any?, index: String, set: Map<String, Any?>, unset: List<String>, lower: List<String> = emptyList()) =
        add(
            StepKind.PATCH, "s" to shape, "k" to storedId, "i" to index, "fresh" to fresh(),
            "set" to set.takeIf { it.isNotEmpty() }, "unset" to held(unset), "lower" to held(lower),
            keep = listOf("id" to id),
        )

    /**
     * The statement that carries the steps out and gives back what [returns] says. With [patchedIf], its
     * `patch` steps write only to a node that meets a predicate: see [WriteBlocks.statement].
     */
    fun text(returns: WriteReturns, patchedIf: String? = null): String =
        blocks.statement(shapes.keys.toList(), returns, patchedIf)

    /** [text] as written for a session that may not call the graph's functions of casing: see [WriteBlocks.casingInline]. */
    fun casingInline(returns: WriteReturns, patchedIf: String? = null): Lazy<String>? =
        blocks.casingInline(shapes.keys.toList(), returns, patchedIf)

    /** The statement of [text], with its [casingInline] form, for the session to run the one it may. */
    fun statement(returns: WriteReturns, patchedIf: String? = null): Statement =
        sqlStatement(text(returns, patchedIf), casingInline(returns, patchedIf))

    /** The steps in the order they were added, as the block is given them: see [bindings]. */
    internal val added: List<Map<String, Any?>> get() = steps

    /**
     * The values of the statement's parameters: the steps as JSON text, the mark, and what the store adds for [patchedIf].
     *
     * The steps are written as the store's layout holds each value, by the shared module's `StoreValues.text`, which a
     * compiled statement that writes binds its parameters by too, so a value saved is held as one `CREATE` made
     * (liberation-data/drivine4j#830): on Postgres a whole float with its fraction, on Oracle every float as extended JSON's
     * double, which the block reads `EXTENDED`, and on SQLite an infinity as `9e999`. A float the store's JSON holds as no
     * number, Postgres's NaN and infinities and SQLite's NaN, is refused by name, with the [org.drivine.DrivineException]
     * a `CREATE` given one is refused with. Bound as text, which the parameter coercer leaves as it is.
     */
    fun bindings(patchedIf: String? = null): Map<String, Any?> =
        mapOf(PLAN to planText(), MARK to mark) + blocks.bindings(shapes.keys.toList(), patchedIf)

    /** The steps as the store's layout holds their values: see [bindings]. */
    private fun planText(): String = CypherCompile.storeText(steps, blocks.store)

    /** A stamp for a node step, which is offered to its node. */
    private fun fresh(): String = Stamps.fresh().also { stamps += it }

    /**
     * Adds a step of [kind] with [fields]. A field that is null is left out: the block reads an absent
     * field as null. One that is empty is not, unless its method leaves it out: an empty list of ids
     * says something of an `unlink` that keeps. Each of [keep] is written even where it is null.
     */
    private fun add(kind: StepKind, vararg fields: Pair<String, Any?>, keep: List<Pair<String, Any?>> = emptyList()) {
        steps += (listOf("op" to kind.op) + fields.filter { it.second != null } + keep).toMap()
    }

    companion object {
        /** The parameter the plan is bound as: the steps, a JSON array. */
        const val PLAN = "_plan"

        /** The parameter that carries the stamp the steps take a new relationship token from: see [mark]. */
        const val MARK = "_mark"
    }
}

/** The direction as a step writes it. */
internal val Direction.code: String
    get() = when (this) {
        Direction.OUTGOING -> "OUT"
        Direction.INCOMING -> "IN"
        Direction.UNDIRECTED -> "BOTH"
    }
