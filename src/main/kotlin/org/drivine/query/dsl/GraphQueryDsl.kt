package org.drivine.query.dsl

/**
 * DSL for building type-safe queries for GraphViews and GraphFragments.
 *
 * Example usage with cleaner context parameter syntax:
 * ```kotlin
 * graphObjectManager.loadAll<RaisedAndAssignedIssue> {
 *     where {
 *         issue.state eq "open"      // Direct property access!
 *         issue.id gt 1000
 *     }
 *     orderBy {
 *         issue.id.asc()             // Direct property access!
 *     }
 * }
 * ```
 *
 * The generated context property extensions enable direct property access
 * (e.g., `issue.state` instead of `query.issue.state`), making the DSL
 * more natural and concise.
 *
 * With context parameters (Kotlin 2.2+), conditions are automatically registered,
 * eliminating the need for this() or other wrapper syntax.
 */

/**
 * Root DSL builder for graph queries.
 * Collects filter conditions and ordering specifications.
 *
 * @param T The query object type that provides property references
 */
class GraphQuerySpec<T : Any>(private val queryObject: T) {
    internal val conditions = mutableListOf<WhereCondition>()
    internal val orders = mutableListOf<OrderTerm>()
    internal val seekValues = mutableListOf<SeekValueSpec>()
    internal val depthOverrides = mutableMapOf<String, Int>()
    internal var limit: Int? = null
    internal var skip: Int? = null

    /**
     * Limits the result to at most [n] entities — for a `@GraphView`, [n] **roots** (relationships
     * stay fully populated), bound as `$_limit` and applied after `ORDER BY`. Pair with [orderBy] for
     * a deterministic top-N; without it the subset is an arbitrary `<= n` (standard Cypher).
     *
     * ```kotlin
     * loadAll<PropositionView> { orderBy { proposition.created.desc() }; limit(20) }
     * ```
     */
    fun limit(n: Int) {
        require(n >= 0) { "limit must be >= 0, was $n" }
        limit = n
    }

    /**
     * Skips the first [n] entities (for pagination), bound as `$_skip` and applied before [limit].
     * Combine with [orderBy] + [limit] for stable pages.
     *
     * ```kotlin
     * loadAll<PropositionView> { orderBy { proposition.created.desc() }; skip(40); limit(20) }
     * ```
     */
    fun skip(n: Int) {
        require(n >= 0) { "skip must be >= 0, was $n" }
        skip = n
    }

    /**
     * Continues a deterministically ordered query after a keyset cursor.
     *
     * Each property in this block must correspond, in the same order, to a root property declared
     * in [orderBy]. Drivine derives the comparison operator from that property's direction (`<` for
     * `DESC`, `>` for `ASC`) and expands compound cursors into the correct lexicographic predicate.
     * Cursor values must be non-null, and so must the ordered properties themselves: a row whose
     * key is null satisfies no comparison and would be skipped by every page after the first. Pair
     * the final key with a unique property (normally the root `@NodeId`) so every result has a
     * unique position.
     *
     * ```kotlin
     * orderBy {
     *     session.lastActivityAt.desc()
     *     session.sessionId.desc()
     * }
     * seek {
     *     session.lastActivityAt after cursor.lastActivityAt
     *     session.sessionId after cursor.sessionId
     * }
     * limit(pageSize)
     * ```
     *
     * [seek] and [skip] are mutually exclusive, and [seek] is only supported on the
     * `loadAll` family — a scored search or a `count`/`deleteAll` rejects it rather than silently
     * returning an unpaginated result.
     */
    fun seek(block: context(SeekBuilder<T>) () -> Unit) {
        check(seekValues.isEmpty()) { "seek may only be specified once" }
        val builder = SeekBuilder(queryObject)
        block(builder)
        require(builder.values.isNotEmpty()) { "seek requires at least one cursor value" }
        seekValues.addAll(builder.values)
    }

    /**
     * Overrides the expansion depth for a recursive relationship at query time.
     * This takes precedence over the maxDepth declared on the @GraphRelationship annotation.
     *
     * Example:
     * ```kotlin
     * graphObjectManager.loadAll<LocationHierarchy> {
     *     depth("subLocations", 5)  // Override annotation's maxDepth
     * }
     * ```
     *
     * @param relationshipName The field name of the recursive relationship
     * @param maxDepth The maximum expansion depth (0 = don't expand)
     */
    fun depth(relationshipName: String, maxDepth: Int) {
        depthOverrides[relationshipName] = maxDepth
    }

    /**
     * Adds filter conditions using the DSL.
     * With context parameters (Kotlin 2.2+), conditions automatically register themselves.
     *
     * Example:
     * ```kotlin
     * where {
     *     query.issue.state eq "open"  // Automatically registered!
     *     query.issue.id gt 1000
     * }
     * ```
     */
    fun where(block: context(WhereBuilder<T>) () -> Unit) {
        val builder = WhereBuilder(queryObject)
        block(builder)
        conditions.addAll(builder.conditions)
    }

    /**
     * Adds ordering specifications using the DSL.
     * With context parameters (Kotlin 2.2+), order specifications can be added naturally.
     *
     * Example:
     * ```kotlin
     * orderBy {
     *     query.issue.id.asc()      // Automatically registered!
     *     query.issue.state.desc()
     * }
     * ```
     */
    fun orderBy(block: context(OrderBuilder<T>) () -> Unit) {
        val builder = OrderBuilder(queryObject)
        block(builder)
        orders.addAll(builder.orders)
    }
}

/**
 * Builder for WHERE conditions.
 * Collects individual filter conditions that will be AND'd together.
 *
 * The query object is available as a property, enabling both syntaxes:
 * ```kotlin
 * where { query ->
 *     this(query.issue.state eq "open")  // Explicit parameter
 * }
 *
 * where {
 *     this(query.issue.state eq "open")  // Access via property
 * }
 * ```
 *
 * @param T The query object type that provides property references
 */
open class WhereBuilder<T : Any>(
    /**
     * The query object providing property references.
     * Can be accessed as `query.issue.state` etc.
     */
    val queryObject: T
) {
    /**
     * The list of conditions collected by this builder.
     * Public to allow access from inline extension functions.
     */
    val conditions = mutableListOf<WhereCondition>()

    /**
     * Adds a single condition.
     * Usage: this(query.issue.state eq "open")
     */
    operator fun invoke(builder: PropertyConditionBuilder) {
        conditions.add(builder.condition)
    }

    /**
     * Adds multiple conditions chained with `and`.
     * Usage: this(query.issue.state eq "open" and query.issue.id gt 1000)
     */
    operator fun invoke(chain: PropertyConditionChain) {
        conditions.addAll(chain.conditions)
    }

    /**
     * Creates an OR condition - at least one of the nested conditions must be true.
     *
     * Usage:
     * ```kotlin
     * where {
     *     anyOf {
     *         query.issue.state eq "open"
     *         query.issue.state eq "reopened"
     *     }
     * }
     * ```
     *
     * Generates: (issue.state = 'open' OR issue.state = 'reopened')
     *
     * Can be combined with AND conditions:
     * ```kotlin
     * where {
     *     query.issue.locked eq false  // AND
     *     anyOf {
     *         query.issue.state eq "open"
     *         query.issue.state eq "reopened"
     *     }
     * }
     * ```
     * Generates: issue.locked = false AND (issue.state = 'open' OR issue.state = 'reopened')
     */
    fun anyOf(block: context(WhereBuilder<T>) () -> Unit) {
        val orBuilder = WhereBuilder(queryObject)
        block(orBuilder)
        if (orBuilder.conditions.isNotEmpty()) {
            conditions.add(WhereCondition.OrCondition(orBuilder.conditions))
        }
    }

    /**
     * Negates the sub-expression built inside the block — `NOT ( … )`. The inner conditions are AND-ed
     * before negation, so `not { query.a eq 1; query.b eq 2 }` renders `NOT (a = $p AND b = $p)`; pair
     * with [anyOf] for `NOT ( … OR … )`. The counterpart of embabel's `PropertyFilter.Not`.
     *
     * ```kotlin
     * where { not { query.property("metadata.status") eq "archived" } }   // → NOT (n.`metadata.status` = $p)
     * ```
     */
    fun not(block: context(WhereBuilder<T>) () -> Unit) {
        val notBuilder = WhereBuilder(queryObject)
        block(notBuilder)
        if (notBuilder.conditions.isNotEmpty()) {
            conditions.add(WhereCondition.NotCondition(notBuilder.conditions))
        }
    }
}

/**
 * Context-aware property to access the query object within a where block.
 * This is the key to the context parameters DSL - `query` becomes magically available!
 */
context(builder: WhereBuilder<T>)
val <T : Any> query: T
    get() = builder.queryObject

/**
 * Context-aware function to create OR conditions within a where block.
 */
context(builder: WhereBuilder<T>)
fun <T : Any> anyOf(block: context(WhereBuilder<T>) () -> Unit) {
    builder.anyOf(block)
}

/**
 * Context-aware function to negate a sub-expression within a where block — `NOT ( … )`.
 */
context(builder: WhereBuilder<T>)
fun <T : Any> not(block: context(WhereBuilder<T>) () -> Unit) {
    builder.not(block)
}

/**
 * Quantified predicate over a relationship: **at least one** related node satisfies the block.
 *
 * The receiver is the relationship's generated `Properties` object (so the target fragment's
 * properties — `resolvedId`, `role`, … — are directly in scope inside the block), and the block's
 * conditions are correlated to a single related node.
 *
 * ```kotlin
 * where { mentions.any { resolvedId eq entityId } }
 * ```
 * → `EXISTS { (root)-[:HAS_MENTION]->(mentions) WHERE mentions.resolvedId = $id }`
 *
 * This is the explicit form of the flat `mentions.resolvedId eq id` shorthand; prefer it when a
 * single related node must satisfy several conditions together, or for symmetry with [none].
 */
context(outer: WhereBuilder<*>)
fun <P : NodeReference> P.any(block: context(WhereBuilder<P>) P.() -> Unit) {
    outer.conditions.add(collectRelationshipCondition(this, block, negate = false))
}

/**
 * Quantified predicate over a relationship: **no** related node satisfies the block.
 *
 * ```kotlin
 * where { mentions.none { resolvedId eq entityId } }
 * ```
 * → `NOT EXISTS { (root)-[:HAS_MENTION]->(mentions) WHERE mentions.resolvedId = $id }`
 */
context(outer: WhereBuilder<*>)
fun <P : NodeReference> P.none(block: context(WhereBuilder<P>) P.() -> Unit) {
    outer.conditions.add(collectRelationshipCondition(this, block, negate = true))
}

/**
 * Runs a quantifier block against a fresh sub-builder scoped to the relationship's [target]
 * `Properties`, then packages the collected conditions into a [WhereCondition.RelationshipCondition]
 * keyed by the target's [NodeReference.nodeAlias] (which the codegen sets to the relationship field
 * name). The relationship's type/direction/target-label are resolved from the view model at render
 * time, exactly as the flat relationship-predicate form already does.
 */
private fun <P : NodeReference> collectRelationshipCondition(
    target: P,
    block: context(WhereBuilder<P>) P.() -> Unit,
    negate: Boolean,
): WhereCondition.RelationshipCondition {
    val sub = WhereBuilder(target)
    block(sub, target)
    return WhereCondition.RelationshipCondition(
        relationshipName = target.nodeAlias,
        targetConditions = sub.conditions,
        negate = negate,
    )
}

/**
 * Builder for ORDER BY specifications.
 *
 * With context parameters, the query object is available and order specs auto-register:
 * ```kotlin
 * orderBy {
 *     query.issue.id.asc()       // Automatically registered!
 *     query.issue.state.desc()
 *     query.issue.closedAt.desc().nullsLast()
 * }
 * ```
 *
 * @param T The query object type that provides property references
 */
class OrderBuilder<T : Any>(
    /**
     * The query object providing property references.
     */
    val queryObject: T
) {
    internal val orders = mutableListOf<OrderTerm>()

    /**
     * Adds an order specification.
     * Usage: this(query.issue.id.ascending())
     * Note: With context parameters, this is typically not needed as order specs auto-register.
     */
    operator fun invoke(order: OrderSpec) {
        orders.add(order)
    }

    /** Registers [order], and gives the handle through which its nulls may then be placed. */
    internal fun register(order: OrderTerm): RegisteredOrder {
        orders.add(order)
        return RegisteredOrder(orders, orders.lastIndex)
    }
}

/**
 * An order an [OrderBuilder] already holds: what `asc()` and `desc()` give inside an `orderBy` block,
 * so that `desc().nullsLast()` places the nulls of the order just registered.
 */
class RegisteredOrder internal constructor(
    private val orders: MutableList<OrderTerm>,
    private val index: Int,
) {
    /** Rows with no value for the property come before every row that has one. See [NullPlacement]. */
    fun nullsFirst() {
        orders[index] = orders[index].nullsFirst()
    }

    /** Rows with no value for the property come after every row that has one. See [NullPlacement]. */
    fun nullsLast() {
        orders[index] = orders[index].nullsLast()
    }
}

/** Collects the typed property values that make up a keyset cursor. */
class SeekBuilder<T : Any>(
    /** The generated query DSL object providing property references. */
    val queryObject: T,
) {
    internal val values = mutableListOf<SeekValueSpec>()
}

/**
 * A property path and its value at the end of the previous page.
 *
 * Obtain these through the typed property references — `property after value` inside a
 * [GraphQuerySpec.seek] block, or `property.after(value)` from Java — rather than
 * constructing them directly: [propertyPath] is interpolated into Cypher, quoted only where its
 * property is not a plain identifier.
 */
data class SeekValueSpec(
    val propertyPath: String,
    val value: Any,
)

/**
 * Context-aware property to access the query object within an orderBy block.
 */
context(builder: OrderBuilder<T>)
val <T : Any> query: T
    get() = builder.queryObject

/** Context-aware access to the generated query object within a [GraphQuerySpec.seek] block. */
context(builder: SeekBuilder<T>)
val <T : Any> query: T
    get() = builder.queryObject

/**
 * What a patch writes, and when: the fields of one node to set or clear, and a predicate the store
 * evaluates before it writes them. See `StatelessGraphObjectManager.patch`.
 *
 * ```kotlin
 * graphObjectManager.patch<SessionData>(sessionId) {
 *     fields { query.lastActivityAt setTo activityAt }
 *     where { anyOf { query.lastActivityAt.isNull(); query.lastActivityAt lt activityAt } }
 * }
 * ```
 *
 * @param T The query object type that provides property references
 */
class PatchSpec<T : Any>(private val queryObject: T) {
    internal val writes = mutableListOf<FieldWrite>()
    internal val conditions = mutableListOf<WhereCondition>()

    /**
     * Names the fields to write: `property setTo value`, or `property.clear()` to remove one. They
     * are fields of the node itself, which for a view is its root.
     */
    fun fields(block: context(FieldsBuilder<T>) () -> Unit) {
        val builder = FieldsBuilder(queryObject)
        block(builder)
        writes.addAll(builder.writes)
    }

    /**
     * The predicate the node must meet for the fields to be written, as a load's `where` is written.
     * On a view it may name a relationship. Without one, the fields are written wherever the node is.
     */
    fun where(block: context(WhereBuilder<T>) () -> Unit) {
        val builder = WhereBuilder(queryObject)
        block(builder)
        conditions.addAll(builder.conditions)
    }

    /** [fields] for Java: `spec.set(dsl.getNote().assign("patched"), dsl.getText().cleared())`. */
    fun set(vararg writes: FieldWrite): PatchSpec<T> = apply { this.writes.addAll(writes) }

    /**
     * [where] with `anyOf`, for Java: at least one of [conditions] must hold.
     * `spec.onlyIfAny(dsl.getSeenAt().isAbsent(), dsl.getSeenAt().isLessThan(now))`. Joined to
     * whatever else the patch asks by `AND`.
     */
    fun onlyIfAny(vararg conditions: PropertyConditionBuilder): PatchSpec<T> = apply {
        require(conditions.isNotEmpty()) { "onlyIfAny needs a condition: with none, nothing could hold." }
        this.conditions.add(WhereCondition.OrCondition(conditions.map { it.condition }))
    }

    /** [where] for Java: `spec.onlyIf(dsl.getText().isEqualTo("one"))`. The conditions are joined by `AND`. */
    fun onlyIf(vararg conditions: PropertyConditionBuilder): PatchSpec<T> = apply { this.conditions.addAll(conditions.map { it.condition }) }
}

/**
 * Collects the fields a patch writes.
 *
 * @param T The query object type that provides property references
 */
class FieldsBuilder<T : Any>(
    /** The query object providing property references. */
    val queryObject: T,
) {
    internal val writes = mutableListOf<FieldWrite>()
}

/**
 * One field a patch writes. Obtain these through the typed property references: `property setTo
 * value` and `property.clear()` inside a [PatchSpec.fields] block, or `property.assign(value)` and
 * `property.cleared()` from Java.
 *
 * @param alias the alias of the node the property is of, as a `where` names it
 * @param propertyName the stored name of the property
 * @param value the value to set; null to remove the property
 */
class FieldWrite internal constructor(
    internal val alias: String,
    internal val propertyName: String,
    internal val value: Any?,
)

/** Context-aware access to the generated query object within a [PatchSpec.fields] block. */
context(builder: FieldsBuilder<T>)
val <T : Any> query: T
    get() = builder.queryObject

/**
 * Represents a WHERE condition in the query.
 * Can be a simple property condition, a relationship filter, a label check, or an OR condition.
 */
sealed class WhereCondition {
    /**
     * Filter on a root fragment property.
     * Example: issue.state eq "open"
     */
    data class PropertyCondition(
        val propertyPath: String,  // e.g., "issue.state"
        val operator: ComparisonOperator,
        val value: Any?
    ) : WhereCondition()

    /**
     * Filter on relationship target properties — a quantified existence check over the relationship.
     * Example: assignedTo { it.name eq "Kent Beck" }
     *
     * Renders as an existence subquery: at least one related node satisfies [targetConditions]
     * (`EXISTS { … }` / `size([…]) > 0`). When [negate] is true it becomes "no related node
     * satisfies them" (`NOT EXISTS { … }`) — the `none { }` quantifier.
     */
    data class RelationshipCondition(
        val relationshipName: String,  // e.g., "assignedTo"
        val targetConditions: List<WhereCondition>,
        val negate: Boolean = false,
    ) : WhereCondition()

    /**
     * Filter by node labels - checks if a node has specific labels.
     * Example: webUser.instanceOf<AnonymousWebUser>()
     * Generates: webUser:Anonymous (or webUser:WebUser:Anonymous for multiple labels)
     */
    data class LabelCondition(
        val alias: String,  // e.g., "webUser"
        val labels: List<String>  // e.g., ["WebUser", "Anonymous"]
    ) : WhereCondition()

    /**
     * OR condition - at least one of the nested conditions must be true.
     * Example: anyOf { this(query.state eq "open"); this(query.state eq "reopened") }
     * Generates: (issue.state = 'open' OR issue.state = 'reopened')
     */
    data class OrCondition(
        val conditions: List<WhereCondition>
    ) : WhereCondition()

    /**
     * Membership of a caller value in a **list-valued** node property — the mirror of `inList`
     * (which is property IN caller-list). `proposition.grounding hasItem "chunk-1"` renders as
     * `$param IN proposition.grounding`. Composes (AND-ed) with every other condition.
     */
    data class ListMembershipCondition(
        val propertyPath: String,  // e.g., "proposition.grounding"
        val value: Any?
    ) : WhereCondition()

    /**
     * Negation of a sub-expression — `not { … }`. The [conditions] are AND-ed and wrapped:
     * `NOT (c1 AND c2 …)`. Wraps a single leaf (`not { query.x eq 1 }` → `NOT (x = $p)`) or a compound
     * (`not { anyOf { … } }` → `NOT ((… OR …))`). The counterpart of embabel's `PropertyFilter.Not`.
     */
    data class NotCondition(
        val conditions: List<WhereCondition>
    ) : WhereCondition()

    /**
     * Label membership where **any** of [labels] matches — `ANY(l IN labels(alias) WHERE l IN $p)`.
     * Distinct from [LabelCondition] (`alias:L1:L2`, which requires **all** labels). The counterpart of
     * embabel's `EntityFilter.HasAnyLabel`. Binds [labels] as a single list parameter.
     */
    data class AnyLabelCondition(
        val alias: String,        // e.g., "chunk"
        val labels: List<String>  // any-of; at least one must be present
    ) : WhereCondition()
}

/**
 * Comparison operators for property conditions.
 */
enum class ComparisonOperator(val cypherOperator: String) {
    EQUALS("="),
    NOT_EQUALS("<>"),
    GREATER_THAN(">"),
    GREATER_THAN_OR_EQUAL(">="),
    LESS_THAN("<"),
    LESS_THAN_OR_EQUAL("<="),
    IN("IN"),
    /** `NOT lhs IN $p` — rendered with a leading `NOT`, binds a list like [IN]. */
    NOT_IN("IN"),
    /**
     * List-membership with the operands reversed vs [IN]: `$p IN lhs` — the bound value on the left, the
     * (list-valued) property on the right. The dynamic-key twin of the typed `hasItem`, so `predicateOn`
     * can express membership on a runtime/bagged key.
     */
    HAS_ELEMENT("IN"),
    CONTAINS("CONTAINS"),
    STARTS_WITH("STARTS WITH"),
    ENDS_WITH("ENDS WITH"),
    /** Regex match, `lhs =~ $p`. */
    MATCHES("=~"),
    /** Case-insensitive contains — `toLower(lhs) CONTAINS toLower($p)`: the database lowercases both sides alike. */
    CONTAINS_IGNORE_CASE("CONTAINS"),
    /** Case-insensitive equals — `toLower(lhs) = toLower($p)`: the database lowercases both sides alike. */
    EQUALS_IGNORE_CASE("="),
    /**
     * Equals the bound value as the database lowercases it — `lhs = toLower($p)`: what [EQUALS_IGNORE_CASE]
     * on a `@CaseInsensitive` property becomes once every node has its lowercased copy, `lhs` being
     * the copy (see [org.drivine.model.LowerCopies]). An index over the copy serves it. Drivine writes it.
     */
    EQUALS_LOWERED("="),
    /** Contains the bound value as the database lowercases it — `lhs CONTAINS toLower($p)`: [CONTAINS_IGNORE_CASE] on a copy, as [EQUALS_LOWERED]. */
    CONTAINS_LOWERED("CONTAINS"),
    IS_NULL("IS NULL"),
    IS_NOT_NULL("IS NOT NULL")
}

/**
 * One term of an order: by a property ([OrderSpec]) or by an expression over the root's properties
 * ([ExpressionOrder]). The terms of an `orderBy` are applied in turn, each breaking the ties of
 * those before it.
 */
sealed interface OrderTerm {
    val direction: OrderDirection

    /** Where the rows with no value go; unset, where the database puts them. See [NullPlacement]. */
    val nulls: NullPlacement?

    /** This term, with the rows that have no value before every row that has one. */
    fun nullsFirst(): OrderTerm

    /** This term, with the rows that have no value after every row that has one. */
    fun nullsLast(): OrderTerm
}

/**
 * Represents an ORDER BY specification.
 *
 * Obtain these through the typed property references — `property.asc()` or `property.desc()` inside
 * a [GraphQuerySpec.orderBy] block — rather than constructing them directly. [propertyPath] is an
 * alias and a property, `alias.property`, and is not written into the statement as it is given:
 * whatever follows the first dot is one property name, backtick-quoted where it is not a plain
 * identifier, and on the root of a view it is read by the key the view projects it under. A path is
 * no place for an expression such as `toLower(n.name)`, which would render as a name no node has:
 * order by an expression with an [ExpressionOrder], built from the functions of `OrderExpressions`.
 *
 * [nulls] says where the rows with no value for the property go; unset, they go where the database
 * puts them, which is not the same place on each. See [NullPlacement].
 */
data class OrderSpec @JvmOverloads constructor(
    val propertyPath: String,  // e.g., "issue.id"
    override val direction: OrderDirection,
    override val nulls: NullPlacement? = null,
) : OrderTerm {
    /** This order, with the rows that have no value for the property before every row that has one. */
    override fun nullsFirst(): OrderSpec = copy(nulls = NullPlacement.FIRST)

    /** This order, with the rows that have no value for the property after every row that has one. */
    override fun nullsLast(): OrderSpec = copy(nulls = NullPlacement.LAST)

    /**
     * Refuses a null placement where one cannot be kept: [where] completes "nulls cannot be placed …".
     */
    internal fun requireNoNullPlacement(where: String) {
        require(nulls == null) {
            "nulls${if (nulls == NullPlacement.FIRST) "First" else "Last"}() on $propertyPath: nulls cannot be placed $where"
        }
    }
}

enum class OrderDirection {
    ASC,
    DESC
}

/**
 * Where an order puts the rows that have no value for its property, whatever its direction.
 *
 * Without one the database decides: Cypher ranks null above every value, so a descending order
 * starts with the null rows, and Oracle does the same. A placement is part of the one statement,
 * which reading the valued rows and the null rows apart is not: under read committed, a row that
 * gains a value between two reads is in neither.
 *
 * It is for the order of the roots. An order of a relationship collection refuses one, and so does
 * a keyset `seek`, whose cursor does not say which side of the nulls it is on.
 */
enum class NullPlacement {
    FIRST,
    LAST
}

/**
 * Represents a sort specification for a collection (relationship).
 * Used to wrap list comprehensions with apoc.coll.sortMaps().
 *
 * @param relationshipPath The path to the relationship, e.g., "assignedTo" or "raisedBy_worksFor"
 * @param propertyName The property to sort by, e.g., "name"
 * @param ascending True for ascending, false for descending
 */
data class CollectionSortSpec(
    val relationshipPath: String,
    val propertyName: String,
    val ascending: Boolean
) {
    /**
     * Whether this sorts the collection of the relationship at [path]: its field name at the top, or
     * the field names that lead to it joined by `_`, as `raisedBy_worksFor`. Compared whole, so a
     * relationship whose name holds an underscore, and one more than two levels down, are told apart.
     */
    fun isFor(path: String): Boolean = relationshipPath == path

    /** Whether the path holds an underscore. A relationship's own name may hold one too: match with [isFor]. */
    @Deprecated("Splits the path on its first underscore, which a relationship's name may hold: match with isFor(path)")
    fun isNested(): Boolean = relationshipPath.contains("_")

    /** The path before its first underscore, e.g. "raisedBy" from "raisedBy_worksFor". */
    @Deprecated("Splits the path on its first underscore, which a relationship's name may hold: match with isFor(path)")
    fun parentRelationship(): String? = if (relationshipPath.contains("_")) relationshipPath.substringBefore("_") else null

    /** The path after its first underscore, e.g. "worksFor" from "raisedBy_worksFor". */
    @Deprecated("Splits the path on its first underscore, which a relationship's name may hold: match with isFor(path)")
    fun nestedRelationship(): String? = if (relationshipPath.contains("_")) relationshipPath.substringAfter("_") else null
}

/** Orders parted by [CypherGenerator.splitOrders]: the sorts of relationship collections, and the orders of the roots. */
internal data class SplitOrders(
    val collectionSorts: List<CollectionSortSpec>,
    val rootOrders: List<OrderTerm>,
)

/**
 * Result of processing order specifications.
 * Separates root-level ORDER BY from collection sorts that need apoc.coll.sortMaps().
 */
data class OrderClauseResult(
    val orderByClause: String?,
    val collectionSorts: List<CollectionSortSpec>,
    /** Root-entity orders, retained for keyset planning after collection sorts are separated. */
    val rootOrders: List<OrderTerm> = emptyList(),
    /** The values the order's expressions bind, by parameter name (`_order_0`, …). */
    val bindings: Map<String, Any?> = emptyMap(),
)
