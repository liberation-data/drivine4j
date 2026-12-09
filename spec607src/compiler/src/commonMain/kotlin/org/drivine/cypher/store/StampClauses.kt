package org.drivine.cypher.store

import org.drivine.DrivineInternalApi
import org.drivine.cypher.store.Stamps.NEVER_STAMPED
import org.drivine.cypher.store.Stamps.PROPERTY
import org.drivine.cypher.store.Stamps.TOKEN

/**
 * The Cypher a save writes to mark a node's [Stamps] on a graph engine, and the clauses a library's user puts in their own
 * Cypher to mark one it changed: drivine4j's, the reference, written here so the libraries write them alike. The spec's
 * `marker.yaml` (`nodeStamps.clauses`) pins each one's text.
 *
 * Oracle, Postgres and SQLite keep the stamp in a column of the node's row, and not as a property: their save statements are
 * written elsewhere, and none of these is used there.
 */
@DrivineInternalApi
object StampClauses {
    /** [PROPERTY] as it is written in a statement: its name holds a dot. */
    const val QUOTED = "`$PROPERTY`"

    /** A property a checked save sets and removes in one statement, to hold the node's write lock while it compares. */
    const val LOCK = "`__drivine.lock`"

    /** A property a save sets on a node it creates and removes again in the same statement, to tell it from one it found. */
    const val MADE = "`__drivine.made`"

    /** The [restamp] or [relink] condition of a stamp that is always replaced, which is written with no `CASE`. */
    const val ALWAYS = "true"

    /** A random token, made by the engine. */
    private const val ENGINE_TOKEN = "left(replace(randomUUID(), '-', ''), $TOKEN)"

    /**
     * The clauses that take the write lock of each node in [aliases] and leave it as it was: a property is set and removed
     * again. What a statement reads of a node after this is what the last writer committed, and stays so until the statement
     * ends. Without it, a statement can decide what it changes from a node another writer is changing at that moment. The
     * stamp itself cannot serve: a statement reads back its own write, not what another writer committed.
     */
    fun lock(vararg aliases: String): String =
        "SET ${aliases.joinToString(", ") { "$it.$LOCK = true" }} REMOVE ${aliases.joinToString(", ") { "$it.$LOCK" }}"

    /** Follows a `MERGE` of [alias]: marks the node when the statement made it. [unmark] removes the mark. */
    fun onCreate(alias: String): String = "ON CREATE SET $alias.$MADE = true"

    /** The `REMOVE` item that takes the mark of [onCreate] off again. */
    fun unmark(alias: String): String = "$alias.$MADE"

    /**
     * The expression for the stamp [alias] was found with, after a `MERGE` followed by [onCreate]: empty for a node the
     * statement made, [NEVER_STAMPED] for one that was there without a stamp, and its stamp for any other. A save weighs what
     * it hands back against this.
     */
    fun foundOf(alias: String): String =
        "CASE WHEN $alias.$MADE IS NOT NULL THEN '' ELSE coalesce($alias.$QUOTED, '$NEVER_STAMPED') END"

    /** The expression for the node token of the stamp [alias] carries. */
    fun nodeTokenOf(alias: String): String = "left($alias.$QUOTED, $TOKEN)"

    /** The expression for the links token of the stamp [alias] carries. */
    fun linksTokenOf(alias: String): String = "right($alias.$QUOTED, $TOKEN)"

    /**
     * The expression for the stamp [alias] carries when it is two tokens joined by a colon, and null otherwise. A stored stamp
     * of any other shape, which no save leaves, counts as none: whatever is written to it replaces it whole, so a node never
     * keeps a part of one.
     */
    fun twoTokensOf(alias: String): String =
        "CASE WHEN size($alias.$QUOTED) = ${2 * TOKEN + 1} AND substring($alias.$QUOTED, $TOKEN, 1) = ':' THEN $alias.$QUOTED ELSE null END"

    /**
     * The `SET` item that replaces the node token of [alias]'s stamp with that of [offered] when [condition] holds. [offered]
     * is an expression for a whole stamp, which a node takes whole when it has none, or one that is not two tokens: that one
     * is replaced whether or not [condition] holds. A condition that is [ALWAYS] is written with no `CASE`.
     */
    fun restamp(alias: String, condition: String, offered: String): String =
        "$alias.$QUOTED = " +
            whenever(alias, condition, "left($offered, $TOKEN) + coalesce(right(${twoTokensOf(alias)}, ${TOKEN + 1}), right($offered, ${TOKEN + 1}))")

    /** As [restamp], for the token that speaks for the node's relationships. */
    fun relink(alias: String, condition: String, offered: String): String =
        "$alias.$QUOTED = " +
            whenever(alias, condition, "coalesce(left(${twoTokensOf(alias)}, ${TOKEN + 1}), left($offered, ${TOKEN + 1})) + right($offered, $TOKEN)")

    /** [stamp] when [condition] holds or [alias] has no stamp of two tokens, else the stamp [alias] has; [stamp] alone for [ALWAYS]. */
    private fun whenever(alias: String, condition: String, stamp: String): String =
        if (condition == ALWAYS) stamp else "CASE WHEN ($condition) OR ${twoTokensOf(alias)} IS NULL THEN $stamp ELSE $alias.$QUOTED END"

    /**
     * The `SET` item that marks the node bound to [alias] as changed, for Cypher that changes a stamped node's properties or
     * labels without going through a library's object manager. It replaces the node token, with one the engine makes, and
     * leaves the links token. A node with no stamp is given one, and a stored stamp that is not two tokens is replaced whole.
     */
    fun setClause(alias: String): String =
        "$alias.$QUOTED = $ENGINE_TOKEN + ':' + coalesce(right(${twoTokensOf(alias)}, $TOKEN), $ENGINE_TOKEN)"

    /**
     * The `SET` item that marks the relationships of the node bound to [alias] as changed, for Cypher that adds or removes a
     * relationship, or changes one's properties, without going through an object manager; written for both ends. It replaces
     * the links token and leaves the node token. A node with no stamp is given one, and a stored stamp that is not two tokens
     * is replaced whole.
     */
    fun linksClause(alias: String): String =
        "$alias.$QUOTED = coalesce(left(${twoTokensOf(alias)}, $TOKEN), $ENGINE_TOKEN) + ':' + $ENGINE_TOKEN"
}
