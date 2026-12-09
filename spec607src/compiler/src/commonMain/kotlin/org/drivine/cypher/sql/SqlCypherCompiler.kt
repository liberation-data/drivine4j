package org.drivine.cypher.sql

import org.drivine.cypher.json.BigIntegerNode
import org.drivine.cypher.json.JsonNode
import org.drivine.cypher.json.JsonNodeFactory
import org.drivine.cypher.json.NullNode
import org.drivine.cypher.json.ObjectNode
import org.drivine.DrivineInternalApi
import org.drivine.cypher.CompilerException
import org.drivine.cypher.CypherReader
import org.drivine.cypher.Procedure
import org.drivine.cypher.time.CommonTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.number
import org.drivine.cypher.ast.Clause
import org.drivine.cypher.ast.Expression
import org.drivine.cypher.ast.Expression.Binary.Operator
import org.drivine.cypher.ast.NodePattern
import org.drivine.cypher.ast.Pattern
import org.drivine.cypher.ast.Projection
import org.drivine.cypher.ast.Query
import org.drivine.cypher.ast.RelationshipPattern
import org.drivine.cypher.ast.RemoveItem
import org.drivine.cypher.ast.SetItem
import org.drivine.cypher.json.CypherEncoder
import org.drivine.cypher.json.CypherJson
import org.drivine.cypher.store.ValueLayout
import org.drivine.cypher.store.StoreValues
import org.drivine.cypher.store.SqliteCypherValues
import org.drivine.cypher.store.Stamps
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.drivine.cypher.api.SearchStore
import org.drivine.cypher.api.VectorIndex
import org.drivine.cypher.api.VectorRequest
import org.drivine.cypher.api.VectorSearch
import org.drivine.schema.ddl.SchemaDdl
import org.drivine.schema.ddl.SchemaDdlResult

/**
 * Compiles a Cypher statement to SQL over a graph's tables, `<graph>_node` and `<graph>_edge`, so a
 * statement written for a graph engine runs on a SQL store and gives the same rows. What is the same on
 * each store is here; a store's own SQL, for JSON, lists, walks and paging, is its subclass's.
 *
 * - A `MATCH` is a join of node and relationship rows, its patterns' labels, types, directions and
 *   properties its conditions. Two relationships of one `MATCH` are two relationships, as in Cypher.
 * - A variable-length relationship, `*min..max`, is a recursive walk from the end of it that is pinned
 *   down, which takes no relationship twice. A variable on one is the list of its relationships.
 * - A path, `p = (…)`, is the ids of its nodes and relationships, read by `nodes`, `relationships` and
 *   `length`. It is not returned whole: each graph engine's driver gives a path as a value of its own.
 * - An `OPTIONAL MATCH` is a lateral join that keeps the row with nulls where nothing is found.
 * - A `WITH` is a query of its own, which the rest of the statement reads from.
 * - A projection that aggregates is grouped by what it holds outside its aggregates, as Cypher groups it.
 * - A value is JSON, so a comparison is JSON's and `'7'` is not `7`, and a missing property is null and
 *   meets no comparison. A map the statement builds keeps its keys in the order written, as a graph
 *   engine gives them.
 * - The statement returns one value a row, as drivine's statements are written to: the one item a
 *   `RETURN` has, or a list of its items when it has more, as drivine gives a row of several columns.
 *   A node is its properties, as drivine gives a node.
 *
 * A statement that writes (`CREATE`, `MERGE`, `SET`, `REMOVE`, `DELETE`) is a procedure, the store's
 * own, which runs as one statement and so is applied whole or not at all. Its rows are carried from
 * clause to clause as a JSON list, a node or a relationship in a row as its id, and each write is made
 * for one row after another, as Cypher makes it: a `MERGE` finds what an earlier row made. A read after
 * a write sees what it wrote. Its parameters are bound as one object, [Parameters.OBJECT].
 */
abstract class SqlCypherCompiler(
    graph: String,
    /** The host's writing of the values it gives as JSON, asked before the compiler's own: see [CypherEncoder]. */
    protected val encoder: CypherEncoder?,
) {
    // The constructor drivine4j's compiler had, kept so that what was compiled against it still links.
    constructor(graph: String) : this(graph, null)

    /**
     * Whether a constant list or map literal of [Parameters.BOUND_LITERAL_LEAVES] leaves or more is bound as a parameter of the statement
     * rather than written into its SQL ([Parameters.literal], liberation-data/drivine4j#955): true by default, on every store
     * and target. A host may turn it off (`GraphOptions.bindLiterals`, the request's `bindLiterals`); every literal is then
     * written into the SQL, as before.
     */
    var bindLiterals: Boolean = true

    /** The JSON text bound at [marker], read as a constant literal is: see [Parameters.literal]. */
    protected open fun literalParameterJson(marker: String, text: String?): String = parameterJson(marker, text)

    /** Whether a constant literal bound in a procedure's parameters keeps the order of its keys as it is read. */
    protected open val procedureLiteralsOrdered: Boolean = true

    /**
     * The statement's list and map literals that are bound as parameters ([Parameters.literal]): each that is constant
     * ([constantValue]), of [Parameters.BOUND_LITERAL_LEAVES] leaves or more, and the outermost, held by no list or map literal
     * anywhere in the statement. A constant literal within one that isn't constant is never bound on its own: bound so, `{b: 1}`
     * in `[{a: null}, {b: 1}]`, grouped by the item unwound, failed on Oracle with ORA-00979, and the small items of a long list
     * of them, each bound, made a statement twelve times as slow there. None where [bindLiterals] is false, nor for a fragment,
     * whose parameters a library names apart from another fragment's, where `_cyl_<n>` is the compiler's own name and two
     * fragments of one statement would bind the same one.
     */
    private var boundLiterals: Set<Expression> = emptySet()

    /** [boundLiterals] of [query]: compared by value, so a literal the compiler writes again, as it was written, is one too. */
    private fun boundLiteralsOf(query: Query): Set<Expression> {
        if (!bindLiterals) return emptySet()
        val outermost = mutableSetOf<Expression>()
        val within = mutableSetOf<Expression>()
        fun literal(expression: Expression) = expression is Expression.ListLiteral || expression is Expression.MapLiteral
        fun holds(expression: Expression) {
            for (child in children(expression)) {
                if (literal(child) && !within.add(child)) continue
                holds(child)
            }
        }
        Texts(mutableSetOf()) { expression ->
            if (literal(expression) && expression !in within) {
                if (leaves(constantValue(expression)) >= Parameters.BOUND_LITERAL_LEAVES) outermost += expression
                holds(expression)
            }
        }.query(query)
        return outermost - within
    }

    /**
     * The value of [expression], a literal whose every leaf is a text, a truth value, a whole number or a finite float, written
     * or negated, in lists and maps of such: null where it is anything else, a null among them, as a literal holding a null
     * that a statement compares has its items written out one by one, bound or not, so binding it makes no one SQL text. Nor
     * where a leaf is the least whole number or a negative zero, which the store's literal writes apart from their JSON text,
     * nor for a map that gives a key twice, which its JSON text would hold once.
     */
    private fun constantValue(expression: Expression): Any? = when (expression) {
        is Expression.Literal -> expression.value.takeIf(::constantLeaf)
        is Expression.Unary -> if (expression.operator != Expression.Unary.Operator.NEGATE) null else when (val v = (expression.operand as? Expression.Literal)?.value) {
            is Long -> if (v == Long.MIN_VALUE) null else -v
            is Double -> (-v).takeIf(::constantLeaf)
            else -> null
        }
        is Expression.ListLiteral -> expression.items.map { constantValue(it) ?: return null }
        is Expression.MapLiteral -> expression.entries.associate { (key, value) -> ValueLayout.unescape(key) to (constantValue(value) ?: return null) }
            .takeIf { it.size == expression.entries.size }
        else -> null
    }

    private fun constantLeaf(value: Any?) = when (value) {
        is String, is Boolean -> true
        is Long -> value != Long.MIN_VALUE
        is Double -> value.isFinite() && !(value == 0.0 && 1.0 / value < 0)
        else -> false
    }

    /** How many texts, truth values and numbers [value], a [constantValue], holds: 0 for null. */
    private fun leaves(value: Any?): Int = when (value) {
        null -> 0
        is List<*> -> value.sumOf(::leaves)
        is Map<*, *> -> value.values.sumOf(::leaves)
        else -> 1
    }


    /**
     * The graph's vector indexes, which `db.index.vector.queryNodes` searches by name: see `GraphOptions.vectorIndexes`.
     * Set before [compile]; none by default, so every search is refused as of an index that does not exist.
     */
    var vectorIndexes: List<VectorIndexSpec> = emptyList()

    /** The store the shared module writes a vector search's candidates for: see [VectorSearch.candidates]. */
    protected abstract val searchStore: SearchStore

    /**
     * The JSON [json], a vector search's query vector, as [VectorSearch.candidates] reads it on this store, failing the
     * statement as it runs where it is null, of another size than [index]'s or, measured by cosine, of no length, as Neo4j
     * fails it: a vector worked out by the statement, which is not checked before it runs.
     */
    protected open fun queryVector(json: String, index: VectorIndexSpec): String =
        throw CompilerException("A vector search (db.index.vector.queryNodes) is not compiled to SQL on this store yet.")

    /**
     * A query vector written in the statement, its [coordinates], as [VectorSearch.candidates] reads it on this store: the
     * text of a JSON array, which pgvector, Oracle's `TO_VECTOR` and SQLite's similarity function each read.
     */
    protected open fun writtenVector(coordinates: List<Double>): String =
        literal(coordinates.joinToString(", ", "[", "]") { org.drivine.cypher.text.JavaText.of(it) })

    /** The graph's name, which a vector search's candidates name its tables by: see [VectorSearch.candidates]. */
    private val graphName = graph

    protected val nodes = "${graph}_node"
    protected val edges = "${graph}_edge"

    /** What the compiler warns of in the statements it compiled, such as a RETURN of several items: a host logs them. */
    val warnings: List<String> get() = warned

    private val warned = mutableListOf<String>()

    private fun warn(message: String) {
        warned += message
    }

    /** Whether the statement is a procedure, which declares no function of its own a query of it may call. */
    protected var procedural = false

    /**
     * How deep the procedure is in loops that write a `FOREACH` or a `CALL { … }` for each row alone: [ROWS] then holds
     * that row, or the few a write of it left. A store whose planner can't tell how many rows [ROWS] holds is told there:
     * see Oracle's [elements].
     */
    protected var rowAlone = 0

    /**
     * Whether a fragment is being compiled, whose terms go into SQL a library writes, which declares no function: a store that
     * declares one only to compare more exactly than its plain SQL compares leaves it out there.
     */
    protected var fragmentary = false

    /** The functions a query of the statement calls, which it declares before it: see [declare]. */
    private val functions = mutableListOf<String>()

    /** Declares [function], a function's whole text, for the statement to call: a query's own, before it; once, however often it is declared. */
    protected fun declare(function: String) {
        if (function !in functions) functions += function
    }

    /**
     * The functions the query [sql] calls by name that it declares only where it calls them: written into SQL that may be left
     * out, they are declared once the query is whole. None here.
     */
    protected open fun calledFunctions(sql: String): List<String> = emptyList()

    /**
     * The call of the store's function that works out [operator], `+`, `-`, `*` or `/`, of the JSON [x] and [y] where either may
     * be a tag of a temporal value read from the store, to the tag it gives (drivine4j#418): on SQLite, the host function each
     * library registers. Null where the store has none, as an Oracle store made by an earlier version, or by a user who may
     * not make a function: such arithmetic then fails by name as the statement runs. On Postgres and Oracle its body is the
     * compiler's own temporal arithmetic, written for each pair of kinds ([TemporalArithmeticFunction]). On Postgres it is
     * called too for a `+` or `-` of sides whose kinds the statement knows ([routesTemporalArithmetic]), and for
     * `duration.between` and its units, [operator] then [TemporalArithmeticFunction.BETWEEN], `months`, `days` or `seconds`.
     */
    protected open fun storedArithmetic(operator: String, x: String, y: String): String? = null

    /**
     * The call of the store's function that writes the JSON list [x] as `toString()` writes a list (drivine-cypher-spec#346), to
     * a SQL text: on Postgres and Oracle the function the store keeps, whose body is the compiler's own text of a list read as
     * the statement runs ([listTextBody]), and on SQLite the host function each library registers. Null where the store has
     * none, as an Oracle store made by an earlier version, or by a user who may not make a function: the list's text is then
     * written out where it is read, as the function's body writes it.
     */
    protected open fun storedListText(x: String): String? = null

    /** Whether the JSON [json] is a list: its [typeOf], where a store has no shorter test of it. */
    protected open fun isArray(json: String): String = "${typeOf(json)} = 'array'"

    /**
     * The SQL text of the JSON list [list], not null, as `toString()` writes it, read item by item as the statement runs: the
     * body of the function the store keeps ([storedListText]), over its argument, so the function and the text written out
     * where the store keeps none can't drift.
     */
    internal fun listTextBody(list: String): String =
        Writer(Parameters(emptyMap(), ::parameterJson, ::parameterCount, text = ::parameterText, asPath = parameterPath)).writtenListText(list)

    /**
     * The duration text of the duration text [duration] times, with [operator] `*`, or divided by, with `/`, the SQL number
     * [number], where the store works it out otherwise than [Temporals.times] and [Temporals.divided]: see SQLite's. Null
     * where the store's SQL works it out exactly.
     */
    protected open fun scaled(operator: String, duration: String, number: String): String? = null

    /**
     * The duration text of the duration texts [a] and [b] added, or with [sign] -1 [b] taken from [a], where the store works it
     * out otherwise than [Temporals.sum]: see SQLite's. Null where the store's SQL works it out exactly.
     */
    protected open fun summed(a: String, b: String, sign: Int): String? = null

    /** [a] and [b] added, or with [sign] -1 [b] taken from [a]: by [summed] where the store gives one, else by [Temporals.sum]. */
    private fun durationSum(a: String, b: String, sign: Int) = summed(a, b, sign) ?: temporals.sum(a, b, sign)

    /** [compiled] with the functions it calls declared before it. */
    private fun withFunctions(compiled: CompiledCypher): CompiledCypher {
        val all = functions + calledFunctions(compiled.sql).filter { it !in functions }
        return if (all.isEmpty()) compiled else compiled.copy(sql = "WITH\n${all.joinToString("\n")}\n${compiled.sql}")
    }

    /** The query [query], a statement of its own that opens with `SELECT`, with what the store's planner is told of it: nothing here. */
    protected open fun planned(query: String): String = query

    /**
     * The value a statement returns, a row's `result`, as the host's driver reads it back: as it is, but where a store's says.
     * Only the statement's own, each of its `UNION`'s queries' among them, not a subquery's, which the statement reads on.
     */
    protected open fun returned(json: String): String = json

    /**
     * The query a `DELETE` reads the ids it deletes from, [query], a subquery of the match itself in the `DELETE`'s `IN`, as
     * [planned] gives it: a store whose planner fails on such a subquery is told more: see Oracle's.
     */
    protected open fun deletedIds(query: String): String = planned(query)

    /** Whether the store aggregates a `CASE` whose result holds a subquery: see `casesFirst`. */
    protected open val aggregatesCaseSubqueries = true

    /**
     * Whether `min` and `max` of a list the statement makes order it by [listSortKey]: not where the store's JSON orders
     * lists item by item already, as Oracle's does, where a grouped `KEEP` ordered by that key closes the session (ORA-03113).
     */
    protected open val extremesByListKey = true

    /** How many values [shared] has bound, to name each subquery it binds one in. */
    private var shares = 0

    /**
     * Sets back what the statements and fragments compiled before left, as each is compiled from its start, so a compiler kept
     * and given one after another compiles each as a fresh one does (drivine-cypher-spec#540): see Oracle's. Fragments a library
     * writes into one statement may name their [bound] subqueries alike, as each name is read only within the subquery it names.
     */
    protected open fun started() {
        shares = 0
    }

    /**
     * Whether [shared] binds a long value: not in an expression that aggregates, whose aggregate a subquery would take
     * from its group, nor in a term a projection beside a variable-length walk sorts by that is none of its items (see `project`).
     */
    private var sharing = true

    /** How many times [shared] has bound its values, which an aggregate's argument it would bind in is worked out first for: see `sharedFirst`. */
    private var sharedBindings = 0

    /**
     * Whether SQL is written only to be searched for a subquery of the statement's own, not run: [sharedBound] then writes
     * its values beside its body, read there by names of no subquery, so neither adds a `SELECT` (see `casesFirst`).
     */
    private var probing = false

    /**
     * The reads, as `w3.c1`, of the columns of a `WITH`'s items whose values are [costly]: a value that reads one is costly
     * too. Made anew for each statement.
     */
    private val costlyColumns = mutableSetOf<String>()

    /**
     * The SQL of each value the statement works out by temporal arithmetic inline, where [marksInlineTemporalArithmetic]: each
     * is [costly]. Made anew for each statement.
     */
    private val costlyValues = mutableSetOf<String>()

    /**
     * Whether a value the statement works out by temporal arithmetic inline, a `+` or `-` of moments and durations or a duration
     * between two, is [costly]: on Oracle, whose optimizer merged the subquery that made such a value into the one that read it,
     * wrote its SQL out again at each read, a `min()`'s kind tests and sort key, and took minutes to plan the copies over three
     * rows (drivine-cypher-spec#514).
     */
    protected open val marksInlineTemporalArithmetic: Boolean get() = false

    /** Whether the store keeps a [costly] value apart: see [routesTemporalArithmetic] and [marksInlineTemporalArithmetic]. */
    private val keepsCostlyApart get() = routesTemporalArithmetic || marksInlineTemporalArithmetic

    /**
     * How many times the statement compiled last compiled a part of it only to see what it binds or whether it is [costly]
     * (`Writer.binds`): each is a compile of that part, so a statement that compiles the same part to see more than once
     * takes as long again for each (drivine-cypher-spec#561). Read by the tests.
     */
    internal var compiledToSee = 0

    /** [value], made by temporal arithmetic inline, known as [costly] where [marksInlineTemporalArithmetic]. */
    private fun <V : Value?> markedCostly(value: V): V {
        if (marksInlineTemporalArithmetic && value is Value.Json) costlyValues += value.sql
        return value
    }

    /**
     * Whether the value [sql] calls the store's function of temporal arithmetic ([storedArithmetic]), is a value worked out by
     * temporal arithmetic inline where the store marks one ([marksInlineTemporalArithmetic]), or reads a column of a `WITH` that
     * holds either ([costlyColumns]): [shared] binds it however short it is, and a `WITH` the compiler makes to work out an
     * aggregate's argument or a sort term over it first is kept apart ([fenced]). So the store works it out once for each row,
     * not again in each place the value is read, as a sort key, a filter or a test of its kind reads it (drivine-cypher-spec#448,
     * #511, #514). Only where the store keeps such a value apart.
     */
    protected fun costly(sql: String): Boolean =
        keepsCostlyApart && (storedArithmeticCalled(sql) || sql in costlyValues || readsCostlyColumn(sql))

    /** Whether [sql] reads one of [costlyColumns]. */
    private fun readsCostlyColumn(sql: String) = costlyColumns.any { Regex(Regex.escape(it) + "(?![A-Za-z0-9_])").containsMatchIn(sql) }

    /** Whether [sql] calls the store's function of temporal arithmetic. Never here: see Postgres's. */
    protected open fun storedArithmeticCalled(sql: String): Boolean = false

    /**
     * The query [query] kept apart from the query that reads it, where the store would merge the two and write each of its values
     * out again wherever that query reads it: see [costly]. As it is here.
     */
    protected open fun fenced(query: String) = query

    /**
     * [read], a key's read of the JSON [json], where [json] may be a list: null there, as a key reads nothing of a list on
     * Postgres and SQLite, whose `->` reads only of an object, so here [read] is taken as it is. A store whose path reads into a
     * list's items, as Oracle's lax path does, reads only of an object (drivine-cypher-spec#488), giving [read] [json] as [shared]
     * binds it, so a long value is written out once.
     */
    protected open fun objectKeyed(json: String, read: (String) -> String) = read(json)

    /**
     * Whether the store's read of a list's elements does other than give none where the list is JSON's null: Oracle's lax
     * `JSON_TABLE` gives one item, null, and Postgres's `jsonb_array_elements` fails on a scalar. So `x IN s` tests `s` for it
     * first where it may be one (drivine-cypher-spec#460). SQLite's `json_each` gives none.
     */
    protected open val elementsOfJsonNull: Boolean get() = false

    /** Whether [called] keeps its query apart already, as [fenced] does, so a query it keeps is not kept apart twice: Oracle's. */
    protected open val calledKeepsApart: Boolean get() = false

    /**
     * Whether temporal arithmetic is compiled inline even where [routesTemporalArithmetic]: in the bodies of the store's
     * function itself ([TemporalArithmeticFunction]), which are that inline SQL.
     */
    internal var inlineTemporalArithmetic = false

    /**
     * Whether a `+` or `-` of temporal values whose kinds the statement knows is worked out by the store's function
     * ([storedArithmetic]) rather than inline: on Postgres, whose planner costs the inline SQL high enough to compile it with JIT,
     * which took minutes and gigabytes over a thousand rows (drivine-cypher-spec#448). The function's body is that same SQL, so
     * the answers are the same.
     */
    protected open val routesTemporalArithmetic: Boolean get() = false

    /**
     * The statement [cypher], with its parameters' values [parameters], as SQL. Neo4j schema DDL is no query: one a SQL
     * store cannot honour is refused as [SchemaDdl] refuses it, and the rest as a schema command, which a
     * PersistenceManager runs through the schema machinery (see [org.drivine.schema.ddl.SchemaCommands]).
     */
    fun compile(cypher: String, parameters: Map<String, Any?> = emptyMap()): CompiledCypher {
        when (val ddl = SchemaDdl.translate(cypher)) {
            is SchemaDdlResult.NotDdl -> {}
            is SchemaDdlResult.Refused -> throw CompilerException(ddl.message)
            else -> throw CompilerException(SCHEMA_COMMAND)
        }
        return compile(CypherReader.read(cypher), parameters)
    }

    /**
     * The statement [cypher] as [compile] gives it, and with [typed] its rows' nodes and relationships tagged with their labels
     * and type, in the columns [ColumnKind.tagged] names: see [ColumnKind]. Untyped, it is compiled byte for byte as [compile]
     * compiles it. For a host that gives a result's values as the graph engines' drivers do, as the drivine CLI prints them.
     */
    fun compile(cypher: String, parameters: Map<String, Any?>, typed: Boolean): CompiledCypher {
        this.typed = typed
        try {
            return compile(cypher, parameters)
        } finally {
            this.typed = false
        }
    }

    /** Whether the statement is compiled typed: see the [compile] that takes it. */
    protected var typed = false
        private set

    /** The columns of the statement's rows, as its last `RETURN`, or its `UNION`'s first query's, gives them: see [CompiledCypher.columns]. */
    private var returned: List<ResultColumn>? = null

    /** The places among [returned] that a query of the statement gives a node, a relationship or a list of them in: see `union`. */
    private val taggedReturned = mutableSetOf<Int>()

    /**
     * Whether the statement's parameters hold NaN or an infinity, at any depth: set as [compile] starts. A store whose JSON holds
     * no such float as a number writes one as a value of its own, and works with that value as the float it is only where the
     * statement is given one, so a statement given none compiles as it would without it (see Postgres's and SQLite's).
     */
    protected var nonFinite = false

    /**
     * Whether the statement is given NaN or an infinity, or may work one out ([worksOutNonFinite]), NaN out of an infinity it reads
     * among them ([worksOutNaN]), as `n.b - n.b` does of one stored: set as [compile] starts, on
     * every store, where [nonFinite] is only where the store compiles anything more for it. Oracle, whose floats hold NaN, keeps
     * NaN apart in `count(DISTINCT …)` only then ([bareNaN]), not for every value it reads, which made such a count 2.6 times
     * as slow.
     */
    protected var nanWorkedOut = false

    /**
     * Refuses a statement that writes and is given NaN or an infinity ([nonFinite]), in its [parameters], where the store's JSON
     * holds no such float and would store another value in its place: by default it holds them, as Oracle's does.
     */
    protected open fun refuseNonFiniteWrite(parameters: Map<String, Any?>) {}

    /**
     * Whether the JSON [json], a value a write works out, is NaN: null where the store writes no NaN, as Postgres and SQLite
     * refuse a write of one (see [refuseNonFiniteWrite]).
     */
    protected open fun writtenNaN(json: String): String? = null

    /**
     * Whether the JSON [json] is NaN itself, not a list or a map holding it: null where it can't be, as the statement is given or
     * works out none and the store holds none. `count(DISTINCT …)`, `collect(DISTINCT …)`, `WITH DISTINCT` or `RETURN DISTINCT`,
     * a projection's grouping keys and a statement's `UNION` without `ALL` keep each such value apart, as Neo4j does, NaN being
     * equal to nothing, while a list or a map holding NaN is compared as any other, as Neo4j compares one stored or worked out for
     * each row (drivine4j#558, drivine4j#685, drivine4j#688). A `UNION` in `CALL { … }` or a subquery still keeps them once.
     */
    protected open fun bareNaN(json: String): String? = null

    /**
     * Whether a statement given no NaN or infinity, one that writes where [writes], is compiled as one given one ([nonFinite])
     * where it may work one out ([worksOutNonFinite]): a float divided by zero, or `toFloat` of a text that names one; or, where
     * [infinitiesStored], NaN out of an infinity it reads ([worksOutNaN]). By default not: a store whose floats hold them works
     * them out as any other.
     */
    protected open fun nonFiniteWorkedOut(writes: Boolean) = false

    /**
     * Whether a float written divided or taken % by an integer written is worked out as by a float, as Neo4j's planner does
     * (`divisor`): where the statement is compiled as one given NaN or an infinity ([nonFinite]). A store whose floats hold
     * them, which compiles none so, does it wherever the statement may work one out ([nanWorkedOut]).
     */
    protected open fun foldsWrittenDivisor() = nonFinite

    /**
     * Whether the store holds an infinity a statement may read, and so work NaN out of with no NaN or infinity given
     * ([worksOutNaN]). By default not: Postgres's JSON holds none, and Oracle's floats hold NaN too.
     */
    protected open val infinitiesStored = false

    /** The statement [query], read already, with its parameters' values [parameters], as SQL: a query, or a procedure where it writes. */
    fun compile(query: Query, parameters: Map<String, Any?>): CompiledCypher {
        functions.clear()
        started()
        returned = null
        taggedReturned.clear()
        costlyColumns.clear()
        costlyValues.clear()
        compiledToSee = 0
        // The warnings are the statement's own: a compiler reused after one that warned carried its warning on, where a fresh
        // compiler gives only this statement's (drivine-cypher-spec#540). A fragment adds none, and surfaces none.
        warned.clear()
        return finished(compiled(query, parameters)).copy(columns = returned.orEmpty())
    }

    /**
     * The condition [cypher], one Cypher expression, as a `WHERE` of the library's own SQL keeps a row by it: see [SqlFragment].
     * Its [variables] are rows of that SQL, and [parameters] the values of the parameters it names.
     */
    @DrivineInternalApi
    fun condition(cypher: String, variables: Map<String, FragmentVariable>, parameters: Map<String, Any?> = emptyMap()): SqlFragment =
        fragment(cypher, variables, parameters) { writer, expression, scope -> writer.fragmentCondition = true; listOf(writer.condition(expression, scope)) }

    /** The value [cypher], one Cypher expression, as the store's JSON: see [condition] and [SqlFragment]. */
    @DrivineInternalApi
    fun value(cypher: String, variables: Map<String, FragmentVariable>, parameters: Map<String, Any?> = emptyMap()): SqlFragment =
        fragment(cypher, variables, parameters) { writer, expression, scope -> listOf(writer.valueJson(expression, scope)) }

    /**
     * The terms an `ORDER BY` of the library's own SQL sorts by [cypher], one Cypher expression, as `ORDER BY` [cypher] sorts a
     * compiled statement's rows: by kind, then value, a temporal value by its sort key, nulls last ascending; see [condition].
     */
    @DrivineInternalApi
    fun order(cypher: String, descending: Boolean, variables: Map<String, FragmentVariable>, parameters: Map<String, Any?> = emptyMap()): SqlFragment =
        fragment(cypher, variables, parameters) { writer, expression, scope -> writer.sortTerms(expression, scope).map { orderTerm(it, descending) } }

    /**
     * A fragment: [cypher] read as one expression, compiled by [write] over [variables] bound as a statement binds the nodes and
     * relationships it matches. A fragment is written into SQL the library writes, which declares no function: one that calls a
     * function the store declares for a statement is refused, and so is one that aggregates, as that SQL groups no rows for it,
     * and one that calls randomUUID() within it, which a statement calls first for each row, as a column that SQL lacks.
     */
    private fun fragment(
        cypher: String,
        variables: Map<String, FragmentVariable>,
        parameters: Map<String, Any?>,
        write: (Writer, Expression, Map<String, Value>) -> List<String>,
    ): SqlFragment {
        // Read as a statement's RETURN, whose parse error would name a statement, and a column of that RETURN's text: on a line
        // of its own, so a line comment the expression ends with leaves the column's name.
        val query = try {
            CypherReader.read("RETURN $cypher\nAS fragment")
        } catch (e: CompilerException) {
            null
        }
        // A RETURN of its own, DISTINCT or ordered, would be read past: only the one item is compiled.
        val projection = (query?.clauses?.singleOrNull() as? Clause.Return)?.projection
            ?.takeIf { !it.distinct && !it.star && it.orderBy.isEmpty() && it.skip == null && it.limit == null }
        val item = projection?.items?.singleOrNull()
        if (query == null || query.unions.isNotEmpty() || item == null || item.name != "fragment") {
            throw CompilerException("A fragment is one Cypher expression: $cypher")
        }
        // A row named as the compiler names its own, `n1` or `x`, would be taken for one of them inside a subquery the fragment
        // writes: no name the compiler gives ends with `_`.
        variables.forEach { (name, variable) ->
            if (!LIBRARY_ROW.matches(variable.row)) {
                throw CompilerException("A fragment's variable $name is a row whose name ends with _, as no row the compiler names does: ${variable.row}")
            }
        }
        // Only the forms the libraries write their filters, orders and seeks in, each held to Neo4j's answer by fragments.yaml:
        // an aggregate, a randomUUID() a statement makes first for each row, and every other form are refused by name.
        FragmentForms.check(item.expression, cypher, variables.keys)
        // As a statement that reads sets them, so the fragment is written as that statement's WHERE or ORDER BY would be.
        val given = parameters.values.any { holdsNonFinite(it, encoder) }
        nonFinite = given || (nonFiniteWorkedOut(false) && (worksOutNonFinite(query, parameters) || (infinitiesStored && worksOutNaN(query, parameters))))
        nanWorkedOut = given || worksOutNonFinite(query, parameters) || worksOutNaN(query, parameters)
        idsAtMost(mostIds(query))
        carriedKeys.clear()
        // A library names each fragment's parameters apart, and a bound literal's name is the compiler's own.
        boundLiterals = emptySet()
        procedural = false
        started()
        // The functions the statements compiled before declared are set aside, and put back after: one the fragment calls is
        // seen though such a statement declared it already, and none it declares is left for the next statement.
        val declared = functions.toList()
        functions.clear()
        val hinting = startHints()
        fragmentary = true
        try {
            val writer = Writer(Parameters(parameters, ::parameterJson, ::parameterCount, text = ::parameterText, asPath = parameterPath))
            writer.labelsOf = variables.values.mapNotNull { variable -> (variable as? FragmentVariable.Node)?.let { "${it.row}.props" to it.labels } }.toMap()
            val scope = variables.mapValues { (_, variable) ->
                val row = variable.row
                when (variable) {
                    is FragmentVariable.Node -> Value.Node("$row.nid", "$row.labels", "$row.props", "$row.stamp")
                    is FragmentVariable.Relationship -> Value.Relationship("$row.eid", "$row.src", "$row.dst", "$row.type", "$row.props")
                }
            }
            val terms = write(writer, item.expression, scope).map(::finishedTerm)
            if (functions.isNotEmpty() || terms.any { calledFunctions(it).isNotEmpty() }) {
                throw CompilerException("A fragment calls a function the store declares for a statement, which SQL a library writes doesn't declare: $cypher")
            }
            val implied = variables.mapNotNull { (name, variable) ->
                val node = variable as? FragmentVariable.Node ?: return@mapNotNull null
                writer.implied["${node.row}.props"]?.let { labels -> node.labels.filter(labels::contains) }?.takeIf { it.isNotEmpty() }?.let { name to it }
            }.toMap()
            return SqlFragment(terms, writer.parameters.valuesOf(terms.joinToString("\n")), nonFinite, fragmentHints(terms), implied)
        } finally {
            fragmentary = false
            functions.clear()
            functions += declared
            endHints(hinting)
        }
    }

    /**
     * What the statements compiled before left of what decides a fragment's hints ([fragmentHints]), set aside so a fragment's
     * are its own: none here. [endHints] puts it back, so a statement compiled after is planned as it would have been.
     */
    protected open fun startHints(): Any? = null

    /** Puts back what [startHints] set aside. */
    protected open fun endHints(saved: Any?) {}

    /**
     * The optimizer hints the library's query that holds the fragment's [terms], over the library's [rows] of the graph's
     * tables, carries in its outermost `SELECT`, as a statement that reads them would be planned ([planned]): none here.
     */
    protected open fun fragmentHints(terms: List<String>): List<String> = emptyList()

    /** A fragment's term [sql] after the last pass the store makes over a statement's text, as [finished] makes it: none here. */
    protected open fun finishedTerm(sql: String): String = sql

    /** The statement [compiled] as the store runs it, after the last pass the store makes over it: none here. */
    protected open fun finished(compiled: CompiledCypher): CompiledCypher = compiled

    /**
     * What the parameter [name] of [parameters] is given as, in words, where that is no map and not null: `SET n = $p` and
     * `CREATE (n $p)` of it are refused (drivine-cypher-spec#485). A temporal value given, a tagged map, is no map.
     */
    private fun noMapGiven(parameters: Map<String, Any?>, name: String): String? {
        if (!parameters.containsKey(name)) return null
        val given = CypherJson.valueToTree(parameters[name], encoder)
        return when {
            given.isNull || given.isMissingNode || given.isObject && !ValueLayout.isTag(given) -> null
            given.isObject -> "a temporal value"
            given.isArray -> "a list"
            given.isTextual -> "a text"
            given.isBoolean -> "a truth value"
            given.isNumber -> "a number"
            else -> "a value of another kind"
        }
    }

    private fun compiled(query: Query, parameters: Map<String, Any?>): CompiledCypher {
        // A variable used as two kinds, or made where it is bound already, is refused for that, before what is not compiled yet.
        val inaccessible = VariableKinds({ contains(it, ::isAggregate) }, { parameters[it] is String }, { noMapGiven(parameters, it) }).check(query) ?: return checked(query, parameters)
        // One a CALL's brackets name that the projection that groups it can't read is refused after a variable not defined
        // anywhere, as Neo4j refuses them (its 42N62 before its 42N44), and before anything else (drivine4j#681).
        try {
            checked(query, parameters)
        } catch (e: CompilerException) {
            if (e.message?.contains(" is not defined: ") == true) throw e
        }
        throw inaccessible
    }

    /** [query] compiled, once [VariableKinds] has checked it. */
    private fun checked(query: Query, parameters: Map<String, Any?>): CompiledCypher {
        // An aggregate in a WHERE, or in the ORDER BY of a projection that neither aggregates nor is DISTINCT, too.
        Aggregates(::isAggregate, ::children).check(query)
        val given = parameters.values.any { holdsNonFinite(it, encoder) }
        val writes = query.unions.isEmpty() && query.clauses.any(::writes)
        nonFinite = given || (nonFiniteWorkedOut(writes) && (worksOutNonFinite(query, parameters) || (infinitiesStored && worksOutNaN(query, parameters))))
        nanWorkedOut = given || worksOutNonFinite(query, parameters) || worksOutNaN(query, parameters)
        idsAtMost(mostIds(query))
        carriedKeys.clear()
        // Each statement starts out of a procedure: a compiler reused after a statement that writes compiled the next that
        // reads as if in that write's block (drivine-cypher-spec#540).
        procedural = false
        boundLiterals = boundLiteralsOf(query)
        if (query.unions.isNotEmpty()) return withFunctions(union(query, parameters))
        if (!writes) {
            val writer = Writer(Parameters(parameters, ::parameterJson, ::parameterCount, text = ::parameterText, asPath = parameterPath, asLiteral = ::literalParameterJson))
            return withFunctions(writer.query(query).let { sql -> CompiledCypher(planned(sql), writer.parameters.valuesOf(sql), nonFinite) })
        }
        if (given) refuseNonFiniteWrite(parameters)
        procedural = true
        // A procedure takes its parameters as one object, and reads each from it.
        val writer = Writer(
            Parameters(
                parameters, { name, _ -> nullIfJsonNull(propertyOf(PARAMS, name)) }, { number(propertyOf(PARAMS, it)) }, inObject = true, text = ::parametersText,
                asPath = parameterPath?.let { read -> { name, _, keys, value -> read(PARAMS, null, listOf(name) + keys, value) } },
            )
        )
        // The parameters' text is written before the procedure's body is: on Oracle, writing it is what says whether the
        // body reads it as extended JSON.
        val values = writer.parameters.values
        val body = writer.procedure(query)
        // The constant literals the body bound are entries of the object too, written after it.
        return CompiledCypher(procedure(body), if (writer.parameters.bindsLiterals) writer.parameters.values else values, nonFinite)
    }

    /**
     * [body] over [values], each read by name where one is long: bound once in a subquery, so a body that reads
     * a value more than once (to test its kind, then to read it) does not write it out again, and operations
     * nested in one another do not grow the statement exponentially. Short values are written where they are
     * read. Oracle groups by no subquery, so a projection that would group by a value so bound works it out first.
     */
    protected fun shared(vararg values: String, body: (List<String>) -> String): String {
        if (!binds(*values)) return body(values.toList())
        return sharedBound(*values, body = body)
    }

    /** [body] over [values] [bound] as [shared] binds them, and counted so: see [sharedBindings]. */
    protected fun sharedBound(vararg values: String, body: (List<String>) -> String): String {
        if (probing) return (values.toList() + body(values.indices.map { "probed.v${it + 1}" })).joinToString(" ")
        sharedBindings++
        return bound(*values, body = body)
    }

    /** Whether [shared] binds [values]: where one is long or [costly], and values are bound here at all. */
    protected fun binds(vararg values: String) = sharing && values.any { it.length > SHARED_ABOVE || costly(it) }

    /** Whether values are bound here at all, as [binds] asks first: not where a subquery would take an aggregate from its group. */
    protected val bindsHere get() = sharing

    /** [body] over the sides [a] and [b] of a `+`, as [shared] binds them: see Oracle's. */
    protected open fun sharedSum(a: String, b: String, body: (List<String>) -> String): String = shared(a, b, body = body)

    /** [body] over the sides [a] and [b] of a comparison, an `IN` among them, as [shared] binds them: see Oracle's. */
    protected open fun sharedCompared(a: String, b: String, body: (List<String>) -> String): String = shared(a, b, body = body)

    /** [shared], of a list of values, as [Temporals] and a store's [TemporalSql] take it. */
    protected val sharedList: (List<String>, (List<String>) -> String) -> String = { values, body -> shared(*values.toTypedArray(), body = body) }

    /** [body] over [values], each bound in a subquery and read by name whatever its length: see [shared]. */
    protected fun bound(vararg values: String, body: (List<String>) -> String): String {
        val alias = "sh${++shares}"
        val columns = values.withIndex().joinToString(", ") { (i, value) -> "$value AS v${i + 1}" }
        val names = values.indices.map { "$alias.v${it + 1}" }
        // A temporal text the compiler wrote is one by name too, so it isn't tested again where it is read (drivine4j#421).
        temporals.carry(values.toList(), names)
        return "(SELECT ${body(names)} FROM (${boundSelect(columns)}) $alias)"
    }

    /**
     * The subquery [bound] binds its values in, of the columns [columns]: kept apart from the query that reads it,
     * where a store would merge the two, so the planner does not write each value out again where it is read.
     */
    protected open fun boundSelect(columns: String) = "SELECT $columns"

    /**
     * The join of the query [query], which reads the row it is joined to, as the rows named [name]; with [optional], one
     * that keeps the row where it gives none, its columns null. [columns] names its columns, each and whether it holds
     * JSON, which [lateralColumn] reads.
     */
    protected open fun lateral(query: String, name: String, optional: Boolean, columns: List<Pair<String, Boolean>>): String =
        if (optional) "LEFT JOIN LATERAL (\n${indent(query)}\n) $name ON TRUE" else "CROSS JOIN LATERAL (\n${indent(query)}\n) $name"

    /** The column [column] of the rows named [name] that a [lateral] join gives, which holds JSON where [json]. */
    protected open fun lateralColumn(name: String, column: String, json: Boolean) = "$name.$column"

    /**
     * The join of the node or relationship table [table], as [row], to the one row whose key column [key] is [id]: how a row
     * of a write's or a list's rows reads its node or relationship back by its id. A plain `LEFT JOIN`; Postgres probes the
     * key for each row instead, as a plain join is planned by the table's statistics (#644).
     */
    protected open fun keyJoin(table: String, row: String, key: String, id: String): String = "LEFT JOIN $table $row ON $row.$key = $id"

    /**
     * The read of the relationship rows [rows], as [row], whose end column [end] is [id], for each row: how a `MERGE`'s
     * pattern reads its relationships, from a table the loop that writes adds to. Null here: the rows are joined plainly.
     * Postgres probes the end's index for each row instead, as a plain join is planned by the table's statistics
     * (drivine4j#663).
     */
    protected open fun endProbe(rows: String, row: String, end: String, id: String): String? = null

    /**
     * The query of a `CALL { … }`, [query], as the row that reads what it returns joins it: kept apart from that
     * row's query, where a store would merge the two and read a value bound in the row wrongly.
     */
    protected open fun called(query: String) = query

    /**
     * The query [query] that makes a value anew for each row, `randomUUID()`, kept apart from the query that reads it, where a
     * store would merge the two and make the value again for each read: a `WITH`'s, and a projection's sorted by it.
     */
    protected open fun once(query: String) = called(query)

    /**
     * The query of an `EXISTS { … }`, [query], as the `EXISTS` reads it: its rows, in the order its body or its `UNWIND`s
     * give them, which the `EXISTS` asks for none of.
     */
    protected open fun existsQuery(query: String) = query

    /**
     * The truth of an `EXISTS { … }`, of a pattern as a predicate or of a subquery's query, [query], as [predicateQuery] gives
     * it: `EXISTS (…)`, on lines of its own where [laidOut]. A store whose planner gets some such `EXISTS` wrong writes it
     * otherwise: see Oracle's. Its Cypher reads a table for certain where [readsTable] ([readsTable] of a query or patterns).
     */
    protected open fun existsOf(query: String, laidOut: Boolean, readsTable: Boolean) =
        if (laidOut) "EXISTS (\n${indent(query)}\n)" else "EXISTS ($query)"

    /**
     * Whether the Cypher of an `EXISTS { … }` reads a table for certain, whatever SQL it is written as: only where it is one
     * query, no `UNION`, of one or more `MATCH`es, none optional, each with or without a `WHERE`, at least one of which matches
     * a node not [bound] there, by the query, an earlier `MATCH` of it or an earlier pattern of its own, or a relationship of
     * at least one step, in a pattern with no shortest path, no quantified path and no relationship that may take no step
     * ([readsTable] of patterns), and then nothing or a `RETURN` that has no aggregate in its items or its order (an
     * expression's subquery, `COUNT { … }`, is not one), no `DISTINCT`, no `*`, no `SKIP` and no `LIMIT`. Any other query, one
     * with an `OPTIONAL MATCH`, a `CALL`, a `WITH`, an `UNWIND` or a write among them, is taken to read none, which costs a
     * store that counts such an `EXISTS` only speed.
     */
    protected fun readsTable(query: Query, bound: Set<String>): Boolean {
        val returns = query.clauses.lastOrNull() as? Clause.Return
        val matches = query.clauses.dropLast(if (returns == null) 0 else 1)
        if (query.unions.isNotEmpty() || matches.isEmpty() || matches.any { it !is Clause.Match || it.optional }) return false
        if (returns != null) with(returns.projection) {
            if (distinct || star || skip != null || limit != null) return false
            if ((items.map { it.expression } + orderBy.map { it.expression }).any { contains(it, ::isAggregate) }) return false
        }
        val names = bound.toMutableSet()
        return matches.filterIsInstance<Clause.Match>().any { match -> readsTable(match.patterns, names).also { names += match.patterns.flatMap(::named) } }
    }

    /**
     * Whether [patterns] read a table for certain: one of them, with no shortest path, no quantified path and no relationship
     * that may take no step, matches a node not [bound] or named by an earlier pattern of them, or a relationship of at least
     * one step: see [readsTable].
     */
    protected fun readsTable(patterns: List<Pattern>, bound: Set<String>): Boolean {
        val names = bound.toMutableSet()
        return patterns.any { p ->
            (
                p.shortest == null && p.relationships.none { it.group != null || (it.range?.min ?: 1) < 1 } &&
                    (p.relationships.isNotEmpty() || p.nodes.any { it.variable == null || it.variable !in names })
                ).also { names += named(p) }
        }
    }

    /** The names [pattern] binds: its path's, its nodes' and its relationships'. */
    private fun named(pattern: Pattern) = listOfNotNull(pattern.variable) + pattern.nodes.mapNotNull { it.variable } + pattern.relationships.mapNotNull { it.variable }

    /**
     * The query [query] of a subquery that a condition reads, as the store's planner is given it: the query of an `EXISTS (…)`
     * or a `NOT EXISTS (…)`, of an `x IN (…)`, and the count a `COUNT { … }` or a quantifier compares. Each such subquery the
     * compiler writes is given here. A store whose planner merges two of them wrongly keeps it from doing so: see Oracle's.
     */
    protected open fun predicateQuery(query: String) = query

    /**
     * Whether `x IN list` in a `WHERE`, of a list a `WITH` of one row binds ([Writer.oneRowColumns]), reads the list again
     * from that `WITH`'s own query, apart from the row, so the store's planner may join it as a semi-join once (see
     * `reread` in `membership`). Read beside the row, the store unnested the list again for each row: over 10,000 nodes,
     * `MATCH (n:T) WITH collect(n.k) AS ks MATCH (m:T) WHERE m.k IN ks` took 14.8 s on Postgres, and 0.02 s read apart
     * (drivine-cypher-spec#528). A store whose planner can't so join the comparison it writes gives a form of its own
     * ([rereadMembership]).
     */
    protected open val rereadsOneRowLists: Boolean get() = false

    /**
     * `x IN list` of such a list read again ([rereadsOneRowLists]), as the store writes it, where it writes it otherwise than
     * as an `EXISTS` of each item compared with the value: [items] is the `FROM` of the list's items read again, each as
     * [item]; [value] is the value; [beside] gives the `EXISTS` that compares it with each item of the row's own list. Null for
     * that `EXISTS`, with each item read again.
     */
    protected open fun rereadMembership(items: String, item: String, value: String, beside: () -> String): String? = null

    /**
     * A `UNION`: each query's rows, in the order of the queries and each query's own order, as a graph engine
     * gives them; without `ALL`, each row once, where it is first given, but one whose item is NaN each time ([bareNaN]).
     */
    private fun union(query: Query, parameters: Map<String, Any?>): CompiledCypher {
        val parts = listOf(query.clauses) + query.unions.map { it.clauses }
        if (parts.any { part -> part.any(::writes) }) unsupported("A write in a UNION")
        if (query.unions.map { it.all }.distinct().size > 1) throw CompilerException("UNION and UNION ALL are not mixed in one statement, as in Cypher.")
        val names = parts.map { part -> (part.last() as Clause.Return).projection.items.map { it.name } }
        if (names.distinct().size > 1) {
            throw CompilerException("Each query of a UNION returns the same names, as in Cypher: ${names.joinToString(" and ") { it.joinToString(prefix = "(", postfix = ")") }}.")
        }
        fun written(untagged: Set<Int>): Pair<Writer, List<Writer.Projected>> {
            val writer = Writer(Parameters(parameters, ::parameterJson, ::parameterCount, text = ::parameterText, asPath = parameterPath, asLiteral = ::literalParameterJson))
            writer.untagged = untagged
            // Every query's names, before any is compiled: a name made in one is no variable of a later one's.
            writer.give(query)
            // Its rows are compared, as a UNION without ALL compares them: see [Writer.distinctParts].
            writer.distinctParts = !query.unions.first().all
            writer.identifiedParts = writer.distinctParts
            return writer to parts.map { clauses -> writer.projected(Query(clauses)) }
        }
        // Each query's result is of one type, as one may build a list or a map, Postgres's `json`, and another give a `jsonb`
        // (drivine4j#679, as drivine4j#516 for a UNION in CALL { … }). Without ALL, it is as JSON compares it.
        val result = if (query.unions.first().all) orderedJson("q.result") else comparable(Value.Json("q.result", ordered = true))
        val warnedBefore = warned.size
        val declaredBefore = functions.size
        val first = written(emptySet())
        // Compiled typed, a column a query gives a node in and another a value of another kind is a value's, which a host reads
        // no tag in: so the queries are written again with that column untagged in each, as compiling untyped gives it.
        val untagged = if (!typed) emptySet() else returned.orEmpty().withIndex().filter { (i, column) -> i in taggedReturned && !column.kind.tagged }.map { it.index }.toSet()
        val (writer, projected) = if (untagged.isEmpty()) first else {
            warned.subList(warnedBefore, warned.size).clear()
            functions.subList(declaredBefore, functions.size).clear()
            returned = null
            taggedReturned.clear()
            written(untagged)
        }
        // Where a query's rows hold a node or a relationship, each query gives its row's identity beside it, and a query whose rows
        // hold none its value, which is its identity (drivine4j#213): see [Writer.rowIdentity]. Where none does, there is none, nor
        // where one may hold a node without its identity, as `head(collect(n))` does: then each compares by its value.
        val identities = projected.any { it.identity } && writer.comparedByProperties(parts.map { (it.last() as Clause.Return).projection }, projected).isEmpty()
        // Where the rows are numbered by their keys ([unionNumbered]), each query works its rows' keys out as columns of its own,
        // `k1`, …, which the numbering reads: Oracle allows no subquery in a `PARTITION BY` (ORA-22818), which such a key may come
        // to hold (drivine-cypher-spec#587). The same keys, of the same result, worked out of its column ([Writer.keyedRows]); not
        // where a query may join no source beside its rows ([Projected.viewable]), whose keys are written out as before.
        val numbers = names.first().indices.map { i -> projected.any { it.numbers.getOrElse(i) { false } } }
        val containers = names.first().indices.map { i -> projected.any { it.containers.getOrElse(i) { false } } }
        val numbered = !query.unions.first().all && unionNumbered(containers)
        val keyColumns = numbered && projected.all { it.viewable }
        val rows = projected.mapIndexed { i, part ->
            val identity = if (!identities) "" else ", ${if (part.identity) "q.identity" else result} AS identity"
            val columns = "${i + 1} AS part, $rowNumber AS n, $result AS result$identity"
            if (!keyColumns) "SELECT $columns FROM (\n${indent(part.sql)}\n) q"
            else writer.keyedRows(columns, part.sql, "q") { x, view ->
                unionKeys("$x.result", names.first().size, numbers, containers, view).mapIndexed { k, key -> key to "k${k + 1}" }
            }
        }.joinToString("\nUNION ALL\n")
        val sql = if (query.unions.first().all) {
            "SELECT u.result FROM (\n${indent(rows)}\n) u\nORDER BY u.part, u.n"
        } else {
            // A row is given once, where it is first given: its rows are compared as JSON compares them, and where they hold a node
            // or a relationship, by its identity too. One whose item is NaN, equal to nothing, is given each time, as Neo4j gives it
            // (drivine4j#688): by its own place beside the result.
            val nan = (if (names.first().size == 1) listOf("u.result") else names.first().indices.map { itemAt("u.result", it) }).mapNotNull(::bareNaN)
            val apart = if (nan.isEmpty()) "" else ", CASE WHEN ${nan.joinToString(" OR ") { "($it)" }} THEN u.part * 1000000000.0 + u.n END"
            // Where an item may be a number, as the store tells such numbers apart ([unionKeys]): each group gives its first row.
            // Where an item may be a list or a map that holds one, as the store keys its numbers ([unionKeys], [unionNumbered]),
            // read of the columns each query worked them out in.
            val rowKeys = unionKeys("u.result", names.first().size, numbers, containers).let { keys -> if (keyColumns) keys.indices.map { "u.k${it + 1}" } else keys }
            val keys = (rowKeys + listOfNotNull("u.identity".takeIf { identities })).joinToString(", ") + apart
            if (numbered) {
                // Each group's first row, as it is: numbered by its place, no JSON aggregated.
                val place = "u.part * 1000000000.0 + u.n"
                val numbered = "SELECT u.result, $place AS k, ROW_NUMBER() OVER (PARTITION BY $keys ORDER BY $place) AS rn FROM (\n${indent(rows)}\n) u"
                "SELECT d.result FROM (\n${indent(numbered)}\n) d\nWHERE d.rn = 1\nORDER BY d.k"
            } else {
                val result = unionResult("u.result", "u.part, u.n", numbers)
                "SELECT d.result FROM (\n${indent("SELECT $result${if (result == "u.result") "" else " AS result"}, MIN(u.part * 1000000000.0 + u.n) AS k FROM (\n${indent(rows)}\n) u\nGROUP BY $keys")}\n) d\nORDER BY d.k"
            }
        }
        return CompiledCypher(planned(sql), writer.parameters.valuesOf(sql), nonFinite)
    }

    // ----- A store's SQL -----

    /** A value [value] the statement writes, as JSON. */
    protected abstract fun literalJson(value: Any?): String

    /** The parameter bound as [marker], the JSON text [text], as JSON. */
    protected abstract fun parameterJson(marker: String, text: String?): String

    /**
     * Where a store reads a value in a parameter that is a map, `${'$'}p.text`, straight from the text bound as [marker], the
     * JSON text [text] (in a procedure, from [PARAMS], with the parameter's name first among [keys]): the value at [keys],
     * [value] as the caller gave it, as JSON. Null where the store reads the parameter as JSON, then each key of it.
     */
    protected open val parameterPath: ((marker: String, text: String?, keys: List<String>, value: Any?) -> String)? = null

    /**
     * The JSON text a parameter's [value] is bound as, in a statement that only reads: one that writes binds them all at
     * once, see [parametersText].
     */
    protected open fun parameterText(value: Any?): String = CypherJson.writeValueAsString(value, encoder = encoder)

    /**
     * The JSON text a statement that writes binds all its [parameters] as, one map: as [parameterText] writes a value,
     * unless the store writes the map otherwise (Oracle, see its own).
     */
    protected open fun parametersText(parameters: Any?): String = parameterText(parameters)

    /** The parameter bound as [marker], a whole number, as one. */
    protected abstract fun parameterCount(marker: String): String

    /** A JSON value as what compares, groups and orders as JSON. */
    protected abstract fun comparable(value: Value.Json): String

    /**
     * The JSON value [json], one not [Value.Json.ordered], of the type a value that is: Postgres's `json` of its `jsonb`, so that
     * the two may be the columns of one `UNION`, in `CALL { … }` (drivine4j#516), a statement's or a subquery's (drivine4j#679).
     * Of a value that is `json` already, the same value. Oracle's JSON and SQLite's text are of one type.
     */
    protected open fun orderedJson(json: String) = json

    /** A SQL value [sql], a number, a text or a truth value, as JSON. */
    protected abstract fun scalar(sql: String): String

    /** The kind of the JSON [json]: `number`, `string`, `boolean`, `array`, `object` or `null`, as text. */
    protected abstract fun typeOf(json: String): String

    /** Whether the JSON [json] is null, or JSON's null: no value, as on a graph engine. */
    protected abstract fun isJsonNull(json: String): String

    /** The JSON [json], or null where it is JSON's null. */
    protected abstract fun nullIfJsonNull(json: String): String

    /** The JSON [json] as a number, where it is one. */
    protected abstract fun number(json: String): String

    /** Whether the JSON [json] is a whole number. */
    protected abstract fun integral(json: String): String

    /** The JSON [json] as text, where it is a string. */
    protected abstract fun text(json: String): String

    /**
     * The JSON string [json] as text, as [text] reads it, where `toString()` of a list or a map writes it among its items: a store
     * that reads a long one as null says so, as the text would be written without it.
     */
    protected open fun wholeText(json: String): String = text(json)

    /**
     * [body] over the texts of the JSON values [jsons], each read as [text] reads it where it is a string. A store whose
     * text read from JSON holds only so much reads a longer one otherwise: see Oracle's.
     */
    protected open fun texts(vararg jsons: String, body: (List<String>) -> String): String = body(jsons.map(::text))

    /**
     * `STARTS WITH`, `ENDS WITH` or `CONTAINS` of the JSON values [a] and [b]: [search] over their texts, as [texts] reads them.
     * A store whose empty text reads as null answers for one otherwise: see Oracle's.
     */
    protected open fun searchedTexts(a: String, b: String, search: (List<String>) -> String): String = texts(a, b, body = search)

    /**
     * `=~` of the JSON values [json] and [pattern]: [matches] over the text of [json], as [texts] reads it, and the text of
     * [pattern]. A store whose empty text reads as null answers for one otherwise: see Oracle's.
     */
    protected open fun matchedText(json: String, pattern: String): String = texts(json) { (x) -> matches(x, text(pattern)) }

    /**
     * Refuses a pattern of `=~` that the statement gives, written or bound, that writes a backreference the stores can't
     * answer as Java does ([Patterns.refusal]): they hold the pattern to the whole text in a group of their own, and past the
     * simplest forms each reads a backreference its own way (#236).
     */
    private fun checkPattern(pattern: String) {
        Patterns.refusal(pattern)?.let { throw CompilerException(it) }
        storeRefusal(pattern)?.let { throw CompilerException(it) }
    }

    /** The text bound at [marker], as a text of the store's. */
    protected open fun textOfMarker(marker: String): String = marker

    /** How this store's regular expressions are written, where they aren't Java's: null where they are, as SQLite's are. */
    internal open val patternDialect: PatternWriter.Dialect? get() = null

    /** [pattern] as this store reads it, null where it reads it as Java does: refused where it has nothing to write for it ([PatternWriter]). */
    private fun writtenPattern(pattern: String): String? {
        val written = PatternWriter.written(pattern, patternDialect ?: return null)
        written.refusal?.let { throw CompilerException(it) }
        return written.pattern
    }

    /** Why this store can't answer a pattern of `=~` the statement gives as Java does, past [Patterns.refusal], or null: see Oracle's. */
    protected open fun storeRefusal(pattern: String): String? = null

    /**
     * Whether a pattern worked out as the statement runs is one this store can't answer as Java does, past a backreference, as
     * SQL of its text [text]; null where the store answers every such pattern: see Oracle's.
     */
    protected open fun refusedComputed(text: String): String? = null

    /**
     * Whether a pattern worked out as the statement runs, its text [text], writes what this store reads as something else than
     * Java does, with no error, which [PatternWriter] writes over in one the statement gives: refused then (#506). Null where
     * the store reads each as Java does.
     */
    protected open fun misreadComputed(text: String): String? = null

    /**
     * Whether the pattern [text], worked out as the statement runs, writes a backreference ([Patterns.BACKREFERENCE]): it is
     * refused then, as one the compiler can't read for its form.
     */
    protected abstract fun holdsBackreference(text: String): String

    /**
     * The pattern of the `=~` being compiled, where the statement gives it, written or bound, else null: a store that works
     * the pattern over as the statement runs can leave out what a pattern given doesn't need (see Oracle's [matches]).
     */
    protected var patternGiven: String? = null

    /**
     * A function that makes a text, or [empty], of the texts of the JSON values [jsons] and the counts [counts]: [body] over
     * the texts, as [texts] reads them. A store whose empty text reads as null, so [body] gives null where it makes an empty
     * text, gives [empty] there instead, where each text is one and each count is not null: where [whereFirstEmpty], only where
     * the first text is empty. [counts] reads them as [countOf] does beside the first text's length, which is not null there,
     * so a count out of range still fails. Where [guarded], a store whose [body] may give a text where one of the texts is
     * null, as Oracle's `REPLACE` does, gives null there. Where a [whereSecondEmpty] is given, a store whose [body] can't tell
     * an empty second text from a null one gives that over the texts there instead, as JSON. See Oracle's (#416).
     */
    protected open fun madeText(
        vararg jsons: String,
        counts: (String) -> List<String> = { emptyList() },
        empty: Any = "",
        whereFirstEmpty: Boolean = false,
        guarded: Boolean = false,
        whereSecondEmpty: ((List<String>) -> String)? = null,
        body: (List<String>) -> String,
    ): String = texts(*jsons, body = body)

    /** The JSON [json] as a condition, where it is `true` or `false`. */
    protected abstract fun boolOf(json: String): String

    // ----- Temporal values, held as tags: see ValueLayout -----

    /** The kind's word of the JSON [json] where it is a temporal value's tag, `date`, `datetime` …, as text: null where it is none. */
    protected abstract fun tagKind(json: String): String

    /** The text `v` of the JSON [json], a temporal value's tag. */
    protected abstract fun tagText(json: String): String

    /** The sort key `s` of the JSON [json], a temporal value's tag: null where it has none, a duration's. */
    protected abstract fun tagKey(json: String): String

    /** A tag of the JSON values [entries], in their order: the store's object of them, as [jsonObject] writes one by default. */
    protected open fun tagObject(entries: List<Pair<String, String>>): String = jsonObject(entries)

    /** A SQL text as a literal, of the store's type of text. */
    protected open fun textLiteralOf(text: String) = "'${text.replace("'", "''")}'"

    /**
     * The tag of the temporal value of [kind] whose canonical text the SQL [text] gives, worked out as the statement runs: its
     * sort key worked out of the text alone ([Temporals.sortKey]). Null where [text] is.
     */
    protected fun tagged(kind: Temporal, text: String): Value.Json {
        val key = temporals.sortKey(text, kind)
        val sql = shared(text) { (t) ->
            val entries = listOf(ValueLayout.KIND to literalJson(ValueLayout.word(kind)), ValueLayout.TEXT to scalar(t)) +
                listOfNotNull(temporals.sortKey(t, kind)?.let { ValueLayout.KEY to scalar(it) })
            "CASE WHEN $t IS NOT NULL THEN ${tagObject(entries)} END"
        }
        val inflight = shared(text) { (t) ->
            "CASE WHEN $t IS NOT NULL THEN ${tagObject(listOf(ValueLayout.KIND to literalJson(ValueLayout.word(kind)), ValueLayout.TEXT to scalar(t)))} END"
        }
        return Value.Json(sql, temporal = kind, tagText = text, tagKey = key, inflight = inflight)
    }

    /** As [taggedOf], in flight: the tag's kind and text alone, its key left to be worked out where it leaves (see [Value.Json.inflight]). */
    protected fun inflightOf(kind: String, text: String): String = shared(kind, text) { (k, t) ->
        "CASE WHEN $t IS NOT NULL THEN ${tagObject(listOf(ValueLayout.KIND to scalar(k), ValueLayout.TEXT to scalar(t)))} END"
    }

    /**
     * The JSON [json], a value in flight, whole: where it is a temporal value's tag with no sort key, not a duration's, the same
     * tag with its key, worked out of its text; else [json] as it is. A tag in flight is never inside a list or a map, which
     * take each item whole, so this looks at [json] alone.
     */
    protected fun completed(json: String): String = shared(json) { (j) ->
        "CASE WHEN ${tagKind(j)} IS NOT NULL AND ${tagKind(j)} <> '${Temporal.DURATION.function}' AND ${tagKey(j)} IS NULL " +
            "THEN ${taggedOf(tagKind(j), tagText(j))} ELSE $j END"
    }

    /** The sort key of the JSON [json], a tag that may be in flight: its key `s`, or where it has none, the key of its text. */
    protected fun keyOf(json: String): String = "COALESCE(${tagKey(json)}, ${temporals.sortKeyOf(tagText(json), tagKind(json), compared = true)})"

    /** [value] in flight, where the statement works it out as it runs (see [Value.Json.inflight]); else [value]. */
    protected fun inFlight(value: Value.Json): Value.Json = value.inflight?.let { value.copy(sql = it, inflight = null) } ?: value

    /**
     * The tag of the temporal value whose kind's word the SQL [kind] gives and whose canonical text the SQL [text] gives, as the
     * statement runs: as [tagged], of a kind the statement doesn't know. Null where [text] is.
     */
    protected fun taggedOf(kind: String, text: String): String = shared(kind, text) { (k, t) ->
        val entries = listOf(ValueLayout.KIND to scalar(k), ValueLayout.TEXT to scalar(t), ValueLayout.KEY to scalar(temporals.sortKeyOf(t, k)))
        "CASE WHEN $t IS NOT NULL THEN ${tagObject(entries)} END"
    }

    /** The tag of the canonical text [canonical] of [kind], a value the statement writes, worked out here. */
    protected fun taggedLiteral(kind: Temporal, canonical: String): Value.Json =
        Value.Json(literalJson(ValueLayout.tag(kind, canonical)), temporal = kind, tagText = textLiteralOf(canonical), tagKey = Temporals.key(kind, canonical)?.let(::textLiteralOf))

    /** The text `v` of [value], a temporal value of a kind the statement makes it: read in flight, where it is carried so. */
    protected fun tagTextOf(value: Value.Json): String = value.tagText ?: tagText(comparable(inFlight(value)))

    /** The sort key `s` of [value], a temporal value of a kind the statement makes it, not a duration: of its text, in flight. */
    protected fun tagKeyOf(value: Value.Json): String =
        value.tagKey ?: if (value.inflight == null) tagKey(comparable(value))
        else value.temporal?.let { kind -> temporals.sortKey(tagText(comparable(inFlight(value))), kind) } ?: keyOf(comparable(inFlight(value)))

    /** The SQL number [sql] as a floating-point number. */
    protected abstract fun float(sql: String): String

    /** A list of [items], JSON each, nulls kept. */
    protected abstract fun jsonArray(items: List<String>): String

    /** A map of [entries], JSON each, its keys in the order given. */
    protected abstract fun jsonObject(entries: List<Pair<String, String>>): String

    /** The map [json] with [entries] set over it. */
    protected abstract fun withEntries(json: String, entries: List<Pair<String, String>>): String

    /** The value of [key] in the JSON map [json]; null where there is none. */
    protected abstract fun propertyOf(json: String, key: String): String

    /**
     * The property [key] of the node or relationship whose properties are [props], where it is an item of a `RETURN` or a
     * `WITH`, returned or passed on: as [propertyOf] reads it, but on a store that must read such an item apart.
     */
    protected open fun itemProperty(props: String, key: String): String = propertyOf(props, key)

    /**
     * The property [key] of the node or relationship whose properties are [props], where it is an argument of `coalesce()`:
     * as [propertyOf] reads it, null where it is JSON's null, but on a store that must read such an argument apart.
     */
    protected open fun coalescedProperty(props: String, key: String): String = nullIfJsonNull(propertyOf(props, key))

    /**
     * The property [key] of [json], the properties of a node or a relationship a subquery reads from its row (`head([n]).a`,
     * `[n][0].a`), or a map other than an unwound item (`properties(n).a`, `WITH properties(n) AS m RETURN m.a`): as
     * [propertyOf] reads it, but on a store that must read such a property apart.
     */
    protected open fun valueProperty(json: String, key: String): String = propertyOf(json, key)

    /**
     * The value at [keys], each of a map in the one before, in the row a write is making ([ROW]), where a statement of the
     * write reads it to work out what it writes: as [propertyOf] reads each key, but on a store that must read it apart.
     */
    protected open fun rowValue(keys: List<String>): String = keys.fold(ROW, ::propertyOf)

    /**
     * The value of [key] in the JSON [json], read from an item of a list the query unwinds (see [Value.Json.fromList]), where
     * it is an item of a `RETURN` or a `WITH`, returned or passed on: as [propertyOf] reads it, but on a store that must read
     * such an item apart.
     */
    protected open fun itemValue(json: String, key: String): String = propertyOf(json, key)

    /** The item of the JSON list [json] at the JSON [index], counted from the end where it is negative. */
    protected abstract fun element(json: String, index: String): String

    /**
     * [element], of a list whose every item the statement makes of the temporal kind [items] (see [Value.Json.items]), so an
     * item read from it is that kind's tag, never a text: see Oracle's.
     */
    protected open fun element(json: String, index: String, items: Temporal?): String = element(json, index)

    /** The value of the JSON map [json] at the key the JSON [key] holds, a text an expression gives (`m[k]`). */
    protected abstract fun keyed(json: String, key: String): String

    /** Whether the labels [labels], a JSON list, hold [label]. */
    protected abstract fun hasLabel(labels: String, label: String): String

    /** Whether the labels [labels], a JSON list, hold each of [all]. */
    protected open fun hasLabels(labels: String, all: List<String>): String = all.joinToString(" AND ") { hasLabel(labels, it) }

    /**
     * The node's properties [props] a compared property is read from as [propertyOf] gives it, the property's [key], and the
     * [labels] the pattern names for the node: what a store whose index is over a label's nodes, as Oracle's, needs to write
     * the index's own expression (#617). [scalar] says the value it is compared with is known to be no list or map, as what
     * each row of a list the statement is given holds at the key it is read from is, nor a text the index doesn't hold ([indexHolds]): a
     * store whose index holds no list need not then let one through.
     */
    protected class IndexedProperty(val props: String, val key: String, val labels: List<String>, val scalar: Boolean = false)

    /**
     * A test an index answers, to stand beside the comparison of the [property], read as [propertyOf]
     * gives it, with the [value], a text or a truth value; null where there is none. [of] is the property's node, where it is
     * one a pattern names.
     */
    protected open fun indexedEquality(property: String, value: String, of: IndexedProperty? = null): String? = null

    /**
     * As [indexedEquality], for a [value] whose kind isn't known as the statement compiles, as an unwound row's: a test an
     * index answers that holds wherever the comparison could, so it leaves out no row the comparison keeps. A number's text
     * differs where its JSON doesn't (`1` and `1.0`). Null where the store has none (#617). [numbers] is false where the
     * value is known to be no number: a text, a truth value, a list or a map.
     */
    protected open fun indexedEqualityOfAny(property: String, value: String, of: IndexedProperty? = null, scalar: Boolean = false, numbers: Boolean = true): String? = null

    /**
     * Where the [property] of one source is compared equal to the [value], a property of another, in the condition a `SELECT`
     * keeps its rows by, and no index answers it ([indexedEqualityOfAny] wrote no test): a test the store's planner can join
     * the two by a hash of, beside the comparison, which no row the comparison keeps fails, and the hint for that `SELECT`
     * that has it join them so. Null where the store's planner needs neither. The hint is left out of a `SELECT` a relationship
     * of whose pattern may join the two already, and the test then stands as it is, beside the comparison.
     */
    protected open fun hashJoin(property: String, value: String, of: IndexedProperty?): Pair<String, String>? = null

    /**
     * As [indexedEquality], for a temporal value of [kind] the statement works out, whose sort key the SQL [key] gives: the
     * index's class of the property is the kind's word and its key that key, each tested on its own, so a value worked out of
     * values written and given alone is worked out once and the index read for it (#161). Null where the store has none.
     */
    protected open fun indexedTagEquality(property: String, kind: Temporal, key: String, of: IndexedProperty? = null): String? = null

    /**
     * The store whose index holds a property's class and key (see [org.drivine.cypher.store.IndexKey]), where a given
     * value's class and key are worked out as the statement compiles, bound once and compared by [indexedKeyEquality]; null
     * where the store writes [indexedEquality] over the value, as Postgres does, which compares the value's JSON.
     */
    protected open val indexKeyStore: org.drivine.cypher.api.Store? = null

    /**
     * As [indexedEquality], for a value given as the statement compiles, whose class is the word [kind] and whose key is bound
     * at the marker [key] (`IndexKey.of`): the index's columns compared with them, not with the key written over the value,
     * which Oracle writes as a `CASE` that reads the value in each of its branches (#286). Null where the store has none.
     */
    protected open fun indexedKeyEquality(property: String, kind: String, key: String, of: IndexedProperty? = null): String? = null

    /**
     * Whether an index answers [indexedKeyEquality] for the property [of] names: the key is bound only where it is compared,
     * so no statement binds a name its SQL doesn't hold.
     */
    protected open fun indexAnswers(of: IndexedProperty?): Boolean = false

    /**
     * The labels a node must carry for a test of [indexedEquality], [indexedEqualityOfAny], [indexedKeyEquality] or
     * [indexedTagEquality] of the property [of] names to be true of it: Oracle's, of the labels whose index it reads, which is
     * null for a node without one. None where the store's test holds for a node of any label, as Postgres's and SQLite's do.
     * A fragment's answer gives them where such a test is one its condition's row must pass ([SqlFragment.impliedLabels]).
     */
    protected open fun impliedLabels(of: IndexedProperty): List<String> = emptyList()

    /**
     * Whether the store's index holds the value [given], a text or a truth value, as a text a test of [indexedEquality] finds:
     * where it doesn't, the comparison stands alone. Oracle's reads an empty text, and one past 4,000 bytes, as null (#617).
     */
    protected open fun indexHolds(given: Any): Boolean = true

    /**
     * The JSON value [json] as a node's or a relationship's key column compares with it: the number it is, a whole one where
     * the store's key holds no other, or null where it is no number. A test of the key that stands beside an id's comparison
     * reads it, so the store reads the row by its primary key (see [Writer.idKey]).
     */
    protected abstract fun keyValue(json: String): String

    /**
     * Whether the key columns [a] and [b], of two rows, hold the same key: a node equal to a node, and a test of the key
     * beside `id(a) = id(b)`. A store whose planner rewrites a join on key = key into a wrong answer compares them in a form
     * it can't rewrite: see Oracle's.
     */
    protected open fun sameKey(a: String, b: String) = "$a = $b"

    /**
     * The key column [key] as a subquery gives it to an `IN` over the same table's key, `nid IN (SELECT n1.nid …)`: a
     * store whose planner rewrites that into a wrong answer gives it in a form it can't rewrite: see Oracle's.
     */
    protected open fun inKey(key: String) = key

    /**
     * Whether the labels [labels], a JSON list, hold each of [all], for a node read by its key: one whose key a condition every
     * row must pass sets equal to the key of a node found some other way (see `Writer.readByKey`) or to a value
     * (`Writer.keyedById`), or one of a relationship's two ends that are both tested for labels (`Writer.keyedEnd`). As
     * [hasLabels] tests them, where the store reads that node by its key anyway. A store whose planner reads the index over
     * labels for each row of the other node, each id or each edge instead, and filters it on the key, tests them in a form the
     * index can't answer: see Oracle's.
     */
    protected open fun keyedLabels(labels: String, all: List<String>) = hasLabels(labels, all)

    /**
     * The hint, in the store's planner's own words, that the rows of [alias], a list of ids or of the values an id is set equal
     * to, are few: null where the store takes no hint, or plans such a list well. See `Writer.keyedById` and Oracle's.
     */
    protected open fun fewRows(alias: String): String? = null

    /**
     * Whether the labels [labels], a JSON list, hold each of [all], for a node a `MATCH` finds after a `WITH` that groups its
     * rows (see [Select.afterGrouping]): one read beside the grouped rows, which the query can't merge into its own. As
     * [hasLabels] tests them. A store whose planner fails on that shape tests them otherwise: see Oracle's.
     */
    protected open fun groupedLabels(labels: String, all: List<String>) = hasLabels(labels, all)

    /** The items of the JSON list [json] as rows named [alias], whose item is [item] and whose place in the list, counted from 1, [itemNo]. */
    protected abstract fun elements(json: String, alias: String): String

    /**
     * The JSON [json] as the list [elements] reads, where it is a text, a number or a truth value: a list of it, as Neo4j reads
     * one beside `IN` (drivine-cypher-spec#457). A store whose [elements] reads such a value as a list of it already gives [json].
     */
    protected open fun oneAsList(json: String): String = json

    /** [elements] of the JSON list [json] that the statement makes hold temporal values at any depth, as Oracle reads them apart: see its own. */
    protected open fun temporalElements(json: String, alias: String) = elements(json, alias)

    /** [temporalElements] of the JSON list [json] where its items are [temporal] values or lists of them, else [elements]. */
    protected fun elements(json: String, alias: String, temporal: Boolean) = if (temporal) temporalElements(json, alias) else elements(json, alias)

    /** The item, as JSON, of the row named [alias] that [elements] gives. */
    protected open fun item(alias: String) = "$alias.item"

    /** The place in its list, counted from 1, of the row named [alias] that [elements] gives. */
    protected open fun itemNo(alias: String) = "$alias.item_no"

    /** The SQL texts [text] of a group's rows put together in the [order] of the rows, with nothing between them: null where there are none. */
    protected abstract fun joinedTexts(text: String, order: String): String

    /** The SQL text [text] ordered by its bytes, whatever the database's collation: as it is where the store orders texts so. */
    protected open fun bytewise(text: String) = text

    /**
     * What orders the JSON list [list] as Cypher orders it, item by item, where every item is a zoned value of [kind] or null, or with
     * [depth] 2, a list of them or null: each item's moment in UTC as a text of one width, null as `~`, which comes after them, and a list
     * held in it as its own items so written; each list then `!`, its end, which comes before any item, so a list that starts another
     * comes first, as Cypher puts it, and the empty list is no null. Null where the list is.
     */
    private fun momentsKey(list: String, kind: Temporal, depth: Int = 1): String = shared(list) { (x) ->
        fun key(list: String, depth: Int): String {
            val alias = "mk$depth"
            val item = item(alias)
            val itemKey = if (depth == 1) tagKey(item) else key(item, depth - 1)
            val joined = joinedTexts("CASE WHEN ${isJsonNull(item)} THEN '~' ELSE $itemKey END", itemNo(alias))
            return "(SELECT COALESCE($joined, '') || '!' FROM ${temporalElements(list, alias)})"
        }
        "CASE WHEN NOT ${isJsonNull(x)} THEN ${bytewise(key(x, depth))} END"
    }

    /** Whether the JSON values [x] and [y], neither of them null, are equal, as Cypher compares them: see [Writer.equality]. */
    protected open fun jsonEquals(x: String, y: String) = "$x = $y"

    /**
     * Whether the identities [x] and [y], neither of them null, are equal: see [Writer.identityOf]. A list of a few thousand
     * relationships' tokens is larger than Oracle's `=` compares, so Oracle compares them otherwise.
     */
    protected open fun identityEquals(x: String, y: String) = jsonEquals(x, y)

    /**
     * Whether the JSON value [json], not null, holds a null in a list or a map, at any depth: exactly, as an `IN` takes a
     * value that holds one to be equal to no item. Null where the store's [jsonEquals] is already null for a value that holds one,
     * as Cypher's comparison is, so no test is needed.
     */
    protected abstract fun holdsNull(json: String): String?

    /**
     * Whether the JSON [json], a property's value a write works out, is a list that holds null, or with [entries], a map of
     * properties one of whose values is: no property, as Neo4j fails a write of one (drivine4j#557). JSON's null as an item of the
     * list itself counts, not a null value, which removes a property, nor a temporal value, which is a tagged map.
     */
    protected abstract fun nullItem(json: String, entries: Boolean): String

    /**
     * What the JSON [json], a property's value a write works out, is as no property Neo4j stores, or with [entries], a map of
     * properties one of whose values is (drivine4j#820): [UNSTORABLE_MAP] for a map that is no temporal value's tag,
     * [UNSTORABLE_NESTED] for a list that holds a map or a list, [UNSTORABLE_MIXED] for a list of more than one kind (a number,
     * a text, a truth value or a temporal kind, whole and fractional numbers one kind, null none), and 0 for any other, as an
     * integer. Tested as each row is written, where the statement leaves the value to be worked out as it runs: it reads the
     * value once, and a scalar's test is its type's alone.
     */
    protected abstract fun unstorableItem(json: String, entries: Boolean): String

    /**
     * [unstorableItem]'s test of [json], with [nullItem] [UNSTORABLE_NULL] first where it is a list that holds null ([nullItem]),
     * as one test: Oracle's reads the value once, as its text, as its [nullItem] does.
     */
    protected open fun unstorableItem(json: String, entries: Boolean, nullItem: Boolean): String =
        if (nullItem) "CASE WHEN ${nullItem(json, entries)} THEN $UNSTORABLE_NULL ELSE ${unstorableItem(json, entries)} END" else unstorableItem(json, entries)

    /**
     * A condition of the procedure's own, cheap to work out, that the JSON [json] is a list or a map: [unstorableItem]'s test
     * of a row is made only where it holds, so a scalar written, the most of what rows give, costs no query of its own. Null
     * where the store has none cheaper than the test.
     */
    protected open fun containerGuard(json: String): String? = null

    /**
     * Whether the JSON [json], what a write sets all of a node's or a relationship's properties from, is no map: null, JSON's null,
     * or a value of another kind, a temporal value's tag among them (drivine-cypher-spec#485). Never null itself.
     */
    protected open fun noMap(json: String): String = shared(json) { (x) -> "(COALESCE(${typeOf(x)}, 'null') <> 'object' OR COALESCE(${tagKind(x)}, '') IN ($tagWords))" }

    /** The words a temporal value's tag names its kind by ([ValueLayout.KIND]), as SQL's list of texts: see [unstorableItem]. */
    protected val tagWords: String = Temporal.entries.joinToString(", ") { "'${ValueLayout.word(it)}'" }

    /**
     * The JSON [json], a property's value a write works out, with each number of it a float where it is a list of numbers
     * that holds a float, as Neo4j stores such a list (#377): `[1, 2.5]` is `[1.0, 2.5]`. Any other value is as it was. With
     * [entries], a map of properties, each of its values so, of those at [keys] at least: a key it lacks stays lacking. Called
     * only where the statement gives such a list ([SqlCypherCompiler.Writer]'s `widenedGiven`), so a write of none costs nothing.
     */
    protected abstract fun widenedNumbers(json: String, entries: Boolean, keys: Set<String>): String

    /**
     * Whether the JSON values [x] and [y], neither of them null, are equal, as Cypher compares values that may hold a null: item
     * by item and key by key, at any depth, false where a pair differs (a list's length, a map's keys, a value's kind among
     * them), else null where a pair holds a null, else true. Called where [holdsNull] says one of them holds one; [equals]
     * compares two that hold none, as [jsonEquals] or [identityEquals] does.
     */
    protected abstract fun nullsEqual(x: String, y: String, equals: (String, String) -> String): String

    /** The item at [index], counted from 0, of the JSON list [json]: null where it has none. */
    protected open fun itemAt(json: String, index: Int) = element(json, literalJson(index.toLong()))

    /** How many items the JSON list [json] holds, as a SQL number. */
    protected open fun listSize(json: String) = number(function("size", json)!!)

    /**
     * The JSON [json], of a kind only the row tells, read as a condition as Neo4j reads it (drivine-cypher-spec#445): a truth value
     * as itself, a list as whether it holds an item, a map as true, and anything else, a temporal value's tag among them, as null.
     * Its kind is read once, a truth value's first, as most conditions are one: a store reads it as it reads its own kinds. With no
     * [maps], where it is a property the store holds ([stored]), which is never a map, an object is a temporal value's tag, and
     * null, with no key of it read: Oracle then orders a condition of it beside others as it did, the cheaper first. [json] is
     * bound once where it is long ([shared]), as it is read for its kind and again for its value.
     */
    protected open fun conditionRead(json: String, maps: Boolean): String = shared(json) { (x) ->
        "CASE ${typeOf(x)} WHEN 'boolean' THEN ${boolOf(x)} WHEN 'array' THEN CASE WHEN ${listSize(x)} > 0 THEN TRUE ELSE FALSE END " +
            (if (maps) "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NULL THEN TRUE END " else "") + "END"
    }

    /**
     * Whether the JSON values [x] and [y] are equal, as Cypher compares values that may hold a null: null where either is null,
     * and as [nullsEqual] compares them where one holds one; else as [equals] compares them.
     */
    private fun nullableEquals(x: String, y: String, equals: (String, String) -> String): String = shared(x, y) { (a, b) ->
        val held = listOfNotNull(holdsNull(a), holdsNull(b))
        val equal = if (held.isEmpty()) equals(a, b) else "CASE WHEN ${held.joinToString(" OR ")} THEN ${nullsEqual(a, b, equals)} ELSE ${equals(a, b)} END"
        "CASE WHEN NOT ${isJsonNull(a)} AND NOT ${isJsonNull(b)} THEN $equal END"
    }

    /** Whether the JSON value [x] is equal to [y], the JSON of [given], a value the statement gives that is not null. */
    protected open fun givenEquals(x: String, y: String, given: Any) = "$x = $y"

    /**
     * Whether an [item] of a list the statement reads is equal to [value], the JSON of [given], a value the statement gives
     * that is not null, as `x IN list` compares them: as [jsonEquals], unless the store compares a value it knows otherwise.
     */
    protected open fun givenMemberEquals(item: String, value: String, given: Any) = jsonEquals(item, value)

    /**
     * Whether the store compares the JSON value [x] with [given], a value the statement gives that is not null, by [keyEquals]:
     * by its class and key worked out as the statement compiles (`IndexKey.of`), bound once (liberation-data/drivine-cypher-spec#287).
     * Where it does, the key is bound only where it's compared, so no statement binds a name its SQL doesn't hold.
     */
    protected open fun comparesByKey(x: String, given: Any): Boolean = false

    /**
     * Whether the JSON value [x] is equal to a value of the class [kind] whose key is bound at the marker [key], three-valued, as
     * [givenEquals] compares it: null where [x] is null or not there, else whether it is of that class and that key. Null where
     * the store doesn't write it so; [givenEquals] is then written. [given] is the value the key is of.
     */
    protected open fun keyEquals(x: String, kind: String, key: String, given: Any): String? = null

    /**
     * [x] [operator] [y], JSON values, where the statement writes or is given [left] or [right], and they are not both integers it
     * makes: a store that compares a number so given otherwise than any two values says how (see Oracle's); null where it
     * compares them as it compares any two.
     */
    protected open fun orderedPast(x: String, operator: String, y: String, left: Any?, right: Any?): String? = null

    /**
     * A test of a JSON value alone, for an `IN` of a list whose items the statement writes or is given, [items], each a text, a
     * number, a truth value or null: where the value meets it, an item is equal to it where it is equal as JSON (see
     * [givenItemMatches]), and where it doesn't, no item is. Null where the store has no such test: then each item is compared with the value as
     * [jsonEquals] compares them.
     */
    protected open fun givenItemsTest(items: List<Any?>): ((String) -> String)? = null

    /**
     * Whether [item], an item of a list whose items the statement writes or is given, [items], each a text, a number, a truth
     * value or null, is equal to the JSON value [value], as an `IN` tests it where the store has no [givenItemsTest] for them.
     */
    protected open fun givenItemEquals(item: String, value: String, items: List<Any?>) = jsonEquals(item, value)

    /**
     * Whether [item], an item of a list of [items] the store's [givenItemsTest] holds for, is equal to the JSON value [value], which
     * meets that test: a plain `=` as JSON, as before, unless the store compares them another way.
     */
    protected open fun givenItemMatches(item: String, value: String, items: List<Any?>) = "$item = $value"

    /**
     * Whether an `IN` of such items, where none is equal to the value, is null where they hold a null and else false, as the
     * statement is compiled, and the value is not read for its nulls: such items are equal to no value that holds one, and a
     * comparison with one of them is null only where the item is null. Else the value is read for its nulls, and compared with
     * each item again where none is equal, as with any list.
     */
    protected open val givenItemsDecided: Boolean get() = false

    /** Whether the JSON values [x] and [y], of one kind, a number, a text or a truth value, stand as [operator] says (`<`, `>=`…). */
    protected open fun ordered(x: String, operator: String, y: String) = "$x $operator $y"

    /**
     * [ordered], where [numbers] says the two may be numbers that are not both integers the statement makes (see `integral`):
     * where not, as they are both integers, or either is a text or a truth value the statement makes or is given, a store that
     * compares other numbers by keys of their own may compare these as they are, which orders them exactly.
     */
    protected open fun ordered(x: String, operator: String, y: String, numbers: Boolean) = ordered(x, operator, y)

    /**
     * Whether the JSON values [x] and [y], which the statement makes integers both (see `integral`), are equal: as [otherwise]
     * compares any two values, unless a store that compares other numbers by keys of their own compares two integers more
     * cheaply as they are.
     */
    protected open fun integerEquals(x: String, y: String, otherwise: () -> String) = otherwise()

    /**
     * Whether the JSON values [x] and [y], neither of them null, are equal, where the statement makes or is given one of them a
     * text or a truth value, which is no number: as [jsonEquals], unless a store compares numbers by keys of its own, which it
     * then needn't read.
     */
    protected open fun numberlessEquals(x: String, y: String) = jsonEquals(x, y)

    /**
     * [numberlessEquals], where the statement makes or is given one of them a text or a truth value, which no list or map is
     * equal to: as [numberlessEquals], unless a store compares two lists or maps otherwise than two such values.
     */
    protected open fun numberlessScalarEquals(x: String, y: String) = numberlessEquals(x, y)

    /**
     * Whether an item of a list the statement writes, of literals, lists and maps, is equal to the JSON value [value], as [jsonEquals]
     * compares them: [items] are the literals' values, each list or map an empty list. A store that compares numbers by keys of
     * its own may compare one more cheaply beside written numbers it knows.
     */
    protected open fun writtenItemEquals(item: String, value: String, items: List<Any?>) = jsonEquals(item, value)

    /**
     * The keys a store compares, sorts and counts the JSON value [json] by beside the value itself, where it may be a number and
     * the store's JSON loses a number's value in comparing it: none by default, where the JSON's own order and equality are
     * Cypher's for numbers. Each is a SQL value: the first null where [json] is no number, which so tells it from any number.
     */
    protected open fun numberKeys(json: String): List<String> = emptyList()

    /**
     * Whether a query that carries the JSON value [json] out as a column carries its [numberKeys] beside it, read where the value
     * is: else they are read of the column in the query after, as a long value worked out in the query, written out again for
     * each key, would grow the statement.
     */
    protected open fun carriesNumberKeys(json: String) = true

    /**
     * The number keys of the values a query carries with them, by the SQL a value is read by after it, `w3.c1`: the columns
     * that carry its keys (see [Value.Json.keys]), noted where the value is read, for the store to read in place of the value's
     * own keys. Set aside as each statement is compiled.
     */
    protected val carriedKeys = mutableMapOf<String, List<String>>()

    /**
     * The terms a group keys the JSON value [json], which may be a number, by in its place, where the store's comparison of it
     * as a value keeps two equal numbers apart: SQLite's, of their text, kept `1` from `1.0` and `0.0` from `0`. A `DISTINCT`
     * is kept by them too where the store keeps one so ([distinctByValue]), and a `UNION`'s rows ([unionKeys]).
     * Null where the value keys it, as on a store that compares numbers by their values (Postgres's `jsonb`). Oracle's are the
     * value and keys beside it, as its JSON compares a number through a decimal `NUMBER` (drivine-cypher-spec#547).
     */
    protected open fun groupedValue(json: String): List<String>? = null

    /**
     * The JSON value [json], an item a group is keyed by as [groupedValue] keys it, as the query that groups reads it: itself
     * by default, where it is a key of the group, or the store reads a column that is no key (SQLite). Oracle reads only keys
     * and aggregates (ORA-00979), and keys a number by its value alone, not its JSON: so it works the item out of its keys
     * and of aggregates of its group (drivine-cypher-spec#547).
     */
    protected open fun groupedItem(json: String): String = json

    /**
     * Whether a `DISTINCT` kept by its items' values ([distinctByValue]) whose rows come in no order seen is a `GROUP BY` of
     * its items, each read as [groupedItem] reads it, not its rows numbered and grouped, each the first of its kind: Oracle's,
     * where numbering the rows and reading the first's JSON took over ten times as long (drivine-cypher-spec#547). Not SQLite's,
     * which reads the first row's columns as they are.
     */
    protected open val distinctGrouped = false

    /**
     * The [numberKeys] of the JSON value [json], which may be a number, that a `DISTINCT` kept by its values ([distinctByValue])
     * carries beside it out of the query that reads it, for the query that groups its rows to read in their place: so they are
     * read where the value is, as a property's by its path, not of its column (drivine-cypher-spec#547). None by default,
     * where [groupedValue] reads what it needs of the column itself.
     */
    protected open fun distinctKeys(json: String): List<String> = emptyList()

    /**
     * Whether a `DISTINCT` whose item may be a number keeps its rows distinct by the items' values ([groupedValue]), its rows
     * numbered and grouped, each the first of its kind, where a `SELECT DISTINCT` compares the store's JSON text: SQLite's
     * kept `1` from `1.0` (drivine-cypher-spec#315), and Oracle's, compared through a decimal `NUMBER`, 1e200 with -1e200
     * (drivine-cypher-spec#547). Not where the store's comparison of a value keys a number by its value (Postgres's `jsonb`).
     */
    protected open val distinctByValue = false

    /**
     * Whether [groupedValue] keys a list or a map by the numbers it holds, by their values, so `[1]` and `[1.0]` group, are kept
     * once and are counted once, as in Neo4j: so a value the statement makes a list or a map that may hold a number is grouped,
     * kept distinct and compared in a `UNION` by it too ([keyedByValue]), and `collect(DISTINCT …)` keys such items
     * ([distinctItems]). SQLite's, whose JSON text kept them apart (drivine-cypher-spec#315); Postgres's `jsonb` compares them
     * by value, and Oracle groups them by them as [groupsContainers] says.
     */
    protected open val keysContainers = false

    /**
     * Whether a group, a `DISTINCT` and `count(DISTINCT …)` key a list or a map the statement makes that may hold a number by its
     * numbers' values ([groupedContainer], [containerCount]), as [keysContainers] says of a store whose own comparison keeps
     * `[1]` apart from `[1.0]`; also on a store whose comparison found two such values equal that are not, Oracle's, through a
     * decimal `NUMBER`, `[1.0e-200]` and `[0]` (drivine-cypher-spec#587). Its `collect(DISTINCT …)` and `UNION` key them as
     * [unionKeys] says.
     */
    protected open val groupsContainers get() = keysContainers

    /**
     * The terms a group keys the JSON value [json] by where the statement makes it a list or a map that may hold a number
     * ([groupsContainers]), each number in it by its value. As [groupedValue] keys it by default.
     */
    protected open fun groupedContainer(json: String): List<String>? = groupedValue(json)

    /** Such a list or a map, [json], as the query that groups by its [groupedContainer] reads it: as [groupedItem] reads it by default. */
    protected open fun groupedContainerItem(json: String): String = groupedItem(json)

    /**
     * The terms a group keys the JSON value [json] by where it may be a number, and, where [container], a list or a map too, as a
     * value of a kind the statement doesn't know may be: as [groupedValue] keys it by default.
     */
    protected open fun groupedValue(json: String, container: Boolean): List<String>? = groupedValue(json)

    /**
     * A source the query that groups by the list or the map [json] joins beside its rows, named [alias], that works out once for
     * each row what [groupedContainer] keys it by, as `alias.v` reads it: null where the store reads its keys of the value
     * itself. Oracle's, which works out the value's text again at each mention of it, and the key mentions it nine times: so
     * keyed, a `DISTINCT` of 250,000 lists took three times as long as of their JSON, and over this source a fifth less
     * (drivine-cypher-spec#587).
     */
    protected open fun containerKeyView(json: String, alias: String): String? = null

    /**
     * Whether a group reads a list's or a map's keys from a view of its own beside its rows ([containerKeyView]), as
     * `count(DISTINCT …)` does of one ([containerCountView]), and an ordered `DISTINCT` from columns its rows work out.
     */
    protected open val viewsContainerKeys = false

    /**
     * A source the query that sorts by [json] joins beside the rows it reads, named [alias], that works [json] out once for each
     * row, as `alias.v` reads it: a value an order term works out of the columns of a query that groups or keeps its rows
     * distinct, which the store would write out again for each of its [numberKeys] ([carriesNumberKeys]). Null where the store
     * has none, and sorts such a value with no keys.
     */
    protected open fun sortValueView(json: String, alias: String): String? = null

    /** Whether a query sorts a value worked out after a group by a source of its own beside its rows ([sortValueView]). */
    protected open val viewsSortValues = false

    /**
     * `count(DISTINCT …)` of the JSON value [json], whose count reads [counted] (JSON's null as SQL's), where the statement makes
     * it a list or a map that may hold a number ([groupsContainers]): each counted once by its numbers' values. As [distinctCount]
     * counts it by default.
     */
    protected open fun containerCount(json: String, counted: String): String? = distinctCount(json, counted)

    /**
     * A source the query that counts the list or the map [json] once each ([containerCount]) joins beside its rows, named [alias],
     * that works out once for each row what it is counted by, as `alias.v` reads it: null where the store counts it by keys read of
     * the value itself, as [containerKeyView] has it of a group.
     */
    protected open fun containerCountView(json: String, alias: String): String? = null

    /** [distinctCount] of a value that, where [container], may be a list or a map too, of a kind the statement doesn't know. */
    protected open fun distinctCount(json: String, counted: String, container: Boolean): String? = distinctCount(json, counted)

    /**
     * What a `UNION` without `ALL` groups its rows by, of each row's `result`, [result], whose [items] are its columns (more than one,
     * a JSON list of them): where [numbers] says which may be a number, the result, or what tells such numbers apart that the
     * store's comparison of the result does not. As it is on a store whose comparison of JSON compares a number by its value,
     * Postgres's `jsonb`. A statement's `UNION`, and one in `CALL { … }` or a `COUNT { … }`, of each column or of the one result
     * there, where SQL's `UNION` compared a number as the store compares its JSON, SQLite's `1` apart from `1.0`
     * (drivine-cypher-spec#315). Not an `EXISTS { … }`'s, whose truth no row kept twice changes. Where [containers] says which
     * may be a list or a map that holds a number, a store whose comparison of one compares its numbers through a decimal may key
     * it by the numbers' values (Oracle's, drivine-cypher-spec#582); where it does, the rows are numbered ([unionNumbered]).
     */
    protected open fun unionKeys(result: String, items: Int, numbers: List<Boolean>, containers: List<Boolean> = emptyList()): List<String> = listOf(result)

    /**
     * [unionKeys], where [view] gives a list or a map the keys read of a source of its own, worked out once for each row, as its
     * `v` ([containerKeyView]), or null where it gives none: a store whose keys read such a source reads them of it.
     */
    protected open fun unionKeys(result: String, items: Int, numbers: List<Boolean>, containers: List<Boolean>, view: (String) -> String?): List<String> =
        unionKeys(result, items, numbers, containers)

    /**
     * Whether a `UNION` without `ALL` whose items [containers] says may be lists or maps that hold a number numbers its rows
     * by the [unionKeys] that find them equal, and keeps each one's first, its own row given: not grouped by those keys, the
     * result read of its group. Oracle's, where the keys of such a list leave its JSON out, and reading the first row's JSON
     * of its group, `MIN(…) KEEP (…)`, took five times as long (drivine-cypher-spec#582).
     */
    protected open fun unionNumbered(containers: List<Boolean>): Boolean = false

    /**
     * The `result` a `UNION` without `ALL` gives of each group of its rows: the first row's, of those its [unionKeys] find equal,
     * by its place [first], or where no order is seen, null, any; where [numbers] says an item may be a number. As the group's
     * key where it is one, as on a store that groups by the result alone, or a store that reads a column that is no key of the
     * row a single min() reads.
     */
    protected open fun unionResult(result: String, first: String?, numbers: List<Boolean>): String = result

    /**
     * The column [value] of a group's rows that is no key of the group, read of its first row by the place [first]: as it is, on a
     * store that reads a column that is no key of the row a single min() reads (SQLite), or of the first row's, where the store
     * reads only keys and aggregates (Oracle).
     */
    protected open fun firstRow(value: String, first: String): String = value

    /**
     * Whether a query carries the [numberKeys] of the JSON value [json] beside it to the query after, where that reads it: where
     * they are read cheaply here, as a property's by its path, and only dearly of the column after, as through its text.
     */
    protected open fun carriesKeysAfter(json: String) = false

    /**
     * Whether the terms compiled read the values of a query that groups its rows, where a value the groups are keyed by is grouped
     * as it is, and its number keys must be read of it, not of the property it is read from by the property's own path, which is
     * no group's key (ORA-00979): see [groupedReads].
     */
    protected var groupedTerms = false
        private set

    /** [work], its terms [groupedTerms] where [grouped]. */
    protected fun <T> groupedReads(grouped: Boolean, work: () -> T): T {
        val was = groupedTerms
        groupedTerms = grouped || was
        try {
            return work()
        } finally {
            groupedTerms = was
        }
    }

    /** Whether the store compares, sorts and counts a number by [numberKeys]: by default it keeps none. */
    protected open val keepsNumberKeys = false

    /** [openSortKey] of the JSON value [json], where [keys] are its [numberKeys], read where they are read. */
    protected open fun openSortKey(json: String, keys: List<String>): List<String> = openSortKey(json)

    /** [jsonNullSortKey] of the JSON value [json], where [keys] are its [numberKeys], read where they are read. */
    protected open fun jsonNullSortKey(json: String, keys: List<String>): List<String> = jsonNullSortKey(json)

    /**
     * `count(DISTINCT …)` of the JSON value [json], whose count reads [counted] (JSON's null as SQL's), where it may be a float:
     * null where the store counts [counted] once each as it counts any value.
     */
    protected open fun distinctCount(json: String, counted: String): String? = null

    /**
     * Where the JSON list [x] comes beside the JSON list [y], neither of them null, as Cypher orders two lists in a comparison
     * (`<`, `>=` …), as a SQL number: -1 before, 0 equal, 1 after. Item by item from the first, at any depth: the first pair
     * that is not equal decides, and a list that the other starts with comes before it. Null where that pair is not ordered:
     * a null in it, values of two kinds, or two maps that differ, which Cypher orders and no store does here yet. A number,
     * a text (by its code points) and a truth value are ordered among their own kind, as [ordered] orders them.
     */
    protected abstract fun listOrder(x: String, y: String): String

    /** A SQL truth value [sql] as JSON's `true` or `false`, or null. */
    protected open fun boolJson(sql: String) = scalar(sql)

    /** What an order sorts the JSON value [json] by: JSON's null as SQL's, which comes last, as a graph engine orders null. */
    protected open fun sortKey(json: String) = nullIfJsonNull(json)

    /**
     * What an order sorts the JSON value [json] by where the statement leaves its kind open, a term after another: values of
     * several kinds as Cypher orders their kinds ([kindOrder]), null last, and those of one kind among themselves. As [sortKey]
     * where a store does not override it. Each store's JSON orders kinds otherwise, `jsonb` a number before a truth value and
     * Oracle's and SQLite's a number before a text, so each one's term is where the kind comes, then the value: Postgres's in one
     * key (drivine4j#307). A value the statement makes of one kind sorts by [sortKey] alone.
     */
    protected open fun openSortKey(json: String): List<String> = listOf(sortKey(json))

    /**
     * [openSortKey] of a value that may be JSON's null ([Value.Json.jsonNull]): JSON's null ties with SQL's, as Cypher has one
     * null, so a term after it decides their order (#500). Where a store's [openSortKey] does not tie them already, it says so.
     */
    protected open fun jsonNullSortKey(json: String): List<String> = openSortKey(json)

    /**
     * The JSON value [json], JSON's null read as SQL's, where rows are given by it to a `UNION` that compares them, and by default
     * where they are grouped or kept distinct ([groupedNull]): as [nullIfJsonNull],
     * but where a store binds a long value in a subquery there, which no store groups by, written out where it is read.
     */
    protected open fun comparedNull(json: String): String = nullIfJsonNull(json)

    /**
     * The JSON value [json] as rows are grouped or kept distinct by it, JSON's null and SQL's one: as [comparedNull], but where a
     * store makes them one more cheaply in a value that each row reads alike, as SQL's null read as JSON's, it says so (#500).
     */
    protected open fun groupedNull(json: String): String = comparedNull(json)

    /**
     * A whole number that fails the statement when it is worked out, with [message] and the SQL value [value] it names:
     * what a compiled statement does where Neo4j fails on a value it reads. No store works it out before a row that
     * needs it, even where [value] is a constant, as a store may work out a failing expression of constants alone. But
     * in a WHERE, one that reads nothing of a row is tested before any row on Postgres, which tests such a condition
     * once, first: as it does any expression that fails, such as `1 / 0`.
     */
    protected abstract fun failure(message: String, value: String): String

    /** Whether the JSON value [json] is a truth value, as the store tests it most cheaply. */
    protected open fun isTruth(json: String): String = "${typeOf(json)} = 'boolean'"

    /**
     * [failure], a whole number that fails the statement, where a JSON value is read: of the JSON type the store's `CASE` takes
     * beside one, and no more, as it is never worked out to a value. [scalar] would write it out again, where it tests for NaN.
     */
    protected open fun failed(failure: String): String = scalar(failure)

    /** [failure] of a [text] that is a SQL text already, which a store need not write as text again: see Oracle's. */
    protected open fun textFailure(message: String, text: String): String = failure(message, text)

    /**
     * [textFailure] of a [text] that may be of constants alone (written in the statement, or the kind of a key written), in a
     * `CASE` whose test reads [of], the value it fails for: a store whose planner may work out a failure of constants alone
     * before any row, as Postgres's does of one in a comparison it estimates, makes it read [of] too, so it is worked out
     * only for a row that takes it (drivine-cypher-spec#399).
     */
    protected open fun failureOf(message: String, text: String, of: String): String = textFailure(message, text)

    /**
     * [round] of [value], whose JSON [json] gives, or [value] itself where it is an infinity, as Neo4j rounds one, to any
     * places in range, by a precision and mode that are not null: on a store whose JSON holds the infinities, where its
     * SQL number, which [round] reads, holds none (Oracle's). There [round] is given the value to read as JSON bound where
     * it is long, so a round of a round doesn't write the value out twice at each level.
     */
    protected open fun infinitiesKept(value: Value, json: () -> String, round: (Value) -> Value.Json): Value.Json = round(value)

    /**
     * `keys()` of a JSON value whose kind is [kind] as text: [keysOf], its keys, where it is a map (a node's or a relationship's
     * properties are one), null where it is null, and otherwise a failure naming the kind, as Neo4j fails on a value
     * that is no map, node or relationship (drivine4j#669).
     */
    protected fun keysOrFailure(json: String, kind: String, keysOf: String) =
        "CASE WHEN ${tagKind(json)} IS NULL AND $kind = 'object' THEN $keysOf WHEN $kind <> 'null' THEN ${scalar(failure(KEYS_OF_NO_MAP, "COALESCE(${tagKind(json)}, $kind)"))} END"

    /** The key [key], a SQL text, as a map holds it: with one more `$` before it where it begins with one (see ValueLayout.escape). */
    protected fun escapedKey(key: String) = shared(key) { (k) -> "CASE WHEN SUBSTR($k, 1, 1) = '$' THEN '$' || $k ELSE $k END" }

    /** The key [key], a SQL text, as a map holds it, as the user wrote it: one `$` fewer where it begins with two (see ValueLayout.unescape). */
    protected fun unescapedKey(key: String) = "CASE WHEN SUBSTR($key, 1, 2) = '$$' THEN SUBSTR($key, 2) ELSE $key END"

    /** What an order sorts the JSON value [json] by where the statement makes it a text: as [sortKey], where that reads no tag apart. */
    protected open fun textSortKey(json: String) = sortKey(json)

    /** What an order sorts the JSON value [json] by where the statement makes it a list ([Value.Json.list]): as [sortKey] where the store orders lists as Cypher does. */
    protected open fun listSortKey(json: String) = sortKey(json)

    /** The terms an order sorts the JSON list [json] by, the first deciding: [listSortKey] alone, unless a store's key may tie where the lists differ. */
    protected open fun listSortKeys(json: String): List<String> = listOf(listSortKey(json))

    /** The term [term] of an `ORDER BY`, ascending or [descending]: null after every value ascending, and before them descending. */
    protected open fun orderTerm(term: String, descending: Boolean) = if (descending) "$term DESC" else term

    /** The whole number of times the SQL whole number [b] goes into [a], short of a fraction. */
    protected open fun wholeQuotient(a: String, b: String) = "trunc($a / $b)"

    /** The values [value] of a group, or of a query's rows ordered by [order], as a JSON list: empty where there are none. */
    protected abstract fun aggregateList(value: String, order: String? = null): String

    /** `collect`: the values [value] of a group that are not null, as a JSON list, in the [order] of the rows where they have one. */
    protected abstract fun collect(value: String, order: String?): String

    /**
     * The items of the JSON list [list] once each, where each is first: what `collect(DISTINCT …)` keeps of what a `WITH`
     * before it collected, for a store dedupes no aggregate in the query that makes it. Where [temporal], the statement makes its
     * list hold temporal values at any depth, and its items are read as [temporalElements] reads them. Where [numbers], an item
     * may be a number, which a store whose comparison of an item tells it apart from an equal one (SQLite's text, `1` and `1.0`;
     * Oracle's decimal, 1e-200 and 0) keeps once by its value, the first of its kind given (drivine-cypher-spec#315). Where
     * [containers], an item may be a list or a map that holds a number, which a store that keys one apart from its JSON (Oracle's,
     * drivine-cypher-spec#582) keeps once by the numbers' values; a store that keys such items by [numbers] reads that alone.
     */
    protected abstract fun distinctItems(list: String, temporal: Boolean = false, numbers: Boolean = false, containers: Boolean = false): String

    /**
     * The items of the JSON list [list] whose item in [identities], a list as long, is first among those equal to it, as
     * [distinctItems] finds them, each that is NaN kept ([bareNaN]): what `collect(DISTINCT …)` keeps of what holds a node or a
     * relationship, by its identity.
     * Worked out in one pass, where comparing each identity with those before it took seconds over a few thousand.
     */
    protected abstract fun firstOfEach(list: String, identities: String): String

    /**
     * `min` or `max` of the JSON values [value] of a group: of values of several kinds, as [kindOrder] orders them; of one
     * kind, as JSON orders them, or by [key] where there is one, what orders them.
     */
    protected abstract fun extreme(value: String, min: Boolean, key: String? = null): String

    /**
     * `sum` of the JSON values [json] of a group, [distinct] each once where it is `DISTINCT `: 0 where there are none.
     * A store whose numbers keep whether they are floats sums them as they are: a float where any is one, as in Cypher.
     */
    protected open fun sum(json: String, distinct: String) = scalar("COALESCE(sum($distinct${number(json)}), 0)")

    /**
     * [aggregate], a `sum` or an `avg` of the JSON values [json] of a group, or the statement failing by name where any of them is
     * not a number nor null: a store's sum adds the numbers alone, so it gave 0, and the average null, where Neo4j gives a duration
     * or fails (drivine-cypher-spec#281). A duration fails as not yet worked out (#282), any other kind as Neo4j fails it. The kinds
     * are told once, in one aggregate, so the test is read once a group.
     */
    private fun ofNumbers(json: String, aggregate: String): String {
        // A number, as most items are, is told by its kind alone: a tag's kind is read only of an item that is none.
        val kind = "max(CASE WHEN ${notNumber(json)} THEN CASE WHEN ${tagKind(json)} = '${Temporal.DURATION.function}' THEN 2 ELSE 1 END END)"
        return "CASE $kind WHEN 2 THEN ${scalar(failureOf(DURATION_SUM, "''", kind))} WHEN 1 THEN ${scalar(failureOf(NOT_SUMMED, "''", kind))} ELSE $aggregate END"
    }

    /** Whether the JSON value [json] is neither a number, as [number] reads one, nor null: what a `sum` passes by. */
    protected open fun notNumber(json: String): String = "(NOT ${isJsonNull(json)} AND ${number(json)} IS NULL)"

    /**
     * Whether the JSON number [json] is NaN, as the store holds one: null where it can be none, as the statement is given or works
     * out none and the store holds none. A duration made of a map with a field that is NaN is `PT0S`, as Neo4j makes it (#534).
     */
    protected open fun nanOf(json: String): String? = null

    /**
     * Whether the JSON number [json] is an infinity, either way, as the store holds one, or a float the store reads as no number,
     * past any duration's range: null where it can be none. Read only where [nanOf] is false. A duration made of a map with a field
     * that is one fails, as Neo4j fails it (#534).
     */
    protected open fun infiniteOf(json: String): String? = null

    /** `avg` of the JSON values [json] of a group, as [sum] adds them, as a float: null where there are none. */
    protected open fun avg(json: String, distinct: String) = scalar(float("avg($distinct${number(json)})"))

    /**
     * Whether a `sum` of the SQL numbers [numbers], [distinct] each once where it is `DISTINCT `, is past a long's
     * range (#339): on a store that sums integers exactly, the sum is a double there, as Neo4j's is. Neo4j goes on as a
     * double from the row where a long would overflow, so its answer follows the order the rows come in:
     * `[9223372036854775807, 1, -1]` is a double there, where the sum here, back in range, is a long. SQL keeps no
     * order, and the total is told by the sum the statement works out anyway, so no value is read again.
     */
    protected fun passesLong(numbers: String, distinct: String) =
        "sum($distinct$numbers) NOT BETWEEN ${Long.MIN_VALUE} AND ${Long.MAX_VALUE}"

    /**
     * Where the JSON [json]'s kind comes among the others, as Cypher orders values of several kinds: a map,
     * a list, a text, a truth value, then a number. JSON orders them otherwise on each store.
     */
    protected fun kindOrder(json: String): String = shared(json) { (x) ->
        "CASE ${typeOf(x)} WHEN 'object' THEN ${tagRank(x, "1")} WHEN 'array' THEN 2 WHEN 'string' THEN 3 WHEN 'boolean' THEN 4 WHEN 'number' THEN 5 END"
    }

    /**
     * Where the JSON object [x] comes among the kinds, as Cypher orders them, where it is a temporal value's tag: after the lists,
     * the moments and the times of day in [TAG_ORDER]'s order, then the durations, all before the texts, as `2.1` … `2.6`. [otherwise]
     * where it is no tag, a map.
     */
    protected fun tagRank(x: String, otherwise: String, rank: (Int) -> String = { "2.$it" }): String =
        "CASE ${tagKind(x)} ${TAG_ORDER.withIndex().joinToString(" ") { (i, kind) -> "WHEN '${kind.function}' THEN ${rank(i + 1)}" }} ELSE $otherwise END"

    /**
     * The JSON list of ids [ids] with each id the map `{[key]: id}`, a node's or a relationship's identity (see `identityOf`), and
     * null where the list is: by its text, so it reads no aggregate in a subquery, as Oracle reads none.
     */
    protected abstract fun idTokens(ids: String, key: String): String

    /** Where the kind of the JSON [json], an item of a list, comes among the others as Cypher orders them: as [kindOrder], null last. */
    protected fun itemRank(json: String): String = "COALESCE(${kindOrder(json)}, 6)"

    /**
     * `a + b` of the JSON values [a] and [b]: numbers added, lists joined, texts put together, and with [truths] a truth value
     * and a text too ([textSummed]). [given] is what the statement gives each as, where it does, or [MadeText] where it makes it
     * a text without giving it: see [summedText].
     */
    protected abstract fun add(a: String, b: String, given: Pair<Any?, Any?> = null to null, truths: Boolean = false): String

    /**
     * Whether `+` of two JSON values whose kinds are [x] and [y] (`number`, `string`, `boolean` …) puts them together as text: a
     * text beside a text, a number or a truth value, as Neo4j writes `'a' + true` (liberation-data/drivine-cypher-spec#341),
     * where a truth value beside a text gave null: where [truths], as [add] is told where a side may be one beside a side that
     * may be a text. Each kind is read once, as before; without [truths], the SQL is as it was.
     */
    protected fun textSummed(x: String, y: String, truths: Boolean) =
        if (truths) "$x || '+' || $y IN ('string+string', 'string+number', 'number+string', 'string+boolean', 'boolean+string')"
        else "$x IN ('string', 'number') AND $y IN ('string', 'number')"

    /** A side of a `+` the statement makes a text, or null, though it does not give it: see [Value.Json.text]. */
    protected object MadeText

    /**
     * The text the JSON [json], a side of a `+` that may put a number and a text together, is written as there: by [written],
     * as `toString` writes it, a float as Java writes a double. Where the statement gives it a number, [given], it is that
     * number's text, worked out here; and where it gives the other side, [other], a number, or this side a text, it is its own
     * text, [plain], for a side is put together with a number only where it is a text. So is a side the statement makes a
     * text ([MadeText]), as `'x' + toString(i)`. So only a side the statement gives or makes neither way, which may be a float,
     * is written as `toString` writes it, which is long: `c.name + 1` compiles as it did before floats were so written.
     * NaN and the infinities count as given neither way: Postgres binds them as texts, so a number may be added to one as text.
     */
    protected fun summedText(json: String, given: Any?, other: Any?, plain: (String) -> String, written: (String) -> String): String = when {
        isGivenNumber(given) -> literal(if (given is Double) org.drivine.cypher.json.jvmDoubleText(given) else given.toString())
        given is String || given === MadeText || isGivenNumber(other) -> plain(json)
        else -> written(json)
    }

    /** Whether [value], given by the statement, is a number JSON holds as one: NaN and the infinities it holds as none. */
    private fun isGivenNumber(value: Any?) = value is Long || value is Int || (value is Double && value.isFinite())

    /** `a op b` of the JSON numbers [a] and [b], as JSON: [operator] is `+`, `-`, `*` or `/`. */
    protected open fun arithmetic(a: String, b: String, operator: String): String = scalar("(${number(a)} $operator ${number(b)})")

    /** The remainder of the SQL numbers [a] and [b]. */
    protected abstract fun modulo(a: String, b: String): String

    /** `a % b` of the JSON numbers [a] and [b], as JSON, by [modulo]. */
    protected open fun remainder(a: String, b: String): String = scalar(modulo(number(a), number(b)))

    /** Whether the text [a] starts with the text [b]. */
    protected abstract fun startsWith(a: String, b: String): String

    /** Whether the text [a] ends with the text [b]. */
    protected abstract fun endsWith(a: String, b: String): String

    /** Whether the whole of the text [text] matches the regular expression [pattern], as `=~` matches it. */
    protected abstract fun matches(text: String, pattern: String): String

    /** `split`: the SQL text [text] cut at each [separator], a SQL text, as a JSON list of texts. */
    protected abstract fun split(text: String, separator: String): String

    /**
     * `replace`: the SQL text [text] with each [search] in it made [replacement]; [searchBytes] and [replacementBytes] are
     * how long they are in UTF-8, where the statement gives them.
     */
    protected open fun replaceText(text: String, search: String, replacement: String, searchBytes: Int? = null, replacementBytes: Int? = null) =
        "REPLACE($text, $search, $replacement)"

    /** The SQL text [text] cut at each character, as JSON: what [split] gives of an empty separator. */
    protected open fun characters(text: String): String = split(text, "''")

    /**
     * What `replace` gives where what to replace is the empty text, as JSON: the SQL text [text] with the SQL text
     * [replacement] before each of its characters and at its end, as Cypher's does. A store's own `REPLACE` gives the text
     * as it is. Null where either is.
     */
    protected abstract fun spaced(text: String, replacement: String): String

    /**
     * What `replace` gives of the SQL texts [text], [search] and [replacement], as JSON. A store's own `REPLACE` of the empty
     * text gives the text as it is, where Cypher's puts the replacement between its characters ([spaced]): which it is is
     * tested as the statement runs only where the statement doesn't give what to replace. See Oracle's, whose empty text is null.
     */
    protected open fun replaced(text: String, search: String, replacement: String, searchBytes: Int?, replacementBytes: Int?): String {
        fun replaced(t: String, s: String, r: String) = scalar(replaceText(t, s, r, searchBytes, replacementBytes))
        return when (searchBytes) {
            null -> shared(text, search, replacement) { (t, s, r) -> "CASE WHEN $s = '' THEN ${spaced(t, r)} ELSE ${replaced(t, s, r)} END" }
            0 -> spaced(text, replacement)
            else -> replaced(text, search, replacement)
        }
    }

    /** The SQL text [text], its characters backwards. */
    protected abstract fun reverseText(text: String): String

    /** The SQL text [text], its characters backwards, as JSON: see Oracle's, which reverses a text past 4,000 bytes otherwise. */
    protected open fun reversedText(text: String) = scalar(reverseText(text))

    /** The kind of the JSON [json] that `reverse()` is given, as [typeOf] gives it: see Oracle's, which reads a property's by its own path. */
    protected open fun reversedKind(json: String) = typeOf(json)

    /** Whether the text [a] holds the text [b]. */
    protected abstract fun containsText(a: String, b: String): String

    /** A function of one argument [json] whose SQL is the store's own: `size`, `toLower`, `head`…; null when there is none. */
    protected abstract fun function(name: String, json: String): String?

    /** The `OFFSET` and `LIMIT` of a query, each a SQL whole number or null. */
    protected abstract fun page(skip: String?, limit: String?): List<String>

    /**
     * Told, as a statement starts to compile, the most ids one of its lists of ids may hold ([mostIds]), null where a walk of
     * it has no bound: a store whose list has a limit holds them so that it fits (see Oracle's). By default, a list has none.
     */
    protected open fun idsAtMost(most: Long?) {}

    /** The list of ids holding only [id]. */
    protected abstract fun ids(id: String): String

    /** The lists of ids [lists], one after another. */
    protected abstract fun joinIds(lists: List<String>): String

    /** The JSON list of ids [json] as the store's list of ids, in its order: null where the JSON is. */
    protected abstract fun storeIds(json: String): String

    /** The list of no ids. */
    protected abstract val noIds: String

    /** Whether the id [id] is among the list of ids [list]. */
    protected abstract fun idIn(id: String, list: String): String

    /** Whether two lists of ids share an id. */
    protected abstract fun idsOverlap(a: String, b: String): String

    /** How many ids the list [list] holds, as JSON. */
    protected abstract fun idCount(list: String): String

    /** The ids of the list [list] as rows named [alias], whose id is [rowId] and whose place, counted from 1, [rowOrd], in its order. */
    protected abstract fun idRows(list: String, alias: String): String

    /** The id of the row named [alias] that [idRows] gives. */
    protected open fun rowId(alias: String) = "$alias.id"

    /** The place in its list, counted from 1, of the row named [alias] that [idRows] gives. */
    protected open fun rowOrd(alias: String) = "$alias.ord"

    /**
     * Whether a walk reads the row it is in: a condition of a quantified path pattern may then read a variable bound
     * outside it.
     */
    protected open val walksReadRow = true

    /** A walk of a variable-length relationship or a quantified path pattern: see [walk]. */
    protected abstract fun walk(walk: Walk): Walked

    /**
     * A walk from the node whose id is [from] to the one whose is [to], as rows named [name], to a depth from
     * [min] to [max] (any, if null). Each step takes the [hops] in turn, from the node the step is at, and meets
     * [conditions]: one hop for a variable-length relationship, a hop for each relationship of a quantified path
     * pattern's. A node the conditions read is the row [nodes] names, at its place among the hops' nodes: the
     * node the step is at first, then the far node of each hop. With [backwards] a walk of one hop is walked from
     * the pattern's later node. [seed], where there is one, is the condition the node walked from meets of its own,
     * over a node row.
     */
    protected class Walk(
        val from: String,
        val to: String,
        val name: String,
        val step: String,
        val hops: List<Hop>,
        val nodes: List<String?>,
        val min: Int,
        val max: Int?,
        val conditions: List<String>,
        val backwards: Boolean,
        val seed: ((String) -> String)?,
    ) {
        init {
            require(nodes.size == hops.size + 1) { "A walk's step has one node more than it has hops." }
            require(!backwards || hops.size == 1) { "A walk of more than one hop a step is walked forwards." }
        }

        /** A relationship a step takes, the row [edge], in [direction] from the node the step is at. */
        class Hop(val edge: String, val direction: RelationshipPattern.Direction)
    }

    /**
     * The condition that the relationship row [edge] leaves the node whose id is [at] in [direction], and the id of
     * the node it reaches.
     */
    protected fun leaves(edge: String, direction: RelationshipPattern.Direction, at: String): Pair<String, String> = when (direction) {
        RelationshipPattern.Direction.OUTGOING -> "$edge.src = $at" to "$edge.dst"
        RelationshipPattern.Direction.INCOMING -> "$edge.dst = $at" to "$edge.src"
        // Either way, and a relationship from a node to itself once: read from [bothWays], or with an OR.
        RelationshipPattern.Direction.EITHER ->
            if (undirectedBothWays) "$edge.a = $at AND ${selfLoopOnce(edge)}" to "$edge.b"
            else "($edge.src = $at OR $edge.dst = $at)" to "CASE WHEN $edge.src = $at THEN $edge.dst ELSE $edge.src END"
    }

    /**
     * Whether a relationship of either direction is read from [bothWays] and joined on equalities, or from the
     * relationship table with an OR across its two directions. Postgres and Oracle read it both ways round (#570).
     * SQLite plans the OR itself, probing the index on each end, and keeps it: see its compiler.
     */
    protected open val undirectedBothWays: Boolean = true

    /**
     * That the relationship type [type], a walk's step's, is [name]: an equality, as any relationship's type is tested.
     * SQLite's is a range: see its compiler.
     */
    protected open fun stepType(type: String, name: String): String = "$type = ${literal(name)}"

    /** The rows a relationship row of [direction] is read from: [bothWays] for either way where [undirectedBothWays], else the relationship table. */
    protected fun edgesFor(direction: RelationshipPattern.Direction): String =
        if (direction == RelationshipPattern.Direction.EITHER && undirectedBothWays) bothWays else edges

    /**
     * The relationship rows read both ways round, for a relationship of either direction: each row once with its ends
     * `a` and `b` as it is stored, `back` 0, and once the other way round, `back` 1. Its `src` and `dst` stay the stored
     * ones, so the relationship keeps the direction it was written in. A step then joins on `a` and `b` with
     * equalities, which a store can hash or index, where an OR across the two directions left Postgres comparing every
     * pair of nodes, and Oracle reading every relationship at each step of a walk. A step reads it with [selfLoopOnce].
     */
    protected val bothWays: String
        get() = "(SELECT eid, src, dst, type, props, src AS a, dst AS b, 0 AS back FROM $edges" +
            " UNION ALL SELECT eid, src, dst, type, props, dst AS a, src AS b, 1 AS back FROM $edges)"

    /**
     * That a row [edge] of [bothWays] is a relationship from a node to itself only once, read as it is stored. It is a
     * condition of the join, not a `WHERE` of the second half, for Postgres pushes a join's equality on `a` into the
     * halves, and reads each by its index, only where neither half has a `WHERE` of its own: with one, it read the
     * whole table twice at each step of a walk, ten times slower than the OR (#570).
     */
    protected fun selfLoopOnce(edge: String) = "($edge.back = 0 OR $edge.src <> $edge.dst)"

    /**
     * The joins of a walk's step from the node whose id is [at]: each hop's relationship, and each node a condition
     * reads. Gives them, the ids of the nodes the hops reach, in turn, and that no two relationships of the step are one.
     */
    protected fun steps(walk: Walk, at: String): Triple<List<String>, List<String>, List<String>> {
        val joins = mutableListOf<String>()
        val reached = mutableListOf<String>()
        walk.nodes.first()?.let { joins += "JOIN $nodes $it ON $it.nid = $at" }
        walk.hops.forEachIndexed { i, hop ->
            val (join, far) = leaves(hop.edge, hop.direction, reached.lastOrNull() ?: at)
            joins += "JOIN ${edgesFor(hop.direction)} ${hop.edge} ON $join"
            reached += far
            walk.nodes[i + 1]?.let { joins += "JOIN $nodes $it ON $it.nid = $far" }
        }
        val distinct = walk.hops.flatMapIndexed { i, a -> walk.hops.drop(i + 1).map { b -> "${a.edge}.eid <> ${b.edge}.eid" } }
        return Triple(joins, reached, distinct)
    }

    /**
     * What a walk is: its rows' [source], the [condition] that joins them to the pattern, the list of
     * the ids of the relationships each row took, [eids], and the list of the ids of the nodes it
     * reached after the pattern's earlier node, [nids], both in the pattern's order.
     */
    protected class Walked(val source: String, val condition: String, val eids: String, val nids: String)

    /** A test of a node's labels among a part's conditions: the entry of its `WHERE` at [at], that the labels [labels] hold each of [all]. */
    private class LabelTest(val at: Int, val labels: String, val all: List<String>)

    /**
     * `reduce`: the JSON list [list] folded from [initial], the JSON each step gives of the value so far and
     * the item, as [step] writes it, as JSON; null where the list is. [name] names what the fold reads from.
     * Where the step is worked out where it cannot read the row, it is [contextStep], which reads what the step
     * reads of the row, and the statement's parameters, from the JSON map [context] gives: asked for only there,
     * for a value such as a path is not JSON.
     */
    protected abstract fun reduce(
        name: String,
        initial: String,
        list: String,
        step: (accumulator: String, item: String) -> String,
        context: () -> String,
        contextStep: (accumulator: String, item: String, context: String) -> String,
    ): String

    /** The number of a row of a query, counted from 1 in the order the query gives its rows. */
    protected abstract val rowNumber: String

    /** `randomUUID()`: a new UUID, as SQL text in its usual form. */
    protected abstract fun uuid(): String

    /**
     * One of openCypher's functions of numbers, [name], one of [MATH_FUNCTIONS] or `atan2`, of [numbers], the store's
     * SQL numbers, as a SQL float: null where one is null. Neo4j works these out as Java's doubles, and gives NaN or
     * an infinity for some (`log(0)`, `sqrt(-1)`, `exp(1000)`, `cot(0)`), which JSON holds neither of: there, the store fails.
     */
    protected abstract fun math(name: String, numbers: List<String>): String

    /**
     * `round(x)`, and `round(x, 0)`: the SQL number [number] to a whole number, half toward +infinity, as Java's `Math.round`
     * rounds. Worked out in decimal: a store whose numbers are decimal takes this, one whose numbers are binary its own,
     * where 0.49999999999999994 + 0.5 is 1.
     */
    protected open fun roundWhole(number: String): String = "FLOOR($number + 0.5)"

    /** `round(x, p)` of two arguments: [number] to [precision] places, half away from zero, as SQL's `ROUND` rounds. */
    protected open fun roundPlaces(number: String, precision: String): String = "ROUND($number, $precision)"

    /** The sign of the SQL number [number]: 1, -1 or 0, as SQL's `SIGN` gives it, and null where it is null. */
    protected open fun signOf(number: String): String = "SIGN($number)"

    /**
     * `round(value, precision, mode)`: the SQL number [number] rounded to [precision] decimal places by [mode], as a SQL
     * number. Worked out in decimal, as Neo4j works it out with Java's `BigDecimal`, so 2.345 is halfway between 2.34 and
     * 2.35: a store whose numbers are decimal (`numeric`, `NUMBER`) takes this, one whose numbers are binary its own.
     */
    protected open fun roundTo(number: String, precision: String, mode: RoundingMode): String = shared(number, precision) { (n, p) ->
        val scale = "POWER(CAST(10 AS NUMERIC), $p)"
        val scaled = "(ABS($n) * $scale)"
        // Rounded as a magnitude, then given the number's sign: UP, DOWN and the HALF_ modes round toward or away from 0.
        val magnitude = when (mode) {
            RoundingMode.UP -> "CEIL($scaled)"
            RoundingMode.DOWN -> "FLOOR($scaled)"
            RoundingMode.HALF_UP -> "FLOOR($scaled + 0.5)"
            RoundingMode.HALF_DOWN -> "CEIL($scaled - 0.5)"
            RoundingMode.HALF_EVEN -> "CASE WHEN $scaled - FLOOR($scaled) = 0.5 THEN FLOOR($scaled) + MOD(FLOOR($scaled), 2) ELSE FLOOR($scaled + 0.5) END"
            RoundingMode.CEILING, RoundingMode.FLOOR, RoundingMode.UNNECESSARY -> null
        }
        when (mode) {
            RoundingMode.CEILING -> "(CEIL($n * $scale) / $scale)"
            RoundingMode.FLOOR -> "(FLOOR($n * $scale) / $scale)"
            else -> "(${signOf(n)} * $magnitude / $scale)"
        }
    }

    /**
     * Fails where a `CALL` returns or yields a variable of [returned] that is bound around it, in [bound], as Neo4j fails:
     * those of the query part it is in, and not those around a `CALL { … }` that it is in and that does not import them.
     * In a statement that writes, each variable the row holds, which a `CALL { … }` there sees whether it imports it or not.
     */
    private fun redeclared(returned: Collection<String>, bound: Collection<String>) {
        returned.firstOrNull { it in bound }?.let { throw CompilerException("The variable $it is bound already, so a CALL does not return or yield it, as in Cypher: name it with AS.") }
    }

    /** `right`: the last [count] characters of the SQL text [text], or all of it where it has fewer. */
    protected abstract fun rightText(text: String, count: String): String

    /** `range`: the whole numbers from [from] to [to], [step] apart, SQL numbers each, as a JSON list. */
    protected abstract fun range(from: String, to: String, step: String): String

    /** The store's SQL for temporal values, which [temporals] works openCypher's out of. */
    protected abstract val temporalSql: TemporalSql

    /**
     * The duration tag `duration.between` gives of the JSON tags [x] and [y], each read as the kind its tag names, with [unit]
     * `months`, `days` or `seconds` that of `duration.inMonths`, `inDays` or `inSeconds`: the body the store's function of
     * temporal arithmetic holds for them ([TemporalArithmeticFunction]), the SQL a statement writes inline where it knows
     * neither side's kind.
     */
    internal fun betweenOfTags(x: String, y: String, unit: String?): String =
        tagged(Temporal.DURATION, shared(y) { (b) -> shared(x) { (a) -> temporals.betweenTags(tagKind(a), tagText(a), tagKind(b), tagText(b), unit) } }).sql

    /** openCypher's temporal values: see [Temporals]. */
    private val temporals by lazy {
        // A failure where a temporal value's text is written is a text, as the text it stands in for is.
        Temporals(temporalSql, sharedList, { message, text -> "CAST(${textFailure(message, text)} AS ${temporalSql.textType})" }) { sharing }
    }

    // ----- A store's procedure, for a statement that writes -----

    /**
     * The statement that runs the procedure whose steps are [program], and gives the rows it returns, of one column. Its
     * variables are those the companion names ([PARAMS], [ROWS] …), [PARAMS] the object bound at [Parameters.OBJECT].
     * A store with a procedural language writes the steps in it: see [statements].
     */
    protected abstract fun procedure(program: List<ProcedureStep>): String

    /**
     * The steps [program] as the statements of a procedural language, each ending in `;`, indented by how deep in
     * loops and conditions it is, from [depth]: a loop over a query's rows is `FOR … IN (…) LOOP`, a value set into a
     * variable `SELECT … INTO …` or `… := …`, and the rows returned and a failure the store's own, [returnRows] and [raise].
     */
    protected fun statements(program: List<ProcedureStep>, depth: Int = 0): List<String> = program.flatMap { step ->
        fun line(text: String) = text.prependIndent("    ".repeat(depth))
        when (step) {
            is ProcedureStep.Select -> listOf(line("${planned("SELECT ${step.expression} INTO ${step.variable}${step.from}")};"))
            is ProcedureStep.Let -> listOf(line("${step.variable} := ${step.expression};"))
            is ProcedureStep.Loop ->
                listOf(line(if (step.multiline) "FOR ${step.record} IN (\n${indent(planned(step.query))}\n) LOOP" else "FOR ${step.record} IN (${planned(step.query)}) LOOP")) +
                    statements(step.body, depth + 1) + line("END LOOP;")
            is ProcedureStep.If -> listOf(line("IF ${step.condition} THEN")) + statements(step.body, depth + 1) + line("END IF;")
            is ProcedureStep.Raise -> listOf(line(raise(step.message)))
            is ProcedureStep.Execute -> listOf(line("${step.statement}${step.into?.let { " INTO $it" }.orEmpty()};"))
            is ProcedureStep.Kept -> listOf(line("${step.list} := ${emptyKept()};"))
            is ProcedureStep.Keep -> listOf(line(keep(step.list, step.item)))
            is ProcedureStep.Return -> returnRows(planned(step.query)).map(::line)
        }
    }

    /** The lists [program] keeps rows in, made by a [ProcedureStep.Kept]: each is declared, of the store's type for them, where it is one. */
    protected fun keptLists(program: List<ProcedureStep>): Set<String> = program.flatMapTo(linkedSetOf()) { step ->
        when (step) {
            is ProcedureStep.Kept -> setOf(step.list)
            is ProcedureStep.Loop -> keptLists(step.body)
            is ProcedureStep.If -> keptLists(step.body)
            else -> emptySet()
        }
    }

    /** A list of rows a write keeps, empty, in a procedural language: see [ProcedureStep.Kept]. */
    protected open fun emptyKept(): String = throw UnsupportedOperationException("This store writes its procedure in no procedural language.")

    /** The statement of a procedural language that keeps the JSON [item] after the rows of [list]: see [ProcedureStep.Keep]. */
    protected open fun keep(list: String, item: String): String = throw UnsupportedOperationException("This store writes its procedure in no procedural language.")

    /** The rows kept in [list], a list [ProcedureStep.Kept] made, as a JSON list. */
    protected abstract fun keptRows(list: String): String

    /** The statements of a procedural language that return the rows of the query [query], whose one column is `result`: see [statements]. */
    protected open fun returnRows(query: String): List<String> = throw UnsupportedOperationException("This store writes its procedure in no procedural language.")

    /** The statement of a procedural language that fails the procedure with [message]: see [statements]. */
    protected open fun raise(message: String): String = throw UnsupportedOperationException("This store writes its procedure in no procedural language.")

    /** The id at [key] of the JSON map [json], or with no key the id [json] is, as the store's id. */
    protected abstract fun idOf(json: String, key: String?): String

    /** The JSON list [list] with the JSON [item] after its items. */
    protected abstract fun appended(list: String, item: String): String

    /** The JSON map [json] without the entries whose values are null. */
    protected abstract fun stripNulls(json: String): String

    /** The JSON map [props] with the entries of [map] set over it, an entry whose value is null removing its key. */
    protected abstract fun merged(props: String, map: String): String

    /** The labels [labels], a JSON list, without [label]. */
    protected abstract fun withoutLabel(labels: String, label: String): String

    /** One statement's compilation: its parameters, and the names it gives its rows and columns. */
    private inner class Writer(val parameters: Parameters) {
        private var counter = 0

        private fun alias(prefix: String) = "$prefix${++counter}"

        /**
         * A query of a `UNION`'s rows, its columns [columns] of the rows [sql], named [q], in a query of its own that Oracle merges
         * into none (`NO_MERGE`), and one level up the keys [keys] works out of those columns, `<x>.<column>`, each named as it
         * names it: where it gives a list or a map to [view], read of a source of its own joined beside them, which works its
         * text out once for each row ([containerKeyView]). Worked out inside the rows, over the item's value, which Oracle merged
         * into each key, a key built the list's JSON again at each mention, and a `UNION` of 250,000 lists took three and a half
         * times as long as with its keys written out over its column (drivine-cypher-spec#587). Where the rows' query reads no
         * source, or reads a variable-length walk, or an item holds a subquery, the keys are written out over the result where
         * the rows are numbered, as before ([Projected.viewable]).
         */
        fun keyedRows(columns: String, sql: String, q: String, keys: (x: String, view: (String) -> String?) -> List<Pair<String, String>>): String {
            val x = alias("uk")
            val views = mutableListOf<String>()
            val keyed = keys(x) { json -> alias("gk").let { view -> containerKeyView(json, view)?.let { views += it; "$view.v" } } }
            val rows = "SELECT /*+ NO_MERGE */ $columns FROM (\n${indent(sql)}\n) $q"
            return (listOf("SELECT $x.*${keyed.joinToString("") { (key, name) -> ", $key AS $name" }}", "FROM (\n${indent(rows)}\n) $x") + views.map(::crossJoin)).joinToString("\n")
        }

        /**
         * Each column of a `WITH` that gives one row, by its name as the query after reads it (`w3.c1`), and that `WITH`'s query:
         * one whose items are each an aggregate or a value written or given, so it groups nothing, in a statement that only reads, and whose query
         * may be read again as it is, as it makes nothing anew, passes on no path, and reads the same rows each time it is read: it
         * keeps no first rows of an order that may tie, nor calls the store for a value made anew ([MAY_READ_OTHER_ROWS]). Every row read after it is read from its
         * one row, so a list in such a column is that row's whether read beside the row or again ([rereadsOneRowLists]).
         */
        private val oneRowColumns = mutableMapOf<String, String>()

        /** The variables made here for a randomUUID() made first, for each row: no variable of the statement's, though one may be quoted as named alike. */
        private val madeAnew = mutableSetOf<String>()

        /**
         * Whether the query compiled is a part of a `UNION` without ALL, whose rows are compared as a whole: there a value that may
         * be JSON's null ([Value.Json.jsonNull]) is given as SQL's, as Cypher has one null (#500).
         */
        var distinctParts = false

        /**
         * Whether such a part's rows are compared by their identity too, where they hold a node or a relationship ([rowIdentity]):
         * not in an `EXISTS { … }`, which keeps no row once.
         */
        var identifiedParts = false

        /** The places of the statement's columns it gives as compiling untyped gives them though compiled [typed]: see `union`. */
        var untagged: Set<Int> = emptySet()

        /** The queries given to compile, [query] and [procedure], whose names [hidden] keeps clear of, not yet in [queryTexts]. */
        private val queries = mutableListOf<Query>()

        /** Each text of the queries given to compile, as far as its first space ([textsIn]), gathered when [hidden] needs it. */
        private val queryTexts = mutableSetOf<String>()

        /**
         * Holds [query] among the [queries]: as [query] and [procedure] do, or first, for the queries of a `UNION` compiled one
         * by one, so a name made in one is named as no later one's variable is.
         */
        fun give(query: Query) {
            queries += query
        }

        /**
         * A variable named [prefix] and a number, new: named as no text of the statement's is, nor begins, so a variable quoted
         * alike, `` `#anew2` `` or `` `#anew2 row` ``, is not taken for it (#479). The counter moves past such a name only:
         * where none is quoted alike, the name is [alias]'s.
         */
        private fun hidden(prefix: String): String {
            if (queries.isNotEmpty()) {
                queries.forEach { textsIn(it, queryTexts) }
                queries.clear()
            }
            var name = alias(prefix)
            while (name in queryTexts) name = alias(prefix)
            return name
        }

        /** A variable of [madeAnew]'s, new, and no variable of the statement's: see [hidden]. */
        private fun anewVariable() = hidden(ANEW).also { madeAnew += it }

        fun query(query: Query): String = projected(query).sql

        /**
         * A fragment's nodes' labels, which the library knows, by the node's properties' column (its row's): an equality of such a
         * node's property with a value is then written as one in a pattern's properties is, with the index of that label
         * ([indexedOf]). By the row, not the variable: a variable bound again within the fragment, `ANY(n IN … WHERE n.k = 1)`,
         * is another node, of no labels known. Empty in a statement.
         */
        var labelsOf: Map<String, List<String>> = emptyMap()

        /**
         * The labels each of a fragment's rows, by its properties' column, must carry for its condition to hold: those of each
         * test an index answers that the condition's row must pass ([impliedLabels]), as [indexedOf] gives them.
         */
        val implied: MutableMap<String, MutableSet<String>> = mutableMapOf()

        /** How many conditions [conditioned] is compiling, one within another: 1 in a fragment's own. */
        private var conditions = 0

        /**
         * Whether the fragment is a condition: a value's or an order's subquery's `WHERE` is the first [conditions] counts, and
         * is no condition every row the library's query keeps passes, so [indexedOf] answers none of it.
         */
        var fragmentCondition = false

        /** [expression] in [scope] as the store's JSON, as a fragment's value: see [SqlFragment]. */
        fun valueJson(expression: Expression, scope: Map<String, Value>): String = comparable(json(expression(expression, scope)))

        /** The terms that sort by [expression] in [scope], as `ORDER BY` sorts by it: see [sortable]. */
        fun sortTerms(expression: Expression, scope: Map<String, Value>): List<String> = sortable(expression(expression, scope))

        /**
         * The property [expression] reads, where it is one of a fragment's node whose labels the library gave ([labelsOf]),
         * as a pattern's properties name it to an index: null in a statement, which names its own in its patterns. Asked only of
         * an `=` the row must pass to be kept, as a pattern's properties are: the index's test is null, not false, for a value
         * it doesn't hold (a list, a long text), which under a `NOT`, an `OR` or in a value would keep or drop the wrong rows. And
         * only of the fragment's own condition ([fragmentCondition]), not one within it ([conditions]): a subquery's or a quantifier's `WHERE` may stand
         * under a `NOT` or beside an `OR`, where its test of the index's label isn't one every row the fragment keeps passes,
         * and a library that reads it as one tests the label no more (drivine-cypher-spec#373).
         */
        private fun indexedOf(expression: Expression, value: Expression, scope: Map<String, Value>): IndexedProperty? {
            if (labelsOf.isEmpty() || !fragmentCondition || conditions != 1) return null
            val property = expression as? Expression.Property ?: return null
            val name = (property.subject as? Expression.Variable)?.name ?: return null
            val node = scope[name] as? Value.Node ?: return null
            val labels = labelsOf[node.props]?.takeIf { it.isNotEmpty() } ?: return null
            return IndexedProperty(node.props, property.key, labels, givenRowsScalar(value, scope))
        }

        /** [query], a statement that ends with `RETURN`, as that `RETURN` projects it: see [Projected.identity]. */
        fun projected(query: Query): Projected {
            give(query)
            var select = Select(emptyMap())
            for ((i, clause) in query.clauses.withIndex()) {
                if (clause is Clause.Return) return project(select, clause.projection, final = true, statement = true)
                select = read(select, clause, orderSeen = orderSeenAfter(query.clauses, i, seenAtEnd = true))
            }
            throw CompilerException("A Cypher statement ends with RETURN.")
        }

        // ----- Clauses -----

        /**
         * A reading clause over the rows [select] reads, and the rows the clauses after it read: a `WITH` is a query
         * of its own. [outer] is what a subquery reads from the row it is in. A `WITH *` alone where nothing is bound passes
         * on nothing, as Neo4j has it, and is left out: SQL has no query of no column (#472). Its `WHERE` is met on the rows it
         * reads, which hold what that reads; with `DISTINCT`, an order, `SKIP` or `LIMIT` it is refused, as it was.
         */
        private fun read(select: Select, clause: Clause, outer: Map<String, Value> = emptyMap(), orderSeen: Boolean = true, keysAfter: Boolean = true): Select = when (clause) {
            is Clause.Match -> match(select, clause)
            is Clause.Unwind -> anewBefore(select, listOf(clause.list), whole = true)
                ?.let { (made, read) -> made.also { unwind(it, clause.copy(list = read.single())) } } ?: select.also { unwind(it, clause) }
            is Clause.With ->
                if (clause.projection == Projection(false, true, emptyList(), emptyList(), null, null) && select.bound.keys.all { it in madeAnew }) {
                    clause.where?.let { filtered(select, it) } ?: select
                } else with(select, clause, outer, orderSeen = orderSeen, keysAfter = keysAfter)
            is Clause.Call -> anewCall(select, clause)
            is Clause.VectorSearch -> vectorSearch(select, clause)
            else -> error("${clause::class.simpleName} reads nothing")
        }

        /**
         * Whether the order of the rows the clause at [at] of [clauses] gives can be seen after it, so a `DISTINCT` there keeps
         * it ([project]): false only where the clauses after it are sure not to see it. A `MATCH` or an `UNWIND` passes the rows
         * on, as does a `WITH` that neither aggregates, orders nor pages. The first `WITH` or `RETURN` that aggregates sees the
         * order where it collects, and not where it only counts, sums, averages or takes the least or greatest; one that orders
         * or pages sees it. A plain `RETURN` at the end, or the end of [clauses], sees it as [seenAtEnd] has it: a statement's
         * rows are seen in order, an `EXISTS { … }`'s or a `COUNT { … }`'s are not. Any other clause, a `CALL` or a write among
         * them, sees it.
         */
        private fun orderSeenAfter(clauses: List<Clause>, at: Int, seenAtEnd: Boolean): Boolean {
            for (clause in clauses.drop(at + 1)) {
                val projection = when (clause) {
                    is Clause.Match, is Clause.Unwind -> continue
                    is Clause.With -> clause.projection
                    is Clause.Return -> clause.projection
                    else -> return true
                }
                if (projection.orderBy.isNotEmpty() || projection.skip != null || projection.limit != null) return true
                if (projection.items.any { contains(it.expression, ::isAggregate) }) {
                    return projection.items.any { item -> contains(item.expression) { isAggregate(it) && !isOrderBlind(it) } }
                }
                if (clause is Clause.Return) return seenAtEnd
            }
            return seenAtEnd
        }

        /**
         * The rows [select] reads kept where [where] holds; each randomUUID() it reads ([anew] tells one) made first, for each
         * row, as [anewBefore] makes it, then the condition over those rows.
         */
        private fun filtered(select: Select, where: Expression, anew: (Expression) -> Boolean = ::isAnew): Select {
            val (made, read) = anewBefore(select, listOf(where), whole = true, anew) ?: (select to listOf(where))
            return made.also { filter(it, read.single()) }
        }

        /** The condition [where] among those [select]'s rows meet, and each node it sets equal to another read by its key: see [readByKey]. */
        private fun filter(select: Select, where: Expression) {
            val (conditioned, tests) = joined(select) { if (guardable(select)) gathered { conditioned(where, select.scope) } else conditioned(where, select.scope) to emptyList() }
            val (sql, compared) = conditioned
            if (tests.isNotEmpty()) {
                // Each condition joined by `AND` keeps the row where it holds, or tests a kind that fails: a row one of them is false
                // for, though another fails, fails nothing, whichever is written first, as in Neo4j (#458, #493). Each is compiled again
                // for its own tests; the first compile is what the statement reads.
                val kept = conjuncts(where).map { conjunct ->
                    val (part, own) = gathered { condition(conjunct, select.scope) }
                    if (own.isEmpty()) part else "($part OR ${anyOf(own)})"
                }
                select.keptBy[select.where.size] = kept.joinToString(" AND ", "(", ")")
                guarded(select, tests)
            }
            select.where += sql
            compared.anchors.filterTo(anchored, select::bindsNode)
            readByKey(select, compared.pairs)
            keyedById(select, compared)
        }

        /**
         * Each node [select] binds whose id [compared] compares with a value, where the row must pass the comparison, tested for
         * its labels as [keyedLabels] tests a node read by its key; and each list an `UNWIND` of [select] reads ([Select.unwound])
         * whose item such an id is set equal to, planned as a few rows ([fewRows]). The key gives the one node, and on Oracle
         * (23.26) the test of a label the index over labels answers had `MATCH (n:L) WHERE id(n) = $id` read every node of `L`
         * through that index, and the key only as a filter on each; `UNWIND $ids AS i MATCH (n:L) WHERE id(n) = i` read it once
         * for each id: 183 ms for 100 ids over 8,000 nodes, growing with ids × nodes (drivine4j#580). A list a value is given as
         * is estimated at 8,168 rows, so with the label tested by its text Oracle read every node once, and joined them to the
         * ids by a hash of the key: 12 ms, where reading each by its key takes 1.5.
         */
        private fun keyedById(select: Select, compared: ComparedKeys) {
            for (key in compared.anchors.distinct()) if (select.labelled(key) != null) select.relabel(key, ::keyedLabels)
            for ((key, value) in compared.values) {
                if (!select.bindsNode(key)) continue
                select.unwound[value]?.let(::fewRows)?.let(select.hints::add)
            }
        }

        /**
         * The keys of the nodes found by more than a key equal to another's: by a label, properties, a relationship they end, or
         * their key compared with a value ([idEquality], [keyedIn]), each in the part that binds the node ([anchor]). Each key is
         * a column of its own query, so this holds them for the whole statement.
         */
        private val anchored = mutableSetOf<String>()

        /** The node whose key is [nid] found by more than its key, where [select] binds it: see [anchored]. */
        private fun anchor(select: Select, nid: String) {
            if (select.bindsNode(nid)) anchored += nid
        }

        /**
         * The keys of the nodes a pattern found after a `WITH` that groups its rows ([Select.afterGrouping]): a label a condition
         * tests of one is tested as its pattern's are, by [groupedLabels]. A node the `WITH` passed on is not among them.
         */
        private val grouped = mutableSetOf<String>()

        /**
         * Each node of [pairs], keys a condition [select]'s rows must pass sets equal (`a = b`, `id(a) = id(b)`), tested for
         * its labels as [keyedLabels] tests a node read by its key, where it is the later of the two [select] binds and tests
         * for labels, or the one of them it does where the other is [anchored]. On Oracle (23.26) the test of a label the index
         * over labels answers had `MATCH (a:Big) MATCH (b:Big) WHERE a = b` read that index for each row of `a`, and filter it on
         * the key, rather than read `b` by its primary key: 1.5 s over 4,000 nodes, growing with their square (#578). The earlier
         * node keeps its test, so the index still finds it; a node equal to one found by nothing else keeps its test too, as
         * there the index is the only way in: `MATCH (a) MATCH (b:Rare) WHERE a = b` would read every node for `b`. Either test
         * keeps the same rows: only the plan changes.
         *
         * The test is written again in place, not written so as it is first added, as it is added with its pattern, before the
         * `WHERE` that compares the keys is read; [Select.labelTest] keeps where it stands. A comparison under `NOT`, beside an
         * `OR`, or read as a value is no key the row is found by, and leaves the test as it is ([conjoining]).
         */
        private fun readByKey(select: Select, pairs: List<Pair<String, String>>) {
            for ((x, y) in pairs) {
                if (x == y) continue
                val (atX, atY) = select.labelled(x) to select.labelled(y)
                val keyed = when {
                    atX != null && atY != null -> if (atX > atY) x else y
                    atX != null -> x.takeIf { y in anchored }
                    atY != null -> y.takeIf { x in anchored }
                    else -> null
                } ?: continue
                select.relabel(keyed, ::keyedLabels)
            }
        }

        /**
         * The later of [from] and [to], the two ends of one relationship, where [select] binds and tests both for labels, tested for
         * its labels as [keyedLabels] tests a node read by its key: the edge gives its key. On Oracle (23.26) the test of a label
         * the index over labels answers had `MATCH (x:A)-[:R]->(y:B)` read one end's label, follow each edge, and read the index
         * over the other's label once for each, filtered on the edge's end: 1.3 s over 8,000 edges from 2,000 nodes of `A`,
         * growing with edges × nodes (drivine4j#581). The earlier end keeps its test, so the index still finds it, as
         * [readByKey] keeps the earlier of two nodes set equal. Where the later end's label is the rarer, that end is found by a
         * scan of the nodes, once, not through the index: the time is still linear. A walk of many relationships, or a
         * relationship from a node to itself, leaves the tests as they are. Where only the later end is given properties
         * ([given] says which), it is the one the pattern starts from best, and keeps its test, and the earlier is read by its key:
         * `MATCH (a:Big)<-[:R]-(x:Small {s: 7})` took 15 ms over 8,000 edges keyed the other way round, a scan of every node
         * for `x`, and 5 ms so; `MATCH (x:Small {s: 7})-[:R]->(a:Big)` takes 4.
         * An end found here with no variable, as `(:Person)`, counts as bound for this ([Select.labelled]), so is tested as it
         * would be named (#269).
         *
         * With [both], for a relationship of either direction read from both halves of a `UNION ALL` ([bothWays]), each end is
         * tested so: Oracle reads the halves first, and found the earlier end through the index once for each edge, 2.6 s over the
         * same 8,000 edges; with both read by their keys, 12 ms, and 14 ms where one end's label is rare.
         */
        private fun keyedEnd(select: Select, from: String, to: String, both: Boolean, given: Pair<Boolean, Boolean>) {
            if (from == to) return
            val (atFrom, atTo) = select.labelled(from) to select.labelled(to)
            if (atFrom == null || atTo == null) return
            val (later, earlier) = if (atFrom > atTo) from to to else to to from
            val laterGiven = if (later == from) given.first && !given.second else given.second && !given.first
            if (both) listOf(from, to).forEach { select.relabel(it, ::keyedLabels) }
            else select.relabel(if (laterGiven) earlier else later, ::keyedLabels)
        }

        /** The rows [select] reads with a UUID made for each, in a `WITH *` of its own, and its variable's name, which is no variable of the statement's: see `project`. */
        private fun seededRows(select: Select): Pair<Select, String> {
            val seed = anewVariable()
            val made = Projection(false, true, listOf(Projection.Item(Expression.Function("randomUUID", false, emptyList()), seed)), emptyList(), null, null)
            return with(select, Clause.With(made, null), select.scope.filterKeys { it !in select.bound }, apart = true) to seed
        }

        /**
         * A `CALL { … }` over the rows [select] reads; one whose query holds a randomUUID() ([holdsAnew]) first given a UUID
         * made for each row, in a `WITH *` of its own, which its query unwinds before its own clauses. A query that reads nothing
         * of the row it is joined to is worked out once for the statement, by each store, and every row was given the same
         * UUID (#412): so it reads the row. That UUID is no variable of the statement's: see `project`.
         */
        private fun anewCall(select: Select, call: Clause.Call): Select {
            if (!holdsAnew(call.query)) return select.also { call(it, call) }
            val (seeded, seed) = seededRows(select)
            // The variable its query unwinds the UUID to is no variable of the statement's either.
            val row = "$seed row".also { madeAnew += it }
            fun read(clauses: List<Clause>) = listOf(Clause.Unwind(Expression.ListLiteral(listOf(Expression.Variable(seed))), row)) + clauses
            val query = Query(read(call.query.clauses), call.query.unions.map { it.copy(clauses = read(it.clauses)) })
            return seeded.also { call(it, call.copy(query = query)) }
        }

        /** A `WITH`: a query of its own, which the rest of the statement reads from, as it reads [outer]. */
        private fun with(select: Select, clause: Clause.With, outer: Map<String, Value> = emptyMap(), apart: Boolean = false, orderSeen: Boolean = true, keysAfter: Boolean = true): Select {
            val (with, hidden) = having(clause)
            return withHaving(select, with, outer, apart, orderSeen, keysAfter).also { next -> hidden.forEach { next.bound.remove(it) } }
        }

        /**
         * A `WITH` that groups its rows, [with], as one that aggregates or is `DISTINCT` does, read as Neo4j reads its `WHERE`,
         * which filters the groups, as SQL's HAVING does (#497). Each aggregate the `WHERE` holds, outside a comprehension's or a
         * quantifier's own expressions, is made an item of the `WITH`, of its own where no item is that aggregate, named as no
         * variable is, and the `WHERE` reads that item. A key the `WITH` groups by, written there as the item is, before its name,
         * is read as that item, as in `WITH i AS j, count(*) AS c WHERE i > 1`; a variable an item is named after is that item,
         * in a larger expression too.
         * The items made are no variables of the statement's: the `WITH` is read, then they are left out of what it binds.
         * [with] as it is where it groups nothing, or has no `WHERE`.
         */
        private fun having(with: Clause.With): Pair<Clause.With, List<String>> {
            val where = with.where ?: return with to emptyList()
            val items = with.projection.items
            if (!with.projection.distinct && items.none { contains(it.expression, ::isAggregate) }) return with to emptyList()
            val names = items.map { it.name }.toSet()
            // Keys and aggregates compared as grouping compares them ([keyOf]): `TOUPPER(x)` is the key `toUpper(x)`.
            val keys = items.filter { !contains(it.expression, ::isAggregate) && variablesIn(it.expression).isNotEmpty() }.associate { keyOf(it.expression) to it.name }
            // An aggregate an item is already is read by that item's name.
            val aggregates = items.filter { isAggregate(it.expression) }.associate { keyOf(it.expression) to it.name }
            val lifted = linkedMapOf<Expression, Projection.Item>()
            val read = replaced(where) { part ->
                when {
                    // Named as no text of the statement's is, so an item quoted alike, `` `#having1` ``, stays the statement's (#479).
                    isAggregate(part) -> Expression.Variable(aggregates[keyOf(part)] ?: lifted.getOrPut(keyOf(part)) { Projection.Item(part, hidden("#having")) }.name)
                    // `WITH i + 10 AS i … WHERE i + 10 > 20` reads the item i, as Neo4j does: no key is read where an item is named.
                    variablesIn(part).any { it in names } -> if (part is Expression.Variable) part else null
                    else -> keys[keyOf(part)]?.let(Expression::Variable)
                }
            }
            if (read == where) return with to emptyList()
            val kept = with.projection.copy(items = items + lifted.values)
            return with.copy(projection = kept, where = read) to lifted.values.map { it.name }
        }

        /** A `WITH` [having] has read: see [with]. */
        private fun withHaving(select: Select, with: Clause.With, outer: Map<String, Value>, apart: Boolean, orderSeen: Boolean = true, keysAfter: Boolean = true): Select {
            val projected = project(select, with.projection, final = false, keysAfter = keysAfter, orderSeen = orderSeen)
            val name = alias("w")
            val next = Select(outer)
            next.walks = select.walks
            next.afterGrouping = select.afterGrouping || with.projection.distinct || with.projection.items.any { contains(it.expression, ::isAggregate) }
            // A value made anew for each row is one value however often the clauses after read it: see [once]. Kept apart
            // from the query that reads it, where that query must not have it merged in: see `casesFirst`.
            val anew = with.projection.items.any { item -> holdsAnew(item.expression) }
            val sql = if (anew) once(projected.sql) else projected.sql
            // A path it passes on is kept apart too: Oracle merged the WITH's query into the one that reads it, and the
            // subqueries that read a path's nodes and relationships by the ids in its columns read the first row's on every row (#537).
            val passesPath = projected.scope.values.any { it is Value.Path }
            // A costly value ([costly]) that a WITH the compiler makes to work it out first gives, or that each condition of the
            // WHERE reads: worked out once for each row, kept apart, not again in each place the query after reads it. A WITH of
            // the statement's own whose WHERE has a condition that reads none is not, so that condition is still met first, where
            // the planner would meet it, nor one whose WHERE reads none, so a LIMIT after it still works out the value only for
            // the rows it keeps.
            fun conditions(e: Expression): List<Expression> =
                if (e is Expression.Binary && e.operator == Operator.AND) conditions(e.left) + conditions(e.right) else listOf(e)
            val fence = (apart && (costly(projected.sql) || projected.costly.isNotEmpty())) ||
                with.where?.let { where -> conditions(where).all { condition -> variablesIn(condition).any { it in projected.costly } } } == true
            val kept = if (fence && !((apart || passesPath) && calledKeepsApart)) fenced(sql) else sql
            next.source("(\n${indent(if (apart || passesPath) called(kept) else kept)}\n) $name")
            // Rows an `UNWIND` read last are still read before what comes after a `WITH` of them: SQLite merges its query in.
            next.afterRows = select.afterRows?.let { name }
            projected.scope.forEach { (variable, value) -> next.bind(variable, value.columnsOf(name)) }
            val items = with.projection.items
            val oneRow = rereadsOneRowLists && !procedural && !with.projection.star && !anew && !passesPath && !apart && kept == sql && !MAY_READ_OTHER_ROWS.containsMatchIn(kept) &&
                // Each item an aggregate itself, or a value the statement writes or is given: an aggregate within an item may be a
                // subquery's own, and that item, like one a subquery's query reads the row in, a key the rows are grouped by.
                items.any { isAggregate(it.expression) } && items.all { isAggregate(it.expression) || isWritten(it.expression) }
            if (oneRow) projected.scope.keys.forEach { variable -> (next.scope[variable] as? Value.Json)?.let { oneRowColumns[it.sql] = kept } }
            // Kept apart, its columns hold the values worked out, which cost nothing more to read.
            if (!fence) projected.costly.forEach { item -> (next.scope[item] as? Value.Json)?.let { costlyColumns += it.sql } }
            passedGiven(select, with.projection, next)
            projected.order.forEach { (column, descending) -> next.order += "$name.$column" to descending }
            return with.where?.let { filtered(next, it) } ?: next
        }

        /**
         * What the statement gives that [projection], a `WITH`'s, passes on as it is, known as given in [next] too
         * ([unwoundGiven]): a variable bound to an item unwound from a list given, as `row` of `WITH row` or `WITH row AS r`,
         * or a parameter, as `WITH ${'$'}m AS m`, one row of it. A write of it is then tested as each row is written only where a
         * row given is no property, as one of the variable before the `WITH` is (drivine4j#820): a `WHERE` or a `LIMIT` that
         * leaves that row out still writes the others. A value the `WITH` works out, as `row.x` or `{a: row.a}`, is not known so.
         */
        private fun passedGiven(select: Select, projection: Projection, next: Select) {
            val passed = projection.items.map { it.expression to it.name } +
                if (projection.star) select.scope.keys.filter { key -> projection.items.none { it.name == key } }.map { Expression.Variable(it) to it } else emptyList()
            for ((expression, name) in passed) {
                val tree = when (expression) {
                    is Expression.Variable -> (select.scope[expression.name] as? Value.Json)?.let { unwoundGiven[it.sql] }
                    is Expression.Parameter -> parameterTree(expression.name)?.let { JsonNodeFactory.instance.arrayNode().add(it) }
                    else -> null
                } ?: continue
                (next.scope[name] as? Value.Json)?.let { unwoundGiven[it.sql] = tree }
            }
        }

        /**
         * A `MATCH` over the rows [select] reads. Each randomUUID() its condition reads is made for each row it finds, first
         * ([filtered]). An `OPTIONAL MATCH` finds its rows in a lateral query, which reads nothing of the row where its pattern
         * does not: Oracle and SQLite worked it out once for the statement, and kept every row's match or none (#412). There
         * each is read beside a UUID made first for the row ([seededRows], [seeded]), so the lateral query reads the row, then
         * made for each row it finds. A shortest path's condition is met where its paths are found, in a lateral query too,
         * which Postgres worked out once where each row joins the same two nodes: each is read beside the row's UUID there as
         * well, and made in the condition.
         */
        private fun match(select: Select, match: Clause.Match): Select {
            // In a statement that writes, the rows read so far are guarded before a pattern may leave some out (#493).
            guard(select)
            // A shortest path is the shortest of the paths that meet the WHERE, as Cypher finds it: the WHERE is met where they are found.
            val shortestWhere = match.where?.takeIf { match.patterns.last().shortest != null }
            val where = match.where.takeIf { shortestWhere == null }
            val seededFirst = match.where?.let(::holdsAnew) == true && (match.optional || shortestWhere != null)
            val (row, seed) = if (seededFirst) seededRows(select) else select to null
            val metByPaths = shortestWhere?.let { if (seed == null) it else seeded(it, seed, madeAnew, inBody = true) }
            if (!match.optional) {
                patterns(row, match.patterns, metByPaths)
                return where?.let { filtered(row, it) } ?: row
            }
            // What is found is read by a lateral query, joined to keep the row when it finds nothing.
            // In a statement that writes, the tests of kinds only the row tells that it reads are of the rows it is read for (#493).
            val (inner, kindTests) = guardedBy(row) {
                var inner = Select(row.scope).also { it.afterGrouping = row.afterGrouping }
                patterns(inner, match.patterns, metByPaths)
                where?.let { inner = if (seed == null) filtered(inner, it) else filtered(inner, seeded(it, seed, madeAnew, inBody = true)) { e -> isSeeded(e, madeAnew) } }
                guard(inner)
                inner
            }
            guarded(row, kindTests)
            val found = inner.bound.filterKeys { it !in row.scope && it !in madeAnew }
            if (found.isEmpty() && inner.sources.isEmpty()) return row
            val name = alias("o")
            // Each variable found under a name of its own: a variable may be called what SQL will not take.
            val named = found.entries.map { (variable, value) -> Triple(variable, value, alias("v")) }
            val columns = named.flatMap { (_, value, column) -> value.columns(column) }.ifEmpty { listOf("1 AS one") }
            val kinds = named.flatMap { (_, value, column) -> value.columnKinds(column) }.ifEmpty { listOf("one" to false) }
            val text = listOf(inner.head(columns.joinToString(", "))) + inner.from() + listOfNotNull(inner.whereClause())
            row.join(lateral(text.joinToString("\n"), name, optional = true, kinds))
            named.forEach { (variable, value, column) -> row.bind(variable, value.columnsOf(PENDING, column).laterally(name, kinds)) }
            return row
        }

        /**
         * The query a subquery is, for the row it is in, whose variables [scope] holds: its rows, or with no `RETURN`,
         * a row for each way its reading clauses are met. Its `UNION`'s rows are compared by identity too where [identified]
         * ([identifiedParts]): not for an `EXISTS { … }`, which keeps no row once.
         */
        private fun correlated(query: Query, scope: Map<String, Value>, what: String, identified: Boolean = true): String {
            if ((query.clauses + query.unions.flatMap { it.clauses }).any(::writes)) unsupported("A write in $what")
            if (query.unions.isNotEmpty()) {
                // Each query's rows as one value each, as a statement's are; without ALL, each once.
                val distinct = !query.unions.first().all
                val order = rowOrder
                try {
                    return comparingParts(distinct, identified = distinct && identified) {
                        val returns = (listOf(query.clauses) + query.unions.map { it.clauses }).map { (it.last() as Clause.Return).projection }
                        val projected = (listOf(query.clauses) + query.unions.map { it.clauses }).map { clauses ->
                            var select = Select(scope)
                            clauses.dropLast(1).forEachIndexed { i, clause -> select = read(select, clause, scope, orderSeenAfter(clauses, i, seenAtEnd = false)) }
                            project(select, (clauses.last() as Clause.Return).projection, final = true, orderSeen = false)
                        }
                        // Of one type in each query, compared or not (drivine4j#679).
                        val result = if (distinct) comparable(Value.Json("q.result", ordered = true)) else orderedJson("q.result")
                        // Compared by identity too, where a query's rows hold a node or a relationship, as a statement's are (drivine4j#213).
                        val identities = projected.any { it.identity } && comparedByProperties(returns, projected).isEmpty()
                        // Where an item may be a number that the store's comparison of the result tells apart from one equal to it
                        // ([unionKeys]), the rows are grouped by the keys a statement's UNION groups by, not compared by SQL's UNION,
                        // which kept SQLite's 1 apart from 1.0 and merged Oracle's 1e-200 with 0 (drivine-cypher-spec#315). Not in an
                        // EXISTS { … }, whose truth no row kept twice changes. Nothing reads which row of a group is given.
                        val items = returns.first().items.size
                        val numbers = (0 until items).map { i -> projected.any { it.numbers.getOrElse(i) { false } } }
                        val containers = (0 until items).map { i -> projected.any { it.containers.getOrElse(i) { false } } }
                        val keys = unionKeys("u.result", items, numbers, containers)
                        val byValue = distinct && identified && keys != listOf("u.result")
                        // Numbered by their keys ([unionNumbered]), the rows' keys are worked out of each query's columns, as
                        // columns of their own the numbering reads, as a statement's UNION's are ([Writer.keyedRows]).
                        val numbered = byValue && unionNumbered(containers)
                        val keyColumns = numbered && projected.all { it.viewable }
                        val parts = projected.joinToString(if (distinct && !byValue) "\nUNION\n" else "\nUNION ALL\n") { part ->
                            val identity = if (!identities) "" else ", ${if (part.identity) "q.identity" else result} AS identity"
                            if (!keyColumns) "SELECT $result AS result$identity FROM (\n${indent(part.sql)}\n) q"
                            else keyedRows("$result AS result$identity", part.sql, "q") { x, view ->
                                unionKeys("$x.result", items, numbers, containers, view).mapIndexed { k, key -> key to "k${k + 1}" }
                            }
                        }
                        // A store whose keys leave the result out reads it of its group ([unionResult]), or keeps any row of
                        // each group as it is ([unionNumbered]); no order is seen.
                        if (!byValue) parts
                        else if (numbered) {
                            val all = ((if (keyColumns) keys.indices.map { "u.k${it + 1}" } else keys) + listOfNotNull("u.identity".takeIf { identities })).joinToString(", ")
                            "SELECT d.result FROM (\n${indent("SELECT u.result, ROW_NUMBER() OVER (PARTITION BY $all ORDER BY NULL) AS rn FROM (\n${indent(parts)}\n) u")}\n) d\nWHERE d.rn = 1"
                        }
                        else "SELECT ${unionResult("u.result", null, numbers).let { if (it == "u.result") it else "$it AS result" }} FROM (\n${indent(parts)}\n) u\nGROUP BY ${(keys + listOfNotNull("u.identity".takeIf { identities })).joinToString(", ")}"
                    }
                } finally {
                    rowOrder = order
                }
            }
            val order = rowOrder
            try {
                var select = Select(scope)
                for ((i, clause) in query.clauses.withIndex()) {
                    if (clause is Clause.Return) return project(select, clause.projection, final = false, keysAfter = false, orderSeen = false).sql
                    select = read(select, clause, scope, orderSeenAfter(query.clauses, i, seenAtEnd = false))
                }
                guard(select)
                return (listOf(select.head("1")) + from(select) + listOfNotNull(select.whereClause())).joinToString("\n")
            } finally {
                rowOrder = order
            }
        }

        /** `CALL { … }`: a lateral query for each row, what it returns bound as variables of the row. */
        private fun call(select: Select, call: Clause.Call) {
            if (call.query.clauses.last() !is Clause.Return) unsupported("A CALL { … } that returns nothing")
            if (call.query.clauses.any(::writes)) unsupported("A write in CALL { … }")
            val order = rowOrder
            // In a statement that writes, the tests of kinds only the row tells that it reads are of the rows it is called for (#493).
            val (projected, kindTests) = guardedBy(select) {
                if (call.query.unions.isEmpty()) calledPart(select, call, call.query.clauses, null, distinct = false) else calledUnion(select, call)
            }
            guarded(select, kindTests)
            // Before it is joined, as rows it finds nothing for are ones Neo4j fails for too (#493).
            guard(select)
            rowOrder = order
            redeclared(projected.scope.keys, select.bound.keys)
            val name = alias("c")
            select.join(lateral(called(projected.sql), name, call.optional, projected.columns))
            projected.scope.forEach { (variable, value) ->
                val returned = value.laterally(name, projected.columns)
                // A value taken from a write's row is null where an OPTIONAL CALL finds nothing: it is read as the call returns it (#336).
                select.bind(variable, if (call.optional && returned is Value.Json) returned.copy(rowKeys = null, tagText = null, tagKey = null, inflight = null, inflightItems = null) else returned)
            }
            projected.order.forEach { (column, descending) -> select.order += lateralColumn(name, column, json = false) to descending }
        }

        /**
         * `CALL db.index.vector.queryNodes(index, k, vector) YIELD node, score`: the [Clause.VectorSearch.k] nodes of the index
         * nearest the vector, each joined to the row as its node and score, best first, its ties by the node's id (Neo4j's
         * order among ties is not stable). The candidates are the shared module's ([VectorSearch.candidates]), through the
         * index where the store has one, so what the clause's `WHERE` and the clauses after it filter are those k, as Neo4j
         * filters what its index found. A vector that is null, of another size than the index's or, measured by cosine, of
         * no length fails the statement, as Neo4j fails it: before it runs where the vector is written or given, and as it
         * runs otherwise.
         */
        private fun vectorSearch(select: Select, search: Clause.VectorSearch): Select {
            val index = vectorIndexes.firstOrNull { it.effectiveName == search.index }
                ?: throw CompilerException("The index '${search.index}' does not exist, as Neo4j says of a vector index the graph has not made.")
            redeclared(listOfNotNull(search.node, search.score), select.bound.keys)
            val k = neighbours(search.k)
            // A vector written or given is known before the statement runs, null among them, so it is checked now.
            val given = if (search.vector is Expression.Literal || search.vector is Expression.Parameter || searchGiven(search.vector) != null) {
                checkedVector(searchGiven(search.vector), index)
            } else null
            // A vector written in the statement is written as the store reads one; one given or worked out is checked as it runs.
            val vector = if (given != null && search.vector !is Expression.Parameter) writtenVector(given)
            else queryVector(json(expression(search.vector, select.scope)).sql, index)
            val request = VectorRequest(
                labels = listOf(index.label), property = index.property, similarity = index.similarity, topK = 1,
                size = index.dimensions, index = VectorIndex(dimensions = index.dimensions),
            )
            val candidates = VectorSearch.candidates(searchStore, graphName, request, vector, k)
            val name = alias("v")
            val columns = listOf("nid" to false, "labels" to true, "props" to true, "stamp" to false, "score" to false)
            // In a statement that writes, the rows read so far are guarded before it is joined, as rows it finds nothing for are ones
            // Neo4j fails for too (#493).
            guard(select)
            // The first rows of the select are the search's own; after others, a lateral join reads each row's, and a store reads
            // what such a join gives its own way ([lateralColumn]).
            val joined = select.sources.isNotEmpty()
            if (joined) select.join(lateral(candidates, name, optional = false, columns)) else select.source("(\n${indent(candidates)}\n) $name")
            fun column(column: String) = if (joined) lateralColumn(name, column, json = false) else "$name.$column"
            // The node is read from the candidates' own columns: a second join of the node table to them on nid loses a filter
            // on it on Oracle (see VectorSearch's ROW).
            search.node?.let { select.bind(it, Value.Node(column("nid"), column("labels"), column("props"), column("stamp"))) }
            val score = column("score")
            search.score?.let { select.bind(it, Value.Json(scalar(score))) }
            select.order += score to true
            select.order += column("nid") to false
            return search.where?.let { filtered(select, it) } ?: select
        }

        /**
         * The number of neighbours a vector search asks for: a whole number from 1 to 2147483647, written or given, as Neo4j
         * fails a search for any other (22N03) and refuses a float before it runs (22NB1).
         */
        private fun neighbours(k: Expression): String {
            val value = searchGiven(k)
            val whole = (value as? Number)?.takeIf { it is Long || it is Int || it is Short || it is Byte }?.toLong()
            return when {
                k !is Expression.Literal && k !is Expression.Parameter && !(k is Expression.Unary && value != null) ->
                    unsupported("A vector search whose number of neighbours is an expression")
                whole == null -> throw CompilerException("db.index.vector.queryNodes() takes a whole number of neighbours, not ${describedGiven(k, value)}, as in Neo4j.")
                whole !in 1..Int.MAX_VALUE -> throw CompilerException("db.index.vector.queryNodes() takes a number of neighbours from 1 to 2147483647, not $whole, as in Neo4j.")
                k is Expression.Parameter -> parameters.count(k.name)
                else -> whole.toString()
            }
        }

        /** The value [expression] is where it is written or given as a parameter, or null where the statement works it out. */
        private fun searchGiven(expression: Expression): Any? = when (expression) {
            is Expression.Literal -> expression.value
            is Expression.Parameter -> parameters.value(expression.name)
            is Expression.ListLiteral -> expression.items.map { searchGiven(it) ?: return null }
            is Expression.Unary -> (searchGiven(expression.operand) as? Number)?.takeIf { expression.operator == Expression.Unary.Operator.NEGATE }?.let {
                when (it) { is Long -> -it; is Int -> -it.toLong(); is Double -> -it; else -> null }
            }
            else -> null
        }

        /** [value], given for [expression], as a message names it. */
        private fun describedGiven(expression: Expression, value: Any?): String = when {
            value == null && expression is Expression.Parameter -> "\$${expression.name}, which is null"
            value == null -> "null"
            value is Number -> org.drivine.cypher.text.JavaText.of(value)
            value is String -> "'$value'"
            else -> "that"
        }

        /**
         * The query vector [value], written or given, refused as Neo4j fails it: null (22N06), not a list of numbers, of another
         * size than [index]'s (51N65), or of no length where the index measures by cosine (22NBG). A list given is any the
         * store binds as one ([CypherJson]): an array too, as a JVM caller gives an embedding, a `float[]`.
         */
        private fun checkedVector(value: Any?, index: VectorIndexSpec): List<Double> {
            val list = when (value) {
                is Iterable<*> -> value.toList()
                is Array<*> -> value.asList()
                is FloatArray -> value.asList()
                is DoubleArray -> value.asList()
                is IntArray -> value.asList()
                is LongArray -> value.asList()
                else -> null
            } ?: throw CompilerException("db.index.vector.queryNodes() takes its vector as a list of numbers, not ${if (value == null) "null" else "that"}, as in Neo4j.")
            val numbers = list.map { (it as? Number)?.toDouble() ?: throw CompilerException("db.index.vector.queryNodes() takes its vector as a list of numbers, as in Neo4j: its coordinates must be finite.") }
            if (numbers.any { !it.isFinite() }) throw CompilerException("db.index.vector.queryNodes() takes a vector whose coordinates are finite, as in Neo4j.")
            if (numbers.size != index.dimensions) {
                throw CompilerException("The index '${index.effectiveName}' is of vectors of ${index.dimensions} dimensions, and the query vector has ${numbers.size}, as Neo4j fails it.")
            }
            if (index.similarity == SimilarityFunction.COSINE && numbers.all { it == 0.0 }) {
                throw CompilerException("The index '${index.effectiveName}' measures by cosine, which a vector of no length has none of, as Neo4j fails it.")
            }
            return numbers
        }

        /**
         * One query of [call], [clauses], for the row [select] reads: its returned items in the order [names] lists
         * them, where a `UNION` names them so, and kept distinct with [distinct]. It sees only the variables of the row it
         * imports ([VariableKinds.imports]): any other name in it is a new variable, as in Cypher (#410). What its brackets
         * import it sees throughout, after a `WITH` that does not pass it on too, as Neo4j has it; what a leading `WITH`
         * imports is gone after one. A leading `WITH *` passes on what it imports ([starredImports]).
         */
        private fun calledPart(select: Select, call: Clause.Call, clauses: List<Clause>, names: List<String>?, distinct: Boolean): Projected {
            val imported = calledScope(call, clauses, select.scope)
            var inner = Select(imported)
            importsApart(imported, clauses)?.let { (source, imports) ->
                inner.source(source)
                imports.forEach { (variable, value) -> inner.bind(variable, value) }
            }
            val bracketed = call.imports != null || call.importsAll
            val outer = if (bracketed) imported else emptyMap()
            val reading = if (bracketed) clauses.dropLast(1) else starredImports(clauses.dropLast(1), imported.keys)
            reading.forEachIndexed { i, clause -> inner = read(inner, clause, outer, orderSeenAfter(reading + clauses.last(), i, seenAtEnd = true)) }
            val projection = (clauses.last() as Clause.Return).projection
            val items = names?.map { name -> projection.items.single { it.name == name } } ?: projection.items
            return project(inner, projection.copy(items = items, distinct = distinct || projection.distinct), final = false)
        }

        /**
         * The reading [clauses] of a `CALL { … }` without brackets, its leading `WITH *` naming each variable it [imports] in
         * place of its star (#472): those are no variables its query binds, so the star gave none of them, and was refused
         * where nothing else was bound. Not one the compiler made (see `anewCall`), which the statement never named. Where it
         * imports none, the `WITH` is as it was, and passes on nothing ([read]). With brackets, Neo4j's star gives none of what
         * they import, which the query sees throughout anyway, so their clauses are as they were.
         */
        private fun starredImports(clauses: List<Clause>, imports: Set<String>): List<Clause> {
            val leading = clauses.indexOfFirst { !(it is Clause.Unwind && it.variable in madeAnew) }
            val with = clauses.getOrNull(leading) as? Clause.With ?: return clauses
            val named = imports.filterNot { it in madeAnew }.sorted()
            if (!with.projection.star || named.isEmpty()) return clauses
            val items = named.filter { name -> with.projection.items.none { it.name == name } }.map { Projection.Item(Expression.Variable(it), it) }
            val replaced = with.copy(projection = with.projection.copy(star = false, items = items + with.projection.items))
            return clauses.subList(0, leading) + replaced + clauses.subList(leading + 1, clauses.size)
        }

        /**
         * The variables of the row, [scope], that the query [clauses] of [call] sees: those it imports ([VariableKinds.imports]),
         * and each the compiler made for it, whatever it imports. Those are no variables of the statement's: the UUID made for
         * each row that `anewCall` unwinds before the clauses, so a query holding a randomUUID() reads the row (#412). Imports
         * are read from the clauses after that `UNWIND`, as the statement wrote them, so a leading `WITH` imports still (#410).
         */
        private fun calledScope(call: Clause.Call, clauses: List<Clause>, scope: Map<String, Value>): Map<String, Value> {
            val written = clauses.dropWhile { it is Clause.Unwind && it.variable in madeAnew }
            val imports = VariableKinds.imports(call, written, scope.keys.filterNot { it in madeAnew })
            return scope.filterKeys { it in imports || it in madeAnew }
        }

        /**
         * Where the query [clauses] of a `CALL { … }` aggregates, the variables of the row it is in, [scope], read from a query
         * of no table of their own in the call's rows: that query, as a source, and the variables as read from it; null where
         * it aggregates nothing. Read from the row, a variable is of the row's query, not the call's: Postgres takes an aggregate
         * of it alone, `count(o)`, as one of the row's query, which it refuses in a FROM, and so does SQLite; Oracle's aggregate
         * reads a variable of an unwound row as null there, so `sum(i + o)` gave 0 (#368). Kept apart with [boundSelect], or
         * Oracle merges it back. Bound as the call's own, so a `WITH *` a projection works out first carries them: not a name
         * the call binds itself, as a CALL within it yields one, and not where its `RETURN` and each `WITH` is `*`, which would
         * return them: a `WITH` of named items before a `RETURN *` passes on only those, as it does without them.
         */
        private fun importsApart(scope: Map<String, Value>, clauses: List<Clause>): Pair<String, Map<String, Value>>? {
            val projections = clauses.mapNotNull { (it as? Clause.With)?.projection ?: (it as? Clause.Return)?.projection }
            if (projections.none { p -> (p.items.map { it.expression } + p.orderBy.map { it.expression }).any { contains(it, ::isAggregate) } }) return null
            if (projections.all { it.star }) return null
            val declared = clauses.flatMap { clause ->
                when (clause) {
                    is Clause.Unwind -> listOf(clause.variable)
                    is Clause.Call -> (listOf(clause.query.clauses) + clause.query.unions.map { it.clauses })
                        .flatMap { (it.last() as? Clause.Return)?.projection?.items.orEmpty().map { item -> item.name } }
                    else -> emptyList()
                }
            }.toSet()
            val named = scope.filterKeys { it !in declared }.entries.map { (variable, value) -> Triple(variable, value, alias("v")) }
            if (named.isEmpty()) return null
            val name = alias("i")
            val columns = named.flatMap { (_, value, column) -> value.columns(column) }
            return "(${boundSelect(columns.joinToString(", "))}) $name" to named.associate { (variable, value, column) -> variable to value.columnsOf(name, column) }
        }

        /**
         * [work], its parts of a `UNION` compared as a whole where [distinct] ([distinctParts]), and by identity too where
         * [identified] ([identifiedParts]), as it was after.
         */
        private fun <T> comparingParts(distinct: Boolean, identified: Boolean = distinct, work: () -> T): T {
            val was = distinctParts to identifiedParts
            distinctParts = distinct
            identifiedParts = identified
            try {
                return work()
            } finally {
                distinctParts = was.first
                identifiedParts = was.second
            }
        }

        /** A `UNION` in a `CALL { … }`: each query's rows, the same items of the same kinds, matched by name as Cypher matches them. */
        private fun calledUnion(select: Select, call: Clause.Call): Projected {
            val query = call.query
            val parts = listOf(query.clauses) + query.unions.map { it.clauses }
            if (query.unions.map { it.all }.distinct().size > 1) throw CompilerException("UNION and UNION ALL are not mixed in one statement, as in Cypher.")
            val returns = parts.map { it.last() as Clause.Return }
            if (returns.any { it.projection.orderBy.isNotEmpty() }) unsupported("An ORDER BY in a query of a UNION in CALL { … }")
            val names = returns.first().projection.items.map { it.name }
            if (returns.any { r -> r.projection.items.map { it.name }.toSet() != names.toSet() }) throw CompilerException("Each query of a UNION returns the same names, as in Cypher.")
            val distinct = !query.unions.first().all
            // Each query's columns alike: none carries number keys, which one query's value may have and another's not.
            val projected = comparingParts(distinct) { keyless { parts.map { calledPart(select, call, it, names, distinct) } } }
            if (projected.map { p -> p.scope.values.map { it::class } }.distinct().size > 1) unsupported("A UNION in CALL { … } whose queries return values of different kinds")
            // A map or a list that holds a node carries a column more, of its identity. Where one query's value has it and another's
            // has none, as `{x: c}` beside `{x: 1}`, the other gives its value as its identity, which it is, so their columns match
            // and what they return compares by identity, as on a graph engine (drivine4j#213). Where the other's may hold a node without
            // its identity, as `head(collect(n))` does, each gives its value as its identity, and it compares by its properties.
            val byProperties = comparedByProperties(returns.map { it.projection }, projected)
            val identified = projected.first().scope.keys.filter { variable -> projected.any { (it.scope.getValue(variable) as? Value.Json)?.identity != null } }
            // Of each such variable whose value [part] gives with no identity, the column its value is in, and that value.
            fun unidentified(part: Projected) = identified.mapNotNull { variable ->
                (part.scope.getValue(variable) as Value.Json).takeIf { it.identity == null }?.let { value ->
                    PENDING_COLUMN.find(value.sql)?.groupValues?.get(1)?.let { column -> variable to (column to value) }
                }
            }.toMap()
            // A value one query writes as JSON that keeps its keys' order ([Value.Json.ordered]), as Postgres's `json` of a list or a map
            // it builds, and another as it compares, Postgres's `jsonb`, is written as one that keeps them in each ([orderedJson]), so
            // the parts' columns are of one type (drivine4j#516). That is a cast on Postgres alone, where writing each as it compares
            // would be one on SQLite too, to its canonical text. Neo4j gives such a map's keys in an order of its own, which the spec
            // leaves unchecked. A UNION that compares its rows has its parts' values compared already, none of them ordered.
            val mixed = projected.first().scope.keys.filter { variable -> projected.map { (it.scope.getValue(variable) as? Value.Json)?.ordered }.distinct().size > 1 }
            // Each query's columns, and only those: a query's rows also carry what it orders them by, as an UNWIND's places, which
            // another query's need not (drivine4j#506).
            // Where a column may be a number that the store's comparison tells apart from one equal to it ([unionKeys]), the rows are
            // grouped by the keys a statement's UNION groups by, not compared by SQL's UNION, which kept SQLite's 1 apart from 1.0
            // and merged Oracle's 1e-200 with 0 (drivine-cypher-spec#315): each group gives its first row, by each part's place
            // and each row's in it, as [unionResult] reads it. Every other column is a key as it is.
            fun columnsWhere(test: (Value.Json) -> Boolean) = projected.first().scope.keys.filter { variable -> projected.any { (it.scope.getValue(variable) as? Value.Json)?.let(test) == true } }
                .mapNotNull { variable -> (projected.first().scope.getValue(variable) as? Value.Json)?.let { PENDING_COLUMN.find(it.sql)?.groupValues?.get(1) } }.toSet()
            val numberColumns = columnsWhere { it.keyedByValue() }
            // A column that may be a list or a map that holds a number, where the store keys its numbers so ([unionKeys]): the rows
            // are then numbered by their keys, each group's first kept as it is ([unionNumbered]).
            val containerColumns = columnsWhere { it.mayHoldNumberInside() }
            fun columnKeys(column: String, at: String = "u.$column", view: (String) -> String? = { null }) =
                if (column in containerColumns) unionKeys(at, 1, listOf(column in numberColumns), listOf(true), view)
                else if (column in numberColumns) unionKeys(at, 1, listOf(true)) else listOf(at)
            val numbered = distinct && unionNumbered(containerColumns.filter { columnKeys(it) != listOf("u.$it") }.map { true })
            // Numbered so, the keys of each column keyed by value are worked out of each query's columns, as columns of their own,
            // `<column>_k1`, …, which the numbering reads: Oracle allows no subquery in a `PARTITION BY` (ORA-22818), which such a
            // key may come to hold (drivine-cypher-spec#587). The same keys, of the same value ([keyedRows]); not where a query may
            // join no source beside its rows ([Projected.viewable]), whose keys are written out as before.
            val keyedColumns = if (!numbered || !projected.all { it.viewable }) emptySet()
                else projected.first().let { first -> returned(first).map { it.first } }.filter { columnKeys(it) != listOf("u.$it") }.toSet()
            val byValue = distinct && (numbered || numberColumns.any { unionKeys("u.$it", 1, listOf(true)) != listOf("u.$it") })
            val sql = projected.withIndex().joinToString(if (distinct && !byValue) "\nUNION\n" else "\nUNION ALL\n") { (i, part) ->
                val q = alias("q")
                val unordered = mixed.mapNotNull { variable ->
                    (part.scope.getValue(variable) as? Value.Json)?.takeUnless { it.ordered }?.let { PENDING_COLUMN.find(it.sql)?.groupValues?.get(1) }
                }.toSet()
                val plain = unidentified(part).values.toMap()
                // Of a variable compared by its properties, the identity column of a query whose value has one, and that value.
                val valued = byProperties.mapNotNull { variable ->
                    (part.scope.getValue(variable) as Value.Json).takeIf { it.identity != null }?.let { value ->
                        PENDING_COLUMN.find(value.sql)?.groupValues?.get(1)?.let { column -> "${column}_identity" to (column to value) }
                    }
                }.toMap()
                // A value a query carries in flight is made whole as it leaves it, so the parts' rows compare and read alike.
                val inflight = part.scope.values.mapNotNull { value -> (value as? Value.Json)?.inflight?.let { PENDING_COLUMN.find(it)?.groupValues?.get(1) } }.toSet()
                val columns = returned(part).flatMap { (column, _) ->
                    val valuedAs = valued[column]?.let { (named, value) -> "${comparable(Value.Json("$q.$named", ordered = value.ordered))} AS $column" }
                    val whole = if (column in inflight) "${completed("$q.$column")} AS $column" else null
                    listOf(valuedAs ?: whole ?: if (column in unordered) "${orderedJson("$q.$column")} AS $column" else "$q.$column") +
                        listOfNotNull(plain[column]?.let { "${comparable(Value.Json("$q.$column", ordered = it.ordered))} AS ${column}_identity" })
                }.joinToString(", ")
                val rows = "${if (byValue) "${i + 1} AS part, $rowNumber AS n, " else ""}$columns"
                if (keyedColumns.isEmpty()) "SELECT $rows FROM (\n${indent(part.sql)}\n) $q"
                else keyedRows(rows, part.sql, q) { x, view ->
                    returned(part).map { it.first }.filter { it in keyedColumns }.flatMap { column ->
                        columnKeys(column, "$x.$column", view).mapIndexed { k, key -> key to "${column}_k${k + 1}" }
                    }
                }
            }.let { parts ->
                if (!byValue) parts else {
                    val first = unidentified(projected.first()).values.map { it.first }.toSet()
                    val named = returned(projected.first()).flatMap { (column, _) -> listOf(column) + listOfNotNull("${column}_identity".takeIf { column in first }) }
                    val read = named.map { column ->
                        if (column !in numberColumns) "u.$column"
                        else unionResult("u.$column", "u.part, u.n", listOf(true)).let { if (it == "u.$column") it else "$it AS $column" }
                    }
                    val keys = named.flatMap { column -> if (column in keyedColumns) columnKeys(column).indices.map { "u.${column}_k${it + 1}" } else columnKeys(column) }
                    if (numbered) {
                        // Each group's first row, its columns as they are, numbered by its place: no JSON aggregated.
                        val rows = "SELECT u.*, ROW_NUMBER() OVER (PARTITION BY ${keys.joinToString(", ")} ORDER BY u.part, u.n) AS rn FROM (\n${indent(parts)}\n) u"
                        return@let "SELECT ${named.joinToString(", ") { "u.$it" }}, u.part * 1000000000.0 + u.n AS first_row FROM (\n${indent(rows)}\n) u\nWHERE u.rn = 1"
                    }
                    "SELECT ${read.joinToString(", ")}, MIN(u.part * 1000000000.0 + u.n) AS first_row FROM (\n${indent(parts)}\n) u\nGROUP BY ${keys.joinToString(", ")}"
                }
            }
            // A value is of a temporal kind where each query makes it of that one. It is at keys of a write's row ([Value.Json.rowKeys])
            // only where each query takes it from those: a property of it is read from the row there, which would read the first
            // query's value for every query's rows (#336). It is read from an unwound item ([Value.Json.fromList]) only where each
            // query reads it from one. Its kind is known only where each query writes it as a value of that one, and a parameter's kind
            // ([Value.Json.given]) only where each query gives it a value of that one (#451). It may be JSON's null
            // ([Value.Json.jsonNull]) where any query's may be, so that what reads it after compares that null and SQL's as one (#512).
            // It is a list ([Value.Json.list]) only where each query makes it one, so that an order sorts the others' numbers and
            // maps by their kinds, not as lists; and it holds no null ([Value.Json.flat]) only where each query's holds none. It keeps
            // its keys' order ([Value.Json.ordered]) where any query's does, as each is then written as one that does ([orderedJson]).
            // It is an integer the compiler makes ([Value.Json.integer]) only where each query's is: else a store that compares other
            // numbers by keys of their own would compare another query's float as JSON (drivine-cypher-spec#309).
            val first = unidentified(projected.first())
            val scope = projected.first().scope.mapValues { (variable, value) ->
                val all = projected.map { it.scope.getValue(variable) as? Value.Json }
                if (value !is Value.Json) value
                else value.copy(
                    ordered = all.any { it?.ordered == true }, inflightItems = null,
                    temporal = all.map { it?.temporal }.distinct().singleOrNull(), items = all.map { it?.items }.distinct().singleOrNull(),
                    rowKeys = all.map { it?.rowKeys }.distinct().singleOrNull(), fromList = all.all { it?.fromList == true },
                    itemItems = all.map { it?.itemItems }.distinct().singleOrNull(), temporals = all.any { it?.temporals == true },
                    entries = all.map { it?.entries }.distinct().singleOrNull(), itemEntries = all.map { it?.itemEntries }.distinct().singleOrNull(),
                    text = all.all { it?.text == true }, texts = all.all { it?.texts == true },
                    known = all.map { it?.known }.distinct().singleOrNull(), given = all.map { it?.given }.distinct().singleOrNull(), anyTyped = all.any { it?.anyTyped == true }, itemsKnown = unionItems(all.map { it?.itemsKnown }), jsonNull = all.any { it?.jsonNull == true },
                    truth = all.all { it?.truth == true }, planned = all.any { it?.planned == true }, itemsPlanned = all.any { it?.itemsPlanned == true },
                    list = all.all { it?.list == true }, itemLists = all.all { it?.itemLists == true }, flat = all.all { it?.flat == true },
                    integer = all.all { it?.integer == true },
                    // Its identity is the column beside it where any query gives one, the first query's own or its value's.
                    identity = if (variable in byProperties) null else value.identity ?: first[variable]?.let { (column, _) -> "$PENDING.${column}_identity" },
                    tagText = null, tagKey = null,
                )
            }
            val added = first.values.map { it.first }.toSet()
            val columns = returned(projected.first()).flatMap { column -> listOf(column) + listOfNotNull(("${column.first}_identity" to true).takeIf { column.first in added }) }
            return Projected(sql, scope, emptyList(), columns)
        }

        /** The columns of [part], a query of a `UNION` in `CALL { … }`, that carry what it returns: not those it orders its rows by. */
        private fun returned(part: Projected): List<Pair<String, Boolean>> {
            val order = part.order.map { it.first }.toSet()
            return part.columns.filterNot { it.first in order }
        }

        private fun unwind(select: Select, unwind: Clause.Unwind) {
            // A list or a map the list is, or holds, reads its members as an item's do (see [routes]): #670.
            // In a statement that writes, a test of a kind its list reads is of the rows before they are unwound, as one that
            // unwinds none may be one Neo4j fails for (#493).
            val (list, kindTests) = guardedBy(select) { if (routes(unwind.list)) item(unwind.list, select) else expression(unwind.list, select.scope) }
            guarded(select, kindTests)
            guard(select)
            val name = alias("u")
            // A list of nodes or relationships unwinds to them, as they are now, so a write reaches them; a null item is a null one.
            if (list is Value.Entities) {
                select.source(elements(list.ids, name))
                val row = alias(if (list.relationships) "e" else "n")
                if (list.relationships) {
                    select.join(keyJoin(edges, row, "eid", idOf(item(name), null)))
                    select.bind(unwind.variable, Value.Relationship("$row.eid", "$row.src", "$row.dst", "$row.type", "$row.props"))
                } else {
                    select.join(keyJoin(nodes, row, "nid", idOf(item(name), null)))
                    select.bind(unwind.variable, Value.Node("$row.nid", "$row.labels", "$row.props", "$row.stamp"))
                }
                select.order += itemNo(name) to false
                return
            }
            // A value that is no list is one row, and null no rows, as in Cypher. A list written with items in flight is unwound so.
            val inflight = (list as? Value.Json)?.inflightItems
            // As the store compares it, as the list is: Postgres's jsonb of its json, SQLite's canonical text of it.
            val items = shared(inflight?.let { comparable(json(list).copy(sql = it, inflight = null, inflightItems = null)) } ?: comparable(json(list))) { (x) ->
                "CASE WHEN ${typeOf(x)} = 'array' THEN $x WHEN NOT ${isJsonNull(x)} THEN ${comparable(Value.Json(jsonArray(listOf(x)), ordered = true))} END"
            }
            select.source(elementsOf(list, items, name))
            select.afterRows = name
            select.unwound[item(name)] = name
            givenTree(unwind.list)?.let { unwoundGiven[item(name)] = it }
            // An item of a list that holds no null holds none, nor is JSON's null; of a list of texts, or of a text, is a text. An item
            // of a list written whose every item is of one known kind is of that kind, as Neo4j types it.
            select.bind(
                unwind.variable,
                Value.Json(
                    if (inflight != null) completed(item(name)) else item(name), inflight = inflight?.let { item(name) },
                    temporal = itemsOf(list), anyTyped = itemAnyTyped(list) || itemEntriesOf(list) != null, items = itemItemsOf(list), entries = itemEntriesOf(list), temporals = itemTemporalsOf(list),
                    list = holdsLists(list), flat = isFlat(list),
                    text = holdsTexts(list) || isText(list), fromList = true, jsonNull = !isFlat(list),
                    known = itemsKind(unwind.list, select.scope),
                    itemsKnown = innerItems(unwind.list, select.scope),
                    planned = itemsPlannedAsAny(unwind.list, select.scope),
                ),
            )
            select.order += itemNo(name) to false
        }

        /**
         * The relationships one part of a pattern matched: one, its id [eids], or with [many] those a
         * variable-length relationship or a quantified path pattern walked, a list of ids. Of the [types] it
         * may have; [nodes] is the list of the ids of the nodes it reaches after the one it starts from.
         */
        private inner class Hop(val eids: String, val many: Boolean, val types: List<String>, val nodes: String) {
            /** That no relationship of this hop is one of [other]'s. */
            fun distinctFrom(other: Hop): String = when {
                !many && !other.many -> "$eids <> ${other.eids}"
                !many -> "NOT (${idIn(eids, other.eids)})"
                !other.many -> "NOT (${idIn(other.eids, eids)})"
                else -> "NOT (${idsOverlap(eids, other.eids)})"
            }
        }

        /**
         * [patterns] matched over the rows [select] reads, their relationships distinct from one another; [shortestWhere] is
         * met by the paths of the last, a shortest path, see [shortest]. With [probingEnds], as a `MERGE` reads its pattern for
         * each row of the loop that writes, each relationship is read by a probe of an end ([endProbe]), not joined by the
         * table's statistics.
         */
        private fun patterns(select: Select, patterns: List<Pattern>, shortestWhere: Expression? = null, probingEnds: Boolean = false) {
            val hops = mutableListOf<Hop>()
            patterns.forEachIndexed { i, pattern -> pattern(select, pattern, hops, shortestWhere.takeIf { i == patterns.lastIndex }, probingEnds) }
            for (i in hops.indices) for (j in i + 1 until hops.size) {
                val (a, b) = hops[i] to hops[j]
                // Relationships of types no relationship has both of cannot be one.
                if (a.types.isEmpty() || b.types.isEmpty() || a.types.intersect(b.types.toSet()).isNotEmpty()) select.where += a.distinctFrom(b)
            }
        }

        private fun pattern(select: Select, pattern: Pattern, hops: MutableList<Hop>, shortestWhere: Expression? = null, probingEnds: Boolean = false) {
            if (pattern.relationships.isNotEmpty()) select.related = true
            if (pattern.shortest != null) return shortest(select, pattern, shortestWhere)
            // A node bound before the pattern, or given properties, is where a walk starts best.
            val pinned = pattern.nodes.map { node -> node.properties != null || node.variable?.let { select.scope[it] } != null }
            val before = select.scope
            // A MERGE's read probes each relationship by its end toward the node the walk starts from: the first bound before
            // the pattern, else the first given properties, else the first. A bound one is taken before one given properties,
            // as the tag of `MATCH (n) MERGE (:Tag {k: 1})-[:R]->(n)`, the same for every row, gains a relationship at each:
            // probed by it, each row would read more than the last (drivine4j#663). A bound node the same for every row, as
            // `MATCH (c {k: 1}) UNWIND … MERGE (c)-[:R]->(:P {k: i})`'s, gains one too: the pattern does not say which varies.
            val toward = if (!probingEnds) 0 else pattern.nodes.indexOfFirst { node -> node.variable?.let { before[it] } != null }
                .takeIf { it >= 0 } ?: pinned.indexOf(true).coerceAtLeast(0)
            val bound = pattern.nodes.map { node ->
                val existing = node.variable?.let { select.scope[it] }
                val value = when (existing) {
                    is Value.Node -> existing
                    null -> {
                        val name = alias("n")
                        select.source("$nodes $name")
                        Value.Node("$name.nid", "$name.labels", "$name.props", "$name.stamp").also { value ->
                            node.variable?.let { select.bind(it, value) } ?: select.findsUnnamed(value.nid)
                            if (select.afterGrouping) grouped += value.nid
                        }
                    }
                    else -> throw CompilerException("${node.variable} is not a node, and is used as one in a pattern.")
                }
                if (node.labels.isNotEmpty()) {
                    val test = if (select.afterGrouping) groupedLabels(value.labels, node.labels) else hasLabels(value.labels, node.labels)
                    select.labelTest(value, node.labels, test)
                }
                node.properties?.let { properties ->
                    indexedEmitted = false
                    // Not after a WITH that groups: Oracle's index expression tests the labels as the index over them does,
                    // which crashed the session there (#601, see groupedLabels).
                    val matched = joined(select) { patternCondition(select) { propertiesMatch(value.props, properties, select.scope, if (select.afterGrouping) emptyList() else node.labels) } }
                    select.where += matched
                    if (indexedEmitted && node.labels.isNotEmpty() && select.labelled(value.nid) != null) {
                        select.relabel(value.nid, ::keyedLabels)
                        // An unwound list whose item is compared so is planned as a few rows, as one an id is set equal to is
                        // (keyedById): Oracle takes a JSON_TABLE to give 8,168, and hashed every node to them (#617).
                        for ((item, name) in select.unwound) if (item in matched) fewRows(name)?.let(select.hints::add)
                    }
                }
                if (node.labels.isNotEmpty() || node.properties != null) anchor(select, value.nid)
                value
            }
            pattern.relationships.forEachIndexed { i, relationship ->
                if (relationship.group != null) {
                    hops += quantified(select, relationship, bound[i].nid, bound[i + 1].nid, seed(pattern.nodes[i], before))
                    return@forEachIndexed
                }
                if (relationship.range != null) {
                    // Walked from its far node when only that one is pinned: the same relationships, read backwards.
                    hops += if (pinned[i + 1] && !pinned[i]) {
                        walk(select, relationship.reversed(), bound[i + 1].nid, bound[i].nid, backwards = true, seed(pattern.nodes[i + 1], before))
                    } else {
                        walk(select, relationship, bound[i].nid, bound[i + 1].nid, backwards = false, seed(pattern.nodes[i], before))
                    }
                    return@forEachIndexed
                }
                if (relationship.variable != null && select.scope[relationship.variable] != null) unsupported("A relationship variable bound before its pattern")
                val name = alias("e")
                val from = bound[i].nid
                val to = bound[i + 1].nid
                val rows = edgesFor(relationship.direction)
                // The end's columns of the rows read, of the near end and of the far one: the far one is probed where the
                // node the walk starts from ([toward]) is past this relationship, reached through it.
                val ends = when (relationship.direction) {
                    RelationshipPattern.Direction.OUTGOING -> "src" to "dst"
                    RelationshipPattern.Direction.INCOMING -> "dst" to "src"
                    RelationshipPattern.Direction.EITHER -> ("a" to "b").takeIf { undirectedBothWays }
                }
                val probe = ends?.takeIf { probingEnds }?.let { (near, far) ->
                    if (i < toward) endProbe(rows, name, far, to) else endProbe(rows, name, near, from)
                }
                if (probe != null) select.join(probe) else select.source("$rows $name")
                val value = Value.Relationship("$name.eid", "$name.src", "$name.dst", "$name.type", "$name.props")
                relationship.variable?.let { select.bind(it, value) }
                anchor(select, from)
                anchor(select, to)
                select.where += when (relationship.direction) {
                    RelationshipPattern.Direction.OUTGOING -> "${value.src} = $from AND ${value.dst} = $to"
                    RelationshipPattern.Direction.INCOMING -> "${value.dst} = $from AND ${value.src} = $to"
                    // Either way, and a relationship from a node to itself once: read from [bothWays], or with an OR.
                    RelationshipPattern.Direction.EITHER ->
                        if (undirectedBothWays) "$name.a = $from AND $name.b = $to AND ${selfLoopOnce(name)}"
                        else "((${value.src} = $from AND ${value.dst} = $to) OR (${value.dst} = $from AND ${value.src} = $to))"
                }
                types(value.type, relationship.types)?.let { select.where += it }
                relationship.properties?.let { select.where += patternCondition(select) { propertiesMatch(value.props, it, select.scope) } }
                keyedEnd(
                    select, from, to, both = relationship.direction == RelationshipPattern.Direction.EITHER && undirectedBothWays,
                    given = (pattern.nodes[i].properties != null) to (pattern.nodes[i + 1].properties != null),
                )
                hops += Hop(value.eid, false, relationship.types, ids(to))
            }
            pattern.variable?.let { variable ->
                val mine = hops.takeLast(pattern.relationships.size)
                val nids = joinIds(listOf(ids(bound.first().nid)) + mine.map { it.nodes })
                val eids = mine.map { if (it.many) it.eids else ids(it.eids) }.let { if (it.isEmpty()) noIds else joinIds(it) }
                select.bind(variable, Value.Path(nids, eids))
            }
        }

        /**
         * `shortestPath(…)` or `allShortestPaths(…)`: the pattern's paths for the row, found in a lateral query, of
         * which the shortest between each two nodes it joins is kept, or every one of the least length. Its
         * relationship is a walk, so a path of it takes no relationship twice, as Cypher's shortest path takes none.
         * The paths are those that meet [where], the `WHERE` of its `MATCH`, as Cypher's shortest path is the least of those.
         * Its relationship's variable bound before is refused, as Neo4j refuses it (its 42N66, drivine4j#427).
         */
        private fun shortest(select: Select, pattern: Pattern, where: Expression?) {
            val relationship = pattern.relationships.singleOrNull()
            if (relationship?.range == null || relationship.group != null) unsupported("A shortest path of anything but one variable-length relationship")
            relationship.variable?.takeIf { select.scope[it] != null }?.let {
                throw CompilerException("$it is bound already, and a shortest path walks no relationship bound before it, as in Neo4j.")
            }
            val inner = Select(select.scope).also { it.afterGrouping = select.afterGrouping }
            val hops = mutableListOf<Hop>()
            // Its ends named, to find the shortest between each two of them where they were not bound before it.
            val ends = listOf(pattern.nodes.first().variable ?: SHORTEST_FROM, pattern.nodes.last().variable ?: SHORTEST_TO)
            pattern(inner, pattern.copy(nodes = listOf(pattern.nodes.first().copy(variable = ends[0]), pattern.nodes.last().copy(variable = ends[1])), shortest = null), hops)
            where?.let { filter(inner, it) }
            guard(inner)
            val found = inner.bound.filterKeys { it !in select.scope && it !in setOf(SHORTEST_FROM, SHORTEST_TO) }.entries.map { (variable, value) -> Triple(variable, value, alias("v")) }
            val length = number(idCount(hops.single().eids))
            val (from, to) = ends.map { (inner.scope.getValue(it) as Value.Node).nid }
            val columns = found.flatMap { (_, value, column) -> value.columns(column) } + "$length AS len" + "$from AS from_nid" + "$to AS to_nid"
            val kinds = found.flatMap { (_, value, column) -> value.columnKinds(column) } + listOf("len" to false, "from_nid" to false, "to_nid" to false)
            val paths = (listOf(inner.head(columns.joinToString(", "))) + inner.from() + listOfNotNull(inner.whereClause())).joinToString("\n")
            val name = alias("sp")
            val s = alias("s")
            val text = when (pattern.shortest) {
                Pattern.Shortest.ONE -> {
                    val ranked = "SELECT $s.*, ROW_NUMBER() OVER (PARTITION BY $s.from_nid, $s.to_nid ORDER BY $s.len) AS k FROM (\n${indent(paths)}\n) $s"
                    "SELECT * FROM (\n${indent(ranked)}\n) ${alias("s")}\nWHERE k = 1"
                }
                // Every path as short as the shortest.
                else -> {
                    val least = "SELECT $s.*, MIN($s.len) OVER (PARTITION BY $s.from_nid, $s.to_nid) AS least FROM (\n${indent(paths)}\n) $s"
                    "SELECT * FROM (\n${indent(least)}\n) ${alias("s")}\nWHERE len = least"
                }
            }
            select.join(lateral(text, name, optional = false, kinds))
            found.forEach { (variable, value, column) -> select.bind(variable, value.columnsOf(PENDING, column).laterally(name, kinds)) }
        }

        /** That the relationship type [type] is one of [types], in a walk's [step] or not; null when any will do. */
        private fun types(type: String, types: List<String>, step: Boolean = false): String? = when (types.size) {
            0 -> null
            1 -> if (step) stepType(type, types.single()) else "$type = ${literal(types.single())}"
            else -> "$type IN (${types.joinToString(", ") { literal(it) }})"
        }

        /**
         * What the node [node] meets of its own, before a walk from it, over a node row: its labels, and its
         * properties where their values do not depend on a row. Null for a node bound before its pattern,
         * which is found where it was bound, or with nothing of its own to meet.
         */
        private fun seed(node: NodePattern, before: Map<String, Value>): ((String) -> String)? {
            if (node.variable?.let { before[it] } != null) return null
            val properties = node.properties?.takeIf { !contains(it) { e -> e is Expression.Variable || e is Expression.Property } }
            if (node.labels.isEmpty() && properties == null) return null
            return { row ->
                (listOfNotNull(node.labels.takeIf { it.isNotEmpty() }?.let { hasLabels("$row.labels", it) }) +
                    listOfNotNull(properties?.let { propertiesMatch("$row.props", it, before, node.labels) })).joinToString(" AND ")
            }
        }

        /**
         * A variable-length relationship, `-[:T*min..max]->`, from the node [from] to the node [to]: a walk
         * from [from] that takes a relationship no more than once, as Cypher takes it, to a depth from
         * `min` (1 if left out) to `max` (any if left out), its rows each way it reaches [to]. Walked
         * [backwards], from the pattern's later node, it keeps its nodes and relationships in the pattern's order.
         * Its variable bound before, a list of relationships that Neo4j walks as it is, is refused rather than bound again
         * to any walk (drivine4j#427), in a shortest path too, which walks through here.
         */
        private fun walk(select: Select, relationship: RelationshipPattern, from: String, to: String, backwards: Boolean, seed: ((String) -> String)?): Hop {
            if (relationship.variable != null && select.scope[relationship.variable] != null) unsupported("A relationship variable bound before its pattern")
            val range = relationship.range!!
            val edge = alias("e")
            val conditions = listOfNotNull(
                types("$edge.type", relationship.types, step = true),
                // Read in the walk's own query, so a test of a kind in it fails as it runs, as it is reached (#493).
                relationship.properties?.let { ungathered { propertiesMatch("$edge.props", it, select.scope) } },
            )
            val walked = walked(
                Walk(from, to, alias("p"), alias("w"), listOf(Walk.Hop(edge, relationship.direction)), listOf(null, null), range.min ?: 1, range.max, conditions, backwards, seed)
            )
            select.source(walked.source)
            select.walks = true
            select.where += walked.condition
            // A variable on it is the list of its relationships.
            relationship.variable?.let { select.bind(it, relationshipList(walked.eids)) }
            return Hop(walked.eids, true, relationship.types, walked.nids)
        }

        /**
         * A quantified path pattern, `((a)-[r:R]->(b) WHERE …){min,max}`, from the node [from] to the node [to]: a walk
         * whose each step is a repetition of the group's pattern, that takes a relationship no more than once, as a
         * walk of a variable-length relationship does. Each variable of the group is bound to the list of what it
         * matched in each repetition, in turn.
         */
        private fun quantified(select: Select, relationship: RelationshipPattern, from: String, to: String, seed: ((String) -> String)?): Hop {
            val group = relationship.group!!
            val inner = group.pattern
            val rows = inner.nodes.map { alias("n") }
            val links = inner.relationships.map { alias("e") }
            val scope = inner.nodes.zip(rows).mapNotNull { (node, row) ->
                node.variable?.let { it to Value.Node("$row.nid", "$row.labels", "$row.props", "$row.stamp") }
            } + inner.relationships.zip(links).mapNotNull { (relationship, edge) ->
                relationship.variable?.let { it to Value.Relationship("$edge.eid", "$edge.src", "$edge.dst", "$edge.type", "$edge.props") }
            }
            scope.groupBy({ it.first }).forEach { (variable, values) ->
                if (values.size > 1) unsupported("A variable named twice in a quantified path pattern")
                if (select.scope[variable] != null) throw CompilerException("$variable is bound outside the quantified path pattern that names it.")
            }
            val tests = inner.nodes.mapNotNull { it.properties } + inner.relationships.mapNotNull { it.properties } + listOfNotNull(group.where)
            val read = tests.flatMap(::variablesIn).toSet()
            // A subquery reads every variable, for [variablesIn] names none of a subquery's: as [evaluate] takes it.
            val subquery = tests.any(::holdsSubquery)
            if (!walksReadRow && read.any { select.scope[it] != null }) unsupported("On Oracle, a quantified path pattern that reads a variable from outside it")
            if (!walksReadRow && subquery && select.scope.isNotEmpty()) unsupported("On Oracle, a subquery in a quantified path pattern that may read a variable from outside it")
            val within = select.scope + scope
            val outer = stepping
            stepping = true
            // Read in the walk's own query, so a test of a kind in them fails as it runs, as it is reached (#493).
            val conditions = try {
                ungathered {
                    inner.nodes.zip(rows).flatMap { (node, row) ->
                        listOfNotNull(
                            node.labels.takeIf { it.isNotEmpty() }?.let { hasLabels("$row.labels", it) },
                            node.properties?.let { propertiesMatch("$row.props", it, within, node.labels) },
                        )
                    } + inner.relationships.zip(links).flatMap { (relationship, edge) ->
                        listOfNotNull(types("$edge.type", relationship.types, step = true), relationship.properties?.let { propertiesMatch("$edge.props", it, within) })
                    } + listOfNotNull(group.where?.let { condition(it, within) })
                }
            } finally {
                stepping = outer
            }
            // A node is joined to the step where a condition reads it.
            val joined = inner.nodes.zip(rows).map { (node, row) ->
                row.takeIf { (subquery && node.variable != null) || node.labels.isNotEmpty() || node.properties != null || node.variable in read }
            }
            val range = relationship.range!!
            val walked = walked(
                Walk(from, to, alias("p"), alias("w"), inner.relationships.zip(links).map { (r, edge) -> Walk.Hop(edge, r.direction) }, joined, range.min ?: 1, range.max, conditions, false, seed)
            )
            select.source(walked.source)
            select.walks = true
            select.where += walked.condition
            // The step's nodes and relationships, k of each a repetition, in turn: each variable is every k-th of them.
            val k = inner.relationships.size
            val nids = joinIds(listOf(ids(from), walked.nids))
            inner.nodes.forEachIndexed { i, node -> node.variable?.let { select.bind(it, Value.Entities(every(nids, i, k, k - i), relationships = false)) } }
            inner.relationships.forEachIndexed { i, r -> r.variable?.let { select.bind(it, Value.Entities(every(walked.eids, i, k, 0), relationships = true)) } }
            val types = inner.relationships.takeIf { rs -> rs.all { it.types.isNotEmpty() } }?.flatMap { it.types }?.distinct().orEmpty()
            return Hop(walked.eids, true, types, walked.nids)
        }

        /**
         * The ids of the store's list [list] from the one after the first [first], every [stride]-th, short of the last
         * [leave], as a JSON list in its order.
         */
        private fun every(list: String, first: Int, stride: Int, leave: Int): String {
            val u = alias("u")
            val v = alias("v")
            return "(SELECT ${comparable(Value.Json(aggregateList(scalar("$v.id"), "$v.ord"), ordered = true))} FROM (SELECT ${named(rowId(u), "id")}, ${named(rowOrd(u), "ord")}, COUNT(*) OVER () AS cnt FROM ${idRows(list, u)}) $v " +
                "WHERE $v.ord > $first AND MOD($v.ord - ${first + 1}, $stride) = 0 AND $v.ord <= $v.cnt - $leave)"
        }

        /** Whether a quantified path pattern's conditions are being compiled: what they hold is in its walk's step. */
        private var stepping = false

        /** [walk]'s rows. On Oracle, no walk is in another's step, for its recursive query holds no `WITH` of its own. */
        private fun walked(walk: Walk): Walked {
            if (!walksReadRow && stepping) unsupported("On Oracle, a variable-length relationship or quantified path pattern in a subquery of a quantified path pattern")
            return walk(walk)
        }

        /** The nodes whose ids are the store's list [nids], in its order: null where the list is. */
        private fun nodeList(nids: String): Value.Entities = Value.Entities(idList(nids), relationships = false)

        /** The relationships whose ids are the store's list [eids], in its order: null where the list is. */
        private fun relationshipList(eids: String): Value.Entities = Value.Entities(idList(eids), relationships = true)

        /** The store's list of ids [list] as a JSON list of them, in its order: null where the list is. */
        private fun idList(list: String): String {
            val u = alias("u")
            return "CASE WHEN $list IS NOT NULL THEN (SELECT ${comparable(Value.Json(aggregateList(scalar(rowId(u)), rowOrd(u)), ordered = true))} FROM ${idRows(list, u)}) END"
        }

        /**
         * The nodes or relationships [entities] lists, as a JSON list of their properties in its order, or with [tagged] of each
         * tagged as [output] gives it: null where the list is.
         */
        private fun entitiesJson(entities: Value.Entities, tagged: Boolean = false): String = entities.gathered?.takeUnless { tagged } ?: shared(entities.ids) { (ids) ->
            val u = alias("u")
            val row = alias(if (entities.relationships) "e" else "n")
            val (table, value) = if (entities.relationships) {
                val relationship = Value.Relationship("$row.eid", "$row.src", "$row.dst", "$row.type", "$row.props")
                edges to if (tagged) taggedRelationship(relationship) else json(relationship).sql
            } else {
                val node = Value.Node("$row.nid", "$row.labels", "$row.props", "$row.stamp")
                nodes to if (tagged) taggedNode(node) else json(node).sql
            }
            val id = if (entities.relationships) "eid" else "nid"
            "CASE WHEN $ids IS NOT NULL THEN (SELECT ${aggregateList(value, itemNo(u))} FROM ${elements(ids, u)} ${keyJoin(table, row, id, idOf(item(u), null))}) END"
        }

        /**
         * The node or the relationship at [at] in [entities]: its id read from the list, and its columns from its row,
         * so it is compared by its id as a node bound by a pattern is. Null where the list has no such item, or [at] is null.
         * Where [at] may be no integer ([tested]), it fails the statement as Neo4j fails a list indexed by a text, a float or a
         * truth value: SQLite read a text as 0 and a float or a truth value as an integer, and gave that item
         * (liberation-data/drivine-cypher-spec#232).
         */
        private fun entityAt(entities: Value.Entities, at: String, tested: Boolean): Value {
            val item = if (!tested) element(entities.ids, at) else shared(at) { (a) ->
                "CASE WHEN ${integral(a)} OR ${isJsonNull(a)} THEN ${element(entities.ids, a)} ELSE ${scalar(textFailure(TEXT_INDEX_OF_LIST, typeOf(a)))} END"
            }
            val id = idOf(item, null)
            val row = alias(if (entities.relationships) "e" else "n")
            fun column(name: String) = "(SELECT $row.$name FROM ${if (entities.relationships) edges else nodes} $row WHERE $row.${if (entities.relationships) "eid" else "nid"} = $id)"
            return if (entities.relationships) Value.Relationship(column("eid"), column("src"), column("dst"), column("type"), column("props"))
            else Value.Node(column("nid"), column("labels"), column("props"), column("stamp"))
        }

        /**
         * The rows of the list of ids [ids], as a `FROM` names them under [name], each joined to the row of its node or, of
         * [relationships], its relationship; and the item each row is, that node or relationship.
         */
        private fun entityItems(ids: String, relationships: Boolean, name: String): Pair<String, Value> {
            val row = alias(if (relationships) "e" else "n")
            return if (relationships) {
                "FROM ${elements(ids, name)} ${keyJoin(edges, row, "eid", idOf(item(name), null))}" to
                    Value.Relationship("$row.eid", "$row.src", "$row.dst", "$row.type", "$row.props")
            } else {
                "FROM ${elements(ids, name)} ${keyJoin(nodes, row, "nid", idOf(item(name), null))}" to
                    Value.Node("$row.nid", "$row.labels", "$row.props", "$row.stamp")
            }
        }

        /** A list comprehension over a list of values, its projection read as [member] reads one where [routed]. */
        private fun listComprehension(comprehension: Expression.ListComprehension, listed: Value, scope: Map<String, Value>, routed: Boolean): Value {
            val list = rowItems(listed, comparable(json(listed)))
            val name = alias("x")
            val inner = scope + (
                comprehension.variable to
                    Value.Json(
                        item(name), temporal = itemsOf(listed), anyTyped = itemAnyTyped(listed), items = itemItemsOf(listed), temporals = itemTemporalsOf(listed), list = holdsLists(listed),
                        known = itemsKind(comprehension.list, scope),
                    )
                )
            // In a statement that writes, where tests of kinds are gathered, those of its items' (#493): its condition's of each item,
            // its projection's of each item the condition keeps.
            var projectionTests = emptyList<String>()
            var conditionTests = emptyList<String>()
            fun <T> tested(body: () -> T, tests: (List<String>) -> Unit): T = if (kindErrors == null) body() else gathered(body).let { (value, gathered) -> tests(gathered); value }
            val projected = comprehension.projection?.let { tested({ member(it, inner, routed) }) { projectionTests = it } }
            val projection = projected?.let { json(it).sql } ?: item(name)
            val condition = comprehension.where?.let { tested({ condition(it, inner) }) { conditionTests = it } }
            val filter = condition?.let { " WHERE $it" }.orEmpty()
            if (projectionTests.isNotEmpty() || conditionTests.isNotEmpty()) {
                val failing = listOfNotNull(
                    conditionTests.ifEmpty { null }?.let(::anyOf),
                    projectionTests.ifEmpty { null }?.let { "(${condition?.let(::truly) ?: "1 = 1"} AND ${anyOf(it)})" },
                )
                kindErrors!! += "EXISTS (${predicateQuery("SELECT 1 FROM ${elementsOf(listed, list, name)} WHERE ${failing.joinToString(" OR ")}")})"
            }
            // Of null, null, as in Cypher, and not an empty list.
            return Value.Json(
                overItems(
                    listed,
                    shared(list) { (items) ->
                        "CASE WHEN NOT ${isJsonNull(items)} THEN (SELECT ${aggregateList(projection, itemNo(name))} FROM ${elementsOf(listed, items, name)}$filter) END"
                    },
                    truth = false, comprehension.list, scope,
                ),
                ordered = true,
                items = if (projected != null) (projected as? Value.Json)?.temporal else itemsOf(listed),
                anyTyped = if (projected != null) itemAnyTyped(projected) else itemAnyTyped(listed),
                itemItems = if (projected != null) itemsOf(projected) else itemItemsOf(listed),
                temporals = if (projected != null) hasTemporals(projected) else holdsTemporals(listed),
                list = true,
                itemLists = projected?.let(::isList) ?: holdsLists(listed),
            )
        }

        /**
         * A list comprehension over a list of nodes or relationships: each item is the node or the relationship, and
         * what it keeps of them, with no projection or one of nodes or relationships, is a list of them. Its projection is
         * read as [member] reads one where [routed].
         */
        private fun entityComprehension(comprehension: Expression.ListComprehension, listed: Value.Entities, scope: Map<String, Value>, routed: Boolean): Value {
            val name = alias("x")
            var kind: Value? = null
            val list = bindsUngathered(listed.ids) { (ids) ->
                val (from, item) = entityItems(ids, listed.relationships, name)
                val inner = scope + (comprehension.variable to item)
                // In a statement that writes, the tests of kinds its items read, any item's, strictly (#493).
                val (projected, filter) = itemsTested(from) {
                    (comprehension.projection?.let { member(it, inner, routed) } ?: item) to comprehension.where?.let { " WHERE ${condition(it, inner)}" }.orEmpty()
                }
                kind = projected
                val value = when (projected) {
                    is Value.Node -> scalar(projected.nid)
                    is Value.Relationship -> scalar(projected.eid)
                    else -> json(projected).sql
                }
                // Of null, null, as in Cypher, and not an empty list.
                "CASE WHEN $ids IS NOT NULL THEN (SELECT ${aggregateList(value, itemNo(name))} $from$filter) END"
            }
            return when (val projected = kind) {
                is Value.Node -> Value.Entities(comparable(Value.Json(list, ordered = true)), false)
                is Value.Relationship -> Value.Entities(comparable(Value.Json(list, ordered = true)), true)
                else -> Value.Json(
                    list, ordered = true, items = (projected as? Value.Json)?.temporal, anyTyped = projected?.let(::itemAnyTyped) == true, itemItems = projected?.let(::itemsOf), list = true,
                    itemLists = projected?.let(::isList) == true, temporals = projected?.let(::hasTemporals) == true,
                )
            }
        }

        private fun RelationshipPattern.reversed() = copy(
            direction = when (direction) {
                RelationshipPattern.Direction.OUTGOING -> RelationshipPattern.Direction.INCOMING
                RelationshipPattern.Direction.INCOMING -> RelationshipPattern.Direction.OUTGOING
                RelationshipPattern.Direction.EITHER -> RelationshipPattern.Direction.EITHER
            }
        )

        /**
         * A pattern's properties: each key equal to its value. [labels] are its node's, where it is a node. A parameter's map is
         * refused, as Neo4j refuses it in a pattern it matches: only CREATE takes one, and CREATE makes its pattern elsewhere.
         */
        private fun propertiesMatch(props: String, properties: Expression, scope: Map<String, Value>, labels: List<String> = emptyList()): String = when (properties) {
            is Expression.MapLiteral -> properties.entries.joinToString(" AND ") { (key, value) ->
                // A property holds no null, as a graph engine stores none in a list.
                val compiled = expression(value, scope)
                equality(
                    Value.Json(propertyOf(props, key), flat = true), compiled, value, scalar(value, scope) || isFlat(compiled),
                    // Not [scalar]: a text the statement works out may be one the index doesn't hold ([indexHolds]). Not for a
                    // fragment's row, whose pattern is within a subquery, which may stand under a `NOT` ([indexedOf]).
                    of = if (props in labelsOf) null else IndexedProperty(props, key, labels, givenRowsScalar(value, scope)),
                    joins = props !in labelsOf,
                )
            }
            is Expression.Parameter -> throw CompilerException(
                "A parameter's map gives a pattern its properties only in CREATE, as in Cypher: match each one, as in " +
                    "MATCH (n) WHERE n.k = \$${properties.name}.k, or (n {k: \$${properties.name}.k}).",
            )
            else -> error("A pattern's properties are a map or a parameter, not $properties.")
        }

        // ----- A statement that writes -----

        /** The procedure's steps, in order: the steps of each loop and condition being written within it, innermost last. */
        private val blocks = ArrayDeque<MutableList<ProcedureStep>>().apply { addLast(mutableListOf()) }

        /** The variables a row holds, and what each is: what [ROWS] and [ROW] carry from clause to clause. */
        private val kinds = linkedMapOf<String, Kind>()

        /** The value each variable of [Kind.VALUE] was when a row was carried: it is read again of the kinds that value was of. */
        private val carried = hashMapOf<String, Value.Json>()

        /** The key each variable is held at in a row: a name of the compiler's, so any variable's name will do. */
        private val keys = hashMapOf<String, String>()

        /** The rows the last write left, as read from [ROWS], and how much was read of them then: nothing more is there to carry. */
        private var unread: Pair<Select, Int>? = null

        /**
         * Whether a `DELETE` is written already: each node or relationship read from the rows after it may be one it deleted, and
         * is bound so a read of it can tell ([Value.Node.deletable]), as Neo4j fails a read of its properties (drivine4j#420).
         */
        private var deleted = false

        /**
         * Whether a row holds the type of each relationship beside its id, at [typeKey]: in a statement that deletes, and reads
         * `type()` or returns, so the type of one deleted is still read after its row is gone, by whatever name a `WITH` gives
         * it after, and given where it is returned (drivine4j#427). No other row holds it.
         */
        private var holdsTypes = false

        /** The steps of the procedure [query] is: its reads, a loop over its rows for each write, and what it returns. */
        fun procedure(query: Query): List<ProcedureStep> {
            give(query)
            holdsTypes = typesRead(query)
            checking = true
            var select = Select(emptyMap())
            val clauses = creates(query.clauses)
            clauses.forEachIndexed { i, clause ->
                when {
                    clause is Clause.Return -> step(ProcedureStep.Return(project(select, clause.projection, final = true, statement = true).sql))
                    clause is Clause.Delete && i == clauses.lastIndex && deleteMatched(select, clause) -> Unit
                    else -> select = next(select, clause, orderSeenAfter(clauses, i, seenAtEnd = true), keysAfter = !carriedNext(clauses, i))
                }
            }
            check(unguarded.isEmpty()) { "A test of a kind only the row tells was made a guard of nowhere" }
            return blocks.single()
        }

        /** [clause] over the rows [select] reads, written for them where it writes: the rows the clauses after it read. */
        private fun next(select: Select, clause: Clause, orderSeen: Boolean = true, keysAfter: Boolean = true): Select {
            if (!writes(clause)) return read(select, clause, orderSeen = orderSeen, keysAfter = keysAfter)
            carry(select)
            when (clause) {
                is Clause.Foreach -> foreach(clause)
                is Clause.Call -> callWriting(clause)
                else -> write(clause)
            }
            return rows()
        }

        /**
         * Whether the rows the clause at [i] of [clauses] gives are carried into [ROWS] next, as JSON, by the write after it: no
         * query after reads its items' number keys ([project]'s `keysAfter`), so a `WITH` there works out none.
         */
        private fun carriedNext(clauses: List<Clause>, i: Int) = clauses.getOrNull(i + 1)?.let(::writes) == true

        /** [clauses] with each run of `CREATE`s one `CREATE` of all their patterns, which makes the same, in one loop over the rows. */
        private fun creates(clauses: List<Clause>): List<Clause> = clauses.fold(mutableListOf()) { merged, clause ->
            val last = merged.lastOrNull()
            if (clause is Clause.Create && last is Clause.Create) merged[merged.lastIndex] = Clause.Create(last.patterns + clause.patterns) else merged += clause
            merged
        }

        private fun step(step: ProcedureStep) {
            blocks.last() += step
        }

        /** The steps [body] writes, as the body of a loop or a condition. */
        private fun block(body: () -> Unit): List<ProcedureStep> {
            blocks.addLast(mutableListOf())
            body()
            return blocks.removeLast()
        }

        /** [body] for each row of [query], whose `item` is [record]`.item`: see [ProcedureStep.Loop]. */
        private fun loop(record: String, query: String, multiline: Boolean = false, body: () -> Unit) = step(ProcedureStep.Loop(record, query, multiline, block(body)))

        /** [body] where [condition] holds. */
        private fun branch(condition: String, body: () -> Unit) = step(ProcedureStep.If(condition, block(body)))

        private fun assign(variable: String, sql: String) = step(ProcedureStep.Select(variable, sql, ""))

        private fun let(variable: String, sql: String) = step(ProcedureStep.Let(variable, sql))

        private fun execute(statement: String, into: String? = null) = step(ProcedureStep.Execute(statement, into))

        private fun key(variable: String) = keys.getOrPut(variable) { "v${keys.size + 1}" }

        /** The key a row holds the type of the relationship [variable] at, where it [holdsTypes]: no variable's key ends in a letter. */
        private fun typeKey(variable: String) = "${key(variable)}t"

        /** [holdsTypes] of [query]: whether it deletes anywhere, and reads `type()` or returns. */
        private fun typesRead(query: Query): Boolean {
            fun deletes(clauses: List<Clause>): Boolean = clauses.any { clause ->
                clause is Clause.Delete || clause is Clause.Foreach && deletes(clause.clauses) ||
                    clause is Clause.Call && (clause.query.clauses + clause.query.unions.flatMap { it.clauses }).let(::deletes)
            }
            val clauses = query.clauses + query.unions.flatMap { it.clauses }
            if (!deletes(clauses)) return false
            if (clauses.any { it is Clause.Return }) return true
            var read = false
            Texts(mutableSetOf()) { expression -> if (expression is Expression.Function && expression.name.lowercase() == "type") read = true }.query(query)
            return read
        }

        /** The rows [select] reads, each a JSON map of the variables it binds, into [ROWS]. */
        private fun carry(select: Select) {
            if (unread?.let { (rows, size) -> rows === select && size == select.size() } == true) return
            guard(select)
            kinds.clear()
            carried.clear()
            val entries = select.scope.map { (variable, value) ->
                if (value is Value.Json) carried[variable] = value
                kinds[variable] = when (value) {
                    is Value.Node -> Kind.NODE
                    is Value.Relationship -> Kind.RELATIONSHIP
                    is Value.Json, is Value.Bool -> Kind.VALUE
                    is Value.Entities -> if (value.relationships) Kind.RELATIONSHIPS else Kind.NODES
                    is Value.Path -> Kind.PATH
                }
                listOf(key(variable) to held(value)) + listOfNotNull((value as? Value.Relationship)?.takeIf { holdsTypes }?.let { typeKey(variable) to scalar(it.type) })
            }.flatten()
            val list = comparable(Value.Json(aggregateList(jsonObject(entries), orderOf(select)), ordered = true))
            // Its hints ([Select.head]) stand before the list: the step is written `SELECT <list> INTO …`.
            step(ProcedureStep.Select(ROWS, select.head(list).removePrefix("SELECT "), (from(select) + listOfNotNull(select.whereClause())).joinToString("") { "\n$it" }))
        }

        /** A value as a row holds it: a node or a relationship as its id, anything else as JSON. */
        private fun held(value: Value): String = when (value) {
            is Value.Node -> scalar(value.nid)
            is Value.Relationship -> scalar(value.eid)
            is Value.Entities -> value.ids
            // A path as the JSON lists of its nodes' and relationships' ids.
            is Value.Path -> comparable(Value.Json(jsonObject(listOf("n" to idList(value.nids), "e" to idList(value.eids))), ordered = true))
            else -> comparable(json(value))
        }

        private fun from(select: Select): List<String> = select.from().ifEmpty { listOf("FROM (SELECT 1) one") }

        /** The order [select] reads its rows in, as an `ORDER BY` lists it: null where it has none. */
        private fun orderOf(select: Select): String? =
            select.order.joinToString(", ") { (term, descending) -> orderTerm(term, descending) }.ifEmpty { null }

        /** The rows in [ROWS], as a query reads them. */
        private fun rows(): Select {
            val select = Select(emptyMap())
            val r = alias("r")
            select.source(elements(ROWS, r))
            // Read before what the clauses after the write read, as an `UNWIND`'s rows are: SQLite read them innermost (#654).
            select.afterRows = r
            select.order += itemNo(r) to false
            bindRow(select, item(r))
            unread = select to select.size()
            return select
        }

        /**
         * The row in [ROW] alone, as a statement of a write reads it, with the variables [needed] bound: a row
         * may hold many, and each node or relationship bound is a join.
         */
        private fun row(needed: Set<String>?, written: Boolean = false): Select = Select(emptyMap()).also { bindRow(it, ROW, needed, written) }

        /**
         * Binds into [select] each variable the row [row] holds, of [needed] where given: a node or a relationship is read from
         * its table, as it is now. With [written], [row] is [ROW], and a value and each property of it are read as [rowValue]
         * reads them, for a statement that works out what a write writes. Each is of its kind in [held], and a value as it was
         * carried in [values]: those of the rows now, but for a row held from before.
         */
        private fun bindRow(
            select: Select, row: String, needed: Set<String>? = null, written: Boolean = false, held: Map<String, Kind> = kinds, values: Map<String, Value.Json> = carried,
        ) {
            held.filterKeys { needed == null || it in needed }.forEach { (variable, kind) ->
                val key = key(variable)
                when (kind) {
                    // After a DELETE, by the id the row holds, which stays where the DELETE took its row (drivine4j#420).
                    Kind.NODE -> {
                        val n = alias("n")
                        select.join(keyJoin(nodes, n, "nid", idOf(row, key)))
                        select.bind(variable, Value.Node(if (deleted) idOf(row, key) else "$n.nid", "$n.labels", "$n.props", "$n.stamp", deletable = deleted))
                    }
                    Kind.RELATIONSHIP -> {
                        val e = alias("e")
                        select.join(keyJoin(edges, e, "eid", idOf(row, key)))
                        val type = if (deleted && holdsTypes) "COALESCE($e.type, ${text(propertyOf(row, typeKey(variable)))})" else "$e.type"
                        select.bind(variable, Value.Relationship(if (deleted) idOf(row, key) else "$e.eid", "$e.src", "$e.dst", type, "$e.props", deletable = deleted))
                    }
                    Kind.VALUE -> select.bind(
                        variable,
                        Value.Json(
                            (if (written) rowValue(listOf(key)) else propertyOf(row, key)).also { sql ->
                                // Known so only while the row is this one: a variable carried again of another value is not.
                                values[variable]?.sql?.let { unwoundGiven[it] ?: rowGiven[it] }?.let { rowGiven[sql] = it } ?: rowGiven.remove(sql)
                            },
                            temporal = values[variable]?.temporal, anyTyped = values[variable]?.anyTyped == true, items = values[variable]?.items,
                            truth = values[variable]?.truth == true, planned = values[variable]?.planned == true, itemsPlanned = values[variable]?.itemsPlanned == true, itemItems = values[variable]?.itemItems, temporals = values[variable]?.temporals == true,
                            entries = values[variable]?.entries, itemEntries = values[variable]?.itemEntries,
                            list = values[variable]?.list == true, itemLists = values[variable]?.itemLists == true,
                            text = values[variable]?.text == true, texts = values[variable]?.texts == true,
                            rowKeys = if (written) listOf(key) else null, fromList = !written, known = values[variable]?.known, given = values[variable]?.given,
                            itemsKnown = values[variable]?.itemsKnown, integer = values[variable]?.integer == true,
                        ),
                    )
                    // A list or a path that is null is held as JSON's null, and read as SQL's.
                    Kind.NODES, Kind.RELATIONSHIPS -> select.bind(variable, Value.Entities(nullIfJsonNull(propertyOf(row, key)), kind == Kind.RELATIONSHIPS))
                    Kind.PATH -> select.bind(
                        variable,
                        Value.Path(storeIds(nullIfJsonNull(propertyOf(propertyOf(row, key), "n"))), storeIds(nullIfJsonNull(propertyOf(propertyOf(row, key), "e")))),
                    )
                }
            }
        }

        /**
         * [value], worked out over the row in [ROW], into [variable]: [expressions] are what it reads. A subquery among
         * them, in a comprehension's, a quantifier's or a reduce's expression too, reads every variable of the row, for
         * [variablesIn] names none of a subquery's.
         */
        private fun evaluate(variable: String, vararg expressions: Expression?, value: (Map<String, Value>) -> String) {
            val read = expressions.filterNotNull()
            val select = row(if (read.any(::holdsSubquery)) null else read.flatMap(::variablesIn).toSet(), written = true)
            val (sql, tests) = if (guardable(select)) gathered { value(select.scope) } else value(select.scope) to emptyList()
            guarded(select, tests)
            guard(select)
            step(ProcedureStep.Select(variable, sql, from(select).joinToString("") { "\n$it" }))
        }

        /** One write: made for each row of [ROWS] in turn, and the rows it leaves put back there; a `DELETE` over all of them at once, see [delete]. */
        private fun write(clause: Clause) {
            if (clause is Clause.Delete) return delete(clause)
            step(ProcedureStep.Kept(OUT))
            val r = alias("r")
            loop(RECORD, "SELECT ${named(item(r), "item")} FROM ${elements(ROWS, r)} ORDER BY ${itemNo(r)}") {
                let(ROW, "$RECORD.item")
                when (clause) {
                    is Clause.Create -> {
                        clause.patterns.forEach { create(it, merging = false) }
                        keep()
                    }
                    is Clause.Merge -> merge(clause)
                    is Clause.Set -> {
                        clause.items.forEach(::set)
                        keep()
                    }
                    is Clause.Remove -> {
                        clause.items.forEach(::remove)
                        keep()
                    }
                    else -> error("${clause::class.simpleName} reads")
                }
            }
            let(ROWS, keptRows(OUT))
        }

        /**
         * A `CALL { … }` that writes, over the rows in [ROWS]: its clauses written for each row alone, in turn, as a
         * graph engine writes them, so what one row writes is there for the next to read. One that returns nothing
         * leaves the rows as it found them; one that returns adds what it returns to each row it gives, the row's
         * own variables as they were before the call, whatever it bound to their names inside it.
         */
        private fun callWriting(call: Clause.Call) {
            if (call.optional) unsupported("An OPTIONAL CALL { … } that writes")
            if (call.query.unions.isNotEmpty()) unsupported("A UNION in CALL { … }")
            val ret = call.query.clauses.last() as? Clause.Return
            if (ret != null && ret.projection.items.any { contains(it.expression, ::isAggregate) }) unsupported("An aggregate in the RETURN of a CALL { … } that writes")
            if (nesting == NESTING) unsupported("A FOREACH or CALL { … } that writes nested more than $NESTING deep")
            ret?.let { r -> redeclared(r.projection.items.map { it.name }, kinds.keys) }
            val kept = "$SAVED${++nesting}"
            val gathered = "$RETURNED$nesting"
            val caller = "$CALLER$nesting"
            val before = LinkedHashMap(kinds)
            val carriedBefore = HashMap(carried)
            val returnedKinds = linkedMapOf<String, Kind>()
            val returnedCarried = hashMapOf<String, Value.Json>()
            let(kept, ROWS)
            if (ret != null) step(ProcedureStep.Kept(gathered))
            // Only what the call imports is seen in it: any other name in it is a new variable, as in Cypher (#410).
            val imported = VariableKinds.imports(call, call.query.clauses, before.keys)
            val clauses = imported(call, imported)
            // Read again after each WITH, where brackets import them: see below.
            val rebound = (call.imports != null || call.importsAll) && clauses.any { it is Clause.With }
            eachRow(kept) {
                if (ret != null || rebound) let(caller, "$RECORD.item")
                restore(before.filterKeys { it in imported }, carriedBefore.filterKeys { it in imported })
                var select = rows()
                for ((i, clause) in clauses.withIndex()) {
                    select = when {
                        // Its rows are carried into the rows the call gives, as JSON: no query after reads their number keys.
                        clause is Clause.Return -> with(select, Clause.With(clause.projection, null), keysAfter = false)
                        // What brackets import is seen throughout the call, as Neo4j has it, after a WITH that does not pass it on too:
                        // read again from the row the call is written for, so `CALL (a) { WITH 1 AS one CREATE (a)-[:R]->() }` joins
                        // the row's a, not a new node. Its WHERE reads them too, so it is met after; one that filters groups reads
                        // the aggregates [having] made items of the WITH.
                        clause is Clause.With && rebound -> having(clause).let { (with, hidden) ->
                            withHaving(select, with.copy(where = null), emptyMap(), apart = false, keysAfter = !carriedNext(clauses, i)).also { w ->
                                bindRow(w, caller, imported - w.scope.keys, held = before, values = carriedBefore)
                                with.where?.let { filter(w, it) }
                                hidden.forEach { w.bound.remove(it) }
                            }
                        }
                        else -> next(select, clause, keysAfter = !carriedNext(clauses, i))
                    }
                }
                if (ret != null) {
                    // The rows this row gives, after those of the rows before it: each the row the call was written for,
                    // read from before the call, with what it returns. A name of the row it returns is the row's.
                    carry(select)
                    val returned = kinds.filterKeys { it !in before }
                    returnedKinds.putAll(returned)
                    returnedCarried.putAll(carried.filterKeys { it in returned })
                    val b = alias("g")
                    val row = comparable(
                        Value.Json(jsonObject(before.keys.map { key(it) to propertyOf(caller, key(it)) } + returned.keys.map { key(it) to propertyOf(item(b), key(it)) }), ordered = true)
                    )
                    // Each kept in turn, as a write keeps its rows: gathered again with those before, each row copied them all (#588).
                    loop(RECORD, "SELECT $row AS item FROM ${elements(ROWS, b)} ORDER BY ${itemNo(b)}") { step(ProcedureStep.Keep(gathered, "$RECORD.item")) }
                }
            }
            if (ret == null) {
                let(ROWS, kept)
                restore(before, carriedBefore)
            } else {
                let(ROWS, keptRows(gathered))
                restore(before + returnedKinds, carriedBefore + returnedCarried)
            }
            unread = null
            nesting--
        }

        /**
         * Writes [body] for each row of [rows], a variable of the procedure, alone in [ROWS] in turn, as a graph engine
         * writes a `FOREACH` or a `CALL { … }` for each row: what one row writes is there for the next to read.
         */
        private fun eachRow(rows: String, body: () -> Unit) {
            val r = alias("r")
            loop(RECORD, "SELECT ${named(item(r), "item")} FROM ${elements(rows, r)} ORDER BY ${itemNo(r)}") {
                assign(ROWS, appended(literalJson(emptyList<Any>()), "$RECORD.item"))
                unread = null
                rowAlone++
                try {
                    body()
                } finally {
                    rowAlone--
                }
            }
        }

        /**
         * The clauses of [call] without a `WITH` that opens them and passes on variables it [imports] alone, as they are:
         * the row holds those already, and what brackets import is seen after it anyway, as Neo4j has it, so
         * `CALL (a, b) { WITH a SET b.x = 1 }` sets b's.
         */
        private fun imported(call: Clause.Call, imports: Set<String>): List<Clause> {
            val clauses = call.query.clauses
            val first = clauses.firstOrNull() as? Clause.With ?: return clauses
            val projection = first.projection
            val importing = first.where == null && !projection.distinct && projection.orderBy.isEmpty() && projection.skip == null && projection.limit == null &&
                projection.items.all { (it.expression as? Expression.Variable)?.name == it.name } &&
                (projection.star || projection.items.all { it.name in imports })
            return if (importing) clauses.drop(1) else clauses
        }

        /** The parameters an expression reads from a map it is given, where it reads none bound: see [Expression.Reduce]. */
        private var givenParameters: Map<String, Value>? = null

        /** How deep in `FOREACH`es and writing `CALL`s the write being made is: each keeps the rows it puts back in a variable of its own depth. */
        private var nesting = 0

        /**
         * A `FOREACH` over the rows in [ROWS]: its list unwound over them, its clauses written for each row and item
         * alone, in turn, then the rows put back as they were, for a `FOREACH` leaves them as it found them.
         */
        private fun foreach(foreach: Clause.Foreach) {
            if (nesting == NESTING) unsupported("A FOREACH or CALL { … } that writes nested more than $NESTING deep")
            if (foreach.clauses.any { it is Clause.Call }) throw CompilerException("A CALL { … } is not written in a FOREACH, as in Cypher.")
            val saved = "$SAVED${++nesting}"
            val items = "$GATHERED$nesting"
            val before = LinkedHashMap(kinds)
            val carriedBefore = HashMap(carried)
            let(saved, ROWS)
            val unwound = rows()
            unwind(unwound, Clause.Unwind(foreach.list, foreach.variable))
            carry(unwound)
            let(items, ROWS)
            eachRow(items) {
                var select = rows()
                for (clause in creates(foreach.clauses)) select = next(select, clause)
            }
            let(ROWS, saved)
            restore(before, carriedBefore)
            unread = null
            nesting--
        }

        /**
         * The rows' variables put back as they were, [before] of each its kind and [carriedBefore] its value, where a
         * `FOREACH` or a `CALL { … }` leaves the rows as it found them: a variable it bound again within is not of its kind.
         */
        private fun restore(before: Map<String, Kind>, carriedBefore: Map<String, Value.Json>) {
            kinds.clear()
            kinds.putAll(before)
            carried.clear()
            carried.putAll(carriedBefore)
        }

        /** The row in [ROW] kept, as a row of what the write leaves. */
        private fun keep() = step(ProcedureStep.Keep(OUT, ROW))

        /**
         * Makes [pattern] for the row in [ROW]: each node not bound before it, and each relationship, with the
         * row given the ids of those it names. With [merging], an undirected relationship is made from the
         * pattern's earlier node, as a `MERGE` makes it.
         */
        private fun create(pattern: Pattern, merging: Boolean) {
            if (pattern.variable != null) unsupported("A path variable in CREATE or MERGE")
            if (pattern.shortest != null) unsupported("A shortest path in CREATE")
            val ids = pattern.nodes.map { node ->
                when (node.variable?.let { kinds[it] }) {
                    Kind.NODE -> {
                        if (node.labels.isNotEmpty() || node.mapped) {
                            throw CompilerException("${node.variable} is bound already, so a CREATE or MERGE makes no node of it with labels or properties.")
                        }
                        idOf(ROW, key(node.variable!!))
                    }
                    null -> {
                        evaluateWritten(node.properties, entries = true) { scope -> written(node.properties, scope) }
                        if (merging) refuseUnmergeable(node.properties, "node")
                        execute(
                            "INSERT INTO $nodes (labels, props, stamp) VALUES (${literalJson(node.labels)}, ${stripNulls(unstamped(VALUE))}, ${stampOf(VALUE)}) RETURNING nid",
                            into = ID,
                        )
                        made(node.variable, Kind.NODE)
                    }
                    else -> throw CompilerException("${node.variable} is not a node, and is used as one in a pattern.")
                }
            }
            pattern.relationships.forEachIndexed { i, relationship ->
                if (relationship.group != null) unsupported("A quantified path pattern in CREATE or MERGE")
                if (relationship.range != null) unsupported("A variable-length relationship in CREATE or MERGE")
                val type = relationship.types.singleOrNull() ?: throw CompilerException("A relationship that CREATE or MERGE makes has one type.")
                if (relationship.variable != null && relationship.variable in kinds) unsupported("A relationship variable bound before its pattern")
                val (src, dst) = when (relationship.direction) {
                    RelationshipPattern.Direction.OUTGOING -> ids[i] to ids[i + 1]
                    RelationshipPattern.Direction.INCOMING -> ids[i + 1] to ids[i]
                    RelationshipPattern.Direction.EITHER ->
                        if (merging) ids[i] to ids[i + 1] else throw CompilerException("A relationship that CREATE makes has a direction.")
                }
                evaluateWritten(relationship.properties, entries = true) { scope -> written(relationship.properties, scope) }
                if (merging) refuseUnmergeable(relationship.properties, "relationship")
                execute("INSERT INTO $edges (src, dst, type, props) VALUES ($src, $dst, ${literal(type)}, ${stripNulls(VALUE)}) RETURNING eid", into = ID)
                made(relationship.variable, Kind.RELATIONSHIP)
            }
        }

        /** Whether the parameter's value [given] may be NaN, as the host's encoder writes it: a list, a map or an array of the platform's own, or a tree's, isn't, though it holds it. */
        private fun bareNaNGiven(given: Any?): Boolean = when (given) {
            null, is String, is Boolean, is Array<*>, is DoubleArray, is FloatArray -> false
            is JsonNode -> !given.isContainerNode && holdsNonFinite(given, Double::isNaN)
            // Not a list or a map of the platform's, but one of the application's own class the encoder may write as a float.
            is Map<*, *>, is Iterable<*> -> !org.drivine.cypher.json.platformOwn(given) && holdsNonFinite(given, encoder, Double::isNaN)
            else -> holdsNonFinite(given, encoder, Double::isNaN)
        }

        /**
         * Fails the statement where a property in [properties], the map a `MERGE` makes a [made] with, now in [VALUE], is null or
         * NaN, as Neo4j fails it: it is equal to nothing, so no `MERGE` would find what this one makes, and each would make
         * another (#543). Only as it is made, as in Neo4j: a `MERGE` of no rows, or one that finds its pattern, does not fail.
         */
        private fun refuseUnmergeable(properties: Expression?, made: String) {
            if (properties !is Expression.MapLiteral) return
            // Tested in one step, which numbers the first that fails: each is then raised where its number is found. One the
            // statement writes, or a parameter bound to a value other than NaN, is tested for neither, so is no cost.
            val refusals = properties.entries.filterNot { (_, written) ->
                present(written) && (written !is Expression.Parameter || !bareNaNGiven(parameters.value(written.name)))
            }.flatMap { (key, _) ->
                val value = propertyOf(VALUE, key)
                listOfNotNull(isJsonNull(value) to "null", writtenNaN(value)?.let { it to "NaN" }).map { (test, what) ->
                    test to "Cannot merge the following $made because of $what property value for '$key'."
                }
            }
            if (refusals.isEmpty()) return
            val numbered = refusals.withIndex().joinToString(" ") { (i, refusal) -> "WHEN ${refusal.first} THEN ${i + 1}" }
            step(ProcedureStep.Select(COUNT, "CASE $numbered ELSE 0 END", ""))
            refusals.forEachIndexed { i, (_, message) -> branch("$COUNT = ${i + 1}") { step(ProcedureStep.Raise(message)) } }
        }

        /**
         * [evaluate] of [written] into [VALUE], [value] the JSON it writes, a property's or with [entries] a map of properties,
         * and the statement failed where a map of properties is no map ([refuseNoMap]), or where that is or has a list that holds null ([refuseNullItems]), or where the statement gives
         * it as no property Neo4j stores ([unstorableGiven]), or the row's value is ([unstorableItem], tested where its kind is not
         * known as the statement compiles, [knownStorable]), and [target], the id of the node or relationship a `SET` writes to,
         * is not null. A list of whole and fractional numbers the statement gives in it is then widened in [VALUE], each of its
         * numbers a float, as Neo4j stores one ([widenedGiven], #377).
         */
        private fun evaluateWritten(written: Expression?, entries: Boolean, target: String? = null, value: (Map<String, Value>) -> String) {
            var tests: List<String>? = emptyList()
            var unstorable: String? = null
            var tested = false
            var widened: Set<String>? = null
            var mapped = true
            evaluate(VALUE, written) { scope ->
                value(scope).also {
                    val carried = asCarried(scope)
                    mapped = !entries || knownMap(written, carried)
                    tests = nullItemTests(written, carried, VALUE, entries)
                    // A row given that is no property is tested for as it is written, as a value worked out as it runs is: a
                    // row a MATCH or a WHERE leaves out then fails nothing, as in Neo4j. Rows given that are all properties need no test.
                    val given = unstorableGiven(written, carried, entries)
                    val rows = given != null && byRows(written!!, carried, entries)
                    unstorable = given.takeUnless { rows }
                    tested = rows || given == null && !knownStorable(written, carried, entries)
                    widened = widenedGiven(written, carried, entries)
                }
            }
            if (!mapped) refuseNoMap(target)
            unstorable?.let { refuseNullItems(null, target, notProperty(it)) }
            refuseNullItems(tests, target, unstorable = if (tested) entries else null)
            widened?.let { assign(VALUE, widenedNumbers(VALUE, entries, it)) }
        }

        /**
         * Whether [written], what a write sets all of a node's or a relationship's properties from, is known when compiling to be a
         * map in every row, so no row needs [refuseNoMap]'s test: none written in a pattern, a map written, or one given, a
         * parameter's or each row's of a list given. A map projection, `n {.k}`, is null where `n` is, so it is tested; and a node
         * or a relationship may be null, as one an `OPTIONAL MATCH` didn't find, so its properties are tested.
         */
        private fun knownMap(written: Expression?, scope: Map<String, Value>): Boolean {
            fun map(node: JsonNode?) = node != null && node.isObject && !ValueLayout.isTag(node)
            return when (written) {
                null, is Expression.MapLiteral -> true
                is Expression.Parameter -> map(parameterTree(written.name))
                else -> givenRows(written, scope)?.all(::map) == true
            }
        }

        /**
         * Fails the statement where [VALUE], what it sets all of a node's or a relationship's properties from, is no map ([noMap]),
         * before anything is written of it: stored, it took the place of every property (drivine-cypher-spec#485). As the row
         * is written, so one a `MATCH` or a `WHERE` leaves out fails nothing; and where [target], the id a `SET` writes to, is null,
         * nothing fails, as for [refuseNullItems].
         */
        private fun refuseNoMap(target: String?) {
            val refused = listOfNotNull(target?.let { "$it IS NOT NULL" }, noMap(VALUE)).joinToString(" AND ")
            step(ProcedureStep.Select(COUNT, "CASE WHEN $refused THEN 1 ELSE 0 END", ""))
            branch("$COUNT = 1") { step(ProcedureStep.Raise(NO_MAP)) }
        }

        /**
         * Where the value [written] gives in [scope], a property's or with [entries] a map of properties, may be a list of numbers
         * that holds a float and a whole number, which Neo4j stores with each a float (#377), and the statement gives it: written,
         * as a parameter, or as an item of a list given ([givenRows]); the keys of the map that may hold one, with [entries], or
         * the one key `""` for a property's; null where it gives none. A list worked out as it runs, as `[1, n.x]`, is stored as
         * it is (#380).
         * A value given only to be read is not widened: `RETURN [1, 2.5]` gives `[1, 2.5]`, as in Neo4j.
         */
        private fun widenedGiven(written: Expression?, scope: Map<String, Value>, entries: Boolean): Set<String>? {
            fun keys(node: JsonNode?) = (node as? ObjectNode)?.properties()?.filter { (_, value) -> mixedNumbers(value) }?.map { it.key }.orEmpty()
            val widened: Set<String> = when {
                written == null -> emptySet()
                entries && written is Expression.MapLiteral ->
                    written.entries.filter { (_, value) -> widenedGiven(value, scope, entries = false) != null }.map { it.first }.toSet()
                entries && written is Expression.Parameter -> keys(parameterTree(written.name)).toSet()
                entries -> givenRows(written, scope)?.flatMap(::keys)?.toSet().orEmpty()
                written is Expression.Parameter -> if (parameterTree(written.name)?.let(::mixedNumbers) == true) setOf("") else emptySet()
                written is Expression.ListLiteral -> {
                    // An item negated, as `-1` is read, is of the kind of what it negates: `[-1, 2.5]` is widened too.
                    fun unsigned(item: Expression) = (item as? Expression.Unary)?.takeIf { it.operator == Expression.Unary.Operator.NEGATE }?.operand ?: item
                    val items = written.items.map { item -> givenItems(unsigned(item), scope) ?: return null }.flatten().filterNotNull()
                    if (items.any { it.isDouble || it.isFloat } && items.any { it.isIntegralNumber }) setOf("") else emptySet()
                }
                else -> if (givenRows(written, scope)?.any { it != null && mixedNumbers(it) } == true) setOf("") else emptySet()
            }
            return widened.takeIf { it.isNotEmpty() }
        }

        /** Whether the JSON [node] is a list of numbers that holds a float and a whole number: see [widenedGiven]. */
        private fun mixedNumbers(node: JsonNode): Boolean = StoreValues.mixedNumbers(node)

        /**
         * Fails the statement where a property it writes is a list that holds null, as Neo4j fails it (drivine4j#557): for the row
         * it writes, so a write of no rows does not fail. [tests] are each such a list where it is true ([nullItemTests]), in one
         * step; none where the statement writes none, which then costs nothing; null where it surely writes one. Where a `SET`
         * writes to [target], it fails only where that is not null: Neo4j sets nothing on null, and works out no value for it
         * (openCypher's Set1 [8]). The id is read in the `SELECT`, as the `UPDATE` reads it, not in Oracle's PL/SQL `IF`.
         * [message] is what it fails with: [NULL_ITEM], or [unstorableGiven]'s refusal, with no [tests], for a value given.
         * With [unstorable], where [VALUE] is worked out as it runs ([knownStorable]), a property's or with it true a map of
         * properties, it is tested by [unstorableItem] in the same step, its test for null among it: the row fails as it names
         * (drivine4j#820), so a row a `WHERE` leaves out fails nothing.
         */
        private fun refuseNullItems(tests: List<String>?, target: String?, message: String = NULL_ITEM, unstorable: Boolean? = null) {
            if (tests == null && target == null) return step(ProcedureStep.Raise(message))
            if (tests?.isEmpty() == true && unstorable == null) return
            val present = target?.let { "$it IS NOT NULL" }
            // A value that surely holds null fails for it, whatever else it is; else the test for null, where there is one, is
            // [nullItem]'s of the value, which [unstorableItem] makes as its own.
            val tested = unstorable.takeIf { tests != null }
            val sql = if (tested == null) {
                val refused = listOfNotNull(present, tests?.joinToString(" OR ")?.let { if (target == null) it else "($it)" })
                "CASE WHEN ${refused.joinToString(" AND ")} THEN $UNSTORABLE_NULL ELSE 0 END"
            } else {
                val test = unstorableItem(VALUE, tested, nullItem = tests!!.isNotEmpty())
                if (present == null) test else "CASE WHEN $present THEN $test ELSE 0 END"
            }
            fun refuse() {
                step(ProcedureStep.Select(COUNT, sql, ""))
                if (tests == null || tests.isNotEmpty()) branch("$COUNT = $UNSTORABLE_NULL") { step(ProcedureStep.Raise(message)) }
                if (tested == null) return
                listOf(UNSTORABLE_MAP to "a map", UNSTORABLE_NESTED to "a list of maps or lists", UNSTORABLE_MIXED to "a list of more than one kind")
                    .forEach { (code, what) -> branch("$COUNT = $code") { step(ProcedureStep.Raise(notProperty(what))) } }
            }
            // A value that is no list or map, most of those written, skips the test where the store tells so cheaply ([containerGuard]).
            val guard = tested?.let { containerGuard(VALUE) }
            if (guard == null) refuse() else branch(guard) { refuse() }
        }

        /**
         * Whether [expression] is known to be no list or map, as [scalar] knows it, or a `coalesce`, a `CASE` or a `+` of such
         * values: a `+` of two values that are neither is a number, a text, a temporal value or a failure. See [knownStorable].
         */
        private fun scalarText(expression: Expression, scope: Map<String, Value>): Boolean = scalar(expression, scope) || when (expression) {
            is Expression.Binary -> expression.operator == Operator.ADD && scalarText(expression.left, scope) && scalarText(expression.right, scope)
            is Expression.Function -> expression.name.equals("coalesce", ignoreCase = true) && expression.arguments.all { scalarText(it, scope) }
            is Expression.Case -> (expression.alternatives.map { it.second } + listOfNotNull(expression.otherwise)).all { scalarText(it, scope) }
            else -> false
        }

        /**
         * The value [expression] reads out of a parameter the statement is given, by keys of known text, as `$m.a` or `$m['a']`
         * read it: null where it reads none so, or the parameter has no such key.
         */
        private fun parameterValue(expression: Expression): JsonNode? = when (expression) {
            is Expression.Parameter -> parameterTree(expression.name)
            is Expression.Property -> parameterValue(expression.subject)?.takeIf { it.isObject }?.get(expression.key)
            is Expression.Index -> {
                val key = (expression.index as? Expression.Literal)?.value as? String
                    ?: (expression.index as? Expression.Parameter)?.let { parameters.value(it.name) as? String }
                key?.let { k -> parameterValue(expression.subject)?.takeIf { it.isObject }?.get(k) }
            }
            else -> null
        }

        /**
         * Whether [list], a list written, is known when compiling to be a property Neo4j stores in every row ([knownStorable]):
         * each item given ([givenItems]) and no map or list, and each row's list of one kind. Items unwound from one list are
         * read row by row, as `[row.a, row.b]` of rows `{a: 1, b: 2}` and `{a: 'x', b: 'y'}` is; items of two lists unwound,
         * whose rows are taken together every way, only where every item over them all is of one kind. [unstorableGiven]
         * refuses only a list of two kinds in every row, so `[row.a, row.b]` of `{a: 1, b: 'x'}` and `{a: 'x', b: 1}` is tested.
         */
        private fun givenListStorable(list: Expression.ListLiteral, scope: Map<String, Value>): Boolean {
            val items = list.items.map { item -> item to (givenItems(item, scope) ?: return false) }
            if (items.any { (_, rows) -> rows.any { it != null && it.isContainerNode && !ValueLayout.isTag(it) } }) return false
            fun source(item: Expression): String? {
                var subject = item
                while (subject is Expression.Property) subject = subject.subject
                return (subject as? Expression.Variable)?.let { (scope[it.name] as? Value.Json)?.sql }
            }
            val lists = items.mapNotNull { (item, _) -> item.takeUnless { it is Expression.Literal || it is Expression.Parameter }?.let(::source) }.distinct()
            fun kinds(rows: List<JsonNode?>) = rows.mapNotNull { it?.let(::itemKind) }
            if (lists.size > 1) return items.flatMap { (_, rows) -> kinds(rows) }.distinct().size <= 1
            val count = items.maxOfOrNull { (_, rows) -> rows.size } ?: 0
            return (0 until count).all { i -> kinds(items.map { (_, rows) -> rows.getOrNull(i) ?: rows.singleOrNull() }).distinct().size <= 1 }
        }

        /**
         * Whether the value [written] gives in [scope], a property's or with [entries] a map of properties, is known when
         * compiling to be one Neo4j stores, or given as one ([unstorableGiven] refuses one written whole that is not), so that no row
         * needs [unstorableItem]'s test: a number, a text, a truth value or a temporal value, a property read from the store,
         * which holds no map, a variable a `WITH` binds to a value of such a kind or a list of them, or a map written of such
         * values, or of the properties of a node or a relationship. Any other, as a key of a row a `WITH` passes on or an entry of
         * a parameter's map, is tested as each row is written (drivine4j#820).
         */
        private fun knownStorable(written: Expression?, scope: Map<String, Value>, entries: Boolean): Boolean = when {
            written == null -> true
            // A value given, as it is: [unstorableGiven] refuses one written whole, not one within a `coalesce()` or a `CASE`.
            written is Expression.Parameter -> parameterTree(written.name)?.let { unstorable(it, entries) == null } ?: true
            !entries && written is Expression.ListLiteral -> givenListStorable(written, scope)
            givenRows(written, scope) != null -> givenRows(written, scope).orEmpty().none { it != null && unstorable(it, entries) != null }
            entries && written is Expression.MapLiteral -> written.entries.all { (_, value) -> knownStorable(value, scope, entries = false) }
            entries -> written is Expression.Variable && (scope[written.name] is Value.Node || scope[written.name] is Value.Relationship) ||
                written is Expression.Function && written.name.equals("properties", ignoreCase = true) &&
                (written.arguments.singleOrNull() as? Expression.Variable)?.let { scope[it.name] is Value.Node || scope[it.name] is Value.Relationship } == true
            scalarText(written, scope) -> true
            written is Expression.Property || written is Expression.Index -> parameterValue(written)?.let { unstorable(it, entries = false) == null }
                ?: ((written as? Expression.Property)?.subject as? Expression.Variable)?.let { scope[it.name] is Value.Node || scope[it.name] is Value.Relationship } == true
            written is Expression.Function && written.name.equals("coalesce", ignoreCase = true) -> written.arguments.all { knownStorable(it, scope, entries = false) }
            written is Expression.Function -> Temporal.ofFunction(written.name.lowercase()) != null
            written is Expression.Case -> (written.alternatives.map { it.second } + listOfNotNull(written.otherwise)).all { knownStorable(it, scope, entries = false) }
            written is Expression.Variable -> (scope[written.name] as? Value.Json)?.let { json ->
                json.temporal != null || (json.known != null && json.known != Value.Known.LIST && json.known != Value.Known.MAP) ||
                    (json.known == Value.Known.LIST && json.itemsKnown in STORABLE_ITEMS)
            } == true
            else -> false
        }

        /**
         * What the value [written] gives in [scope], a property's or with [entries] a map of properties, is where the statement
         * gives it, and it is no property Neo4j stores (drivine4j#820): "a map", "a list of maps or lists" or "a list of more
         * than one kind", as [unstorable] names it; null where it is one, or where the statement leaves it to be worked out as it
         * runs. Given as a parameter, an item unwound from a list given ([givenRows]), or a list written of such items and literals.
         * Of rows given, it is so where any row is: each row is then tested as it is written ([unstorableItem]), so one a `MATCH`
         * or a `WHERE` leaves out fails nothing.
         */
        private fun unstorableGiven(written: Expression?, scope: Map<String, Value>, entries: Boolean): String? = when {
            written == null -> null
            entries && written is Expression.MapLiteral -> written.entries.firstNotNullOfOrNull { (_, value) -> unstorableGiven(value, scope, entries = false) }
            written is Expression.Parameter -> parameterTree(written.name)?.let { unstorable(it, entries) }
            !entries && written is Expression.ListLiteral -> {
                // Each item as the JSON each row gives it, where every item is given: a literal, a parameter or an unwound item.
                val items = written.items.map { item -> givenItems(item, scope) ?: return null }
                // The kinds each item is of, over the rows: two items of no kind in common are of two in every row that holds
                // both, which one item of two kinds over the rows is not, as `[row.a]` of rows `{a: 1}` and `{a: 'x'}`, stored.
                val kinds = items.map { rows -> rows.mapNotNull { it?.let(::itemKind) }.toSet() }.filter { it.isNotEmpty() }
                when {
                    items.any { rows -> rows.any { it != null && it.isContainerNode && !ValueLayout.isTag(it) } } -> "a list of maps or lists"
                    kinds.withIndex().any { (i, a) -> kinds.drop(i + 1).any { b -> a.none(b::contains) } } -> "a list of more than one kind"
                    else -> null
                }
            }
            else -> givenRows(written, scope)?.firstNotNullOfOrNull { row -> row?.let { unstorable(it, entries) } }
        }

        /**
         * Whether [written], which [unstorableGiven] refuses, gives its value by the rows of a list given ([givenRows]): alone, as
         * an item of a list written or, with [entries], as a value of a map written. Its rows are then tested as each is written
         * ([unstorableItem]), so one a `MATCH` or a `WHERE` leaves out fails nothing, where any other value given fails every row.
         */
        private fun byRows(written: Expression, scope: Map<String, Value>, entries: Boolean): Boolean = givenRows(written, scope) != null || when {
            entries && written is Expression.MapLiteral -> written.entries.any { (_, value) -> byRows(value, scope, entries = false) }
            !entries && written is Expression.ListLiteral -> written.items.any { givenRows(it, scope) != null }
            else -> false
        }

        /** The JSON [item], an item of a list written, gives in each row, where the statement gives it ([unstorableGiven]); else null. */
        private fun givenItems(item: Expression, scope: Map<String, Value>): List<JsonNode?>? = when (item) {
            is Expression.Literal -> listOf(CypherJson.valueToTree(item.value, encoder))
            is Expression.Parameter -> listOf(parameterTree(item.name))
            else -> givenRows(item, scope)
        }

        /**
         * Why the JSON [node], a property's or with [entries] a map of properties, is no property Neo4j stores: a map that is no
         * temporal value's tag, a list that holds a map or a list, or a list of more than one kind ([itemKind]), whole and
         * fractional numbers one kind; null where it is one. A null in a list is [holdsNullItem]'s.
         */
        private fun unstorable(node: JsonNode, entries: Boolean): String? = when {
            entries -> if (node.isObject) node.firstNotNullOfOrNull { unstorable(it, entries = false) } else null
            ValueLayout.isTag(node) -> null
            node.isObject -> "a map"
            node.isArray && node.any { it.isContainerNode && !ValueLayout.isTag(it) } -> "a list of maps or lists"
            node.isArray && node.mapNotNull(::itemKind).distinct().size > 1 -> "a list of more than one kind"
            else -> null
        }

        /** The kind of the JSON [node], an item of a list, as Neo4j keeps a list of one: a number, a text, a truth value or a temporal kind; null for null. */
        private fun itemKind(node: JsonNode): String? = when {
            ValueLayout.isTag(node) -> node[TAG]?.textValue()
            node.isNumber -> "number"
            node.isTextual -> "text"
            node.isBoolean -> "boolean"
            else -> null
        }

        /**
         * The tests of the JSON [json], the value [written] gives in [scope], a property's or with [entries] a map of properties,
         * for a list that holds null ([nullItem]): none where it can hold none, as a value of one kind, a property read from the
         * store or a list or map written or given without one; null where it surely is or has one, as `[null]` written, or a
         * parameter bound to one. A map written is known entry by entry, and tested whole where an entry is worked out as it
         * runs: no entry is read out of it, which Oracle does not do safely for a text past 32 KB.
         */
        private fun nullItemTests(written: Expression?, scope: Map<String, Value>, json: String, entries: Boolean): List<String>? {
            if (written == null) return emptyList()
            if (entries && written is Expression.MapLiteral) {
                val tested = written.entries.map { (_, value) -> nullItemTests(value, scope, json, entries = false) ?: return null }
                return if (tested.all { it.isEmpty() }) emptyList() else listOf(nullItem(json, entries = true))
            }
            if (written is Expression.Parameter) return if (parameterTree(written.name)?.let { holdsNullItem(it, entries) } == true) null else emptyList()
            if (!entries && written is Expression.ListLiteral &&
                written.items.any { it == Expression.Literal(null) || it is Expression.Parameter && parameterTree(it.name) == null }
            ) return null
            // A list written of items none of which is null, as `[row.tag]` of rows given each with a tag, or `[date('2026-11-13')]`:
            // a temporal value made of values that are not null is none, or fails.
            if (!entries && written is Expression.ListLiteral && written.items.all { item ->
                    present(item) || givenRows(item, scope)?.none { row -> row == null || row.isNull } == true ||
                        item is Expression.Function && Temporal.ofFunction(item.name.lowercase()) != null && item.arguments.all(::present)
                }
            ) return emptyList()
            // A variable of a kind known when compiling other than a list, as `WITH n.x > 1 AS b` binds, is no list, nor is a temporal value.
            if (!entries && written is Expression.Variable &&
                (scope[written.name] as? Value.Json)?.let { it.known != null && it.known != Value.Known.LIST || it.temporal != null } == true
            ) return emptyList()
            if (scalar(written, scope) || flat(written, scope) || givenRows(written, scope)?.none { it != null && holdsNullItem(it, entries) } == true) return emptyList()
            return listOf(nullItem(json, entries))
        }

        /**
         * [scope] with each value a write reads from the row it is making as it was when the row was carried ([carried]): what
         * is known of it then, that it holds no null ([Value.Json.flat]) or is an item of a list the statement gives
         * ([unwoundGiven]), is so of it in the row, as `id` of `UNWIND ${'$'}ids AS id CREATE (:A {id: id})`. Read only to
         * know so, never compiled.
         */
        private fun asCarried(scope: Map<String, Value>): Map<String, Value> =
            scope.mapValues { (variable, value) -> if (value is Value.Json && value.rowKeys != null) carried[variable] ?: value else value }

        /** Whether the JSON [node] is a list that holds null, or with [entries], a map one of whose values is: see [nullItem]. */
        private fun holdsNullItem(node: JsonNode, entries: Boolean): Boolean =
            if (entries) node.isObject && node.any { holdsNullItem(it, entries = false) } else node.isArray && node.any(JsonNode::isNull)

        /** The properties a pattern writes, as JSON: none where it gives none. */
        private fun written(properties: Expression?, scope: Map<String, Value>): String =
            properties?.let { comparable(json(expression(it, scope))) } ?: literalJson(emptyMap<String, Any>())

        /** The id in [ID] of what was made, held in the row at [variable]'s key, or at a key of its own for one of no variable. */
        private fun made(variable: String?, kind: Kind): String {
            val key = variable?.let(::key) ?: "a${++counter}"
            assign(ROW, withEntries(ROW, listOf(key to scalar(ID))))
            variable?.let { kinds[it] = kind }
            return idOf(ROW, key)
        }

        /**
         * A `MERGE` for the row in [ROW]: a row for each way its pattern is found, with `ON MATCH SET`
         * written to it, or where it is not found, the pattern made, with `ON CREATE SET`.
         */
        private fun merge(merge: Clause.Merge) {
            if (merge.pattern.variable != null) unsupported("A path variable in CREATE or MERGE")
            val select = row(variablesIn(merge.pattern))
            patterns(select, listOf(merge.pattern), probingEnds = true)
            val found = select.bound.filterKeys { it !in kinds }
            val before = LinkedHashMap(kinds)
            val match = listOf("SELECT ${withEntries(ROW, found.map { (variable, value) -> key(variable) to held(value) })} AS item") +
                from(select) + listOfNotNull(select.whereClause())
            let(FOUND, "FALSE")
            loop(MATCHED, match.joinToString("\n"), multiline = true) {
                let(FOUND, "TRUE")
                let(ROW, "$MATCHED.item")
                found.forEach { (variable, value) -> kinds[variable] = if (value is Value.Node) Kind.NODE else Kind.RELATIONSHIP }
                merge.onMatch.forEach(::set)
                keep()
            }
            kinds.clear()
            kinds.putAll(before)
            branch("NOT $FOUND") {
                create(merge.pattern, merging = true)
                merge.onCreate.forEach(::set)
                keep()
            }
        }

        /** The table [variable]'s node or relationship is a row of, its key column, and its id in [ROW]. */
        private fun target(variable: String, writing: String): Triple<String, String, String> = when (kinds[variable]) {
            Kind.NODE -> Triple(nodes, "nid", idOf(ROW, key(variable)))
            Kind.RELATIONSHIP -> Triple(edges, "eid", idOf(ROW, key(variable)))
            Kind.VALUE, Kind.NODES, Kind.RELATIONSHIPS, Kind.PATH -> throw CompilerException("$variable is not a node or a relationship, and $writing writes to one.")
            null -> throw CompilerException("$variable is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.")
        }

        private fun set(item: SetItem) {
            when (item) {
                is SetItem.Property -> {
                    val (table, id, row) = target(item.variable, "SET")
                    // A map written, or a list written that holds one or a list, is no property, as Neo4j refuses it, and as drivine's saves do.
                    val written = item.value
                    if (written is Expression.MapLiteral || written is Expression.ListLiteral && written.items.any { it is Expression.MapLiteral || it is Expression.ListLiteral }) {
                        throw CompilerException(notProperty(if (written is Expression.MapLiteral) "a map" else "a list of maps or lists"))
                    }
                    evaluateWritten(item.value, entries = false, target = row) { scope -> comparable(json(expression(item.value, scope))) }
                    if (table == nodes && item.key == Stamps.PROPERTY) execute("UPDATE $nodes SET stamp = ${text(VALUE)} WHERE nid = $row")
                    else execute("UPDATE $table SET props = ${merged("props", jsonObject(listOf(item.key to VALUE)))} WHERE $id = $row")
                }
                is SetItem.Replace -> {
                    val (table, id, row) = target(item.variable, "SET")
                    evaluateWritten(item.value, entries = true, target = row) { scope -> properties(expression(item.value, scope)) }
                    if (table == nodes) execute("UPDATE $nodes SET props = ${stripNulls(unstamped(orEmpty(VALUE)))}, stamp = ${stampOf(VALUE)} WHERE nid = $row")
                    else execute("UPDATE $table SET props = ${stripNulls(orEmpty(VALUE))} WHERE $id = $row")
                }
                is SetItem.Add -> {
                    val (table, id, row) = target(item.variable, "SET")
                    evaluateWritten(item.value, entries = true, target = row) { scope -> properties(expression(item.value, scope)) }
                    if (table == nodes) {
                        // The stamp is kept where the map has no entry for it, and removed where its entry is null.
                        val stamp = "CASE WHEN ${propertyOf(VALUE, Stamps.PROPERTY)} IS NULL THEN stamp ELSE ${stampOf(VALUE)} END"
                        execute("UPDATE $nodes SET props = ${merged("props", unstamped(orEmpty(VALUE)))}, stamp = $stamp WHERE nid = $row")
                    } else {
                        execute("UPDATE $table SET props = ${merged("props", orEmpty(VALUE))} WHERE $id = $row")
                    }
                }
                is SetItem.Labels -> {
                    val (table, id, row) = target(item.variable, "SET")
                    if (table != nodes) throw CompilerException("${item.variable} is not a node, and a label is set on one.")
                    item.labels.forEach { label ->
                        execute("UPDATE $nodes SET labels = ${appended("labels", literalJson(label))} WHERE $id = $row AND NOT ${hasLabel("labels", label)}")
                    }
                }
            }
        }

        private fun remove(item: RemoveItem) {
            when (item) {
                is RemoveItem.Property -> {
                    val (table, id, row) = target(item.variable, "REMOVE")
                    if (table == nodes && item.key == Stamps.PROPERTY) execute("UPDATE $nodes SET stamp = NULL WHERE nid = $row")
                    else execute("UPDATE $table SET props = ${merged("props", jsonObject(listOf(item.key to literalJson(null))))} WHERE $id = $row")
                }
                is RemoveItem.Labels -> {
                    val (table, id, row) = target(item.variable, "REMOVE")
                    if (table != nodes) throw CompilerException("${item.variable} is not a node, and a label is removed from one.")
                    item.labels.forEach { label -> execute("UPDATE $nodes SET labels = ${withoutLabel("labels", label)} WHERE $id = $row") }
                }
            }
        }

        /** What `SET n = …` and `SET n += …` write: a node's properties, its stamp among them, a relationship's, or a map. */
        private fun properties(value: Value): String = when (value) {
            is Value.Relationship -> value.props
            else -> comparable(json(value))
        }

        /** The JSON [json], or an empty map where it is null. */
        private fun orEmpty(json: String) = "COALESCE(${nullIfJsonNull(json)}, ${literalJson(emptyMap<String, Any>())})"

        /** The JSON map [json] with its entry for the stamp null: a node's stamp is a column of its row, and no property of its map. */
        private fun unstamped(json: String) = withEntries(json, listOf(Stamps.PROPERTY to literalJson(null)))

        /** The stamp the JSON map [json] gives a node, as the text its column holds. */
        private fun stampOf(json: String) = text(propertyOf(json, Stamps.PROPERTY))

        /**
         * A `DELETE` over all the rows in [ROWS] at once, which it leaves as they are (#587): one statement for each table,
         * the ids of every row's relationships, then of its nodes, each with its relationships where it is `DETACH`, as the
         * edge table's foreign keys cascade. A node or a relationship on many rows, or named twice, is deleted once. Nothing
         * the clause writes is read before it is done, so it deletes what a statement for each row in turn would.
         */
        private fun delete(delete: Clause.Delete) {
            val targets = delete.expressions.map { expression ->
                val variable = (expression as? Expression.Variable)?.name ?: unsupported("A DELETE of anything but a variable")
                variable to target(variable, "DELETE").first
            }
            fun ids(table: String) = targets.filter { it.second == table }.map { it.first }.distinct().ifEmpty { null }?.joinToString(" UNION ALL ") { variable ->
                val r = alias("r")
                predicateQuery("SELECT ${idOf(item(r), key(variable))} FROM ${elements(ROWS, r)}")
            }
            deleteIds(ids(edges), ids(nodes), delete.detach)
            deleted = true
        }

        /**
         * The relationships whose ids the query [relationships] gives deleted, then the nodes whose ids [nodeIds] gives:
         * with their relationships where [detach]; without, the statement fails where one has a relationship still.
         */
        private fun deleteIds(relationships: String?, nodeIds: String?, detach: Boolean) {
            relationships?.let { execute("DELETE FROM $edges WHERE eid IN (${predicateQuery(it)})") }
            if (nodeIds == null) return
            val ids = predicateQuery(nodeIds)
            if (!detach) {
                step(ProcedureStep.Select(COUNT, "count(*)", " FROM $edges WHERE src IN ($ids) OR dst IN ($ids)"))
                branch("$COUNT > 0") { step(ProcedureStep.Raise("A node is deleted that still has relationships: delete them first, or DETACH DELETE it.")) }
            }
            execute("DELETE FROM $nodes WHERE nid IN ($ids)")
        }

        /**
         * A `DELETE` that ends the statement written as one statement that reads the ids it deletes from [select] itself,
         * so the rows of its match, which nothing after it reads, are not gathered into [ROWS] first (#587): that list held
         * an id for each of 1.1M nodes in `MATCH (n) DETACH DELETE n`. Only where the statement reads its match once, and
         * that is all it would read: the clause deletes one variable, a node with `DETACH` or a relationship, and every
         * variable [select] binds is a node or a relationship, so gathering the rows works out no value it would not. A
         * plain `DELETE` of nodes reads them twice, to test them for relationships and to delete them, and two of
         * relationships and nodes read the match again once the relationships are gone, so they are gathered as before.
         * False where it is not written so, and then nothing is.
         */
        private fun deleteMatched(select: Select, delete: Clause.Delete): Boolean {
            if (!select.scope.values.all { it is Value.Node || it is Value.Relationship }) return false
            val variable = delete.expressions.map { (it as? Expression.Variable)?.name ?: return false }.distinct().singleOrNull() ?: return false
            guard(select)
            val read = (from(select) + listOfNotNull(select.whereClause())).joinToString("") { "\n$it" }
            when (val target = select.scope[variable]) {
                is Value.Node -> if (delete.detach) deleteIds(null, deletedIds(select.head("${inKey(target.nid)} AS id") + read), detach = true) else return false
                is Value.Relationship -> deleteIds(deletedIds(select.head("${inKey(target.eid)} AS id") + read), null, detach = delete.detach)
                else -> return false
            }
            return true
        }

        // ----- Projection -----

        /**
         * What a `WITH` or a `RETURN` makes of the rows it reads: the [sql] of its query, what each item's name is
         * bound to among its columns, the order of its rows, each term a column of the query and whether it descends,
         * and its [columns], each named and whether it holds JSON, as a [lateral] join of the query reads them. With
         * [identity], the `RETURN` of a part of a `UNION` that compares rows, a statement's or a subquery's, gives its row's identity beside its
         * `result`, as a column `identity`: see [rowIdentity].
         */
        inner class Projected(
            val sql: String,
            val scope: Map<String, Value>,
            val order: List<Pair<String, Boolean>>,
            val columns: List<Pair<String, Boolean>>,
            val identity: Boolean = false,
            /** The items whose values are [costly]: a read of one of their columns is costly too. */
            val costly: Set<String> = emptySet(),
            /**
             * Of a statement's own `RETURN`, whether each item may be a number that is no integer, or, where the store
             * [keysContainers], a list or a map that may hold one: see [unionKeys].
             */
            val numbers: List<Boolean> = emptyList(),
            /** Of a statement's own `RETURN`, whether each item may be a list or a map that holds a number ([mayHoldNumberInside]): see [unionKeys]. */
            val containers: List<Boolean> = emptyList(),
            /**
             * Whether a `UNION` may work the keys of its rows out of a source of their own joined beside them ([keyedRows]): on a
             * store that reads a group's keys of a view ([viewsContainerKeys]), where the rows have a source, no variable-length walk
             * among them, and no item holds a subquery, as a sort's view and the count's are joined ([sortValueView],
             * [countingBeside]), and not while probing.
             */
            val viewable: Boolean = false,
        )

        /**
         * The columns of a projection's query that carry an item's [numberKeys] beside it, by the item's column, `p3.c1`: an order
         * of the item in the query after reads them, not the item's column again (see [project]).
         */
        private val keyedColumns = mutableMapOf<String, List<String>>()

        /**
         * Whether no value is [keyed], and none carries keys it was given: in the queries of a `UNION` in `CALL { … }`, whose
         * columns are matched, where one query's value may have them and another's not.
         */
        private var keysLeft = false

        /** [work], no value [keyed] in it. */
        private fun <T> keyless(work: () -> T): T {
            val was = keysLeft
            keysLeft = true
            try {
                return work()
            } finally {
                keysLeft = was
            }
        }

        /**
         * [value], where it may be a number, with the store's number keys of it ([Value.Json.keys]) to carry beside it for a query
         * after to read, where they are read cheaply here and dearly there, as a property's by its path ([carriesKeysAfter]). As
         * it is where the store keeps none, or reads them of the column after.
         */
        private fun keyed(value: Value): Value {
            if (value !is Value.Json || !keepsNumberKeys || !value.mayBeNumber() || value.keys != null) return value
            val sql = value.inflight ?: value.sql
            if (!carriesNumberKeys(sql) || !carriesKeysAfter(sql)) return value
            return value.copy(keys = groupedNumberKeys(sql).ifEmpty { return value })
        }

        /**
         * The query a `WITH` or a `RETURN` makes of [select]: its items as columns, grouped where it
         * aggregates, or is `DISTINCT` and orders by an aggregate ([groupsRows]), then ordered, skipped and limited. Rows it does not order, group or keep distinct
         * stay in the order [select] reads them, as a graph engine keeps them. With [statement], it is the statement's own last
         * `RETURN`, or one of its `UNION`'s, not a subquery's: it names the statement's columns ([returned]), and where the
         * statement is compiled [typed], gives its nodes and relationships tagged ([output]), and its `result` as the host's
         * driver reads it back (`returned(json)`, which Oracle encodes again with `oracleReencodeJson`).
         * Where [keysAfter], a query after may read its items' number keys, which are carried beside them ([keyed]): a final
         * `RETURN`, or a `COUNT { … }`'s or an `EXISTS { … }`'s, whose columns nothing reads, carries none, nor one whose rows a write
         * gathers into [ROWS] as JSON ([carriedNext], a writing `CALL { … }`'s `RETURN`); nor does a query that compares its rows
         * (`DISTINCT`, `GROUP BY`), which compares an item by itself, as its JSON or as the store keys a number ([groupedValue],
         * [distinctByValue], [distinctKeys]), not by keys carried beside it for the query after (drivine-cypher-spec#315).
         *
         * A `DISTINCT` of rows that come in an order keeps each row where the first of its kind came, as Neo4j does (#316), where
         * that order can be seen: by its own `SKIP` or `LIMIT`, or, with [orderSeen], by what reads its rows ([orderSeenAfter]).
         */
        fun project(select: Select, written: Projection, final: Boolean, statement: Boolean = false, keysAfter: Boolean = !final, orderSeen: Boolean = true): Projected {
            // As in Neo4j, a star gives the variables in the order of their names, before the items named after it.
            // Not a randomUUID() made first for a CALL or a condition (see `anewCall`), which the statement never named.
            val starred = select.bound.keys.filterNot { it in madeAnew }.sorted()
            val items = (if (written.star) starred.map { Projection.Item(Expression.Variable(it), it) } else emptyList()) + written.items
            if (items.isEmpty()) throw CompilerException("A projection has at least one item.")
            // An order term, or a part of one, written as an item but for its functions' names' case is that item, as Neo4j
            // names a function in any case: so `ORDER BY TOUPPER(x.a) + count(*)` after `toUpper(x.a)` reads the key.
            val projection = written.copy(
                orderBy = written.orderBy.map { sort ->
                    sort.copy(expression = replaced(sort.expression) { part -> items.firstOrNull { it.expression != part && keyOf(it.expression) == keyOf(part) }?.expression })
                },
            )
            // Before aggregatesFirst, which names each variable it groups by as an item of its own.
            requireExplicitGrouping(items, projection.orderBy, select.scope.keys, projection.distinct)
            anewFirst(select, projection, items)?.let { (made, kept) -> return project(made, kept, final, statement, keysAfter, orderSeen) }
            casesFirst(select, projection, items)?.let { (cased, kept) -> return project(cased, kept, final, statement, keysAfter, orderSeen) }
            // After casesFirst, which refuses what it must of an aggregate's CASE before working it out first.
            sharedFirst(select, projection, items)?.let { (shared, kept) -> return project(shared, kept, final, statement, keysAfter, orderSeen) }
            sortsFirst(select, projection, items)?.let { (sorted, kept) -> return project(sorted, kept, final, statement, keysAfter, orderSeen) }
            aggregatesFirst(select, projection, items)?.let { (grouped, kept) -> return project(grouped, kept, final, statement, keysAfter, orderSeen) }
            heldFirst(select, projection, items)?.let { (held, keyed) -> return project(held, keyed, final, statement, keysAfter, orderSeen) }
            if (final && items.size > 1) {
                warn(
                    "The statement returns ${items.size} items (${items.joinToString { it.name }}). Prefer returning a single map or value, such as RETURN { key1: val1, key2: val2 }: " +
                        "on Oracle, Postgres and SQLite it is returned as a list of its items, as drivine gives a row of several columns.",
                )
            }
            rowOrder = orderOf(select)
            // In a statement that writes, the tests of kinds only the row tells that its items read, of the rows it reads (#493).
            val kindTests = mutableListOf<String>()
            fun <T> tested(body: () -> T): T = if (!guardable(select)) body() else gathered(body).let { (value, tests) -> kindTests += tests; value }
            val compiled = countingBeside(select) { items.map { item ->
                item.name to tested { aggregating(item.expression) { item(item.expression, select) } }.let { value ->
                    // Typed as Neo4j types what it is bound to, for a truth value written beside it ([plannedAsAny]).
                    if (value !is Value.Json) value
                    else value.copy(planned = plannedAsAny(item.expression, select.scope), itemsPlanned = itemsPlannedAsAny(item.expression, select.scope))
                }
            } }
            val aggregating = groupsRows(projection, items)
            // Where rows are compared (DISTINCT, GROUP BY), each item is compared as [compared] has it.
            val compared = projection.distinct || aggregating
            // An item that may be a number carries the store's number keys beside it where a query after reads them (see
            // numberKeys): read once here, where the value is, as a property by its own path. Not where rows are compared (DISTINCT,
            // GROUP BY), which compare an item by itself, or by the keys the store groups it by ([groupedValue], [distinctKeys]),
            // no query after reading them: those are no carried keys, which grouped by too, an aggregate over a few walks took a
            // third as long again and more (drivine-cypher-spec#547).
            var columns = compiled.mapIndexed { i, (_, value) ->
                val column = if (compared) compared(value) else value
                // Where no query after reads it, or in a query of a UNION in CALL { … }, whose columns are matched, a value carried
                // with keys is carried without them.
                "c${i + 1}" to when {
                    contains(items[i].expression, ::isAggregate) -> column
                    !keysLeft && !compared && keysAfter -> keyed(column)
                    else -> (column as? Value.Json)?.takeIf { it.keys != null }?.copy(keys = null) ?: column
                }
            }
            // Where rows are compared, the number keys a query before carries beside an item are what compares it there too
            // ([groupedValue], [distinctKeys]): read of their columns, not of the item's again (see carriedKeys).
            if (compared) {
                compiled.zip(columns).forEach { (item, column) ->
                    val keys = (item.second as? Value.Json)?.keys
                    val value = column.second as? Value.Json
                    if (keys != null && value != null) carriedKeys[value.inflight ?: value.sql] = keys
                }
            }
            // Whether rows compared are compared by an item's value as the store keys it ([groupedValue]), not as the item is: one
            // that may be a number, an integer or a text the statement makes is compared as it is. Not a long value whose keys
            // the store would write out again for each (Oracle's), which is compared as it is too.
            val keyedItems = columns.map { (_, value) -> compared && value is Value.Json && value.groupedByValue() && value.groupedBy(value.inflight ?: value.sql) != null }
            // A DISTINCT of rows that come in an order, and that orders them no way of its own, keeps each row where the first of
            // its kind came, as Neo4j keeps it (#316): each row is numbered in that order, and the distinct rows are ordered by the
            // least number of each. A SELECT DISTINCT keeps no order: Oracle hashes or sorts its rows, and Postgres may, by its plan.
            // Only where the order is seen: by its own SKIP or LIMIT, or by what reads its rows ([orderSeen]). Elsewhere, as where
            // only count() reads them, the SQL is as it was. Not a procedure's, `db.labels()`'s: its rows, each label of each node,
            // come in no order Neo4j gives, but each node's labels in theirs.
            val procedural = items.any { item -> variablesIn(item.expression).any(Procedure::reads) }
            val orderSeenHere = select.order.isNotEmpty() && (orderSeen || projection.skip != null || projection.limit != null) && !procedural
            val numbered = projection.distinct && !aggregating && projection.orderBy.isEmpty() && orderSeenHere
            // A DISTINCT whose item may be a number, on a store that keeps one distinct by its value ([distinctByValue]), as SQLite
            // must, whose text kept `1` from `1.0`, and Oracle, whose JSON found 1e200 equal to -1e200: its rows are numbered too, in
            // their order where it is seen, and grouped by the items' values ([groupedValue]); each distinct row is its first row,
            // whose columns are read beside the least number of its kind (drivine-cypher-spec#315). Not a procedure's, whose rows
            // are labels and types, texts. On Oracle, where no order is seen, a GROUP BY of its items ([distinctGrouped]).
            val keptByValue = projection.distinct && !aggregating && distinctByValue && !procedural && keyedItems.any { it }
            // Only where each item may be a key of a GROUP BY, holding no subquery (ORA-22818), told by the word, so a property
            // `n.selected` read by its path is grouped by, nor a parameter, each mention of which the driver binds as a marker of
            // its own, so the item read is not the one grouped by (ORA-00979, as heldFirst holds one); and each order term is
            // worked out of the items after it, or is one: a term that reads more of the row, as one over an aggregate worked out
            // first does, is worked out where the rows are, which a GROUP BY reads no column of but its keys (ORA-00979). Else its
            // rows are numbered and grouped, as on SQLite.
            val groupable = items.none { item -> contains(item.expression) { it is Expression.Parameter } } &&
                columns.all { (_, value) -> value.groupKeys().none(SUBQUERY::containsMatchIn) } &&
                projection.orderBy.all { sort ->
                    items.any { it.expression == sort.expression } ||
                        !contains(sort.expression) { isAggregate(it) || it is Expression.Variable && it.name.startsWith("#aggregate") }
                }
            val groupedDistinct = keptByValue && distinctGrouped && !numbered && groupable
            val byValue = keptByValue && !groupedDistinct
            // Whether the query groups its rows: where it aggregates, or keeps them distinct by a GROUP BY of its items.
            val grouping = aggregating || groupedDistinct
            // A list or a map the rows are grouped by, keyed by its numbers' values ([groupedContainer]), is worked out once for each
            // row, in a source joined beside them where the store keys it so ([containerKeyView]), and read of it: on Oracle, its
            // key written out over the value worked the value's text out again at each mention, and a DISTINCT of 250,000 lists took
            // three times as long as of their JSON; read of the source, a fifth less (drivine-cypher-spec#587). Not an item that
            // aggregates, nor one carried in flight, nor where the rows have no source to join it beside. A DISTINCT kept in an
            // order seen ([byValue]) works its keys out so too, as columns its rows give the query that groups them: written out
            // over the item there, each built the list's JSON again, and such a DISTINCT of 250,000 lists took half as long again.
            // Not beside a variable-length walk, nor of an item that holds a subquery, as a sort's view is joined to none
            // ([sortValueView]): its keys are written out over its column in the query that groups the rows, as before.
            val keyViewed = mutableSetOf<String>()
            if ((grouping || byValue && !select.walks && !probing) && viewsContainerKeys && select.sources.isNotEmpty()) {
                columns = columns.mapIndexed { i, pair ->
                    val value = pair.second
                    if (!keyedItems[i] || value !is Value.Json || value.inflight != null || value.mayBeNumber() || !value.mayHoldNumberWithin() ||
                        contains(items[i].expression, ::isAggregate) || byValue && SUBQUERY.containsMatchIn(value.sql)
                    ) return@mapIndexed pair
                    val view = alias("gk")
                    val source = containerKeyView(value.sql, view) ?: return@mapIndexed pair
                    select.source(source)
                    keyViewed += pair.first
                    pair.first to value.copy(sql = "$view.v")
                }
            }
            // Where rows are grouped, an item so keyed is read as the store reads it of its group ([groupedItem]): worked out of
            // its keys on Oracle, which keys a number by its value alone, not its JSON, so the integer 2^53 and the float 2^53 are
            // one group, and 1e200 and -1e200 two (drivine-cypher-spec#547). As it is elsewhere.
            val read = if (!grouping) columns else columns.mapIndexed { i, pair ->
                val value = pair.second
                if (!keyedItems[i] || value !is Value.Json || contains(items[i].expression, ::isAggregate)) pair
                else pair.first to (value.inflight?.let { value.copy(inflight = value.groupedRead(it)) } ?: value.copy(sql = value.groupedRead(value.sql)))
            }
            val selectList = read.flatMap { (column, value) -> value.columns(column) }.toMutableList()
            // A DISTINCT over groups compares such an item by its group's keys too, which the select list may read: its value
            // alone may be equal to another group's, as Oracle's JSON found 1e200 equal to -1e200.
            if (projection.distinct && aggregating) {
                columns.forEachIndexed { i, (column, value) ->
                    if (read[i] !== columns[i] && value is Value.Json) value.groupedBy(value.inflight ?: value.sql)!!.forEachIndexed { k, key -> selectList += "$key AS ${column}g${k + 1}" }
                }
            }
            // A row of DISTINCT whose item is NaN, equal to nothing, is kept apart, as Neo4j keeps it (drivine4j#685): its own
            // number beside it, which no other row has. Only where an item may be NaN ([bareNaN]), so a statement given and working
            // out none compiles as it did. It binds no value in a subquery: so bound beside the DISTINCT of a CALL { … }'s query,
            // Oracle (23.26) read the values of the row the CALL runs for as null, `NO_DECORRELATE` or not, as
            // `UNWIND [0.0, 1.0] AS z CALL (z) { RETURN DISTINCT z / z AS v } RETURN z, v` gave v null (drivine4j#502).
            // A DISTINCT grouped by its items keeps such a row apart as a group does, by a key of its own.
            if (projection.distinct && !grouping) {
                val nans = compiled.zip(columns).mapNotNull { (item, column) ->
                    (column.second as? Value.Json)?.takeIf { (item.second as? Value.Json)?.let(::mayBeFloat) == true }?.let { unshared { bareNaN(it.sql) } }
                }
                if (nans.isNotEmpty()) selectList += "CASE WHEN ${nans.joinToString(" OR ") { "($it)" }} THEN $rowNumber END AS d1"
            }
            // An order is written over the items' names, and where nothing is grouped or kept distinct, the variables too.
            val name = alias("p")
            // An item carried with the store's number keys ([keyed]), where no rows are compared: an order of the item in the query
            // after reads them from their columns, where read of the item's column again they would be read through a property's
            // text.
            columns.forEach { (column, value) ->
                (value as? Value.Json)?.keys?.let { keys -> keyedColumns["$name.$column"] = keys.indices.map { "$name.${column}k${it + 1}" } }
            }
            // Where rows are compared, an order term of the items that is no item is read over their columns, once compared:
            // a group is keyed by an item, and by no part of one.
            val itemColumns = items.zip(columns).associate { (item, pair) -> item.name to pair.second.columnsOf(name, pair.first) }
            val after = mutableMapOf<String, List<String>>()
            // The sources such a term is worked out once in, beside the rows of the query that sorts ([sortValueView]), so its
            // number keys are read of its column: else Oracle sorted it by its JSON alone, through a decimal `NUMBER`, and 1e-200
            // came after 1e200 (drivine-cypher-spec#597). Not beside a variable-length walk, where a term binds nothing it needn't;
            // nor for a term that reads a pattern or a subquery (`COUNT { … }`, `EXISTS { CALL … }`, a pattern comprehension), whose
            // walks and calls Oracle (23.26) is known to close the session over in a source of their own (ORA-03113), and which
            // give integers or lists, sorted by their JSON as before.
            val sortViews = mutableListOf<String>()
            val sortView = if (!viewsSortValues || select.walks) null else { json: String ->
                alias("sk").let { view -> sortValueView(json, view)?.let { sortViews += it; "$view.v" } }
            }
            fun sortViewOf(term: Expression) = sortView.takeUnless {
                holdsSubquery(term) || contains(term) { it is Expression.Subquery || it is Expression.PatternComprehension || it is Expression.PatternPredicate || it is Expression.Exists }
            }
            // A term worked out in the query is sorted by in the query that reads it: the value carried out as a column, and
            // what sorts it (JSON's null as SQL's) worked out of that column. Oracle (23.26), sorting by a value that reads
            // the row more than once beside a variable-length walk, closes the session.
            val sorted = mutableMapOf<String, (String) -> List<String>>()
            // An item made anew for each row, randomUUID(), is sorted by of its column, as it is given, not made again: see [once].
            val anew = items.filter { contains(it.expression, ::isAnew) }.map { it.name }.toSet()
            var sortsAnew = false
            fun carried(column: String, value: () -> Value, aggregates: Expression) {
                val (carried, numbered, sorts) = aggregating(aggregates) { sortTerm(value()) }
                selectList += "$carried AS $column"
                // The value's number keys (see numberKeys) carried beside it, each read once, where the value is read, where
                // the store reads them so ([carriesNumberKeys]): read again of the column in the query after, a property read
                // through its text would be read through it for each. Any other value's are read of its column there.
                // Not where rows are compared: read of the value by its path beside a GROUP BY of its JSON, a key was no group's
                // (ORA-00979); they are read of the column it is carried in, after.
                if (!numbered || compared || !carriesNumberKeys(carried)) {
                    sorted[column] = { at -> sorts(at, if (numbered) numberKeys(at) else emptyList()) }
                    return
                }
                val keyColumns = numberKeys(carried).mapIndexed { k, key -> "${column}k${k + 1}".also { selectList += "$key AS $it" } }
                sorted[column] = { at -> sorts(at, keyColumns.map { "$name.$it" }) }
            }
            // The keys each such item is grouped by after, read here where it is ([distinctKeys]), as columns of their own.
            if (byValue) {
                columns.forEachIndexed { i, (column, value) ->
                    if (keyedItems[i] && value is Value.Json) distinctKeys(value.inflight ?: value.sql).forEachIndexed { k, key -> selectList += "$key AS ${column}g${k + 1}" }
                }
            }
            // A list or a map so kept, keyed by its numbers' values ([groupedContainer]), has those keys worked out here too, as
            // columns of their own, where the store reads a group's keys of a view ([viewsContainerKeys]): the query that groups by
            // them reads their columns, as Oracle groups by no subquery (ORA-22818), which such a key may come to hold
            // (drivine-cypher-spec#587). Each is read of the source the item was worked out in, beside the rows, as a group's is
            // ([containerKeyView]); an item worked out in none is keyed over its column by the query that groups, as before.
            val containerKeyColumns = mutableMapOf<String, List<String>>()
            if (byValue && viewsContainerKeys) {
                columns.forEachIndexed { i, (column, value) ->
                    if (column !in keyViewed || !keyedItems[i] || value !is Value.Json || value.mayBeNumber() || !value.mayHoldNumberWithin()) return@forEachIndexed
                    groupedContainer(value.inflight ?: value.sql)?.let { keys ->
                        containerKeyColumns[column] = keys.mapIndexed { k, key -> "${column}h${k + 1}".also { selectList += "$key AS $it" } }
                    }
                }
            }
            // In no order seen, as the store numbers rows as they come ([rowNumber]): Oracle refuses a window with no ORDER BY
            // (ORA-30485).
            if (numbered || byValue) selectList += "${if (orderSeenHere) "ROW_NUMBER() OVER (ORDER BY ${orderOf(select)})" else rowNumber} AS rn"
            // Where rows are grouped, a term's number keys are read of the values the groups are keyed by, not by their paths
            // (see groupedReads).
            // An order term that is an item, by the item it is: see the query that groups a DISTINCT's rows by value.
            val itemSorted = mutableMapOf<String, Int>()
            val sorts = groupedReads(grouping) { projection.orderBy.mapIndexed { i, sort ->
                val column = "s${i + 1}"
                // An order term that is an item, as written, is that item: so it may be ordered by where rows are compared.
                val item = items.indexOfFirst { it.expression == sort.expression }
                // A variable an item is named after is that item, not the variable of that name before it.
                val overItems = if (!aggregating) null else replaced(sort.expression) { part ->
                    if (part is Expression.Variable && part.name in itemColumns) part else items.firstOrNull { it.expression == part }?.let { Expression.Variable(it.name) }
                }
                when {
                    contains(sort.expression) { it is Expression.Variable && it.name in anew } && variablesIn(sort.expression).all { it in itemColumns } -> {
                        after[column] = sortable(expression(sort.expression, itemColumns), sortViewOf(sort.expression))
                        sortsAnew = true
                    }
                    // One that may be JSON's null, where rows are compared, as its column is grouped by: see [compared].
                    // Where rows are grouped, an item read of its group ([groupedItem]) is so read here too.
                    item >= 0 -> {
                        itemSorted[column] = item
                        carried(column, {
                            if (read[item] !== columns[item]) read[item].second
                            else compiled[item].second.let { if (compared && mayBeJsonNull(it)) columns[item].second else it }
                        }, sort.expression)
                    }
                    compared && !contains(sort.expression) { isAggregate(it) || it is Expression.Variable && it.name.startsWith("#aggregate") } ->
                        after[column] = sortable(expression(sort.expression, itemColumns), sortViewOf(sort.expression))
                    // Where rows are grouped, so is one whose every aggregate and key is an item, each such part read by its item's
                    // name, as aggregatesFirst reads it: worked out in the query, each key is read again as the GROUP BY reads it
                    // ([keysRead]), on Oracle through its text ([itemProperty]), at each level of an operation over it, and
                    // `me.age + count(you.age)` compiled to twice what it did in 0.3.0 (#413).
                    overItems != null && !holdsSubquery(overItems) && !contains(overItems, ::isAggregate) && variablesIn(overItems).all { it in itemColumns } ->
                        after[column] = sortable(expression(overItems, itemColumns), sortViewOf(overItems))
                    // One that aggregates reads the rows it aggregates, as an item does; so does one that reads an aggregate
                    // aggregatesFirst worked out first, which no item is. Beside a variable-length walk it binds no value in a
                    // subquery: carried out of a WITH's query, one so bound closes Oracle's (23.26) session (ORA-03113), as
                    // `WITH b ORDER BY toString(coalesce(b.name, b.title))` did, its argument long enough to be bound. Elsewhere
                    // it does, so operations nested in it compile to a statement that grows with them, not exponentially.
                    // Where rows are grouped, a part of it that is an item keying the groups reads that item's column value, as
                    // the GROUP BY does: Oracle refuses another read of the key (ORA-00979), as `me.age` read from the
                    // properties beside `me.age AS age` read through its text ([itemProperty]) was (#413).
                    else -> {
                        val (overKeys, keys) = if (aggregating) keysRead(sort.expression, items, read) else sort.expression to emptyMap()
                        val term = { carried(column, { tested { expression(overKeys, select.scope + compiled.toMap() + keys) } }, sort.expression) }
                        if (select.walks) unshared(term) else term()
                    }
                }
                column to sort.descending
            } }.ifEmpty {
                if (numbered) listOf("o1" to false)
                else if (compared) emptyList() else select.order.mapIndexed { i, (term, descending) ->
                    val name = "o${i + 1}"
                    selectList += "$term AS $name"
                    name to descending
                }
            }
            val groupBy = if (!grouping) emptyList() else {
                val keys = mutableListOf<String>()
                items.zip(columns).forEach { (item, pair) ->
                    if (!contains(item.expression, ::isAggregate)) keys += pair.second.groupKeys()
                    // A variable an aggregating item reads beside its aggregates is read as it is, so it is a key as it is too, where
                    // the store keys it otherwise ([groupedItem]).
                    else variablesOutsideAggregates(item.expression).forEach { variable ->
                        select.scope[variable]?.let { value ->
                            keys += value.groupKeys()
                            (value as? Value.Json)?.let { json -> (json.inflight ?: json.sql).takeIf { json.groupedRead(it) != it } }?.let { keys += it }
                        }
                    }
                }
                // A key that is NaN, equal to nothing, makes a group of each row, as Neo4j groups it (drivine4j#688): by a value made
                // for each row beside it. Only where a key may be NaN ([bareNaN]), so a statement given and working out none compiles
                // as it did. One value for the row, where any of its keys is NaN.
                val nans = compiled.zip(columns).mapNotNull { (item, pair) ->
                    val (name, value) = item
                    if (items.first { it.name == name }.expression.let { contains(it, ::isAggregate) }) return@mapNotNull null
                    // Written out, not bound in a subquery as Oracle's test binds a long value: Oracle groups by no subquery (ORA-22818).
                    (pair.second as? Value.Json)?.takeIf { (value as? Value.Json)?.let(::mayBeFloat) == true }?.let { unshared { bareNaN(it.sql) } }
                }
                if (nans.isNotEmpty()) {
                    val apart = "CASE WHEN ${nans.joinToString(" OR ") { "($it)" }} THEN ${uuid()} END"
                    keys += apart
                    // DISTINCT over the groups keeps each such group apart too, as Neo4j keeps it (drivine4j#685): by that value, the
                    // one row's of its group, as an aggregate, which the select list may read where it may not read a key it groups by.
                    if (projection.distinct && aggregating) selectList += "MIN($apart) AS d1"
                }
                keys.distinct()
            }
            // A numbered DISTINCT whose rows a WITH passes on reads that WITH's query with its ORDER BY, on purpose, though the
            // ROW_NUMBER() sorts them by the same terms: without it, Postgres and Oracle plan the window worse, about 70% and 90%
            // slower than a SELECT DISTINCT at 100k rows, against about 6% and 45% with it (drivine-cypher-spec#316).
            guarded(select, kindTests)
            guard(select)
            val rows = buildList {
                add(select.head("${if (projection.distinct && !numbered && !byValue && !groupedDistinct) "DISTINCT " else ""}${selectList.joinToString(",\n       ")}"))
                addAll(select.from())
                select.whereClause()?.let(::add)
                if (groupBy.isNotEmpty()) add("GROUP BY ${groupBy.joinToString(", ")}")
            }.joinToString("\n")
            // The distinct rows, each with the least number of its kind ([numbered]): grouped by every column the DISTINCT compares,
            // a NaN's d1 among them, which keeps that row apart.
            // Kept distinct by value ([byValue]), the rows are grouped by each item's columns, one that may be a number by its value,
            // and by d1; any other column, an order term's, is read of the group's first row, as SQLite reads a column that is no key
            // beside a single min(), from the row that gives it (sqlite.org/lang_select.html, "Bare columns in an aggregate query").
            // On a store that reads only keys and aggregates where rows are grouped (Oracle), an item kept by value is read as a
            // group reads it ([groupedItem]), of the keys read where it was ([distinctKeys]) and carried beside it; an order term
            // that is an item compared as it is is a key too, as that item is; any other column that is no key is read of the
            // group's first row ([firstRow]). SQLite reads each as it is, of the group's first row.
            val inner = if (!numbered && !byValue) rows else {
                val q = alias("q")
                val kept = selectList.map { it.substringAfterLast(" AS ") }.filter { it != "rn" }
                val carriedBeside = { column: String -> kept.filter { Regex("${column}g\\d+").matches(it) } }
                val keyedColumns = mutableSetOf<String>()
                fun first(column: String) = firstRow("$q.$column", "$q.rn")
                // Order terms that are items compared as they are, keys as those items are, where the store reads no other column.
                val sortKeys = itemSorted.filter { (column, item) -> byValue && column in kept && !keyedItems[item] && first(column) != "$q.$column" }.keys
                val keyNames = mutableSetOf<String>()
                val keys = if (!byValue) kept.map { "$q.$it" } else {
                    columns.withIndex().flatMap { (i, column) ->
                        val names = column.second.columnKinds(column.first).map { it.first }
                        if (!keyedItems[i]) names.also { keyNames += it }.map { "$q.$it" }
                        else {
                            keyedColumns += column.first
                            carriedBeside(column.first).takeIf { it.isNotEmpty() }?.let { beside -> carriedKeys["$q.${column.first}"] = beside.map { "$q.$it" } }
                            names.flatMap { name ->
                                val worked = containerKeyColumns[name]?.takeIf { name == column.first }?.map { "$q.$it" }
                                worked ?: (if (name == column.first) (column.second as Value.Json).groupedBy("$q.$name") else groupedValue("$q.$name")) ?: listOf("$q.$name")
                            }
                        }
                    } + listOfNotNull("$q.d1".takeIf { "d1" in kept }) + sortKeys.map { "$q.$it" }
                }
                val besides = columns.flatMap { carriedBeside(it.first) }.toSet() + containerKeyColumns.values.flatten()
                val keptRead = kept.filter { it !in besides }.map { column ->
                    when {
                        !byValue || column in keyNames || column in sortKeys || column == "d1" -> "$q.$column AS $column"
                        // A list or a map keyed by its numbers' values is no key, and is read of the first row of its kind, as
                        // Neo4j keeps it: `[1]` before `[1.0]` is `[1]` (drivine-cypher-spec#587).
                        column in keyedColumns -> (columns.first { it.first == column }.second as Value.Json).let { value ->
                            if (!value.mayBeNumber() && groupsContainers && value.mayHoldNumberWithin()) "${first(column)} AS $column"
                            else "${value.groupedRead("$q.$column")} AS $column"
                        }
                        else -> "${first(column)} AS $column"
                    }
                }
                "SELECT ${keptRead.joinToString(", ")}, MIN($q.rn) AS o1\n" +
                    "FROM (\n${indent(rows)}\n) $q\nGROUP BY ${keys.joinToString(", ")}"
            }
            // What sorts a term in the query that reads this one: worked out there, of the column carried out, or that column.
            // Each is named for the query after it, which sorts by them in turn: the last by the term's column, any before it,
            // where its kind comes ([openSortKey]) or a list's key ([listSortKeys]), by that column with a number after it.
            fun sortedBy(column: String): List<Pair<String, String>> =
                (after[column] ?: sorted[column]?.invoke("$name.$column") ?: listOf("$name.$column")).let { terms ->
                    terms.mapIndexed { i, term -> (if (i == terms.lastIndex) column else "${column}_${i + 1}") to term }
                }
            val order = sorts.flatMap { (column, descending) -> sortedBy(column).map { (named, _) -> named to descending } }
            var identity: String? = null
            var numbers = emptyList<Boolean>()
            var containers = emptyList<Boolean>()
            val outerColumns = if (final) {
                val read = columns.map { (column, value) -> value.columnsOf(name, column) }
                numbers = read.map { (it as? Value.Json)?.keyedByValue() == true }
                containers = read.map { (it as? Value.Json)?.mayHoldNumberInside() == true }
                if (statement) returned = columnsReturned(items.map { it.name }, read)
                val values = if (statement && typed) read.mapIndexed { i, value -> if (i in untagged) json(value) else output(value) } else read.map(::json)
                // A value that may be JSON's null is given as SQL's where a UNION compares rows by it; in a row of several, a list's item,
                // SQL's null is JSON's (#500).
                val result = if (values.size == 1) values.single().let { if (distinctParts && it.jsonNull) comparedNull(it.sql) else it.sql }
                else jsonArray(values.map { it.sql })
                // Where a UNION compares rows by it, a row that holds a node or a relationship is compared by its identity too (drivine4j#213).
                identity = if (distinctParts && identifiedParts) rowIdentity(read) else null
                "${if (statement) returned(result) else result} AS result${identity?.let { ", $it AS identity" }.orEmpty()}"
            } else {
                (columns.flatMap { (column, value) -> value.columns(column).map { "$name.${it.substringAfterLast(" AS ")}" } } +
                    sorts.flatMap { (column, _) -> sortedBy(column).map { (named, term) -> "$term AS $named" } }).joinToString(", ")
            }
            val outer = buildList {
                add("SELECT $outerColumns")
                add("FROM (\n${indent(if (sortsAnew) once(inner) else inner)}\n) $name")
                sortViews.forEach { add(crossJoin(it)) }
                if (sorts.isNotEmpty()) {
                    add("ORDER BY ${sorts.flatMap { (column, descending) -> sortedBy(column).map { (_, term) -> orderTerm(term, descending) } }.joinToString(", ")}")
                }
                addAll(page(projection.skip?.let(::count), projection.limit?.let(::count)))
            }.joinToString("\n")
            // What each item is bound to in the query that reads this one: its columns, which that query names.
            val scope = items.zip(columns).associate { (item, pair) -> item.name to pair.second.columnsOf(PENDING, pair.first) }
            val kinds = columns.flatMap { (column, value) -> value.columnKinds(column) } + order.map { (column, _) -> column to false }
            // An item that aggregates is one value of its group, read as any other.
            val costlyItems = items.zip(columns).filter { (item, pair) -> !contains(item.expression, ::isAggregate) && (pair.second as? Value.Json)?.sql?.let(::costly) == true }
                .map { it.first.name }.toSet()
            val viewable = viewsContainerKeys && !probing && select.sources.isNotEmpty() && !select.walks &&
                compiled.none { (_, value) -> (value as? Value.Json)?.let { SUBQUERY.containsMatchIn(it.inflight ?: it.sql) } == true }
            return Projected(outer, scope, order, kinds, identity = identity != null, costly = costlyItems, numbers = numbers, containers = containers, viewable = viewable)
        }

        /**
         * The identity of a row of the items [items], as a part of a `UNION` that compares rows gives it beside its `result`: the
         * row's value as JSON that compares, with each node or relationship in it as its id ([identityOf]), so that two
         * different nodes or relationships with equal properties are two rows, as on a graph engine (drivine4j#213). Null where
         * no item holds one: such a row is compared by its value alone, and the SQL is as it was.
         */
        private fun rowIdentity(items: List<Value>): String? {
            if (items.size > 1) return identityHolding(items) { ids -> jsonArray(ids) }
            val item = items.single()
            val identity = identityOf(item) ?: return null
            // JSON's null as SQL's, as the result gives it.
            return if ((item as? Value.Json)?.jsonNull == true) comparedNull(identity) else identity
        }

        /**
         * [value] as rows are compared by it, where they are grouped or kept distinct: JSON as what compares, and JSON's null,
         * which a value read out of a map or a list may be ([Value.Json.jsonNull]), and SQL's as one, as Cypher has one null (#500).
         * It may still be JSON's null, as Oracle's [groupedNull] gives it, so it is still read as one that may be. In a part of a
         * `UNION` that compares rows ([distinctParts]) it is SQL's, as another part's value that is never JSON's null gives it.
         */
        private fun compared(value: Value): Value = when {
            value !is Value.Json -> value
            value.jsonNull -> comparable(value).let { value.copy(sql = if (distinctParts) comparedNull(it) else groupedNull(it), ordered = false, inflight = null, inflightItems = null) }
            value.ordered -> value.copy(sql = comparable(value), ordered = false, inflight = null, inflightItems = null)
            else -> value
        }

        /**
         * [term], each part of it that is an item of a grouping projection keying the groups, one of [items], read by a
         * name no variable has, and what each such name is bound to: the item's value among [columns], as it is grouped by.
         * [replaced] reads no comprehension's, quantifier's or reduce's own expressions, so a part it reads is never one
         * whose variables such a one binds again: a key is read beside `[me IN [1] | me]` as anywhere else.
         */
        private fun keysRead(term: Expression, items: List<Projection.Item>, columns: List<Pair<String, Value>>): Pair<Expression, Map<String, Value>> {
            val keys = items.withIndex().filter { (_, item) -> !contains(item.expression, ::isAggregate) && variablesIn(item.expression).isNotEmpty() }
                .associate { (i, item) -> item.expression to i }
            val bound = mutableMapOf<String, Value>()
            // Named as no variable is, unless quoted so.
            val read = replaced(term) { part -> keys[part]?.let { i -> Expression.Variable("#key ${i + 1}").also { bound[it.name] = columns[i].second } } }
            return read to bound
        }

        /**
         * The rows [select] reads with each randomUUID() that a term of the projection reads inside a larger expression made
         * first ([anewBefore]), and the projection with the term reading that UUID's column; null where there is none. A term
         * that is a randomUUID() alone is a column of the projection already. Two items written alike are given a UUID each,
         * as in Neo4j; an order term written as an item reads that item's, as Neo4j sorts by the item.
         */
        private fun anewFirst(select: Select, projection: Projection, items: List<Projection.Item>): Pair<Select, Projection>? {
            val itemTerms = items.map { it.expression }
            val orderTerms = projection.orderBy.map { it.expression }.filter { it !in itemTerms }.distinct()
            val (made, read) = anewBefore(select, itemTerms + orderTerms, whole = false) ?: return null
            val reads = itemTerms.zip(read).reversed().toMap() + orderTerms.zip(read.drop(items.size))
            val kept = projection.copy(
                star = false,
                items = items.zip(read) { item, term -> item.copy(expression = term) },
                orderBy = projection.orderBy.map { it.copy(expression = reads.getValue(it.expression)) },
            )
            return made to kept
        }

        /**
         * The rows [select] reads with each randomUUID() that [terms] read made first, for each row, in a `WITH *` of its own,
         * and each term as it reads that UUID's column, in their order; null where there is none, or, where not [whole], where
         * each is a term alone. Worked out in the term, the UUID could be bound in a subquery that reads nothing of the row
         * ([shared]), or read in a comprehension's subquery that reads nothing of it either, and each store works such a
         * subquery out once for the statement: every row was given the same UUID (#412). Made first, it is a column of the
         * row, as a `WITH`'s own randomUUID() is ([once]). One in a comprehension's, a quantifier's, a reduce's or a pattern
         * comprehension's own expressions is made again for each item there, as in Neo4j: it is read beside a UUID made first
         * for the row ([seeded]), so that subquery reads the row. Each call is a UUID of its own, in two terms written alike
         * too, as in Neo4j, where `randomUUID() = randomUUID()` is false. [anew] tells a call: see [match] for another.
         */
        private fun anewBefore(select: Select, terms: List<Expression>, whole: Boolean, anew: (Expression) -> Boolean = ::isAnew): Pair<Select, List<Expression>>? {
            // A call read beside a row's UUID already ([isSeeded]) reads the row: left as it is, as a call alone is.
            fun seededHere(e: Expression) = isSeeded(e, madeAnew)
            fun alone(term: Expression) = anew(term) || seededHere(term)
            fun holds(e: Expression): Boolean = anew(e) || (!seededHere(e) && children(e).any(::holds))
            val inBodies = terms.any { seeded(it, ANEW, madeAnew) != it }
            if (!inBodies && terms.none { (whole || !alone(it)) && holds(it) }) return null
            val made = mutableListOf<Projection.Item>()
            val seed = if (!inBodies) null else anewVariable().also { made += Projection.Item(Expression.Function("randomUUID", false, emptyList()), it) }
            val reads = terms.map { term ->
                if (!whole && alone(term)) term
                else replaced(term) { e ->
                    if (anew(e)) Expression.Variable(anewVariable()).also { made += Projection.Item(e, it.name) } else e.takeIf(::seededHere)
                }
                    .let { read -> if (seed == null) read else seeded(read, seed, madeAnew) }
            }
            val with = Projection(false, true, made, emptyList(), null, null)
            // Kept apart, as sortsFirst keeps its own, so no store merges it back into the query that reads it.
            return with(select, Clause.With(with, null), select.scope.filterKeys { it !in select.bound }, apart = true) to reads
        }

        /**
         * On a store that aggregates no `CASE` holding a subquery ([aggregatesCaseSubqueries]), the rows [select] reads with
         * each aggregate's argument that is such a `CASE` worked out first, in a `WITH *` of its own, and the projection with
         * the aggregate of that argument read from there: Oracle (23.26) fails `collect(CASE WHEN … THEN [r] ELSE [m.title] END)`
         * with ORA-00979, or closes the session (ORA-03113). Null where there is none.
         */
        private fun casesFirst(select: Select, projection: Projection, items: List<Projection.Item>): Pair<Select, Projection>? {
            if (aggregatesCaseSubqueries) return null
            val arguments = linkedSetOf<Expression>()
            // Those of a collect whose list is read, not only counted by size(): see below.
            val gathered = linkedSetOf<Expression>()
            (items.map { it.expression } + projection.orderBy.map { it.expression }).forEach { term ->
                val sized = mutableListOf<Expression>()
                contains(term) { e ->
                    if (e is Expression.Function && e.name.lowercase() == "size") sized += e.arguments
                    if (isAggregate(e) && e is Expression.Function) e.arguments.filter { argument ->
                        // Every subquery is written `SELECT`, so the argument's SQL is searched for one as it is, case and all. Its long
                        // values are written once, as bound ones are ([probing]): written out wherever each was read, as an aggregate's
                        // argument writes them, a temporal CASE's SQL ran to 165 million characters, and one nested again past the JVM's
                        // longest string.
                        contains(argument) { it is Expression.Case } && probed { json(expression(argument, select.scope)).sql }.contains("SELECT")
                    }.forEach {
                        arguments += it
                        if (e.name.lowercase() == "collect" && sized.none { s -> s === e }) gathered += it
                    }
                    false
                }
            }
            if (arguments.isEmpty()) return null
            // Gathered by collect, a list of nodes or relationships beside a value of another kind, or the null of a CASE with no
            // ELSE, closes Oracle's (23.26) session (ORA-03113) wherever the CASE is worked out: refused, as Oracle gave an error of
            // its own for it (ORA-00979) before. Counted, by count() or the size() of the collect, it is read.
            gathered.forEach { argument ->
                contains(argument) { e ->
                    if (e is Expression.Case) {
                        val kinds = (e.alternatives.map { it.second } + listOfNotNull(e.otherwise)).map { unshared { expression(it, select.scope) } is Value.Entities } +
                            listOfNotNull(false.takeIf { e.otherwise == null })
                        if (kinds.any { it } && !kinds.all { it }) unsupported("On Oracle, an aggregate of a CASE that gives a list of nodes or relationships beside a value of another kind")
                    }
                    false
                }
            }
            // Named as no variable is, unless quoted so.
            val names = arguments.associateWith { "#case${++counter}" }
            val with = Projection(false, true, names.map { (argument, name) -> Projection.Item(argument, name) }, emptyList(), null, null)
            fun cased(expression: Expression) = replaced(expression) { names[it]?.let(Expression::Variable) }
            val kept = projection.copy(
                star = false,
                items = items.map { it.copy(expression = cased(it.expression)) },
                orderBy = projection.orderBy.map { it.copy(expression = cased(it.expression)) },
            )
            // Kept apart, or Oracle merges it back into the query that aggregates.
            return with(select, Clause.With(with, null), apart = true) to kept
        }

        /**
         * The rows [select] reads with each aggregate's argument that [shared] would bind a value in, or that is [costly], worked out
         * first, in a `WITH *` of its own, and the projection with the aggregate of that argument read from there; null where there
         * is none.
         * An aggregate's argument is compiled with no value bound ([aggregating]): bound in a subquery around the aggregate,
         * a value would be taken from the group the aggregate reads, which no store reads from a subquery's FROM. Unbound, an
         * operation that reads its operands more than once writes them out again at each level, and `count(t + duration({minutes: i}))`
         * compiled to megabytes (#333). Worked out first, for each row, the argument binds its values as any item does, and
         * the aggregate reads its column, as it does where a `WITH` works it out first in the statement itself.
         */
        private fun sharedFirst(select: Select, projection: Projection, items: List<Projection.Item>): Pair<Select, Projection>? {
            if (!sharing) return null
            // Order terms too, beside a variable-length walk as well: there `project` binds no value in one that is none of the
            // items, so worked out here, in a WITH's item, is the only place its aggregate's argument binds one.
            val terms = items.map { it.expression } + projection.orderBy.map { it.expression }
            val arguments = linkedSetOf<Expression>()
            terms.forEach { term ->
                contains(term) { e ->
                    if (isAggregate(e) && e is Expression.Function) e.arguments.filter { it !in arguments && bindsOrCostly(it, select) }.forEach { arguments += it }
                    false
                }
            }
            if (arguments.isEmpty()) return null
            // Named as no variable is, unless quoted so.
            val names = arguments.associateWith { "#shared${++counter}" }
            val with = Projection(false, true, names.map { (argument, name) -> Projection.Item(argument, name) }, emptyList(), null, null)
            fun shared(expression: Expression) = replaced(expression) { term ->
                if (isAggregate(term) && term is Expression.Function) term.copy(arguments = term.arguments.map { names[it]?.let(Expression::Variable) ?: it }) else null
            }
            val kept = projection.copy(
                star = false,
                items = items.map { it.copy(expression = shared(it.expression)) },
                orderBy = projection.orderBy.map { it.copy(expression = shared(it.expression)) },
            )
            // Kept apart, as casesFirst keeps its own, so no store merges it back into the query that aggregates.
            return with(select, Clause.With(with, null), select.scope.filterKeys { it !in select.bound }, apart = true) to kept
        }

        /**
         * Beside a variable-length walk, the rows [select] reads with each term the projection sorts by that [shared] would
         * bind a value in worked out first, in a `WITH *` of its own, and the projection sorted by that term's column; null
         * where there is none. There `project` binds no value in a term that is none of the items (a value so bound, carried
         * out of a WITH's query, closed Oracle's session), so an operation that reads its operands more than once wrote them
         * out again at each level, and `ORDER BY (datetime(b.at) + duration({minutes: b.m})).minute` compiled to megabytes
         * (#378). Worked out first, for each row, the term binds its values as any item does, as where a `WITH` works it out
         * first in the statement itself.
         *
         * Only where rows are not compared: after DISTINCT or an aggregate, a term is sorted by over the items' columns, as
         * Neo4j sorts by nothing else there. A term that reads an item's name reads that item's expression, as it is sorted
         * by, in a comprehension's, a quantifier's or a reduce's own expressions too. Over aggregatesFirst's grouping `WITH`,
         * whose rows are its groups already, a term over an aggregate's result reads that result's column as any other. Left
         * as it was, in the order these are seen: a term holding an aggregate or randomUUID(); one holding a subquery, whose
         * names neither [scoped] nor [variablesIn] sees; one that reads an item's name where it is not replaced, where a name
         * the comprehension binds would hide it or a variable of the item's expression, in a pattern or as a map projection's
         * variable; and one that, so read, is an item or binds nothing. Of a term left so for its subquery or for an item's name,
         * each largest part that [partFirst] accepts, found through [strictOperands] alone, and that [shared] would bind a value
         * in is worked out first in the same `WITH *`, once however many terms hold it or are it, and the term reads its column
         * (drivine4j#809): left whole, `ORDER BY COUNT { … } * datetime(b.at).minute` compiled to hundreds of kilobytes. An item made
         * anew, randomUUID(), that such a term reads is made first, in a `WITH *` before the term's, and read from there by both.
         * Where a term is [costly], beside no walk too: an item it reads, by its name or as written, is made first so, as one made
         * anew is, and a costly variable that is the term alone is sorted by over the rows kept apart, so the store's function is
         * called once for each row (drivine-cypher-spec#448).
         */
        private fun sortsFirst(select: Select, projection: Projection, items: List<Projection.Item>): Pair<Select, Projection>? {
            if (!sharing || projection.distinct || items.any { contains(it.expression, ::isAggregate) }) return null
            val named = items.associate { it.name to it.expression }
            // Each expression's [costly] asked once: it is compiled to see, and the same item or term was compiled again for each
            // place below that asks, a third of a compile's time over a sort by a moved moment (drivine-cypher-spec#561).
            val costlyTerms = mutableMapOf<Expression, Boolean>()
            fun costlyTerm(expression: Expression) = costlyTerms.getOrPut(expression) { costly(expression, select) }
            // Beside no walk, only where a term is costly ([costly]): worked out in the query that sorts, the store's function was
            // called again in each place the sort key reads the value (drivine-cypher-spec#448).
            if (!select.walks && projection.orderBy.none { sort -> costlyTerm(scoped(sort.expression) { v, _ -> named[v.name]?.takeIf { v.name !in select.scope } }) }) return null
            val terms = linkedMapOf<Expression, Expression>()
            // Each item made anew that a term reads, by its name, and the column it is made first in.
            val made = linkedMapOf<String, String>()
            // Of a term left as it was, the parts worked out first, and the terms read over them.
            val parts = linkedSetOf<Expression>()
            val overParts = linkedSetOf<Expression>()
            // An item that is the variable of its own name, `b AS b`, is read alike where the parts are worked out.
            val renamed = named.filter { (name, item) -> item != Expression.Variable(name) }.keys
            // Whether a term is a costly variable alone, sorted by over the rows kept apart: see below.
            var keptApart = false
            // Each term that is a costly item as written, and that item's name, which it is sorted by once the item is worked out first.
            val asItems = linkedMapOf<Expression, String>()
            fun partsFirst(term: Expression) {
                val found = mutableListOf<Expression>()
                fun visit(e: Expression) {
                    if (partFirst(e, renamed) && items.none { it.expression == e } && binds(e, select)) found += e
                    else strictOperands(e)?.forEach(::visit)
                }
                visit(term)
                if (found.isEmpty()) return
                parts += found
                overParts += term
            }
            projection.orderBy.map { it.expression }.distinct().forEach { term ->
                // An aggregate is sorted by as `project` sorts it; so is a randomUUID() of its own.
                if (contains(term) { isAggregate(it) || isAnew(it) }) return@forEach
                // A subquery's, `COUNT { … }`'s, names are seen by neither scoped nor variablesIn: one there is read as it was,
                // but for its parts that read no item.
                if (holdsSubquery(term)) return@forEach partsFirst(term)
                // Each item's name read first as a name no variable has, so one left where it is not replaced is seen.
                val marked = scoped(term) { v, local ->
                    v.takeIf { it.name in named && it.name !in local && local.none { name -> name in variablesIn(named.getValue(it.name)) } }
                        ?.let { Expression.Variable("#item ${it.name}") }
                }
                if (variablesIn(marked).any { it in named }) return@forEach partsFirst(term)
                val read = scoped(marked) { v, _ -> if (v.name.startsWith("#item ")) named[v.name.removePrefix("#item ")] else null }
                // An item a term reads, by its name or as written, whose value is costly ([costly]) is worked out first, as one made
                // anew is below, so neither the item nor the term calls the store's function again for the row; a costly variable
                // that is the term alone is sorted by over the rows kept apart, not worked out into a column beside its own, which
                // would call it twice (drivine-cypher-spec#448).
                if (keepsCostlyApart) {
                    contains(marked) { e ->
                        val name = (e as? Expression.Variable)?.name?.takeIf { it.startsWith("#item ") }?.removePrefix("#item ")
                        if (name != null && costlyTerm(named.getValue(name))) made.getOrPut(name) { "#sort${++counter}" }
                        false
                    }
                    items.firstOrNull { it.expression == read && costlyTerm(read) }?.let {
                        made.getOrPut(it.name) { "#sort${++counter}" }
                        asItems[term] = it.name
                    }
                    if (read is Expression.Variable && items.none { it.expression == read } && costlyTerm(read)) {
                        keptApart = true
                        return@forEach
                    }
                }
                // A term that is an item, as written or by its name, is sorted by as `project` sorts it: by the item, bound as it is.
                if (items.none { it.expression == read } && (binds(read, select) || costlyTerm(read))) {
                    terms[term] = read
                    contains(marked) { e ->
                        val name = (e as? Expression.Variable)?.name?.takeIf { it.startsWith("#item ") }?.removePrefix("#item ")
                        if (name != null && contains(named.getValue(name), ::isAnew)) made.getOrPut(name) { "#sort${++counter}" }
                        false
                    }
                }
            }
            if (terms.isEmpty() && parts.isEmpty() && made.isEmpty()) {
                if (!keptApart) return null
                val rows = Projection(false, true, emptyList(), emptyList(), null, null)
                return with(select, Clause.With(rows, null), select.scope.filterKeys { it !in select.bound }, apart = true) to projection
            }
            // An item made anew for each row, randomUUID(), that a term reads is made first, in a WITH of its own, as a WITH's
            // items read none of each other; the projection, compiled again, reads it and works the term out over its column.
            // Worked out in the term, it would be made again, and the rows sorted by a value none of them is given.
            if (made.isNotEmpty()) {
                val with = Projection(false, true, made.map { (name, column) -> Projection.Item(named.getValue(name), column) }, emptyList(), null, null)
                // A term that is such an item as written is sorted by that item, by its name, as `project` sorts it: the item now reads
                // its column, which the term, written out again, would work out again.
                val kept = projection.copy(
                    star = false,
                    items = items.map { item -> made[item.name]?.let { item.copy(expression = Expression.Variable(it)) } ?: item },
                    orderBy = projection.orderBy.map { sort -> asItems[sort.expression]?.let { sort.copy(expression = Expression.Variable(it)) } ?: sort },
                )
                return with(select, Clause.With(with, null), select.scope.filterKeys { it !in select.bound }, apart = true) to kept
            }
            // Named as no variable is, unless quoted so.
            val names = terms.keys.associateWith { "#sort${++counter}" }
            // A part that another term is, as read, is read from that term's column: worked out again, it is bound twice.
            val whole = terms.entries.associate { (term, read) -> read to names.getValue(term) }
            val columns = parts.associateWith { whole[it] ?: "#sort${++counter}" }
            val worked = terms.map { (term, read) -> Projection.Item(read, names.getValue(term)) } +
                parts.filter { it !in whole }.map { Projection.Item(it, columns.getValue(it)) }
            fun overColumns(term: Expression) = replaced(term) { e -> columns[e]?.let(Expression::Variable) ?: e.takeIf { strictOperands(it) == null } }
            val with = Projection(false, true, worked, emptyList(), null, null)
            val kept = projection.copy(
                star = false,
                items = items,
                orderBy = projection.orderBy.map { sort ->
                    names[sort.expression]?.let { sort.copy(expression = Expression.Variable(it)) } ?: sort.takeIf { it.expression in overParts }?.let { it.copy(expression = overColumns(it.expression)) } ?: sort
                },
            )
            // Kept apart, as sharedFirst keeps its own, so no store merges the value it binds back into the query beside the walk.
            return with(select, Clause.With(with, null), select.scope.filterKeys { it !in select.bound }, apart = true) to kept
        }

        /**
         * Whether [part] of an order term [sortsFirst] leaves as it was may be worked out first: it reads no item's name in [items],
         * nor anything whose names [variablesIn] doesn't see (a subquery anywhere, in a comprehension's own expressions too; a
         * pattern; a map projection), and neither aggregates nor makes a value anew.
         */
        private fun partFirst(part: Expression, items: Set<String>): Boolean =
            !holdsSubquery(part) && !contains(part) {
                isAggregate(it) || isAnew(it) || it is Expression.PatternComprehension || it is Expression.PatternPredicate ||
                    it is Expression.Exists || it is Expression.MapProjection
            } && variablesIn(part).none { it in items }

        /**
         * The operands of [expression] where it always reads each of them, an operation of arithmetic, a comparison, a negation or a key read, so a
         * part [sortsFirst] works out of one first is worked out where the term would work it out anyway; null for anything
         * else, which a part is not looked for in: a `CASE`, `coalesce()`, `AND` or a comprehension may read an operand only
         * for some rows, and one worked out first for every row could fail where the term doesn't.
         */
        private fun strictOperands(expression: Expression): List<Expression>? = when (expression) {
            is Expression.Binary -> if (expression.operator in ARITHMETIC || expression.operator in COMPARISONS) listOf(expression.left, expression.right) else null
            is Expression.Unary -> if (expression.operator == Expression.Unary.Operator.NEGATE) listOf(expression.operand) else null
            is Expression.Property -> listOf(expression.subject)
            else -> null
        }

        /**
         * [expression] with each variable [replacement] gives a replacement for replaced, as [replaced] replaces, and in a
         * comprehension's, a quantifier's and a reduce's own expressions too: [replacement] is given the names bound there.
         */
        private fun scoped(expression: Expression, local: Set<String> = emptySet(), replacement: (Expression.Variable, Set<String>) -> Expression?): Expression =
            replaced(expression) { e ->
                fun r(part: Expression, names: Set<String> = local) = scoped(part, names, replacement)
                when (e) {
                    is Expression.Variable -> replacement(e, local)
                    is Expression.ListComprehension -> e.copy(list = r(e.list), where = e.where?.let { r(it, local + e.variable) }, projection = e.projection?.let { r(it, local + e.variable) })
                    is Expression.Quantifier -> e.copy(list = r(e.list), where = e.where?.let { r(it, local + e.variable) })
                    is Expression.Reduce -> e.copy(initial = r(e.initial), list = r(e.list), expression = r(e.expression, local + e.accumulator + e.variable))
                    else -> null
                }
            }

        /**
         * Whether [shared] binds a value in [expression], compiled over the rows [select] reads. Compiled only to see:
         * the names it takes and the functions it declares (a `reduce`'s on Oracle) are given back, so a statement whose
         * aggregates bind nothing compiles as it did.
         */
        private fun binds(expression: Expression, select: Select): Boolean = binds { expression(expression, select.scope) }

        /**
         * Whether [shared] binds a value in [expression] ([binds]), or else it is [costly], compiled once to see both: an aggregate's
         * argument was compiled once for each, which over temporal arithmetic is most of a compile (drivine-cypher-spec#561).
         */
        private fun bindsOrCostly(expression: Expression, select: Select): Boolean {
            var bound = false
            var sql = ""
            binds {
                val was = sharedBindings
                val value = expression(expression, select.scope)
                bound = sharedBindings > was
                // Its JSON only where [costly] is asked, as it was compiled for that alone.
                if (!bound && keepsCostlyApart) sql = runCatching { json(value).sql }.getOrDefault("")
            }
            return bound || keepsCostlyApart && costly(sql)
        }

        /**
         * Whether [expression], compiled over the rows [select] reads, is [costly]: compiled only to see, as [binds] compiles it.
         * Not where it reads what [select] doesn't bind, an item's name.
         */
        private fun costly(expression: Expression, select: Select): Boolean {
            if (!keepsCostlyApart) return false
            var sql = ""
            binds { sql = runCatching { json(expression(expression, select.scope)).sql }.getOrDefault("") }
            return costly(sql)
        }

        /**
         * Whether [shared] would bind a value in [term], over an aggregate's result, where [term] is no aggregate itself:
         * each aggregate in it compiled as it is, with nothing bound ([aggregating]), and the operations over them with
         * [shared] on. Compiled only to see, as [binds] is. An order term reads each item it names, in [named], by its name:
         * the item's value, compiled over the rows [select] reads as `project` compiles it, is bound to that name, so a comprehension's own name hides
         * it as it hides any variable, and the item's expression is never read where a comprehension binds its variables.
         */
        private fun bindsOverAggregates(term: Expression, select: Select, named: Map<String, Expression> = emptyMap()): Boolean {
            if (isAggregate(term) || !contains(term, ::isAggregate)) return false
            return binds {
                // Each item compiled as `project` compiles it, with shared on where it does not aggregate, lest one nested deep be
                // written out again at each level; what it binds is its own, not the term's.
                val items = named.filterKeys { it in variablesIn(term) }.mapValues { (_, item) ->
                    val was = sharedBindings
                    aggregating(item) { expression(item, select.scope) }.also { sharedBindings = was }
                }
                val results = mutableMapOf<String, Value>()
                // Named as no variable is, unless quoted so.
                val over = replaced(term) { part ->
                    if (!isAggregate(part)) null else Expression.Variable("#over${results.size + 1}").also { results[it.name] = unshared { expression(part, select.scope) } }
                }
                expression(over, select.scope + items + results)
            }
        }

        /**
         * Whether [shared] binds a value in what [work] compiles, the names it takes, the functions it declares and the nodes it notes
         * as [anchored], and the columns of one row it notes ([oneRowColumns]), given back: a name taken again later may be another node's, found by nothing but its key. No test of a kind
         * it reads is gathered ([ungathered]): one read outside the query that names its rows, a guard's of a `CALL { … }`'s, failed
         * the statement with a column that is none.
         */
        private fun binds(work: () -> Unit): Boolean {
            compiledToSee++
            val (wasCounter, wasShares, wasBindings) = Triple(counter, shares, sharedBindings)
            val wasFunctions = functions.size
            val wasAnchored = anchored.toSet()
            val wasOneRow = oneRowColumns.toMap()
            try {
                ungathered(work)
                return sharedBindings > wasBindings
            } finally {
                counter = wasCounter
                shares = wasShares
                sharedBindings = wasBindings
                functions.subList(wasFunctions, functions.size).clear()
                anchored.retainAll(wasAnchored)
                // A name taken again later is another WITH's, which may give many rows.
                oneRowColumns.keys.retainAll(wasOneRow.keys)
            }
        }

        /**
         * Whether a projection of [items] groups its rows, by the items that don't aggregate: where an item aggregates, or where it
         * is DISTINCT and orders by an aggregate, so the aggregate is worked out over each row's group, as Neo4j works it out; not
         * grouped, the query aggregated all its rows into one (drivine4j#439).
         */
        private fun groupsRows(projection: Projection, items: List<Projection.Item>) = items.any { contains(it.expression, ::isAggregate) } ||
            projection.distinct && projection.orderBy.any { contains(it.expression, ::isAggregate) }

        /**
         * Where a projection that groups ([groupsRows]) would group by an item whose SQL holds a subquery, which Oracle
         * groups by no subquery, or a parameter, each mention of which the driver binds as a marker of its own,
         * so the item in the select list is not the one grouped by, the rows [select] reads with each such item
         * worked out first, in a `WITH *` of its own, and the projection with those items read from there, as
         * variables a group is keyed by; null where there is none.
         */
        private fun heldFirst(select: Select, projection: Projection, items: List<Projection.Item>): Pair<Select, Projection>? {
            if (!groupsRows(projection, items)) return null
            // A variable is held already: one a WITH carries in flight is grouped by its column, though it is read whole.
            val held = items.filter { item ->
                item.expression !is Expression.Variable && !contains(item.expression, ::isAggregate) && (
                    contains(item.expression) { it is Expression.Parameter } ||
                        compared(expression(item.expression, select.scope)).groupKeys().any { it.contains("SELECT", ignoreCase = true) }
                    )
            }
            if (held.isEmpty()) return null
            // Named as no variable is, unless quoted so.
            val names = held.associate { it.expression to "#key${++counter}" }
            val with = Projection(false, true, held.map { Projection.Item(it.expression, names.getValue(it.expression)) }, emptyList(), null, null)
            fun keyed(expression: Expression) = names[expression]?.let(Expression::Variable) ?: expression
            val keyed = projection.copy(
                star = false,
                items = items.map { it.copy(expression = keyed(it.expression)) },
                orderBy = projection.orderBy.map { it.copy(expression = keyed(it.expression)) },
            )
            return with(select, Clause.With(with, null)) to keyed
        }

        /**
         * Where a projection holds `collect(DISTINCT …)`, or reads an aggregate item by item (a comprehension, a quantifier
         * or a reduce over `collect(…)`, `IN collect(…)`, a slice of it…), the rows [select] reads grouped first, in a `WITH` of their own:
         * each item that does not aggregate a key of its own; each variable an aggregating item names beside its aggregates,
         * in a body, a pattern or a subquery it holds too, and each key an aggregating order term names; and each aggregate,
         * the items' and the order terms', `collect(DISTINCT …)` collected without its `DISTINCT`. Then the projection, over
         * those, keeps each item of such a collection once, where it is first, as a graph engine does: by its id for a node
         * or a relationship, not its properties. An order term, or a part of one, that is an item is read by the item's name.
         * A store dedupes no aggregate in the query that makes it, and Oracle's `LISTAGG`, which does, gives at most 4,000
         * bytes; and Oracle reads no aggregate of the query it is in from a subquery, which reading a list item by item is.
         * So too where an operation over an aggregate's result would bind a value ([bindsOverAggregates]): in the query
         * that aggregates, nothing is bound ([aggregating]), so `max(n.title) + ': ' + max(n.first) + ' ' + max(n.last)`
         * wrote each aggregate out again at every level, to 68 MB on Postgres, and ran the compiler out of memory on Oracle
         * (#373); over the aggregates' columns, the operation binds its values as any item does. So too where an item that
         * aggregates reads a key that is a property ([readsOutsideAggregates]), as `r.role + count(*)` beside `r.role`:
         * grouped in place, it would be grouped by the variable `r` it names, a row for each relationship, where Neo4j gives
         * one for each role (#491); over the keys' columns, it reads the key's. Null where the projection does none of these.
         */
        private fun aggregatesFirst(select: Select, projection: Projection, items: List<Projection.Item>): Pair<Select, Projection>? {
            fun collectsDistinct(expression: Expression) = expression is Expression.Function && expression.distinct && expression.name.lowercase() == "collect"
            fun iteratesAggregate(expression: Expression) = iterated(expression).any { contains(it, ::isAggregate) }
            val terms = items.map { it.expression } + projection.orderBy.map { it.expression }
            // An order term reads an item by its name.
            val byName = items.associate { it.name to it.expression }
            // A key that is a property, read by an item that aggregates: grouped by as itself, not by its variable.
            val properties = items.map { it.expression }.filter { it is Expression.Property && !contains(it, ::isAggregate) }.toSet()
            if (terms.none { contains(it, ::collectsDistinct) || contains(it, ::iteratesAggregate) } &&
                items.none { bindsOverAggregates(it.expression, select) } &&
                projection.orderBy.none { bindsOverAggregates(it.expression, select, byName) } &&
                items.none { contains(it.expression, ::isAggregate) && readsOutsideAggregates(it.expression, properties) }
            ) return null
            // Named as no variable is, unless quoted so.
            val keys = items.filter { !contains(it.expression, ::isAggregate) }.associate { it.expression to "#group${++counter}" }
            val aggregates = linkedMapOf<Expression, String>()
            terms.forEach { term -> contains(term) { if (isAggregate(it)) aggregates.getOrPut(it) { "#aggregate${++counter}" }; false } }
            // A variable a comprehension's, a quantifier's or a reduce's body names outside its own is kept, but where it is read
            // only in a key that `rekeyed` reads by its name; so is a pattern's or a subquery's. A subquery may name any variable:
            // each the projection groups by is kept.
            fun named(expression: Expression): Set<String> = if (isAggregate(expression)) emptySet() else variablesOutsideAggregates(expression) + when (expression) {
                // A set, as in variablesReadIn: a list less a name loses only its first, so a scope's variable of the comprehension's
                // name, read in both its WHERE and its projection, was grouped by.
                is Expression.ListComprehension -> listOfNotNull(expression.where, expression.projection).flatMap(::named).toSet() - expression.variable
                is Expression.Quantifier -> listOfNotNull(expression.where).flatMap(::named) - expression.variable
                is Expression.Reduce -> named(expression.expression) - expression.accumulator - expression.variable
                is Expression.PatternComprehension, is Expression.PatternPredicate, is Expression.Exists -> variablesIn(expression)
                is Expression.Subquery -> keys.keys.filterIsInstance<Expression.Variable>().map { it.name }
                else -> emptySet()
            } + children(expression).flatMap(::named)
            fun kept(term: Expression) = keys[term]?.let(Expression::Variable) ?: aggregates[term]?.let { name ->
                if (collectsDistinct(term)) Expression.Function(DISTINCT_ITEMS, false, listOf(Expression.Variable(name))) else Expression.Variable(name)
            }
            // [term] with each key in it read as [key] reads it, in a comprehension's, a quantifier's or a reduce's body too, where
            // the body binds no variable the key reads.
            fun readingKeys(term: Expression, bound: Set<String>, key: (Expression) -> Expression?): Expression = replaced(term) { part ->
                fun inBody(body: Expression?, vararg names: String) = body?.let { readingKeys(it, bound + names, key) }
                when {
                    variablesIn(part).none { it in bound } && key(part) != null -> key(part)
                    part is Expression.ListComprehension -> part.copy(
                        list = readingKeys(part.list, bound, key),
                        where = inBody(part.where, part.variable),
                        projection = inBody(part.projection, part.variable),
                    )
                    part is Expression.Quantifier -> part.copy(list = readingKeys(part.list, bound, key), where = inBody(part.where, part.variable))
                    part is Expression.Reduce -> part.copy(
                        initial = readingKeys(part.initial, bound, key),
                        list = readingKeys(part.list, bound, key),
                        expression = inBody(part.expression, part.accumulator, part.variable)!!,
                    )
                    else -> null
                }
            }
            // Neo4j reads `any(y IN list WHERE y = e)` as `e IN list`, and `none(…)` as `NOT e IN list`, where `e` reads no `y`;
            // `y IN [e]` and `e IN [y]` are `y = e` to it. Not `all(…)` or `single(…)`, a WHERE that is more than the one
            // comparison (`AND`, `OR`), `y.p = e`, or `y IN [e1, e2]`: those group by each variable `e` reads.
            fun readAsIn(part: Expression.Quantifier): Boolean {
                val where = part.where as? Expression.Binary ?: return false
                fun compared(left: Expression, right: Expression) = when (Expression.Variable(part.variable)) {
                    left -> right
                    right -> left
                    else -> null
                }
                val compared = when (where.operator) {
                    Expression.Binary.Operator.EQUALS -> compared(where.left, where.right)
                    Expression.Binary.Operator.IN -> (where.right as? Expression.ListLiteral)?.items?.singleOrNull()?.let { compared(where.left, it) }
                    else -> null
                }
                // A `y` that a comprehension or a reduce in `e` binds of its own is not the quantifier's.
                return part.kind in setOf(Expression.Quantifier.Kind.ANY, Expression.Quantifier.Kind.NONE) && compared != null && part.variable !in variablesReadIn(compared)
            }
            // As Neo4j reads a key in an item that aggregates: by its name in a part that holds no aggregate, and in a list
            // comprehension's WHERE, all through. In the projection of a comprehension over an aggregate, or the WHERE of a
            // quantifier or the step of a reduce over one, Neo4j groups by each variable the key reads as well, so the body is kept
            // as it is, and those variables beside: `[t IN collect(m.title) | r.role]` beside `r.role` gives a row for each `r`,
            // where `[t IN collect(m.title) WHERE t STARTS WITH r.role]` and `count(*) + [y IN [1] | r.role][0]` give one for each
            // role, and so does `any(t IN collect(m.title) WHERE t = r.role)`, which Neo4j reads as `r.role IN collect(m.title)`.
            // [read] reads a key or an aggregate, and [key] a key in a body.
            fun rekeyed(term: Expression, read: (Expression) -> Expression?, key: (Expression) -> Expression?): Expression = replaced(term) { part ->
                read(part) ?: when {
                    !contains(part, ::isAggregate) -> readingKeys(part, emptySet(), key)
                    part is Expression.ListComprehension && part.where != null ->
                        part.copy(list = rekeyed(part.list, read, key), where = readingKeys(part.where, setOf(part.variable), key))
                    part is Expression.Quantifier && readAsIn(part) ->
                        part.copy(list = rekeyed(part.list, read, key), where = readingKeys(part.where!!, setOf(part.variable), key))
                    else -> null
                }
            }
            val keyOf = { part: Expression -> if (part in keys) kept(part) else null }
            val rekeyedItems = items.map { it.copy(expression = rekeyed(it.expression, ::kept, keyOf)) }
            // An order term, or a part of one, that is an item is read by the item's name, as over a DISTINCT projection it can only be;
            // a variable an item is named after is that item, not the variable of that name before it. In a body, as an item reads it.
            val itemNames = items.associate { it.expression to it.name }
            val asItem = { term: Expression -> if (term is Expression.Variable && term.name in byName) term else itemNames[term]?.let(Expression::Variable) }
            val rekeyedOrder = projection.orderBy.map { sort -> sort.copy(expression = rekeyed(sort.expression, { asItem(it) ?: kept(it) }, { asItem(it) ?: keyOf(it) })) }
            // An order term that aggregates may name a key too, by the variable the projection groups by; or, as an item does, the
            // variable of a key that is a property, in a body that groups by it.
            val keyed = keys.keys.filterIsInstance<Expression.Variable>().map { it.name } + properties.flatMap(::variablesIn)
            val beside = (items.zip(rekeyedItems).filter { (item, _) -> contains(item.expression, ::isAggregate) }.flatMap { (_, item) -> named(item.expression) } +
                projection.orderBy.zip(rekeyedOrder).filter { (sort, _) -> contains(sort.expression, ::isAggregate) }.flatMap { (_, sort) -> named(sort.expression) }
                    .filter { it in keyed })
                .distinct().filter { it in select.scope }
            val grouped = Projection(
                distinct = false,
                star = false,
                items = keys.map { (expression, name) -> Projection.Item(expression, name) } + beside.map { Projection.Item(Expression.Variable(it), it) } +
                    aggregates.map { (aggregate, name) -> Projection.Item(if (collectsDistinct(aggregate)) (aggregate as Expression.Function).copy(distinct = false) else aggregate, name) },
                orderBy = emptyList(),
                skip = null,
                limit = null,
            )
            val kept = projection.copy(star = false, items = rekeyedItems, orderBy = rekeyedOrder)
            return with(select, Clause.With(grouped, null)) to kept
        }

        /**
         * The order of the rows the projection being compiled reads, which `collect` gathers them in, as Cypher
         * gathers them: a group's rows are not read in the order of the query they come from.
         */
        private var rowOrder: String? = null

        /**
         * The rows the items of the projection being compiled are read of, where `count(DISTINCT …)` of a list or a map the
         * statement makes reads its keys of a view joined beside them ([containerCountView]): see [countingBeside]. Null elsewhere.
         */
        private var countViewsBeside: Select? = null

        /**
         * [work], the items of a projection over [select] compiled, where `count(DISTINCT …)` of a list or a map the statement
         * makes, keyed by its numbers' values, reads its keys of a view of its own beside the rows ([containerCountView]), worked
         * out once for each row: so its aggregate reads a column, as Oracle allows no subquery in one (ORA-22818), which such a
         * key may come to hold (drivine-cypher-spec#587). Not where the rows have no source to join it beside, nor beside a
         * variable-length walk, where a sort's view is joined to none either ([sortValueView]).
         */
        private fun <T> countingBeside(select: Select, work: () -> T): T {
            val was = countViewsBeside
            countViewsBeside = select.takeIf { viewsContainerKeys && it.sources.isNotEmpty() && !it.walks }
            try {
                return work()
            } finally {
                countViewsBeside = was
            }
        }

        /** [work], with no value bound in a subquery where [expression] aggregates: see [sharing]. */
        private fun <T> aggregating(expression: Expression, work: () -> T): T =
            if (contains(expression, ::isAggregate)) unshared(work) else work()

        /** [work], with no value bound in a subquery: see [sharing]. */
        private fun <T> unshared(work: () -> T): T {
            val was = sharing
            sharing = false
            try {
                return work()
            } finally {
                sharing = was
            }
        }

        /**
         * [work], its SQL only searched for a subquery of the statement's own: see [probing]. The functions it declares are given
         * back, as [binds] gives them back: a `reduce`'s step written so would declare a function that reads no value it names.
         */
        private fun <T> probed(work: () -> T): T {
            val was = probing
            val wasFunctions = functions.size
            probing = true
            try {
                return work()
            } finally {
                probing = was
                functions.subList(wasFunctions, functions.size).clear()
            }
        }

        /**
         * Refuses what Cypher refuses (Neo4j's 42I18): an item that aggregates and names a variable of [scope] outside its
         * aggregates and each key it reads, in a comprehension's, a quantifier's, a reduce's or a pattern's body too, which a
         * graph engine would have to group by without being told. A key is an item that does not aggregate, and Neo4j reads
         * one there only where it is a variable or a variable's property ([isPlainKey]): `x.a + count(*)` beside `x.a`, but
         * not `toUpper(p.name) + count(*)` beside `toUpper(p.name)`; in a pattern's parts, only where it is a variable. So too
         * a term of [orderBy] that aggregates, beside items that aggregate or where the projection is [distinct], and names a
         * variable of [scope] outside an item's name and an item that does not aggregate, whatever that item is, as Neo4j takes
         * them.
         */
        private fun requireExplicitGrouping(items: List<Projection.Item>, orderBy: List<Projection.SortItem>, scope: Set<String>, distinct: Boolean) {
            val grouping = items.filterNot { contains(it.expression, ::isAggregate) }
            val grouped = grouping.map { it.expression }.toSet()
            val keys = grouped.filter(::isPlainKey).toSet()
            items.filter { contains(it.expression, ::isAggregate) }.forEach { item ->
                val implicit = namedOutside(item.expression, emptySet(), scope, keys) - keys.filterIsInstance<Expression.Variable>().map { it.name }.toSet()
                if (implicit.isNotEmpty()) {
                    throw CompilerException(
                        "${item.name} aggregates, and names ${implicit.joinToString()} outside its aggregates, which no other item is: " +
                            "Cypher would group by it without being told. Aggregate in a WITH first, " +
                            "as in WITH ${implicit.joinToString()}, collect(…) AS items RETURN { … }."
                    )
                }
            }
            // One that is DISTINCT groups by its items where it orders by an aggregate (drivine4j#439), as one that aggregates does.
            if (grouping.size == items.size && !distinct) return
            val names = items.map { it.name }.toSet()
            orderBy.filter { contains(it.expression, ::isAggregate) }.forEach { sort ->
                // Not less the variables an item is: one an item renames, named in an order term's pattern, is a new variable of the
                // pattern's to Neo4j, which matches any node, so it is refused rather than read as the key.
                val implicit = namedOutside(sort.expression, names, scope, grouped)
                if (implicit.isNotEmpty()) {
                    throw CompilerException(
                        "A term of an ORDER BY aggregates, and names ${implicit.joinToString()} outside its aggregates and the items: " +
                            "Cypher would group by it without being told. Order by an item's name, or by an expression of the items and aggregates."
                    )
                }
            }
        }

        /**
         * The variables of [scope] that [expression] names outside its aggregates, and outside each part of it [keys] holds,
         * a comprehension's, a quantifier's, a reduce's or a pattern's body among them, but for those it binds or [local]
         * holds. A pattern binds each of its variables not of [scope], and in its parts, as Neo4j reads them, a key is only one
         * that is a variable: `q.name = p.name` in a pattern comprehension's WHERE names `p`, though `p.name` is a key.
         * A subquery's own query is read for none.
         */
        private fun namedOutside(expression: Expression, local: Set<String>, scope: Set<String>, keys: Set<Expression>): Set<String> {
            fun outside(part: Expression, inner: Set<String> = local) = namedOutside(part, inner, scope, keys)
            fun patterned(pattern: Pattern, parts: List<Expression>): Set<String> {
                val named = variablesIn(pattern) + listOfNotNull(pattern.variable)
                val bound = local + (named - scope)
                val variables = keys.filterIsInstance<Expression.Variable>().toSet<Expression>()
                return (named intersect scope) - local + parts.flatMap { namedOutside(it, bound, scope, variables) }
            }
            return when {
                isAggregate(expression) || expression in keys -> emptySet()
                expression is Expression.Variable -> if (expression.name in local || expression.name !in scope) emptySet() else setOf(expression.name)
                // A map projection of a key reads the key, as Neo4j reads it.
                expression is Expression.MapProjection -> (
                    if (expression.variable in local || expression.variable !in scope || Expression.Variable(expression.variable) in keys) emptySet()
                    else setOf(expression.variable)
                    ) +
                    children(expression).flatMap { outside(it) }
                expression is Expression.ListComprehension -> outside(expression.list) +
                    listOfNotNull(expression.where, expression.projection).flatMap { outside(it, local + expression.variable) }
                expression is Expression.Quantifier -> outside(expression.list) + listOfNotNull(expression.where).flatMap { outside(it, local + expression.variable) }
                expression is Expression.Reduce -> outside(expression.initial) + outside(expression.list) +
                    outside(expression.expression, local + expression.accumulator + expression.variable)
                expression is Expression.PatternComprehension -> patterned(expression.pattern, listOfNotNull(expression.where, expression.projection))
                expression is Expression.PatternPredicate -> patterned(expression.pattern, emptyList())
                expression is Expression.Exists -> expression.patterns.flatMap { patterned(it, listOfNotNull(expression.where)) }.toSet()
                else -> children(expression).flatMap { outside(it) }.toSet()
            }
        }

        /**
         * A `SKIP` or `LIMIT`: a whole number of 0 or more, written or bound to a parameter. Neo4j refuses any other, a float
         * such as 2.0 among them, so one is refused here rather than taken as it was, as no limit or the whole of a float (#420).
         */
        private fun count(expression: Expression): String = when (expression) {
            is Expression.Literal -> when (val value = expression.value) {
                // The least whole number is read as one literal: see [CypherReader].
                is Long -> value.takeIf { it >= 0 }?.toString() ?: throw CompilerException("SKIP and LIMIT take a whole number of 0 or more, not $value, as in Neo4j.")
                else -> throw CompilerException("SKIP and LIMIT take a whole number, not ${org.drivine.cypher.text.JavaText.of(value)}.")
            }
            // `-1` is a negated number.
            is Expression.Unary -> {
                val negated = known(expression)?.takeIf { it is Number } ?: unsupported("SKIP or LIMIT of an expression")
                // `-0` is 0, which Neo4j takes.
                if (negated == 0L) "0"
                else throw CompilerException("SKIP and LIMIT take a whole number of 0 or more, not -${org.drivine.cypher.text.JavaText.of(negated)}, as in Neo4j.")
            }
            is Expression.Parameter -> {
                val value = parameters.value(expression.name)
                // A Short or a Byte is an integer as the store binds it (see [CypherJson]), and as Neo4j's driver sends it.
                val whole = (value as? Number)?.takeIf { it is Long || it is Int || it is Short || it is Byte }?.toLong()
                if (whole == null || whole < 0) {
                    val described = when (value) {
                        null -> "null"
                        is Number -> org.drivine.cypher.text.JavaText.of(value)
                        else -> givenKind(expression, emptyMap())?.noun ?: "of another kind"
                    }
                    throw CompilerException("SKIP and LIMIT take a whole number of 0 or more, and $${expression.name} is $described, as in Neo4j.")
                }
                parameters.count(expression.name)
            }
            else -> unsupported("SKIP or LIMIT of an expression")
        }

        // ----- Expressions -----

        /**
         * [where], a condition that keeps the rows it is true of, as SQL: within it, a comparison whose truth is all a `WHERE` reads
         * (one of its conditions joined by `AND` or `OR`) may be false where Cypher's is null, as neither keeps a row.
         */
        fun condition(where: Expression, scope: Map<String, Value>): String = conditioned(where, scope).first

        /** [condition], with the [ComparedKeys] it compares where the row must pass the comparison: its own, not a subquery's within it. */
        private fun conditioned(where: Expression, scope: Map<String, Value>): Pair<String, ComparedKeys> {
            val outer = comparedKeys
            comparedKeys = ComparedKeys()
            filtering = true
            conjoining = true
            conditions++
            return try {
                conditionOf(where, scope) to comparedKeys
            } finally {
                filtering = false
                conjoining = false
                comparedKeys = outer
                conditions--
            }
        }

        /**
         * The keys a condition compares where a row must pass the comparison ([conjoining]): [pairs] of keys it sets equal, and
         * [anchors], keys it compares with a value. See [readByKey] and [keyedById].
         */
        private inner class ComparedKeys {
            val pairs = mutableListOf<Pair<String, String>>()
            val anchors = mutableListOf<String>()

            /** Each key of [anchors] set equal to a value, and that value's SQL: see [keyedById]. */
            val values = mutableListOf<Pair<String, String>>()
        }

        /** The [ComparedKeys] of the condition being compiled. */
        private var comparedKeys = ComparedKeys()

        /** Whether the expression being compiled is read by a `WHERE` for its truth alone: see [condition]. */
        private var filtering = false

        /** Whether the expression [evaluate] has begun is read by a `WHERE` for its truth alone, as [filtering] said as it began. */
        private var filtered = false

        /**
         * Whether the expression being compiled is one a row must pass to be kept: the `WHERE` [condition] itself, or one of its
         * conditions joined by `AND` alone. A test beside such a one, true wherever it is, may stand by it ([idKey]).
         */
        private var conjoining = false

        /** Whether the expression [evaluate] has begun is one a row must pass to be kept, as [conjoining] said as it began. */
        private var conjoined = false

        // ----- Kinds only the row tells, in a statement that writes (drivine-cypher-spec#493) -----

        /**
         * Whether the statement writes. Where only the row tells a value's kind, a read gives null where Neo4j fails, as a SQL
         * engine orders conditions as it likes and a failure there would fail statements Neo4j runs (#453, #458). A statement
         * that writes must not act on that null: there each such place gives a test of the kind that never fails ([kindErrors]),
         * and the statement fails before it uses a row that test holds for ([guard]), as Neo4j fails it.
         */
        private var checking = false

        /**
         * The tests of the kinds only the row tells that the expression being compiled reads, each a SQL truth value of the row
         * that never fails, true where Neo4j fails the statement: gathered where [checking], by [gathered]. Null where nothing
         * gathers them, and a place then fails as it runs, as it is reached ([kindTested]).
         */
        private var kindErrors: MutableList<String>? = null

        /** The parts read in a statement that writes that hold tests of kinds not yet made a [guard] of: none once it is compiled. */
        private val unguarded = mutableSetOf<Select>()

        /** [body] compiled, and the tests of kinds it gathers ([kindErrors]): none outside a statement that writes. */
        private fun <T> gathered(body: () -> T): Pair<T, List<String>> {
            if (!checking) return body() to emptyList()
            val outer = kindErrors
            val mine = mutableListOf<String>()
            kindErrors = mine
            try {
                return body() to mine
            } finally {
                kindErrors = outer
            }
        }

        /** [body] compiled with no tests of kinds gathered: each place it reads fails as it runs, as it is reached. */
        private fun <T> ungathered(body: () -> T): T {
            val outer = kindErrors
            kindErrors = null
            try {
                return body()
            } finally {
                kindErrors = outer
            }
        }

        /**
         * A place where only the row tells a value's kind, in a statement that writes: [read], what a read gives, where [test]
         * is gathered ([kindErrors]), or else [failing], which fails as it runs where the test holds.
         */
        private fun kindTested(test: String, read: String, failing: () -> String): String =
            kindErrors?.let { it += test; read } ?: failing()

        /**
         * The test, in a statement that writes, that [subject] read at [key] fails, as in Neo4j (#493): neither is null, and the
         * key is neither a whole number of a list, a float none though it is whole, nor a text of a map. It never fails.
         */
        private fun indexTest(subject: String, key: String): String {
            val (s, k) = typeOf(subject) to typeOf(key)
            // A temporal value the row tells is read by no key the row gives, as in Neo4j (#484).
            return truly(
                "NOT ${isJsonNull(subject)} AND NOT ${isJsonNull(key)} AND NOT (($s = 'array' AND ${integral(key)}) OR " +
                    "($k = 'string' AND $s = 'object' AND ${tagKind(subject)} IS NULL))",
            )
        }

        /**
         * [read], the entry [key] of [map], a value only the row tells the kind of, in a statement that writes: tested that [map] is a
         * map, as Neo4j fails a key of any other value (#493). Of a temporal value the row tells, only a field of its kind is read,
         * as Neo4j reads it: its stored layout's keys, and any other, fail (#484).
         */
        private fun keyTested(map: String, key: String, read: Value.Json): Value.Json {
            val tag = tagKind(map)
            val kinds = if (key in temporals.fieldNames) Temporal.entries.filter { temporals.field("NULL", it, key) != null }.map { it.function } else emptyList()
            val temporalKey = if (kinds.isEmpty()) "$tag IS NOT NULL" else "$tag IS NOT NULL AND NOT $tag IN (${kinds.joinToString { "'$it'" }})"
            val test = truly("NOT ${isJsonNull(map)} AND (NOT ${typeOf(map)} = 'object' OR $temporalKey)")
            return read.copy(sql = kindTested(test, read.sql) {
                "CASE WHEN $test THEN ${failed(failureOf(KEY_OF_KIND, kindNoun(map), map))} ELSE ${read.sql} END"
            })
        }

        /**
         * Whether [expression] is, for each row the statement gives ([givenRows]), a map or null: an item of `UNWIND ${'$'}rows AS r`
         * whose every row is a map, or a map at a key of each. A key of it then needs no test of its kind ([keyTested]), so a bulk
         * write of rows given, as `UNWIND ${'$'}rows AS r CREATE (:T {m: r.n})`, is compiled as it was. A temporal value given is no map.
         */
        private fun givenMaps(expression: Expression, scope: Map<String, Value>): Boolean =
            givenRows(expression, scope) { unwoundGiven[it] ?: rowGiven[it] }?.all { it == null || it.isNull || it.isObject && !it.has(TAG) } == true

        /**
         * Whether [expression] reads, out of a parameter the statement is given, a map, or null or nothing ([parameterValue]): a key
         * of it then needs no test of its kind ([keyTested]), as the statement is compiled for each call.
         */
        private fun givenMap(expression: Expression): Boolean {
            var root = expression
            while (root is Expression.Property) root = root.subject
            if (root !is Expression.Parameter) return false
            return parameterValue(expression).let { it == null || it.isNull || it.isObject && !it.has(TAG) }
        }

        /**
         * Each value a write reads from the row it is making, or a query from the rows a write left ([bindRow]), by its SQL, where it
         * was an item of a list the statement gives when the row was carried ([unwoundGiven]): that list. Read by [givenMaps] alone.
         */
        private val rowGiven = mutableMapOf<String, JsonNode>()

        /** [read], [subject] read at [key], failing as it runs where [indexTest] holds, by the kinds of both. */
        private fun indexFailing(subject: String, key: String, read: String): String {
            val fraction = truly("${typeOf(key)} = 'number' AND NOT ${integral(key)}")
            val named = "${kindNoun(subject)} || ' by a ' || CASE WHEN $fraction THEN 'number with a fraction' ELSE ${kindNoun(key)} END"
            return "CASE WHEN ${indexTest(subject, key)} THEN ${failed(failureOf(INDEX_OF_KIND, named, subject))} ELSE $read END"
        }

        /**
         * The kind of the JSON [json], a SQL text, as a message names it: a list, a map, a temporal value, a text, a number or a
         * truth value, where [typeOf] names a store's JSON (`array`, `object`, `string`, `boolean`).
         */
        private fun kindNoun(json: String): String =
            "CASE ${typeOf(json)} WHEN 'array' THEN 'list' WHEN 'object' THEN CASE WHEN ${tagKind(json)} IS NULL THEN 'map' ELSE 'temporal value' END " +
                "WHEN 'string' THEN 'text' WHEN 'boolean' THEN 'truth value' ELSE ${typeOf(json)} END"

        /**
         * Whether [value], written [written], is to be tested for its kind as the statement runs where an operator or a function
         * takes it as a number or converts it ([numbersTested], [conversionTested]): in a statement that writes, where only the row
         * tells its kind. A value the statement writes, a parameter or a key of one given a value [taken] takes, or null (the
         * statement is compiled for each call), an item or a key of rows given each of which [taken] takes, or null, a temporal
         * value the statement makes, a node, a relationship and a condition are not: their kinds are known when compiling, as they
         * are for a bulk write of rows given. A temporal value, which `%`, `^`, a negation and the conversions take none of, is
         * tested by its callers there, as Neo4j fails it, where a SQL store gave null. A parameter's key given
         * a value of another kind, `${'$'}m.a * 2` of `{a: 'x'}`, is tested, as Neo4j fails it for each row that
         * reaches it, where a SQL store gave null.
         */
        private fun rowKind(value: Value, written: Expression, scope: Map<String, Value>, taken: (JsonNode) -> Boolean): Boolean {
            if (!checking || value !is Value.Json || value.temporal != null || value.known != null) return false
            if (written is Expression.Literal) return false
            var root = written
            while (root is Expression.Property) root = root.subject
            if (root is Expression.Parameter) return parameterValue(written)?.let { !it.isNull && !taken(it) } == true
            if (givenKind(written, scope) != null) return false
            return givenRows(written, scope) { unwoundGiven[it] ?: rowGiven[it] }?.all { it == null || it.isNull || taken(it) } != true
        }

        /**
         * Whether [written] gives a number or null as it runs, never a value of another kind: `%` or `^`, a negation, or a value
         * [summedNumber] knows to be a number. A side that is one is tested where it is worked out, not again around it. `-`, `*`
         * and `/` give a temporal value of one (`n.d * 2`), so they are one only where [temporals] says the arithmetic around them
         * takes a temporal value, tested by [temporalRefused]: `(n.d * 2) % 3` is tested, as Neo4j fails it.
         */
        private fun numberMade(value: Value, written: Expression, scope: Map<String, Value>, temporals: Boolean): Boolean =
            (value is Value.Json && summedNumber(value, written, scope)) || givenNumber(written) ||
                (written is Expression.Binary && (written.operator == Operator.MODULO || written.operator == Operator.POWER || temporals && written.operator in NUMERIC_ONLY)) ||
                (written is Expression.Unary && written.operator == Expression.Unary.Operator.NEGATE)

        /**
         * [sql], the arithmetic [symbol] (`-`, `*`, `/`, `%`, `^`, or a negation's `-`) of [sides], each a value, as written, and its
         * JSON read: in a statement that writes, tested that no side whose kind only the row tells is a text, a list, a map or a
         * truth value while none is null, as Neo4j fails it as it runs where a SQL store gave null, and a SET removed the property or
         * a WHERE that asked for null deleted the node (drivine4j#420). A truth value beside a number is tested already where
         * [truths] marks its side ([truthRead]); a temporal value, which `-`, `*` and `/` take, is tested by [temporalRefused] where
         * [temporals], and fails here for `%`, `^` and a negation, of a duration too, as Neo4j takes a negation from 0. Where the
         * statement only reads, [sql] as it was:
         * a failure there would fail statements Neo4j runs, as SQL orders conditions freely (#453).
         */
        private fun numbersTested(
            symbol: String, sides: List<Triple<Value, Expression, String>>, scope: Map<String, Value>, sql: String,
            truths: List<Boolean> = sides.map { false }, temporals: Boolean = false, message: String = ARITHMETIC_OF_KIND,
        ): String {
            if (!checking) return sql
            // A temporal value the statement makes or is given is tested too where the operator takes none (`-${'$'}d` of a duration).
            val open = sides.map { (value, written, _) ->
                (rowKind(value, written, scope) { it.isNumber } || !temporals && (value as? Value.Json)?.temporal != null) && !numberMade(value, written, scope, temporals)
            }
            if (open.none { it }) return sql
            fun wrong(json: String, truth: Boolean): String {
                val kinds = listOf("'string'", "'array'") + (if (truth) emptyList() else listOf("'boolean'"))
                val map = if (temporals) "(${typeOf(json)} = 'object' AND ${tagKind(json)} IS NULL)" else "${typeOf(json)} = 'object'"
                return "(${typeOf(json)} IN (${kinds.joinToString(", ")}) OR $map)"
            }
            val reads = sides.map { it.third }
            // Beside null, null, as in Neo4j: only where no side is null does a side of another kind fail it.
            val present = sides.withIndex().filterNot { (_, side) -> givenNumber(side.second) }.map { (i, _) -> "NOT ${isJsonNull(reads[i])}" }
            val wrongs = open.indices.filter { open[it] }.map { wrong(reads[it], truths[it]) }
            val test = truly((present + anyOf(wrongs)).joinToString(" AND "))
            return afterAggregate(sides.map { it.second }) {
                kindTested(test, sql) {
                    val first = open.indexOf(true)
                    val last = open.lastIndexOf(true)
                    val named = if (first == last) kindNoun(reads[first]) else "CASE WHEN ${wrong(reads[first], truths[first])} THEN ${kindNoun(reads[first])} ELSE ${kindNoun(reads[last])} END"
                    "CASE WHEN $test THEN ${failed(failureOf(message, "'$symbol of a ' || $named", reads[first]))} ELSE $sql END"
                }
            }
        }

        /**
         * [body], a test of a kind only the row tells of [sides], gathered as [kindTested] gathers it, but where a side reads an
         * aggregate's value (`-collect(n.v)[0]`), failing as it runs: the test reads what is worked out of the rows grouped, which
         * the guard of the rows read before they are grouped can't, and where it did, the SQL was refused (misuse of aggregate)
         * though each value was a number. An aggregate's own argument (`collect(n.v * 2)`) is tested of the rows read, as elsewhere.
         */
        private fun afterAggregate(sides: List<Expression>, body: () -> String): String =
            if (sides.any { contains(it, ::isAggregate) }) ungathered(body) else body()

        /** [arithmetic] of [binary]'s sides [left] and [right], read [a] and [b], tested as [numbersTested] tests them. */
        private fun numbered(
            binary: Expression.Binary, left: Value, right: Value, a: String, b: String, scope: Map<String, Value>, truths: List<Boolean> = listOf(false, false),
            arithmetic: () -> String,
        ): String = numbersTested(
            NUMERIC_SYMBOLS.getValue(binary.operator), listOf(Triple(left, binary.left, a), Triple(right, binary.right, b)), scope, arithmetic(),
            truths, temporals = binary.operator in TRUTH_TESTED,
        )

        /**
         * [made], the numeric function [function] (`abs()`, `sign()`, `round()`, `ceil()`, `floor()`, `sqrt()`, `exp()`, `log()`,
         * `log10()`, the trigonometric functions, `degrees()`, `radians()` or `haversin()`) of [arguments], those at [tested]
         * tested: in a statement that writes, tested that none whose kind only the row tells is a text, a list, a map, a truth
         * value or a temporal value while none is null, as Neo4j fails it as it runs, where a SQL store gave null, and a SET
         * removed the property or a WHERE that asked for null deleted the node (liberation-data/drivine-cypher-spec#607). A
         * temporal value the statement makes or a parameter gives is tested too, as none of them takes one. Where the statement
         * only reads, [made] as it was (#453).
         */
        private fun numericTested(
            function: Expression.Function, arguments: List<Value>, scope: Map<String, Value>, made: Value.Json,
            tested: List<Int> = arguments.indices.toList(),
        ): Value.Json {
            if (!checking) return made
            val sides = tested.filter { it < arguments.size && it < function.arguments.size }
                .map { Triple(arguments[it], function.arguments[it], comparable(json(arguments[it]))) }
            if (sides.isEmpty()) return made
            return made.copy(sql = numbersTested("${function.name}()", sides, scope, made.sql, message = NUMERIC_FUNCTION_OF_KIND))
        }

        /**
         * [sql], `toInteger()`, `toFloat()` or `toBoolean()` ([name]) of [value], written [written] and read [x]: in a statement that
         * writes, tested that a value whose kind only the row tells is of a kind the function takes, as Neo4j fails another as it
         * runs where a SQL store gave null, or for `toBoolean()` of a float, true (drivine4j#420): `toInteger()` takes a truth value,
         * a number or a text, `toFloat()` a number or a text, and `toBoolean()` a truth value, an integer or a text. Null is null.
         * Where the statement only reads, [sql] as it was (#453).
         */
        private fun conversionTested(name: String, value: Value, written: Expression, x: String, scope: Map<String, Value>, sql: String): String {
            val taken: (JsonNode) -> Boolean = when (name) {
                "tointeger" -> { node -> node.isNumber || node.isTextual || node.isBoolean }
                "tofloat" -> { node -> node.isNumber || node.isTextual }
                "toboolean" -> { node -> node.isIntegralNumber || node.isTextual || node.isBoolean }
                else -> return sql
            }
            // A temporal value the statement makes or is given, which none of them takes, is tested too (`toInteger(${'$'}d)` of a date).
            val temporal = checking && (value as? Value.Json)?.temporal != null
            if (!temporal && !rowKind(value, written, scope, taken) || isText(value)) return sql
            if (name != "toboolean" && value is Value.Json && summedNumber(value, written, scope)) return sql
            val type = typeOf(x)
            val test = truly(
                when (name) {
                    "tointeger" -> "$type IN ('array', 'object')"
                    "tofloat" -> "$type IN ('array', 'object', 'boolean')"
                    else -> "($type IN ('array', 'object') OR ($type = 'number' AND NOT ${integral(x)}))"
                },
            )
            return afterAggregate(listOf(written)) {
                kindTested(test, sql) {
                    val function = mapOf("tointeger" to "toInteger", "tofloat" to "toFloat", "toboolean" to "toBoolean").getValue(name)
                    val kind = "CASE WHEN $type = 'number' THEN 'float' ELSE ${kindNoun(x)} END"
                    "CASE WHEN $test THEN ${failed(failureOf(CONVERSION_OF_KIND, "'$function() of a ' || $kind", x))} ELSE $sql END"
                }
            }
        }

        /**
         * [sql], read over the items of [listed], written [list], in a statement that writes beside the test that the statement makes
         * [listed] a node, a relationship, a map or a temporal value, which Neo4j refuses as a list when it plans the statement (#493);
         * [truth] where [sql] is a SQL truth value. One only the row tells the kind of is read as [rowItems] reads it, as Neo4j reads it.
         */
        private fun overItems(listed: Value, sql: String, truth: Boolean, list: Expression, scope: Map<String, Value>): String {
            if (!checking) return sql
            val known = givenKind(list, scope)
            val test = when {
                listed is Value.Node || listed is Value.Relationship -> "1 = 1"
                listed !is Value.Json || listed.list || isList(listed) || known == Value.Known.LIST -> return sql
                known == Value.Known.MAP || listed.temporal != null || (list as? Expression.Function)?.name?.lowercase() == "properties" ->
                    truly("NOT ${isJsonNull(comparable(json(listed)))}")
                else -> return sql
            }
            return kindTested(test, sql) {
                val noun = when (listed) {
                    is Value.Node -> "node"
                    is Value.Relationship -> "relationship"
                    else -> if ((listed as? Value.Json)?.temporal != null) "temporal value" else "map"
                }
                val failure = failureOf(LIST_OF_KIND, literal(noun), if (listed is Value.Json) comparable(listed) else "''")
                "CASE WHEN $test THEN ${if (truth) "$failure = 1" else failed(failure)} ELSE $sql END"
            }
        }

        /**
         * The JSON [json] of [listed], read for its items, in a statement that writes as Neo4j reads a value only the row tells the
         * kind of: a map, or a temporal value the store holds as one, as a list of it, as a value of one kind is (#493, #459). A store's
         * JSON read an object's entries as items, or failed. A list the statement makes, and any value where it only reads, as before.
         */
        private fun rowItems(listed: Value, json: String): String =
            if (!checking || listed !is Value.Json || listed.list || isList(listed)) json
            else "CASE WHEN ${typeOf(json)} = 'object' THEN ${comparable(Value.Json(jsonArray(listOf(json)), ordered = true))} ELSE $json END"

        /**
         * [body], which reads items of a list in a query of its own, [from], and in a statement that writes, where tests of kinds
         * are gathered, the test that any item is of a kind Neo4j fails the statement for, of the expression around it (#493).
         */
        private fun <T> itemsTested(from: String, body: () -> T): T {
            if (kindErrors == null) return body()
            val (value, tests) = gathered(body)
            if (tests.isNotEmpty()) kindErrors!! += "EXISTS (${predicateQuery("SELECT 1 $from WHERE ${anyOf(tests)}")})"
            return value
        }

        /**
         * [condition], a pattern's properties among [select]'s conditions, as [select] is to be given it: where tests of kinds are
         * gathered, they are of [select]'s own rows, which its [guard] keeps where one holds, so a pattern that finds nothing fails
         * nothing, as in Neo4j, and none is read outside the query that names the pattern's nodes (#493).
         */
        private fun patternCondition(select: Select, condition: () -> String): String {
            if (kindErrors == null) return condition()
            val (sql, tests) = gathered(condition)
            if (tests.isNotEmpty()) {
                select.keptBy[select.where.size] = "($sql OR ${anyOf(tests)})"
                guarded(select, tests)
            }
            return sql
        }

        /** [where]'s conditions joined by `AND`, at its top: [where] itself where it joins none. */
        private fun conjuncts(where: Expression): List<Expression> =
            if (where is Expression.Binary && where.operator == Operator.AND) conjuncts(where.left) + conjuncts(where.right) else listOf(where)

        /**
         * [body] over [values], [shared] where no tests of kinds are gathered: a test gathered within it is read outside it,
         * where a name it binds is none (#493).
         */
        private fun bindsUngathered(vararg values: String, body: (List<String>) -> String): String =
            if (kindErrors == null) shared(*values, body = body) else body(values.toList())

        /** [tests] as one SQL truth value: true where any is. */
        private fun anyOf(tests: List<String>) = tests.singleOrNull() ?: tests.joinToString(" OR ", "(", ")")

        /**
         * [tests], of a part of an expression read only where [reached] holds, as a `CASE`'s result is, gathered for the
         * expression around it. Where nothing gathers them, nothing: see [lazily].
         */
        private fun reachedWhere(reached: String, tests: List<String>) {
            if (tests.isEmpty()) return
            kindErrors?.let { it += "(${truly(reached)} AND ${anyOf(tests)})" }
        }

        /**
         * [body], a part of an expression read only where the SQL truth value [reached] holds ([reachedWhere]); [reached] is
         * worked out from the parts [body] compiles, so it is given after. Where nothing gathers tests, compiled as it is: each
         * place in it fails as it runs, where SQL reads it, which is only where it is reached.
         */
        private fun <T> lazily(body: () -> T): Pair<T, (String) -> Unit> {
            if (kindErrors == null) return body() to { _ -> }
            val (value, tests) = gathered(body)
            return value to { reached -> reachedWhere(reached, tests) }
        }

        /** [condition], a SQL truth value, as one that is true or false, never null: false where it is null. */
        private fun truly(condition: String) = "CASE WHEN $condition THEN 1 ELSE 0 END = 1"

        /** [condition], a SQL truth value, as true where it is false or null. */
        private fun untrue(condition: String) = "CASE WHEN $condition THEN 0 ELSE 1 END = 1"

        /**
         * The query of the rows [select] reads, kept as the statement would keep them but for the kinds only the row tells, where
         * one of them is of a kind Neo4j fails the statement for: null where no test of a kind was gathered for [select]. A `WHERE`
         * keeps a row where each of its conditions joined by `AND` holds or tests a kind that fails, so a row a condition is false for
         * fails nothing, whichever is written first, as in Neo4j (#458).
         */
        private fun guardQuery(select: Select): String? {
            if (select.kindTests.isEmpty()) return null
            val where = select.where.mapIndexed { i, condition -> select.keptBy[i] ?: condition } + anyOf(select.kindTests)
            return predicateQuery((listOf(select.head("1")) + select.from().ifEmpty { listOf("FROM (SELECT 1) one") } + where.joinToString("\n  AND ", "WHERE ")).joinToString("\n"))
        }

        /**
         * The statement failed before the rows [select] reads are used, where one is of a kind only the row tells that Neo4j fails
         * the statement for: a test of the expression it is read in where tests are gathered ([kindErrors]), and else a step of the
         * procedure, where [select] reads nothing around it.
         */
        private fun guard(select: Select) {
            val query = guardQuery(select) ?: return
            select.kindTests.clear()
            select.keptBy.clear()
            unguarded -= select
            val test = "EXISTS ($query)"
            val gathering = kindErrors
            if (gathering != null) gathering += test
            else if (select.reads.isEmpty()) {
                step(ProcedureStep.Select(COUNT, "CASE WHEN $test THEN 1 ELSE 0 END", ""))
                branch("$COUNT = 1") { step(ProcedureStep.Raise(KIND_ONLY_THE_ROW_TELLS)) }
            } else error("A test of a kind only the row tells, read around its query, is gathered by nothing")
        }

        /**
         * Whether tests of kinds only the row tells may be gathered for the rows [select] reads: in a statement that writes, where
         * [select] is a query of its own, whose [guard] is a step, or is read in an expression whose tests are gathered, which its
         * [guard] is one of. Elsewhere each place fails as it runs.
         */
        private fun guardable(select: Select) = checking && (select.reads.isEmpty() || kindErrors != null)

        /**
         * [body], which reads a query of its own for each row of [select], and the tests of kinds only the row tells that it reads,
         * where they may be made a [guard] of [select]'s ([guardable]): none elsewhere.
         */
        private fun <T> guardedBy(select: Select, body: () -> T): Pair<T, List<String>> = if (guardable(select)) gathered(body) else body() to emptyList()

        /** [tests] of kinds only the row tells, of the rows [select] reads, made a [guard] of before they are used. */
        private fun guarded(select: Select, tests: List<String>) {
            if (tests.isEmpty()) return
            select.kindTests += tests
            unguarded += select
        }

        /**
         * Whether the list or the map literal, the map projection, the list comprehension or the `collect()` being compiled
         * ([routes]) is an item of a `RETURN` or a `WITH`, or a member of one, so that a property among its members is read as
         * [storedProperty] reads it: see [item] and [member]. Its compile takes it ([membersRouted]) before it compiles
         * anything, so a value worked out of a member reads its properties as elsewhere: a workaround for #670.
         */
        private var routesMembers = false

        /**
         * The pattern comprehension that is the argument of the `size()` being compiled: Neo4j counts its pattern's rows there and
         * never works out its projection, so in a statement that writes, a kind only the row tells in the projection fails nothing,
         * `size([(n)-->(m) | m.name * 2])` of a text included (drivine4j#420). Its WHERE is read, and tested, as elsewhere.
         */
        private var countedComprehension: Expression.PatternComprehension? = null

        /**
         * The value [expression] gives in [scope]: see [evaluate]. Marked [Value.Json.flat] where it is known to hold no null in a list or a map,
         * and with its [Value.Json.known] kind where the statement writes it as a value of one.
         */
        fun expression(expression: Expression, scope: Map<String, Value>): Value {
            val outer = filtering
            val conjunct = conjoining
            // Only a condition joined by AND or OR is read for its truth alone: NOT, a CASE or a function reads null apart from false.
            filtering = outer && expression is Expression.Binary && (expression.operator == Operator.AND || expression.operator == Operator.OR)
            filtered = outer
            // And only one joined by AND must itself be true for the row to be kept: beside an OR, another may keep it.
            conjoining = conjunct && expression is Expression.Binary && expression.operator == Operator.AND
            conjoined = conjunct
            val evaluated = try {
                evaluate(expression, scope)
            } finally {
                filtering = outer
                conjoining = conjunct
            }
            val kinded = if (evaluated is Value.Json && evaluated.known == null) knownKind(expression, scope)?.let { evaluated.copy(known = it) } ?: evaluated else evaluated
            val value = if (kinded is Value.Json && kinded.itemsKnown == null) listItems(expression, scope)?.let { kinded.copy(itemsKnown = it) } ?: kinded else kinded
            return when {
                value is Value.Json && !value.flat && flat(expression, scope) -> value.copy(flat = true)
                value is Value.Entities && !value.flat && flat(expression, scope) -> value.copy(flat = true)
                else -> value
            }
        }

        private fun evaluate(expression: Expression, scope: Map<String, Value>): Value = when (expression) {
            // A null written is JSON's null, as a map's is: see [Value.Json.jsonNull].
            is Expression.Literal -> Value.Json(literalJson(expression.value), text = expression.value is String, jsonNull = expression.value == null)
            is Expression.Parameter ->
                givenParameters?.get(expression.name) ?: Value.Json(
                    parameters.json(expression.name), temporal = Temporal.ofValue(parameters.value(expression.name)), given = givenKind(expression, emptyMap()),
                )
            is Expression.Variable -> scope[expression.name] ?: throw CompilerException("${expression.name} is not defined: a variable is bound by a pattern, a WITH or an UNWIND before it is used.")
            is Expression.Property -> {
                // A parameter given a value of another kind than a map has no properties, as Neo4j refuses `${'$'}x.num` of 123
                // when it plans the statement (drivine4j#420).
                (expression.subject as? Expression.Parameter)?.let { givenKind(it, scope) }?.takeIf { it != Value.Known.MAP }?.let {
                    throw CompilerException("${it.noun.replaceFirstChar(Char::uppercase)} has no properties, as in Neo4j.")
                }
                inParameter(expression)?.let { Value.Json(it, jsonNull = true) } ?: expression(expression.subject, scope).let { subjectValue ->
                    property(subjectValue, expression.key, mapsGiven(expression.subject, scope)).let { read ->
                        // In a statement that writes, a key of a value that turns out no map fails it, as `x['k']` does (#493): not of
                        // one the statement makes a map, nor of a map each row the statement gives holds there ([givenMaps]).
                        if (!checking || subjectValue !is Value.Json || read !is Value.Json || subjectValue.temporal != null ||
                            subjectValue.known == Value.Known.MAP || subjectValue.entries != null ||
                            expression.subject is Expression.MapLiteral || expression.subject is Expression.MapProjection ||
                            givenMaps(expression.subject, scope) || givenMap(expression.subject)
                        ) read
                        else keyTested(comparable(json(subjectValue)), expression.key, read)
                    }
                }
            }
            is Expression.HasLabels -> when (val subject = expression(expression.subject, scope)) {
                is Value.Node -> Value.Bool("(${if (subject.nid in grouped) groupedLabels(subject.labels, expression.labels) else hasLabels(subject.labels, expression.labels)})")
                else -> throw CompilerException("A label is tested of a node.")
            }
            is Expression.ListLiteral -> literal(expression) {
                val routed = membersRouted()
                val items = expression.items.map { member(it, scope, routed) }
                // A null written among nodes or relationships is an item of a list of them, as a node that is null is.
                val entities = items.filterIndexed { i, _ -> expression.items[i] != Expression.Literal(null) }
                fun ids(relationships: Boolean): Value.Entities {
                    val listed = items.map { item ->
                        when (item) {
                            is Value.Node -> scalar(item.nid)
                            is Value.Relationship -> scalar(item.eid)
                            else -> json(item).sql
                        }
                    }
                    return Value.Entities(comparable(Value.Json(jsonArray(listed), ordered = true)), relationships)
                }
                when {
                    entities.isNotEmpty() && entities.all { it is Value.Node } -> ids(relationships = false)
                    entities.isNotEmpty() && entities.all { it is Value.Relationship } -> ids(relationships = true)
                    else -> Value.Json(
                        jsonArray(items.map { json(it).sql }),
                        ordered = true,
                        inflightItems = items.takeIf { all -> all.any { (it as? Value.Json)?.inflight != null } }
                            ?.let { all -> jsonArray(all.map { json(it).let { item -> item.inflight ?: item.sql } }) },
                        items = kindOf(expression.items.zip(items)), anyTyped = Expression.Literal(null) in expression.items || items.any(::itemAnyTyped),
                        identity = identityHolding(items) { jsonArray(it) },
                        itemItems = itemKindOf(expression.items.zip(items)),
                        itemEntries = itemEntriesOf(expression.items.zip(items)),
                        temporals = items.any(::hasTemporals),
                        list = true,
                        itemLists = entities.isNotEmpty() && entities.all(::isList),
                        texts = items.all(::isText),
                    )
                }
            }
            is Expression.MapLiteral -> literal(expression) {
                val routed = membersRouted()
                val entries = expression.entries.map { (key, value) -> key to member(value, scope, routed) }
                Value.Json(
                    jsonObject(entries.map { (key, value) -> key to json(value).sql }),
                    ordered = true,
                    identity = identityHolding(entries.map { it.second }) { ids -> jsonObject(entries.map { it.first }.zip(ids)) },
                    entries = entries.mapNotNull { (key, value) -> (value as? Value.Json)?.temporal?.let { key to it } }.toMap().takeIf { it.isNotEmpty() },
                    anyTyped = entries.any { itemAnyTyped(it.second) }, temporals = entries.any { hasTemporals(it.second) },
                )
            }
            is Expression.MapProjection -> mapProjection(expression, scope)
            is Expression.Binary -> binary(expression, scope)
            is Expression.Unary -> unary(expression, scope)
            is Expression.Index -> {
                // A list read by a number, or a map, a node or a relationship by a text, needs no test of its kind as it runs:
                // one the statement makes a list, as an item of a list of lists, is one.
                val given = indexOfKind(expression, scope)
                val index = expression.index
                val listed by lazy { expression(expression.subject, scope) }
                val subjectKind by lazy { given ?: Value.Known.LIST.takeIf { (listed as? Value.Json)?.let { it.list || it.texts } == true } }
                // An item taken out of another value is read as it was before, its kind not tested: it is seldom known, and testing it
                // at each level of a list of lists made the statement grow faster than twice as its depth doubled.
                val untested = expression.subject is Expression.Index || expression.subject is Expression.Slice
                val subject = { comparable(json(listed)) }
                val at = comparable(json(expression(index, scope)))
                val known = known(index)
                when {
                    known is String -> inParameter(expression)?.let { Value.Json(it, jsonNull = true) }
                        ?: expression(expression.subject, scope).let { subjectValue ->
                            property(subjectValue, ValueLayout.escape(known), mapsGiven(expression.subject, scope)).let { read ->
                                // In a statement that writes, a text key of a value that turns out no map fails it, as in Neo4j (#493).
                                if (!checking || subjectValue !is Value.Json || subjectValue.temporal != null || read !is Value.Json) read
                                else keyTested(comparable(json(subjectValue)), known, read)
                            }
                        }
                    // An item of a list of nodes or relationships is the node or the relationship, so it is compared by its id;
                    // of one collect gathers in this query, its properties, for a store reads no aggregate from a subquery. A
                    // pattern comprehension gathers its properties too, but in a subquery of its own, so its item is read by id.
                    listed is Value.Entities && !contains(expression.subject, ::isAggregate) ->
                        entityAt(listed as Value.Entities, at, givenKind(index, scope) != Value.Known.INTEGER)
                    // An item of a list that holds a node or a relationship holds it by identity too: see [Value.Json.identity].
                    known is Number -> (
                        if (subjectKind == Value.Known.LIST) element(subject(), at, itemsOf(listed))
                        // In a statement that writes, an index of a value of another kind, or not a whole number, fails it, as in Neo4j (#493).
                        else if (checking) subject().let { list -> element(list, at, itemsOf(listed)).let { read -> kindTested(indexTest(list, at), read) { indexFailing(list, at, read) } } }
                        else if (untested) element(subject(), at, itemsOf(listed)) else listItem(subject(), at)
                    ).let { item ->
                        Value.Json(
                            item, temporal = itemsOf(listed), anyTyped = itemAnyTyped(listed) || itemEntriesOf(listed) != null, items = itemItemsOf(listed), entries = itemEntriesOf(listed),
                            identity = identityOf(listed, item, true) { element(it, at) },
                            list = holdsLists(listed), text = holdsTexts(listed), temporals = itemTemporalsOf(listed), jsonNull = !isFlat(listed),
                        )
                    }
                    else -> {
                        // The identity a list of nodes keeps beside it is read as the item is, with no kind tested: it is a list.
                        fun item(list: String, tested: Boolean) = shared(list, at) { (map, key) ->
                            // Of a subject whose kind is known, the key of the other kind fails with no test of its kind, but
                            // only where it is there: a node an OPTIONAL MATCH didn't find, or a list split from null, read by
                            // any key is null, as in Neo4j.
                            fun unlessNull(message: String) = "CASE WHEN NOT ${isJsonNull(map)} THEN ${scalar(failureOf(message, typeOf(key), map))} END"
                            val byNumber = when {
                                !tested || subjectKind == Value.Known.LIST || untested -> element(map, key, itemsOf(listed))
                                subjectKind == Value.Known.MAP -> unlessNull(NUMBER_KEY_OF_MAP)
                                else -> listItem(map, key)
                            }
                            val byText = when {
                                !tested || subjectKind == Value.Known.MAP || untested -> keyed(map, key)
                                subjectKind == Value.Known.LIST -> unlessNull(TEXT_INDEX_OF_LIST)
                                else -> mapEntry(map, key)
                            }
                            "CASE ${typeOf(key)} WHEN 'number' THEN $byNumber WHEN 'string' THEN $byText END"
                        }
                        // In a statement that writes, an index or a key of another kind than its subject takes fails it, as in Neo4j (#493):
                        // read as one of no tested kind, beside the test.
                        val read = if (!checking) item(subject(), tested = true)
                        else subject().let { list -> item(list, tested = false).let { taken -> kindTested(indexTest(list, at), taken) { indexFailing(list, at, taken) } } }
                        // Of a node or a relationship the statement deleted, a failure, as a read of a property by name is (drivine4j#420).
                        readOfDeleted(listed, read).let { taken ->
                            Value.Json(
                                taken, temporal = itemsOf(listed), anyTyped = itemAnyTyped(listed) || itemEntriesOf(listed) != null, items = itemItemsOf(listed), entries = itemEntriesOf(listed),
                                identity = identityOf(listed, taken, true) { item(it, tested = false) },
                                list = holdsLists(listed), text = holdsTexts(listed), temporals = itemTemporalsOf(listed), jsonNull = !isFlat(listed),
                            )
                        }
                    }
                }
            }
            is Expression.Slice -> slice(expression, scope)
            is Expression.Function -> function(expression, scope)
            Expression.CountStar -> Value.Json(scalar("count(*)"))
            is Expression.Case -> case(expression, scope)
            is Expression.ListComprehension -> {
                val routed = membersRouted()
                when (val listed = expression(expression.list, scope)) {
                    is Value.Entities -> entityComprehension(expression, listed, scope, routed)
                    else -> listComprehension(expression, listed, scope, routed)
                }
            }
            is Expression.Reduce -> {
                val start = expression(expression.initial, scope)
                val initial = comparable(json(start))
                val listed = expression(expression.list, scope)
                val list = comparable(json(listed))
                val own = setOf(expression.accumulator, expression.variable)
                // Each item is of the kind of the list's items where the statement writes them so; the accumulator's is left open.
                val known = itemsKind(expression.list, scope)
                // What the step reads of the row and of the parameters, for a store that works it out where it reads neither.
                val read = (variablesIn(expression.expression) - own).filter { it in scope }
                val given = parametersIn(expression.expression)
                val context = {
                    // A path is no JSON a function may be given.
                    if (read.any { scope.getValue(it) is Value.Path }) throw CompilerException("A path read in the step of reduce() does not run on Oracle: its function is given the row as JSON.")
                    comparable(Value.Json(jsonObject(read.map { it to json(scope.getValue(it)).sql } + given.map { "$$it" to parameters.json(it) }), ordered = true))
                }
                Value.Json(
                    reduce(
                        alias("f"), initial, list,
                        step = { accumulator, item ->
                            val inner = scope + mapOf(expression.accumulator to Value.Json(accumulator), expression.variable to Value.Json(item, temporal = itemsOf(listed), anyTyped = itemAnyTyped(listed), temporals = itemTemporalsOf(listed), known = known))
                            // Its step reads the accumulator, so a test of a kind in it fails as it runs, in turn, as in Neo4j (#493).
                            ungathered { comparable(json(expression(expression.expression, inner))) }
                        },
                        context = context,
                        contextStep = { accumulator, item, map ->
                            // A value read from the map is of the kind the statement made it.
                            val inner = read.associateWith { (scope.getValue(it) as? Value.Json).let { v -> Value.Json(propertyOf(map, it), temporal = v?.temporal, anyTyped = v?.anyTyped == true, items = v?.items, known = v?.known, given = v?.given) } } +
                                mapOf(expression.accumulator to Value.Json(accumulator), expression.variable to Value.Json(item, temporal = itemsOf(listed), anyTyped = itemAnyTyped(listed), temporals = itemTemporalsOf(listed), known = known))
                            val was = givenParameters
                            givenParameters = given.associateWith {
                                Value.Json(propertyOf(map, "$$it"), temporal = Temporal.ofValue(parameters.value(it)), given = givenKind(Expression.Parameter(it), emptyMap()))
                            }
                            try {
                                ungathered { comparable(json(expression(expression.expression, inner))) }
                            } finally {
                                givenParameters = was
                            }
                        },
                    ),
                    // It may hold what its start, its list or a value of the row its step reads holds (#347).
                    temporals = hasTemporals(start) || hasTemporals(listed) || read.any { hasTemporals(scope.getValue(it)) },
                    // Its step may give JSON's null, as a null written or read from a map does.
                    jsonNull = true,
                )
            }
            is Expression.PatternComprehension -> {
                val inner = Select(scope)
                patterns(inner, listOf(expression.pattern))
                expression.where?.let { filter(inner, it) }
                // In a statement that writes, the tests of kinds its projection reads are of the rows its WHERE keeps, and guarded
                // with its WHERE's, as an EXISTS { … }'s are: each reads the pattern's own rows (#493).
                // Under size(), Neo4j works out the projection for no row ([countedComprehension]): its tests are dropped.
                val (projected, projectionTests) =
                    if (expression === countedComprehension) gathered { expression(expression.projection, inner.scope) }.first to emptyList()
                    else guardedBy(inner) { expression(expression.projection, inner.scope) }
                guarded(inner, projectionTests)
                guard(inner)
                // A body that reads no variable of the pattern's own, `[(p)-->() | p.name]`, is worked out for each of the pattern's
                // rows in a derived table, and gathered from there: an aggregate that reads only the row's columns is an aggregate of
                // the row's query, which Postgres refuses and SQLite works out over every row, all of them in one (#467). One that
                // reads nothing of any row, a literal or a parameter, is the comprehension's aggregate as it is.
                val own = variablesIn(expression.pattern) + listOfNotNull(expression.pattern.variable) - scope.keys
                val read = variablesReadIn(expression.projection)
                val apart = read.none { it in own } && (read.isNotEmpty() || holdsSubquery(expression.projection))
                fun gathered(value: String): String {
                    fun rows(columns: String) = (listOf(inner.head(columns)) + inner.from() + listOfNotNull(inner.whereClause())).joinToString(" ")
                    if (!apart) return "(${rows(aggregateList(value))})"
                    val each = alias("pc")
                    return "(SELECT ${aggregateList("$each.v")} FROM (${rows("$value AS v")}) $each)"
                }
                // A comprehension of nodes or relationships is a list of them, so a write to an item of it reaches them.
                when (projected) {
                    is Value.Node -> Value.Entities(comparable(Value.Json(gathered(scalar(projected.nid)), ordered = true)), false, gathered(json(projected).sql))
                    is Value.Relationship -> Value.Entities(comparable(Value.Json(gathered(scalar(projected.eid)), ordered = true)), true, gathered(json(projected).sql))
                    else -> Value.Json(
                        gathered(json(projected).sql), ordered = true, items = (projected as? Value.Json)?.temporal, anyTyped = itemAnyTyped(projected), itemItems = itemsOf(projected), list = true,
                        itemLists = isList(projected), temporals = hasTemporals(projected),
                    )
                }
            }
            is Expression.PatternPredicate -> exists(listOf(expression.pattern), null, scope)
            is Expression.Exists -> exists(expression.patterns, expression.where, scope)
            is Expression.Subquery -> when (expression.kind) {
                Expression.Subquery.Kind.EXISTS -> Value.Bool(
                    existsOf(predicateQuery(existsQuery(correlated(expression.query, scope, "EXISTS { … }", identified = false))), laidOut = true, readsTable(expression.query, scope.keys)),
                )
                Expression.Subquery.Kind.COUNT ->
                    Value.Json(scalar("(${predicateQuery("SELECT count(*) FROM (\n${indent(correlated(expression.query, scope, "COUNT { … }"))}\n) ${alias("q")}")})"))
            }
            is Expression.Quantifier -> {
                // Read by a WHERE for its truth alone, a quantifier that is null may be false, as neither keeps a row.
                val filter = filtered
                val listed = expression(expression.list, scope)
                val name = alias("q")
                fun quantified(from: String, item: Value, listNull: String, itemNo: String): String {
                    val inner = scope + (expression.variable to item)
                    fun exists(condition: String) = "EXISTS (${predicateQuery("SELECT 1 $from WHERE $condition")})"
                    val kind = expression.kind
                    // In a statement that writes, where tests of kinds are gathered, an item's that fails fails the statement, where no item
                    // before it decides the quantifier, as Neo4j reads them in turn (#493): each item's condition is read three-valued.
                    val itemTests = if (kindErrors == null || expression.where == null) null else gathered { conditionOf(expression.where, inner) }
                    if (itemTests != null && itemTests.second.isNotEmpty()) {
                        val (condition, tests) = itemTests
                        val e = anyOf(tests)
                        // single() is decided by a second item whose condition is true, as Neo4j stops there (drivine4j#420).
                        val decides = when (kind) {
                            Expression.Quantifier.Kind.ANY, Expression.Quantifier.Kind.NONE, Expression.Quantifier.Kind.SINGLE -> truly(condition)
                            Expression.Quantifier.Kind.ALL -> truly("NOT ($condition)")
                        }
                        val undecided = if (kind == Expression.Quantifier.Kind.SINGLE) "< 2" else "= 0"
                        val q = alias("q")
                        kindErrors!! += predicateQuery(
                            "SELECT 1 FROM (SELECT CASE WHEN $e THEN 1 ELSE 0 END AS e, SUM(CASE WHEN NOT ($e) AND $decides THEN 1 ELSE 0 END) " +
                                "OVER (ORDER BY $itemNo ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING) AS b $from) $q WHERE $q.e = 1 AND COALESCE($q.b, 0) $undecided",
                        ).let { "EXISTS ($it)" }
                    }
                    // Cypher's quantifiers are three-valued: an item whose condition is null decides nothing, and leaves null one no
                    // item decides. Each item's is read once, in one pass, and counted: 1 is true, 0 false, and null null.
                    fun counted(condition: String): String {
                        val counts = alias("q")
                        val (t, f, u) = listOf("$counts.v", "NOT $counts.v", "$counts.v IS NULL").map { "count(CASE WHEN $it THEN 1 END)" }
                        val counted = when (kind) {
                            Expression.Quantifier.Kind.ANY -> "WHEN $t > 0 THEN 1 WHEN $u > 0 THEN NULL ELSE 0"
                            Expression.Quantifier.Kind.ALL -> "WHEN $f > 0 THEN 0 WHEN $u > 0 THEN NULL ELSE 1"
                            Expression.Quantifier.Kind.NONE -> "WHEN $t > 0 THEN 0 WHEN $u > 0 THEN NULL ELSE 1"
                            // Two items whose condition is true make single() false, whatever the others' are.
                            Expression.Quantifier.Kind.SINGLE -> "WHEN $t > 1 THEN 0 WHEN $u > 0 THEN NULL WHEN $t = 1 THEN 1 ELSE 0"
                        }
                        return "(${predicateQuery("SELECT CASE $counted END FROM (SELECT $condition AS v $from) $counts")}) = 1"
                    }
                    val value = if (itemTests != null && itemTests.second.isNotEmpty()) counted(itemTests.first)
                    else if (filter && kind != Expression.Quantifier.Kind.SINGLE) {
                        // any() is true where an item's condition is true, and all() where each one's is: each is kept where its condition
                        // is true, as a WHERE keeps a row, so an IN in it is false where it is null. none() is true where each one's is false.
                        val condition = expression.where?.let { if (kind == Expression.Quantifier.Kind.NONE) conditionOf(it, inner) else condition(it, inner) } ?: "TRUE"
                        when (kind) {
                            Expression.Quantifier.Kind.ANY -> exists(condition)
                            Expression.Quantifier.Kind.ALL -> "NOT ${exists("CASE WHEN $condition THEN 0 ELSE 1 END = 1")}"
                            else -> "NOT ${exists("CASE WHEN NOT ($condition) THEN 0 ELSE 1 END = 1")}"
                        }
                    } else counted(expression.where?.let { conditionOf(it, inner) } ?: "TRUE")
                    // Of a null list, null, as in Cypher, and its items are not read, where it may be one.
                    return if (present(expression.list)) value else "CASE WHEN NOT ($listNull) THEN $value END"
                }
                Value.Bool(
                    overItems(
                        listed,
                        // Over a list of nodes or relationships, each item is the node or the relationship, read from its table.
                        if (listed is Value.Entities) bindsUngathered(listed.ids) { (ids) -> entityItems(ids, listed.relationships, name).let { (from, item) -> quantified(from, item, "$ids IS NULL", itemNo(name)) } }
                        else bindsUngathered(rowItems(listed, comparable(json(listed)))) { (items) ->
                            val item = Value.Json(item(name), temporal = itemsOf(listed), anyTyped = itemAnyTyped(listed), temporals = itemTemporalsOf(listed), known = itemsKind(expression.list, scope))
                            quantified("FROM ${elementsOf(listed, items, name)}", item, isJsonNull(items), itemNo(name))
                        },
                        truth = true, expression.list, scope,
                    ),
                )
            }
        }

        /**
         * `list[from..to]`: the items from the one at `from` up to the one before `to`, each counted from the end where it is
         * negative, a bound left out the list's end; null where the list or a bound given is. A slice of nodes or
         * relationships is a list of them.
         */
        private fun slice(slice: Expression.Slice, scope: Map<String, Value>): Value {
            val listed = expression(slice.subject, scope)
            val bounds = listOfNotNull(slice.from, slice.to).map { comparable(json(expression(it, scope))) }
            val list = if (listed is Value.Entities) listed.ids else comparable(json(listed))
            fun sliced(list: String) = shared(list, *bounds.toTypedArray()) { values ->
                val x = values[0]
                var i = 1
                val from = slice.from?.let { values[i++] }
                val to = slice.to?.let { values[i] }
                val e = alias("e")
                val v = alias("v")
                // A bound counted from the end where it is negative, as an index is: past either end, the end it is past.
                fun bound(json: String) = "CASE WHEN ${number(json)} < 0 THEN $v.cnt + ${number(json)} ELSE ${number(json)} END"
                val within = listOfNotNull(from?.let { "$v.item_no > ${bound(it)}" }, to?.let { "$v.item_no <= ${bound(it)}" })
                val items = "SELECT ${item(e)} AS item, ${itemNo(e)} AS item_no, COUNT(*) OVER () AS cnt FROM ${elementsOf(listed, x, e)}"
                val query = "SELECT ${comparable(Value.Json(aggregateList("$v.item", "$v.item_no"), ordered = true))} FROM ($items) $v" +
                    within.joinToString(" AND ", " WHERE ")
                val present = (listOf("${typeOf(x)} = 'array'") + listOfNotNull(from, to).map { "NOT ${isJsonNull(it)}" }).joinToString(" AND ")
                "CASE WHEN $present THEN ($query) END"
            }
            // A slice of a list that holds a node or a relationship holds it by identity too: see [Value.Json.identity].
            return if (listed is Value.Entities) Value.Entities(sliced(list), listed.relationships)
            else sliced(list).let { taken ->
                Value.Json(
                    taken, items = itemsOf(listed), anyTyped = itemAnyTyped(listed), identity = identityOf(listed, taken, false, ::sliced), itemItems = itemItemsOf(listed), list = true,
                    itemLists = holdsLists(listed), texts = holdsTexts(listed), temporals = holdsTemporals(listed),
                )
            }
        }

        private fun exists(patterns: List<Pattern>, where: Expression?, scope: Map<String, Value>): Value.Bool {
            val inner = Select(scope)
            patterns(inner, patterns)
            where?.let { filter(inner, it) }
            guard(inner)
            return Value.Bool(existsOf(predicateQuery((listOf(inner.head("1")) + inner.from() + listOfNotNull(inner.whereClause())).joinToString(" ")), laidOut = false, readsTable(patterns, scope.keys)))
        }

        /**
         * The value [index] is where it is written, a number negated or bound to a parameter, else null: as an index, a text is
         * the property of that name and a number an item. A `SKIP` or `LIMIT` ([count]) and a parameter's kind ([givenKind]) read it too.
         */
        private fun known(index: Expression): Any? = when (index) {
            is Expression.Literal -> index.value
            is Expression.Parameter -> parameters.value(index.name)
            // `-1` is a negated number.
            is Expression.Unary -> (index.operand as? Expression.Literal)?.value?.takeIf { index.operator == Expression.Unary.Operator.NEGATE && it is Number }
            else -> null
        }

        /**
         * The divisor [b] of [binary], `/` or `%`, as a float where the statement may work NaN or an infinity out
         * ([foldsWrittenDivisor]) and both sides are numbers worked out from numbers written in it alone, the dividend a float and
         * the divisor an integer ([writtenNumber]): Neo4j's planner works those out before it runs, as Java does, so `1.0 / 0` is
         * an infinity there and `5.0 % 0` NaN, where a float divided or taken % by an integer 0 it runs fails (#408, #686), as
         * `pi() % 0` does.
         */
        private fun divisor(binary: Expression.Binary, b: String) =
            if (foldsWrittenDivisor() && writtenNumber(binary.left) == Value.Known.FLOAT && writtenNumber(binary.right) == Value.Known.INTEGER) scalar(float(number(b))) else b

        /** The kind of [expression] where it is a number worked out from numbers written in the statement alone (`1.0`, `-0`, `1 - 1`), as Java does. */
        private fun writtenNumber(expression: Expression): Value.Known? = when (expression) {
            is Expression.Literal -> Value.Known.of(expression.value)?.takeIf { it == Value.Known.INTEGER || it == Value.Known.FLOAT }
            is Expression.Unary -> writtenNumber(expression.operand)?.takeIf { expression.operator == Expression.Unary.Operator.NEGATE }
            is Expression.Binary -> {
                val (left, right) = writtenNumber(expression.left) to writtenNumber(expression.right)
                when {
                    left == null || right == null -> null
                    expression.operator == Operator.POWER -> Value.Known.FLOAT
                    expression.operator in setOf(Operator.ADD, Operator.SUBTRACT, Operator.MULTIPLY, Operator.DIVIDE, Operator.MODULO) ->
                        if (left == Value.Known.FLOAT || right == Value.Known.FLOAT) Value.Known.FLOAT else Value.Known.INTEGER
                    else -> null
                }
            }
            else -> null
        }

        /**
         * The kind of value [expression] is in [scope], where the statement writes it as one ([Value.Json.known]): a literal, a
         * negated number, a list or a map written, or a variable bound to one. A function that gives a float ([FLOAT_FUNCTIONS])
         * is a float, arithmetic of two numbers of known kinds is a float where either is one or for `^` and else an integer, a `+`
         * of a text and a text, a number or a truth value is a text (`true + 'a'`, liberation-data/drivine-cypher-spec#345), and a
         * `CASE` each of whose values is of one kind is of that kind. Read from the statement alone, compiling nothing, so a check
         * may run before its operand is compiled. Null where the kind is left open, as it is for a property, a parameter, another
         * function's value, or arithmetic with one: Neo4j checks those when the row is read.
         */
        private fun knownKind(expression: Expression, scope: Map<String, Value>): Value.Known? = when (expression) {
            is Expression.Literal -> Value.Known.of(expression.value)
            is Expression.Unary -> knownKind(expression.operand, scope)
                ?.takeIf { expression.operator == Expression.Unary.Operator.NEGATE && (it == Value.Known.INTEGER || it == Value.Known.FLOAT) }
            is Expression.ListLiteral -> Value.Known.LIST
            is Expression.MapLiteral -> Value.Known.MAP
            is Expression.Variable -> (scope[expression.name] as? Value.Json)?.known
            is Expression.Function -> Value.Known.FLOAT.takeIf { expression.name.lowercase() in FLOAT_FUNCTIONS }
            is Expression.Binary -> if (expression.operator !in ARITHMETIC) null else listOf(knownKind(expression.left, scope), knownKind(expression.right, scope)).let { sides ->
                when {
                    // A text put together with a text, a number or a truth value is a text.
                    expression.operator == Operator.ADD && Value.Known.TEXT in sides && sides.all { it in TEXT_SUMMED } -> Value.Known.TEXT
                    !sides.all { it == Value.Known.INTEGER || it == Value.Known.FLOAT } -> null
                    expression.operator == Operator.POWER || Value.Known.FLOAT in sides -> Value.Known.FLOAT
                    else -> Value.Known.INTEGER
                }
            }
            // A CASE with no ELSE gives null where no WHEN holds, and Neo4j types it by its values alone; a null written leaves it open.
            is Expression.Case -> (expression.alternatives.map { it.second } + listOfNotNull(expression.otherwise)).map { knownKind(it, scope) }.distinct().singleOrNull()
            else -> null
        }

        /**
         * Refuses [index], `subject[index]`, where the statement writes its subject as a value that is no list or map, or its
         * index as a value of a kind its subject is not indexed by ([knownKind]): a list by an integer, a map by a text. As
         * Neo4j refuses it; where the subject's kind is left open, it is compiled as before. An index given as a parameter is of
         * its value's kind ([givenKind]): the statement is compiled for each call, and its SQL is already made by that value, a
         * text read as a property and a number as an item, so one of the other kind would be read as neither. A subject given as
         * a parameter is of its value's kind too, and a node or a relationship is read as a map (drivine4j#698). The subject's
         * kind, where it is known, for the read to test no kind as it runs; null where it is left open.
         *
         * A text key of a property of a node or a relationship is refused, as Neo4j refuses it when it plans the statement,
         * whatever the store holds: a property is a list or a single value, never a map. Where the subject may be a map, only the
         * row tells, and it is compiled as before; one the statement makes temporal is refused by [VariableKinds]
         * (liberation-data/drivine-cypher-spec#484).
         */
        private fun indexOfKind(index: Expression.Index, scope: Map<String, Value>): Value.Known? {
            if (givenKind(index.index, scope) == Value.Known.TEXT) {
                val owner = ((index.subject as? Expression.Property)?.subject as? Expression.Variable)?.let { scope[it.name] }
                if (owner is Value.Node || owner is Value.Relationship) throw CompilerException(TEXT_KEY_OF_PROPERTY)
            }
            // A node or a relationship is read by a text, as a map is.
            val read = (index.subject as? Expression.Variable)?.let { scope[it.name] }
            val subject = (if (read is Value.Node || read is Value.Relationship) Value.Known.MAP else givenKind(index.subject, scope)) ?: return null
            val by = when (subject) {
                Value.Known.LIST -> Value.Known.INTEGER
                Value.Known.MAP -> Value.Known.TEXT
                else -> throw CompilerException("${subject.noun.replaceFirstChar(Char::uppercase)} is not a list or a map, and is indexed as one, as in Neo4j.")
            }
            val kind = givenKind(index.index, scope) ?: return subject
            if (kind != by) throw CompilerException("${subject.noun.replaceFirstChar(Char::uppercase)} is indexed by ${by.noun}, not ${kind.noun}, as in Neo4j.")
            return subject
        }

        /**
         * The item of the JSON [list] at the number [index], failing the statement where [list] is a map, a node or a
         * relationship, as Neo4j fails a number key of one (drivine4j#698): a number read a map as a list, and Oracle's lax
         * `$[0]` of an object is the object.
         */
        private fun listItem(list: String, index: String): String = shared(list) { (l) ->
            "CASE WHEN ${typeOf(l)} = 'object' THEN ${scalar(failureOf(NUMBER_KEY_OF_MAP, typeOf(index), l))} ELSE ${element(l, index)} END"
        }

        /** The entry of the JSON [map] at the text [key], failing the statement where [map] is a list, as Neo4j fails a text index of one (drivine4j#698). */
        private fun mapEntry(map: String, key: String): String = shared(map) { (m) ->
            "CASE WHEN ${typeOf(m)} = 'array' THEN ${scalar(failureOf(TEXT_INDEX_OF_LIST, typeOf(key), m))} ELSE ${keyed(m, key)} END"
        }

        /**
         * The kind of [expression] where the statement makes it ([knownKind]) or a parameter gives it: a parameter's is its
         * value's, as the statement is compiled for each call. Null where it is left open, or null.
         */
        private fun givenKind(expression: Expression, scope: Map<String, Value>): Value.Known? = knownKind(expression, scope)
            ?: (expression as? Expression.Parameter)?.let { parameter ->
                when (val value = known(parameter)) {
                    is List<*> -> Value.Known.LIST
                    is Map<*, *> -> Value.Known.MAP
                    else -> Value.Known.of(value)
                }
            }

        /**
         * The kind of each item of [list] where the statement writes it as a list whose every item is of one known kind
         * ([knownKind]), as Neo4j types the variable of an `UNWIND`, a quantifier, a list comprehension or a `reduce()` over it (#420): `['a', 'b']` is of
         * texts. Null where an item's kind is left open or null, where two are of other kinds, and of an empty list.
         */
        private fun itemsKind(list: Expression, scope: Map<String, Value>): Value.Known? =
            (list as? Expression.ListLiteral)?.items?.map { knownKind(it, scope) }?.distinct()?.singleOrNull()

        /**
         * Neo4j's static type of [list] where it is `List<one kind>`, narrower than `List<Any>`, as it infers it when it plans the
         * statement: the one kind ([Value.Items]) of its items. Neo4j refuses `toString()` of such a list, and so does the compiler
         * (liberation-data/drivine-cypher-spec#296); every form that makes a list is typed here, and what it gives is carried as
         * [Value.Json.itemsKnown]. Each form, as it is typed:
         *
         * - a list written: the kind its items share ([itemOf]), integers and floats both numbers, maps, nodes and relationships all
         *   maps; none where an item is null or of a kind left open, two differ, or it is empty, unless [compiled] gives one (below);
         * - `collect()`, `DISTINCT` or not: its argument's kind, and [Value.Items.ONE] where that is left open, as of a property;
         * - a pattern comprehension: [Value.Items.ONE];
         * - `keys()`, `labels()` and `split()`: texts; `range()`: numbers; `nodes()` and `relationships()`: maps;
         * - a list comprehension: its list's kind with no projection or the variable as it, else its projection's kind ([itemOf])
         *   with the variable of its list's items' kind;
         * - `tail()`, `reverse()` and a slice: their list's kind;
         * - `+` of two lists: their kind where both are of one, the same;
         * - `coalesce()`: the kind every argument is of, the same; a null among them is of any kind, so none;
         * - `head()`, `last()` and an item `[i]`: of a list whose items are lists of one kind, that kind ([innerItems]);
         * - a `CASE`: the kind each of its values is of, its `ELSE` too; none with no `ELSE`, which may give null;
         * - a variable: the kind of the list it is bound to, by a `WITH`, by an `UNWIND` of a list of lists of one kind ([innerItems]),
         *   or by a `UNION` each of whose queries makes it such a list ([unionItems]); a list of nodes or relationships, maps, a null
         *   among them or not;
         * - and, where [compiled], the value compiled of it, is given: that value's kind where it is a list of nodes or relationships
         *   (maps), of temporal values of one kind ([Value.Items.TEMPORAL], from [Value.Json.items]), or one already typed. That kind
         *   is taken before [list] is read, so a null among the items doesn't clear it: `[n, null]` is maps and
         *   `[date('2024-01-02'), null]` temporal values, though Neo4j, which takes `[1, null]`, probably takes both (not captured).
         *
         * Null where [list] is of any items, or no list.
         */
        private fun listItems(list: Expression, scope: Map<String, Value>, compiled: Value? = null): Value.Items? =
            if (compiled is Value.Entities) Value.Items.MAP
            else (compiled as? Value.Json)?.let { json -> json.itemsKnown ?: Value.Items.TEMPORAL.takeIf { json.items != null } } ?: when (list) {
            is Expression.ListLiteral -> list.items.map { itemOf(it, scope) }.distinct().singleOrNull()
            is Expression.Variable -> when (val bound = scope[list.name]) {
                is Value.Entities -> Value.Items.MAP
                is Value.Json -> bound.itemsKnown
                else -> null
            }
            is Expression.Function -> when (list.name.lowercase()) {
                "collect" -> list.arguments.singleOrNull()?.let { itemOf(it, scope) ?: Value.Items.ONE }
                "keys", "labels", "split" -> Value.Items.TEXT
                "range" -> Value.Items.NUMBER
                "nodes", "relationships" -> Value.Items.MAP
                "tail", "reverse", DISTINCT_ITEMS -> list.arguments.singleOrNull()?.let { listItems(it, scope) }
                "coalesce" -> list.arguments.map { listItems(it, scope) }.distinct().singleOrNull()
                "head", "last" -> list.arguments.singleOrNull()?.let { innerItems(it, scope) }
                else -> null
            }
            is Expression.Index -> innerItems(list.subject, scope)
            is Expression.Case -> list.otherwise?.let { otherwise -> (list.alternatives.map { it.second } + otherwise).map { listItems(it, scope) }.distinct().singleOrNull() }
            is Expression.Slice -> listItems(list.subject, scope)
            is Expression.Binary ->
                if (list.operator != Operator.ADD) null
                else listItems(list.left, scope)?.takeIf { it == listItems(list.right, scope) }
            is Expression.PatternComprehension -> Value.Items.ONE
            is Expression.ListComprehension ->
                if (list.projection == null || list.projection == Expression.Variable(list.variable)) listItems(list.list, scope)
                else itemOf(list.projection, scope + (list.variable to Value.Json("NULL", known = itemsKind(list.list, scope))))
            else -> null
        }

        /**
         * Of [list], a list whose every item is a list of one kind ([listItems]), that kind: the kind of the list `head()`, `last()`
         * or an item `[i]` of it gives, and an `UNWIND` of it binds, as Neo4j 2026.10.1 refuses `toString(head([[1], [2]]))` and
         * `UNWIND [[1], [2]] AS x RETURN toString(x)` (liberation-data/drivine-cypher-spec#296).
         * Known of a list written, and of `tail()`, `reverse()` or a slice of one; null of anything else.
         */
        private fun innerItems(list: Expression, scope: Map<String, Value>): Value.Items? = when (list) {
            is Expression.ListLiteral -> list.items.map { listItems(it, scope) }.distinct().singleOrNull()
            is Expression.Function -> list.arguments.singleOrNull()?.takeIf { list.name.lowercase() in setOf("tail", "reverse") }?.let { innerItems(it, scope) }
            is Expression.Slice -> innerItems(list.subject, scope)
            else -> null
        }

        /**
         * The kind of the items of a `UNION`'s column whose queries give it lists of the kinds [kinds] ([Value.Json.itemsKnown]): a
         * list Neo4j types as narrower than `List<Any>` where every query's is, of one kind or of [Value.Items.ONE] where they differ,
         * as Neo4j 2026.10.1 refuses `toString()` of one of `[1, 2]` and `['a']` (liberation-data/drivine-cypher-spec#296). Null
         * where any query's is of any items. Each query's is [listItems]'s; [listItems] reads the column's as a variable's.
         */
        private fun unionItems(kinds: List<Value.Items?>): Value.Items? =
            if (kinds.any { it == null }) null else kinds.distinct().singleOrNull() ?: Value.Items.ONE

        /**
         * The kind ([Value.Items]) Neo4j types [item], an item of a list, as when it plans the statement: a value of a kind the
         * statement makes ([knownKind]), a map projection, a node or a relationship, all three maps, or a list [listItems] knows the items of. Null
         * where it is left open.
         */
        private fun itemOf(item: Expression, scope: Map<String, Value>): Value.Items? = when (knownKind(item, scope)) {
            Value.Known.INTEGER, Value.Known.FLOAT -> Value.Items.NUMBER
            Value.Known.TEXT -> Value.Items.TEXT
            Value.Known.BOOLEAN -> Value.Items.BOOLEAN
            Value.Known.LIST -> Value.Items.LIST
            Value.Known.MAP -> Value.Items.MAP
            null -> when {
                item is Expression.MapProjection -> Value.Items.MAP
                item is Expression.Variable && (scope[item.name] is Value.Node || scope[item.name] is Value.Relationship) -> Value.Items.MAP
                listItems(item, scope) != null -> Value.Items.LIST
                else -> null
            }
        }

        /**
         * Refuses `toInteger()` or `toFloat()` of [function] where the statement makes its argument a kind Neo4j refuses when it
         * plans the statement ([knownKind]): a map, and for `toFloat()` a truth value or a list too, which gave null (#420). A list
         * given to `toInteger()` Neo4j plans, and refuses only as the row is read, so it is compiled to fail each row ([integerOfList]);
         * a parameter or a value whose kind is left open is compiled as before.
         */
        private fun conversionOfKind(function: Expression.Function, scope: Map<String, Value>) {
            val (taken, nouns) = CONVERTED_KINDS[function.name.lowercase()] ?: return
            val kind = function.arguments.singleOrNull()?.let { knownKind(it, scope) } ?: return
            if (kind == Value.Known.LIST && function.name.lowercase() == "tointeger") return
            if (kind !in taken) throw CompilerException("${function.name}() takes $nouns, not ${kind.noun}, as in Neo4j.")
        }

        /**
         * Refuses [binary], `-`, `*`, `/`, `%` or `^`, where a side is known to be a text, a truth value, a list or a map
         * ([givenKind]): Neo4j refuses it when it plans the statement, where the SQL gave null (#420). A temporal value, of
         * no such kind, is taken where the store takes it, as `date - duration` and `duration * 2`.
         */
        private fun numbersOfKind(binary: Expression.Binary, scope: Map<String, Value>) {
            listOf(binary.left, binary.right).forEach { side ->
                val kind = givenKind(side, scope) ?: return@forEach
                if (kind != Value.Known.INTEGER && kind != Value.Known.FLOAT) {
                    throw CompilerException("${NUMERIC_SYMBOLS[binary.operator]} takes numbers, not ${kind.noun}, as in Neo4j.")
                }
            }
        }

        /**
         * Refuses [binary], a `+` of [left] and [right], where the statement makes, writes or binds one a truth value (a
         * condition among them, or a parameter given one: [givenKind]) and the other a number, a truth value, a map or a temporal
         * value, or one a map and the other anything known but a map or a list (a number, a text or a temporal value): Neo4j
         * refuses it when it plans the statement, where the SQL gave null (liberation-data/drivine-cypher-spec#341,
         * liberation-data/drivine-cypher-spec#345). A truth value is put together with a text or a list, as Neo4j gives
         * `'a' + true` and `[1] + true`. A side whose kind is left open is compiled as before: a truth value read as the
         * statement runs beside a number fails it ([truthRead]).
         */
        private fun sumOfKind(binary: Expression.Binary, left: Value, right: Value, scope: Map<String, Value>) {
            fun kind(value: Value, written: Expression): Value.Known? = if (value is Value.Bool || truthTyped(value)) Value.Known.BOOLEAN else givenKind(written, scope)
            fun temporal(value: Value) = (value as? Value.Json)?.temporal != null
            fun noun(value: Value, written: Expression): String? = if (temporal(value)) "a temporal value" else kind(value, written)?.noun
            val sides = listOf(left to binary.left, right to binary.right)
            val pairs = listOf(sides[0] to sides[1], sides[1] to sides[0])
            for ((side, other) in pairs) {
                if (kind(side.first, side.second) != Value.Known.BOOLEAN) continue
                val against = other.takeIf { temporal(it.first) || kind(it.first, it.second) !in setOf(Value.Known.TEXT, Value.Known.LIST) }
                    ?.let { noun(it.first, it.second) } ?: continue
                throw CompilerException("+ of a truth value takes a text or a list, not $against, as in Neo4j.")
            }
            for ((side, other) in pairs) {
                if (temporal(side.first) || kind(side.first, side.second) != Value.Known.MAP) continue
                val against = other.takeIf { temporal(it.first) || kind(it.first, it.second) !in setOf(Value.Known.MAP, Value.Known.LIST) }
                    ?.let { noun(it.first, it.second) } ?: continue
                throw CompilerException("+ of a map takes a map or a list, not $against, as in Neo4j.")
            }
        }

        /**
         * Refuses [binary], `*` or `/` of [left] and [right], where the statement makes a side a temporal value other than a
         * duration, as Neo4j refuses `date('2024-01-01') * 2` when it plans the statement (liberation-data/drivine-cypher-spec#345):
         * it gave null. A duration is scaled by a number ([temporalBinary]).
         */
        private fun scaledOfKind(binary: Expression.Binary, left: Value, right: Value) {
            if (binary.operator != Operator.MULTIPLY && binary.operator != Operator.DIVIDE) return
            val kind = listOf(left, right).firstNotNullOfOrNull { side -> (side as? Value.Json)?.temporal?.takeIf { it != Temporal.DURATION } } ?: return
            throw CompilerException("${NUMERIC_SYMBOLS[binary.operator]} takes numbers or a duration, not a ${kind.function}, as in Neo4j.")
        }

        /**
         * Refuses [expression], an operand of [operator], where its kind is known ([knownKind]) to be other than a truth value, as
         * Neo4j refuses it. A parameter is of its value's kind too ([givenKind]), as Neo4j 2026.10.2 refuses `NOT ${'$'}s` of a text
         * (liberation-data/drivine-cypher-spec#345) and `${'$'}x AND true` of 123 when it plans the statement (drivine4j#420). A list
         * or a map Neo4j types as one when it plans the statement is refused too ([typedKind]); a parameter given a list is not, as
         * Neo4j reads it by whether it holds an item (drivine-cypher-spec#445).
         */
        private fun requireCondition(expression: Expression, scope: Map<String, Value>, operator: String) {
            val kind = givenKind(expression, scope) ?: typedKind(expression, scope) ?: return
            // A list given is read as whether it holds an item, as Neo4j reads it (#445); one written is refused, as there.
            if (kind == Value.Known.LIST && expression is Expression.Parameter) return
            if (kind != Value.Known.BOOLEAN) throw CompilerException("$operator takes a truth value, not ${kind.noun}, as in Neo4j.")
        }

        /**
         * [expression] read as a condition: refused where Neo4j types it as a list or a map when it plans the statement
         * ([typedKind]), as Neo4j refuses it, and else [bool] of it (drivine-cypher-spec#445).
         */
        private fun conditionOf(expression: Expression, scope: Map<String, Value>): String {
            typedKind(expression, scope)?.let { throw CompilerException("${it.noun.replaceFirstChar(Char::uppercase)} is not a condition, as in Neo4j.") }
            return bool(expression(expression, scope), stored(expression, scope))
        }

        /**
         * A list or a map, where Neo4j types [expression] as one when it plans the statement though the statement doesn't write it
         * as one ([knownKind]), as Neo4j 2026.10.2 refuses each read as a condition (drivine-cypher-spec#445): a list a function
         * makes (`tail()`, `keys()`, `labels()`, `range()`, `split()`, `collect()`, `nodes()`, `relationships()`), a list
         * comprehension, a pattern comprehension, a slice, a `+` with a side of these, a `reduce()` whose start and step are
         * lists, or a list whose items' kind is typed ([listItems]); and `properties()` or a map projection. Null where Neo4j types it as any value, as it does a property, an
         * item unwound from a list of values of any kind, `reverse()`, `coalesce()`, a `CASE` and an item or an entry of a
         * parameter: those are read as the row is ([bool]).
         */
        private fun typedKind(expression: Expression, scope: Map<String, Value>): Value.Known? = when (expression) {
            is Expression.Function -> when (expression.name.lowercase()) {
                "tail", "keys", "labels", "range", "split", "collect", "nodes", "relationships" -> Value.Known.LIST
                "properties" -> Value.Known.MAP
                else -> null
            }
            is Expression.ListComprehension, is Expression.PatternComprehension, is Expression.Slice -> Value.Known.LIST
            is Expression.MapProjection -> Value.Known.MAP
            // Neo4j types reduce() by its start and its step, the accumulator typed as its start (Cannot coerce LIST to BOOLEAN).
            is Expression.Reduce -> Value.Known.LIST.takeIf { list ->
                val inner = scope + (expression.accumulator to Value.Json("NULL", known = list)) + (expression.variable to Value.Json("NULL"))
                (knownKind(expression.initial, scope) ?: typedKind(expression.initial, scope)) == list &&
                    (knownKind(expression.expression, inner) ?: typedKind(expression.expression, inner)) == list
            }
            is Expression.Binary -> Value.Known.LIST.takeIf {
                expression.operator == Operator.ADD && listOf(expression.left, expression.right).any { side -> (knownKind(side, scope) ?: typedKind(side, scope)) == Value.Known.LIST }
            }
            else -> null
        } ?: Value.Known.LIST.takeIf { knownKind(expression, scope) == null && listItems(expression, scope) != null }

        /**
         * A value in a parameter that is a map, `${'$'}p.text`, `${'$'}p.a.b` or `${'$'}p['a'].b`, each key a property or an index
         * [known] as a text, read at once from the text the parameter is bound as, where the store reads it so (see
         * [Parameters.json]). Oracle crashed the session where a statement took a parameter past 32 KB as JSON, then the
         * value from it, for each of two rows (#256).
         */
        private fun inParameter(value: Expression): String? {
            val keys = mutableListOf<String>()
            var subject: Expression = value
            while (true) {
                val (key, next) = when (subject) {
                    is Expression.Property -> subject.key to subject.subject
                    is Expression.Index -> (known(subject.index) as? String ?: break).let(ValueLayout::escape) to subject.subject
                    else -> break
                }
                keys.add(0, key)
                subject = next
            }
            if (subject !is Expression.Parameter || givenParameters?.containsKey(subject.name) == true) return null
            return parameters.json(subject.name, keys)
        }

        /**
         * The item [expression] of a `RETURN` or a `WITH` over [select]: a property of a node or a relationship, the item
         * itself or a member of a list or a map literal the item is (`[n.i, n.t]`, `{t: n.t}`, and so on in a literal it
         * holds), read as [itemProperty] reads it (#670), and a property of an unwound item ([Value.Json.fromList]) as
         * [itemValue] reads it, but beside a variable-length walk; anything else as elsewhere. A node or a
         * relationship is compiled once here: compiling the item over it again lost the rows of statements that match a
         * relationship.
         */
        private fun item(expression: Expression, select: Select): Value {
            if (routes(expression) && !select.walks) {
                routesMembers = true
                try {
                    return expression(expression, select.scope)
                } finally {
                    routesMembers = false
                }
            }
            if (expression is Expression.Property && !select.walks) {
                storedProperty(expression(expression.subject, select.scope), expression.key, mapsGiven(expression.subject, select.scope))?.let { return it }
            }
            return expression(expression, select.scope)
        }

        /**
         * The property [key] of the node or the relationship [subject], read as [itemProperty] reads it, and of an unwound item
         * ([Value.Json.fromList]) as [itemValue] reads it, where it is an item or a member of one (see [item]); null where it is
         * a node's stamp, read from its column, or [subject] is neither, or a value of an unwound item [itemValue] doesn't read.
         * A property of a node or a relationship holds no null in a list, as expression() marks it (see flat). An unwound item's
         * key is read as [ofMap] reads it, by [maps].
         */
        private fun storedProperty(subject: Value, key: String, maps: Boolean = false): Value? = when (subject) {
            is Value.Node -> if (key != Stamps.PROPERTY) Value.Json(readOfDeleted(subject, itemProperty(subject.props, key)), flat = true) else null
            is Value.Relationship -> Value.Json(readOfDeleted(subject, itemProperty(subject.props, key)), flat = true)
            // A value of an unwound item, but a temporal value's field, and one a write reads from its row as rowValue does.
            // It may hold temporal values deeper, as property() has it, so that a list of them is read by its places (#369).
            // One of a kind known other than a map is left to property(), which refuses it.
            is Value.Json -> if (subject.fromList && subject.temporal == null && subject.rowKeys == null && key !in temporals.fieldNames &&
                (subject.known == null || subject.known == Value.Known.MAP))
                Value.Json(ofMap(subject, comparable(subject), maps) { itemValue(it, key) }, temporals = subject.temporals, jsonNull = !subject.flat)
            else null
            else -> null
        }

        /**
         * Whether [expression] reads its members as [member] routes them, where it is an item or a member of one: a list or a
         * map literal, a map projection, a list comprehension's projection, and the argument of a `collect()` (#670).
         */
        private fun routes(expression: Expression) = expression is Expression.ListLiteral || expression is Expression.MapLiteral ||
            expression is Expression.MapProjection || expression is Expression.ListComprehension ||
            expression is Expression.Function && !expression.distinct && expression.name.lowercase() == "collect"

        /** Whether the expression [evaluate] has begun ([routes]) reads its members as [member] routes them; taken once, by it. */
        private fun membersRouted() = routesMembers.also { routesMembers = false }

        /**
         * The member [member] in [scope] of what [routes]: a list or a map literal's member, a map projection's entry, a list
         * comprehension's projection or a `collect()`'s argument. Where that is an item, or a member of one, and [routed] says
         * so, a property a variable holds (`n.t`, `r.t`, `m.t` of an unwound map) is read as [storedProperty] reads it, and
         * what [routes] routes its own members so; anything else as elsewhere.
         *
         * **A workaround, to be removed with [itemProperty]'s.** A long text property read as a direct member of a list or
         * map (`[n.i, n.t]`, `{t: n.t}`, `n {.t}`, `collect(n.t)`, `[x IN [n] | x.t]`, `[m.t]` of an unwound map) is routed
         * the CLOB way on Oracle, to avoid an Oracle server defect (#670). A value worked out of a property (`[size(n.t)]`,
         * `[n.t + 'x']`) is read as elsewhere, and on Oracle its read of the property takes the guarded route the last pass
         * gives it (see `OracleCypherCompiler.finished`).
         */
        private fun member(member: Expression, scope: Map<String, Value>, routed: Boolean): Value {
            if (routed) {
                // Only a variable's node or relationship, looked up and not compiled: compiled twice, another subject would
                // take new aliases and bindings, and change what the rest of the statement compiles to.
                val subject = ((member as? Expression.Property)?.subject as? Expression.Variable)?.let { scope[it.name] }
                if (subject != null) (member as Expression.Property).let { storedProperty(subject, it.key, mapsGiven(it.subject, scope)) }?.let { return it }
                if (routes(member)) routesMembers = true
            }
            return expression(member, scope)
        }

        /**
         * The property [key] of [subject]. One of a node or a relationship a pattern binds is read as [propertyOf] reads it; one of a
         * node or a relationship taken from a list by its place ([entityAt]), or of a map or a node's properties the statement works
         * out, as [valueProperty] reads it, which on Oracle reads a long text through its text (#531), a temporal field's name
         * among the keys too ([temporalField]). An unwound item's, which `JSON_TABLE` takes out, is read as [propertyOf] reads it.
         * A key of a value that may be a list, and the identity it keeps beside it, is read as [ofMap] reads it, by [maps].
         */
        private fun property(subject: Value, key: String, maps: Boolean = false): Value = when (subject) {
            is Value.Entities -> throw CompilerException("A list has no properties.")
            is Value.Node -> Value.Json(readOfDeleted(subject, if (key == Stamps.PROPERTY) scalar(subject.stamp) else propertyOfRow(subject.props, key)))
            is Value.Relationship -> Value.Json(readOfDeleted(subject, propertyOfRow(subject.props, key)))
            // A value the statement writes as one of a kind other than a map has none, as Neo4j says when it plans the statement.
            is Value.Json -> subject.takeIf { it.truth }?.let { throw CompilerException("A truth value has no properties.") } ?: subject.known?.takeIf { it != Value.Known.MAP }?.let { throw CompilerException("${it.noun.replaceFirstChar(Char::uppercase)} has no properties.") }
                // An entry of a map the statement makes of a temporal kind is of it, though it is named like a temporal field: read
                // from the row a write is making where the map is in it, as any entry of it is.
                ?: subject.entries?.get(key)?.let { kind ->
                    subject.rowKeys?.let { keys -> Value.Json(rowValue(keys + key), temporal = kind, anyTyped = subject.anyTyped, rowKeys = keys + key, jsonNull = !subject.flat) }
                        ?: Value.Json(mapProperty(subject, comparable(subject), key, maps = true), temporal = kind, anyTyped = subject.anyTyped, jsonNull = !subject.flat)
                }
                ?: temporalField(subject, key, maps) ?: subject.rowKeys?.let { keys -> Value.Json(rowValue(keys + key), rowKeys = keys + key, jsonNull = !subject.flat) }
                ?: mapProperty(subject, comparable(subject), key, maps).let { taken ->
                    Value.Json(taken, identity = identityOf(subject, taken, true) { ofMap(subject, it, maps) { i -> propertyOf(i, key) } }, temporals = subject.temporals, jsonNull = !subject.flat)
                }
            is Value.Bool -> throw CompilerException("A truth value has no properties.")
            is Value.Path -> throw CompilerException("A path has no properties.")
        }

        /**
         * Whether [entity], bound [Value.Node.deletable] or [Value.Relationship.deletable], is one the statement deleted: its id
         * is held, and its row is gone. A node or a relationship that is there has properties, if only `{}`.
         */
        private fun isDeleted(entity: Value): String = when (entity) {
            is Value.Node -> "${entity.props} IS NULL AND ${entity.nid} IS NOT NULL"
            is Value.Relationship -> "${entity.props} IS NULL AND ${entity.eid} IS NOT NULL"
            else -> error("Only a node or a relationship is deleted.")
        }

        /**
         * [read], JSON of [entity]'s row, as it is; or, where [entity] may be one the statement deleted and is, a failure, as
         * Neo4j fails a read of a property or the labels of a node or a relationship deleted in its transaction (drivine4j#420).
         */
        private fun readOfDeleted(entity: Value, read: String): String = when {
            entity is Value.Node && entity.deletable -> "CASE WHEN ${isDeleted(entity)} THEN ${scalar(failure(DELETED_NODE, entity.nid))} ELSE $read END"
            entity is Value.Relationship && entity.deletable -> "CASE WHEN ${isDeleted(entity)} THEN ${scalar(failure(DELETED_RELATIONSHIP, entity.eid))} ELSE $read END"
            else -> read
        }

        /**
         * The property [key] of the node or the relationship whose properties are [props]: as [propertyOf] reads it where they are
         * a column of its row, and as [valueProperty] reads it where a subquery reads them, as [entityAt] does.
         */
        private fun propertyOfRow(props: String, key: String) = if (COLUMN.matches(props)) propertyOf(props, key) else valueProperty(props, key)

        /**
         * The property [key] of [json], the value of [subject]: as [propertyOf] reads it where [subject] is an unwound item
         * ([Value.Json.fromList]), which `JSON_TABLE` takes out, and as [valueProperty] reads it elsewhere; as [ofMap] reads it, by [maps].
         */
        private fun mapProperty(subject: Value.Json, json: String, key: String, maps: Boolean = false) =
            ofMap(subject, json, maps) { if (subject.fromList) propertyOf(it, key) else valueProperty(it, key) }

        /**
         * [read], a key's read of [json], the value of [subject], as [objectKeyed] has it where [subject] may be a list, which a
         * key reads nothing of (drivine-cypher-spec#488): not where the statement makes it a map, nor where [maps], a map or null
         * in each row the statement is given ([mapsGiven]), so a bulk write of rows given is compiled as it was.
         */
        private fun ofMap(subject: Value.Json, json: String, maps: Boolean, read: (String) -> String) =
            if (maps || subject.known == Value.Known.MAP) read(json) else objectKeyed(json, read)

        /**
         * Whether [expression] is a map or null in each row the statement is given, or out of a parameter ([givenMaps], [givenMap]), or
         * is a property a node or a relationship stores, which is never a map nor a list of maps, so its key is read as before
         * (`size(n.m.a)` by its whole path, see Oracle's [valueProperty]).
         */
        private fun mapsGiven(expression: Expression, scope: Map<String, Value>) = givenMaps(expression, scope) || givenMap(expression) ||
            ((expression as? Expression.Property)?.subject as? Expression.Variable)?.let { scope[it.name] }
                .let { it is Value.Node || it is Value.Relationship }

        /**
         * The temporal kind the statement makes each of [values], as each is written and compiled, where it makes
         * every one of the same kind, a null written among them aside: a `CASE`, a `coalesce` or a list of dates is
         * a date, or a list of them. Null where they are of different kinds or of none.
         */
        private fun kindOf(values: List<Pair<Expression, Value>>): Temporal? =
            values.filter { (written, _) -> written != Expression.Literal(null) }.map { (_, value) -> (value as? Value.Json)?.temporal }.distinct().singleOrNull()

        /**
         * Whether [value], given as [given] where the statement gives it, is known to be neither a text nor a truth value: a
         * number, a list, a map, a temporal value, a node or a relationship. Beside such a side, a `+` puts no truth value
         * together with a text, so [add] need not read for one (see [textSummed]).
         */
        private fun untexted(value: Value, given: Any?): Boolean =
            given is Number || given is List<*> || given is Map<*, *> || isList(value) || value is Value.Node || value is Value.Relationship ||
                (value as? Value.Json)?.let { it.temporal != null || it.known in setOf(Value.Known.INTEGER, Value.Known.FLOAT, Value.Known.LIST, Value.Known.MAP) } == true

        /** Whether the statement makes [value] a list: see [Value.Json.list]. */
        private fun isList(value: Value): Boolean = value is Value.Entities || (value as? Value.Json)?.list == true

        /** Whether the statement makes [value] a list whose every item is a list: see [Value.Json.itemLists]. */
        private fun holdsLists(value: Value): Boolean = (value as? Value.Json)?.itemLists == true

        /** Whether the statement makes [value] a text, or null: see [Value.Json.text]. */
        private fun isText(value: Value): Boolean = (value as? Value.Json)?.text == true

        /**
         * Whether [value], written as [written], is known to be no temporal value, though it may be null: a node, a relationship, a
         * truth value, a value the statement makes a text, a list or of a known kind, or a literal or a parameter given as a value of
         * no temporal kind (a text bound as a parameter among them). A value read from the store, or worked out of one, may be one.
         */
        private fun untemporal(value: Value, written: Expression?): Boolean = when (value) {
            is Value.Json -> value.temporal == null && (value.text || value.list || value.known != null || written?.let(::given).let(::untemporalGiven))
            is Value.Bool, is Value.Node, is Value.Relationship, is Value.Entities -> true
            is Value.Path -> false
        }

        /** Whether [given], a value written or given as a parameter, is not null and is no temporal value. */
        private fun untemporalGiven(given: Any?): Boolean = given is String || given is Number || given is Boolean || given is List<*> || given is Map<*, *>

        /**
         * Whether each item of the list [value], written as [written], is known to be no temporal value and no map, or null: a list the
         * statement makes of texts, one it writes of literals and of parameters given such values (`[$s]`, drivine4j#779), or a list
         * given as a parameter whose items are such. Not a map, which a temporal value as a map of its kind ([kinded]) might be equal
         * to. At [depth] 2, so are the items of each item that is a list.
         */
        private fun untemporalItems(value: Value, written: Expression?, depth: Int = 1): Boolean {
            fun givenOf(item: Any?, depth: Int): Boolean =
                item == null || untemporalGiven(item) && item !is Map<*, *> && (depth == 1 || item !is List<*> || item.all { givenOf(it, depth - 1) })
            fun writtenOf(item: Expression, depth: Int): Boolean =
                item is Expression.Literal || item is Expression.Parameter && givenOf(given(item), depth) ||
                    depth > 1 && item is Expression.ListLiteral && item.items.all { writtenOf(it, depth - 1) }
            return depth == 1 && holdsTexts(value) || (written as? Expression.ListLiteral)?.items?.all { writtenOf(it, depth) } == true ||
                (written?.let(::given) as? List<*>)?.all { givenOf(it, depth) } == true
        }

        /** Whether the statement makes [value] a list whose every item is a text, or null: see [Value.Json.texts]. */
        private fun holdsTexts(value: Value): Boolean = (value as? Value.Json)?.texts == true

        /** The items of the JSON list [json], the value [list], as rows named [alias]: by [temporalElements] where it holds temporal values at any depth. */
        private fun elementsOf(list: Value, json: String, alias: String) = elements(json, alias, temporal = holdsTemporals(list))

        /**
         * Whether the statement makes the list or map [list] hold, at any depth, temporal values, as its items or deeper: see
         * [temporalElements]. A list of other values, or of lists of them, is read as [elements] reads it.
         */
        private fun holdsTemporals(list: Value) = itemsOf(list) != null || itemItemsOf(list) != null || (list as? Value.Json)?.temporals == true

        /** Whether the statement makes [value] a temporal value, or a list or a map that holds one at any depth: see [Value.Json.temporals]. */
        private fun hasTemporals(value: Value) = (value as? Value.Json)?.temporal != null || holdsTemporals(value)

        /** Whether an item taken from the list [list] may hold temporal values at any depth: not where it is of a temporal kind itself. */
        private fun itemTemporalsOf(list: Value) = (list as? Value.Json)?.let { it.temporals && it.items == null } == true

        /** The temporal kind the statement makes each item of the list [list]: see [Value.Json.items]. */
        private fun itemsOf(list: Value): Temporal? = (list as? Value.Json)?.items

        /** Whether Neo4j types the items of the list [list] as any value, though the statement makes them temporal: see [Value.Json.anyTyped]. */
        private fun itemAnyTyped(list: Value): Boolean = (list as? Value.Json)?.anyTyped == true

        /** Whether [value] holds a value of open kind Neo4j types as a truth value: see [Value.Json.truth]. */
        private fun truthTyped(value: Value): Boolean = (value as? Value.Json)?.truth == true

        /** The temporal kind the statement makes each item of each item of the list [list]: see [Value.Json.itemItems]. */
        private fun itemItemsOf(list: Value): Temporal? = (list as? Value.Json)?.itemItems

        /** The temporal kinds, by their keys, of the entries of each item of the list [list], maps all: see [Value.Json.itemEntries]. */
        private fun itemEntriesOf(list: Value): Map<String, Temporal>? = (list as? Value.Json)?.itemEntries

        /**
         * The temporal kinds, by their keys, of the entries of each of [values], maps all, where each is of the same kind or a null
         * written: a null written among them aside, as [kindOf] tells it of values. Null where no key's entries are of one kind.
         */
        private fun itemEntriesOf(values: List<Pair<Expression, Value>>): Map<String, Temporal>? {
            val maps = values.filter { (written, _) -> written != Expression.Literal(null) }
            if (maps.isEmpty()) return null
            val keys = maps.flatMap { (_, value) -> (value as? Value.Json)?.entries?.keys.orEmpty() }.toSet()
            return keys.mapNotNull { key ->
                val kinds = maps.mapNotNull { (written, value) ->
                    val entry = (written as? Expression.MapLiteral)?.entries?.firstOrNull { it.first == key }?.second
                    if (entry == Expression.Literal(null)) null else listOf((value as? Value.Json)?.entries?.get(key))
                }.flatten().distinct()
                kinds.singleOrNull()?.let { key to it }
            }.toMap().takeIf { it.isNotEmpty() }
        }

        /** The temporal kind the statement makes each item of each of [values], lists all, as [kindOf] tells it of values. */
        private fun itemKindOf(values: List<Pair<Expression, Value>>): Temporal? = listKindOf(values, ::itemsOf)

        /**
         * The kind [of] gives each of [values], lists all, where it gives every one the same: a null written among them aside, and
         * an empty list written, which holds no item of another kind. Null where they are of different kinds or of none.
         */
        private fun listKindOf(values: List<Pair<Expression, Value>>, of: (Value) -> Temporal?): Temporal? =
            values.filter { (written, _) -> written != Expression.Literal(null) && written != Expression.ListLiteral(emptyList()) }
                .takeIf { listed -> listed.isNotEmpty() && listed.all { (_, value) -> isList(value) } }?.map { (_, value) -> of(value) }?.distinct()?.singleOrNull()

        /**
         * A field of a temporal value, `d.year` or `dur.days`: of the kind the statement makes it, or of the kind a
         * text's shape tells, where a map's is its entry of that name; null for a name no temporal value has. A map's entry
         * may hold what the map holds, as `{minute: l}.minute` does: see [Value.Json.temporals]. [maps] as [ofMap] takes it.
         */
        private fun temporalField(subject: Value.Json, key: String, maps: Boolean = false): Value? {
            if (key !in temporals.fieldNames) return null
            subject.temporal?.let { kind ->
                val field = temporals.field(tagTextOf(subject), kind, key) ?: return Value.Json(literalJson(null))
                return Value.Json(scalar(field.sql))
            }
            // A temporal value's tag by the kind it names; any other map by its entry.
            return Value.Json(shared(comparable(inFlight(subject))) { (x) ->
                val kinds = Temporal.entries.filter { temporals.field("NULL", it, key) != null }
                val read = temporals.byTag(tagKind(x), tagText(x), kinds) { kind, t -> scalar(temporals.field(t, kind, key)!!.sql) }
                "CASE WHEN ${tagKind(x)} IS NOT NULL THEN $read ELSE ${mapProperty(subject, x, key, maps)} END"
            }, temporals = subject.temporals)
        }

        /**
         * Temporal arithmetic and comparison, where the statement makes either side of a temporal kind: a moment
         * and a duration added or taken away, two durations added, a duration scaled, two moments compared as the
         * moments they are. Null where neither side is of a temporal kind, or the operator is no such one.
         *
         * A side of one kind beside a side of another, or of none ([untemporal]), written as [leftWritten] and [rightWritten], is
         * equal to it nowhere, and ordered beside it nowhere, though their ISO texts might be: a store has the temporal value as its
         * ISO text, which a text that spells it is too (drivine4j#379). Null where either is null, as in Cypher. A value read from
         * the store is its text alone, so it is compared by its text, as before.
         */
        private fun temporalBinary(operator: Operator, left: Value, right: Value, leftWritten: Expression? = null, rightWritten: Expression? = null): Value? {
            val l = (left as? Value.Json)?.temporal
            val r = (right as? Value.Json)?.temporal
            if (l == null && r == null) return null
            val (jsonA, jsonB) = comparable(json(left)) to comparable(json(right))
            val apart = if (l != null && r != null) l != r else if (l != null) untemporal(right, rightWritten) else untemporal(left, leftWritten)
            if (apart && operator in COMPARISONS) {
                val answer = when (operator) {
                    Operator.EQUALS -> "FALSE"
                    Operator.NOT_EQUALS -> "TRUE"
                    else -> return Value.Bool(NO_TRUTH)
                }
                return Value.Bool(shared(jsonA, jsonB) { (x, y) -> "CASE WHEN NOT ${isJsonNull(x)} AND NOT ${isJsonNull(y)} THEN $answer END" })
            }
            val known = listOf(left, right).map { (it as? Value.Json)?.takeIf { value -> value.temporal != null } }
            // A side the statement makes of a kind: its tag's text, read as it was made where it was made here.
            val a = known[0]?.let(::tagTextOf) ?: text(jsonA)
            val b = known[1]?.let(::tagTextOf) ?: text(jsonB)
            val duration = Temporal.DURATION
            return when (operator) {
                Operator.ADD, Operator.SUBTRACT -> {
                    val sign = if (operator == Operator.ADD) 1 else -1
                    // Each side in flight, where the statement works it out: a sum reads only its kind and text.
                    val (flightA, flightB) = listOf(left, right).map { comparable(inFlight(json(it))) }
                    fun whole(json: String, side: Value) = if ((side as? Value.Json)?.inflight != null) completed(json) else json
                    // A side read from the store: [temporal] of the two, the tag of the kind it names, null where neither is a tag of
                    // a kind it reads; then, in an addition, the two added as any two values are, as Cypher adds a temporal value to a
                    // list, each whole, for the sum may be a list that holds it. Where the other side is a duration, a side that
                    // reaches that sum is no tag, which [temporal] would have added the duration to, and is taken as it is. Bound as a
                    // sum's sides are, so a stored text past 32 KB beside a long duration leaves Oracle's session open (#370). The
                    // sum is in flight: whole, its key is worked out once, where it leaves the expression.
                    // Whole, the sum is the same SQL with its tag's key worked out where it is made, not of a value worked out
                    // before it and bound in a subquery of its own, which Oracle took minutes to plan.
                    fun orAdded(value: String, x: String, y: String, byDuration: Boolean): String {
                        val (p, q) = if (byDuration) x to y else whole(x, left) to whole(y, right)
                        return if (sign > 0) "COALESCE($value, ${addTagged(p, left, q, right, false, false) { m, n -> add(m, n) }})" else value
                    }
                    fun read(kind: Temporal?, byDuration: Boolean = false, temporal: (String, String, Boolean) -> String): Value.Json {
                        fun sum(whole: Boolean) = sharedSum(flightA, flightB) { (x, y) -> orAdded(temporal(x, y, whole), x, y, byDuration) }
                        return Value.Json(sum(whole = true), temporal = kind, inflight = sum(whole = false))
                    }
                    fun v(json: String, side: Int) = known[side]?.let(::tagTextOf) ?: tagText(json)
                    fun isDuration(json: String) = "${tagKind(json)} = '${duration.function}'"
                    // The value of the kind a stored tag names [x], with the duration [d], a tag's text, added or taken away.
                    fun addTo(x: String, d: String, sign: Int, whole: Boolean) = temporals.byTag(tagKind(x), tagText(x), Temporal.instants + duration) { kind, t ->
                        if (kind == duration) durationSum(t, d, sign) else temporals.add(t, kind, d, sign)
                    }.let { text -> if (whole) taggedOf(tagKind(x), text) else inflightOf(tagKind(x), text) }
                    fun Value.Json.of(whole: Boolean) = if (whole) sql else inflight!!
                    // Worked out by the store's function where [routesTemporalArithmetic], of each side in flight, as the inline SQL
                    // below works it out: the function's body is that SQL. A side read from the store is the function's to read only
                    // where it is the kind [test] asks of it; elsewhere the sum is of no temporal value, as below.
                    if (routesTemporalArithmetic && !inlineTemporalArithmetic) {
                        val word = OPERATOR_WORDS.getValue(operator)
                        fun stored(kind: Temporal?, byDuration: Boolean = false, test: ((String, String) -> String)? = null) = Value.Json(
                            sharedSum(flightA, flightB) { (x, y) ->
                                val call = storedArithmetic(word, x, y)!!
                                if (test == null) call else orAdded("CASE WHEN ${test(x, y)} THEN $call END", x, y, byDuration)
                            },
                            temporal = kind,
                        )
                        fun isTag(json: String) = "${tagKind(json)} IS NOT NULL"
                        return when {
                            l == duration && r == duration -> stored(duration)
                            l != null && l.instant && r == duration -> stored(l)
                            l == duration && r != null && r.instant && sign > 0 -> stored(r)
                            l == null && r == duration -> stored(null, byDuration = true) { x, _ -> isTag(x) }
                            l == duration && r == null && sign > 0 -> stored(null, byDuration = true) { _, y -> isTag(y) }
                            l == duration && r == null -> stored(duration) { _, y -> isDuration(y) }
                            l != null && l.instant && r == null -> stored(l.takeIf { sign < 0 }) { _, y -> isDuration(y) }
                            l == null && r != null && r.instant && sign > 0 -> stored(null) { x, _ -> isDuration(x) }
                            else -> null
                        }
                    }
                    // Known as costly where the store marks such a value: see [marksInlineTemporalArithmetic].
                    markedCostly(when {
                        l == duration && r == duration -> tagged(duration, durationSum(a, b, sign))
                        l != null && l.instant && r == duration -> tagged(l, temporals.add(a, l, b, sign))
                        l == duration && r != null && r.instant && sign > 0 -> tagged(r, temporals.add(b, r, a, 1))
                        // A value read from the store, its kind named by its tag, and a duration the statement gives.
                        l == null && r == duration -> read(null, byDuration = true) { x, y, whole -> addTo(x, v(y, 1), sign, whole) }
                        l == duration && r == null && sign > 0 -> read(null, byDuration = true) { x, y, whole -> addTo(y, v(x, 0), 1, whole) }
                        // A duration read from the store, taken from a duration or added to a moment the statement gives. A sum is of
                        // no kind, for what is read may be a list, which the moment is added to as any value is.
                        l == duration && r == null -> read(duration) { x, y, whole -> "CASE WHEN ${isDuration(y)} THEN ${tagged(duration, durationSum(v(x, 0), tagText(y), sign)).of(whole)} END" }
                        l != null && l.instant && r == null ->
                            read(l.takeIf { sign < 0 }) { x, y, whole -> "CASE WHEN ${isDuration(y)} THEN ${tagged(l, temporals.add(v(x, 0), l, tagText(y), sign)).of(whole)} END" }
                        l == null && r != null && r.instant && sign > 0 ->
                            read(null) { x, y, whole -> "CASE WHEN ${isDuration(x)} THEN ${tagged(r, temporals.add(v(y, 1), r, tagText(x), 1)).of(whole)} END" }
                        else -> null
                    })
                }
                Operator.MULTIPLY -> when {
                    l == duration -> number(comparable(json(right))).let { k -> tagged(duration, scaled("*", a, k) ?: temporals.times(a, k)) }
                    r == duration -> number(comparable(json(left))).let { k -> tagged(duration, scaled("*", b, k) ?: temporals.times(b, k)) }
                    else -> null
                }
                // Each part divided, as Cypher divides a duration: times `1.0 / k` lost a month on Postgres (P1Y / 3, #260).
                Operator.DIVIDE -> if (l == duration) number(comparable(json(right))).let { k -> tagged(duration, scaled("/", a, k) ?: temporals.divided(a, k)) } else null
                Operator.EQUALS, Operator.NOT_EQUALS, Operator.LESS_THAN, Operator.GREATER_THAN, Operator.LESS_THAN_OR_EQUAL, Operator.GREATER_THAN_OR_EQUAL -> {
                    val sql = mapOf(
                        Operator.EQUALS to "=", Operator.NOT_EQUALS to "<>", Operator.LESS_THAN to "<", Operator.GREATER_THAN to ">",
                        Operator.LESS_THAN_OR_EQUAL to "<=", Operator.GREATER_THAN_OR_EQUAL to ">=",
                    ).getValue(operator)
                    // Equal where their tags are, as JSON is, unless the statement makes both of a kind: so a property compared with a
                    // value of a kind is compared as the index over it holds it (see equality).
                    if ((sql == "=" || sql == "<>") && (l == null || r == null)) null
                    else Value.Bool(compareTagged(json(left), json(right), (l ?: r)!!, sql))
                }
                else -> null
            }
        }

        /**
         * [left] [operator] [right], where the statement makes one or both of them a temporal value of [kind], as Neo4j compares
         * them: by their sort keys `s` (see [Temporals.key]), which order two values of a kind as Neo4j does, a zoned value by its
         * moment and then its offset, and are equal only where the two are the same value. A duration has no order, and is equal to
         * another of the same canonical text. A side of another kind, a stored text that spells a date among them, is equal to
         * none and in no order with it; a side that is null is null.
         */
        private fun compareTagged(left: Value.Json, right: Value.Json, kind: Temporal, operator: String): String {
            val sides = listOf(left, right)
            val equality = operator == "=" || operator == "<>"
            if (kind == Temporal.DURATION && !equality) return NO_TRUTH
            // A side in flight is read so, by the key of its text where it has none.
            fun key(value: Value.Json, json: String) = if (kind == Temporal.DURATION) (if (value.temporal == kind) tagTextOf(value) else tagText(json))
                else if (value.temporal == kind) tagKeyOf(value) else if (value.inflight != null) keyOf(json) else tagKey(json)
            // Two sides the statement makes of the kind need no test of it.
            if (sides.all { it.temporal == kind }) return "${key(left, comparable(left))} $operator ${key(right, comparable(right))}"
            return sharedCompared(comparable(inFlight(left)), comparable(inFlight(right))) { (x, y) ->
                val open = sides.zip(listOf(x, y)).filter { (value, _) -> value.temporal != kind }
                val ofKind = open.joinToString(" AND ") { (_, json) -> "${tagKind(json)} = '${kind.function}'" }
                val compared = "${key(left, x)} $operator ${key(right, y)}"
                val nulls = open.joinToString(" OR ") { (_, json) -> isJsonNull(json) }
                "CASE WHEN $nulls THEN NULL WHEN $ofKind THEN $compared${if (equality) " ELSE ${if (operator == "=") "FALSE" else "TRUE"}" else ""} END"
            }
        }

        /**
         * Why `sum` or `avg` ([name]) of [value], written as [written], is refused as the statement compiles, where its kind is known
         * to be one they don't take: a duration, not yet worked out (#282); a truth value, a node, a relationship, a path, a temporal
         * value of another kind, or a text, a list or a map written, which Neo4j refuses (drivine-cypher-spec#281). Null where it
         * may be a number, and where it is a text or a list the statement makes, which is tested as it runs ([ofNumbers]).
         */
        private fun refusedSum(name: String, value: Value, written: Expression, scope: Map<String, Value>): String? {
            fun not(noun: String) = "$NOT_SUMMED $name() of ${noun}."
            if (truthTyped(value)) return not("a truth value")
            return when (value) {
                is Value.Bool -> not("a truth value")
                is Value.Node -> not("a node")
                is Value.Relationship -> not("a relationship")
                is Value.Entities -> not("a list")
                is Value.Path -> not("a path")
                is Value.Json -> when {
                    value.temporal == Temporal.DURATION -> "$DURATION_SUM $name() of a duration."
                    value.temporal != null -> not("a ${value.temporal.function}")
                    // Not by [Value.Json.text] or [Value.Json.list]: an item of a list with none is either, vacuously, where Neo4j sums
                    // it as 0 (`UNWIND [] AS x RETURN sum(x)`). Such a value is tested as the statement runs.
                    else -> when (val known = value.known ?: knownKind(written, scope)) {
                        null, Value.Known.INTEGER, Value.Known.FLOAT -> null
                        else -> not(known.noun)
                    }
                }
            }
        }

        /**
         * Whether [value], written as [written], is known to be a number or null, so a `sum` or an `avg` of it is not tested as the
         * statement runs ([ofNumbers]): a number written or given, arithmetic of known numbers, `count(*)`, a `COUNT` subquery, or a
         * function that gives a number ([NUMBER_FUNCTIONS]).
         */
        private fun summedNumber(value: Value.Json, written: Expression, scope: Map<String, Value>): Boolean =
            (value.known ?: knownKind(written, scope)).let { it == Value.Known.INTEGER || it == Value.Known.FLOAT } || given(written) is Number ||
                when (written) {
                    Expression.CountStar -> true
                    is Expression.Subquery -> written.kind == Expression.Subquery.Kind.COUNT
                    is Expression.Function -> written.name.lowercase() in NUMBER_FUNCTIONS
                    else -> false
                }

        /**
         * Whether [value], written as [written], can't be a tag of a temporal value, so that [temporalRefused] need not test it as the
         * statement runs. A closed set; every other side is tested, though a test costs: beside a walk on Oracle, a side tested
         * was worked out again, and a statement took twice as long, past the store's PGA limit (drivine4j#809). It can't where:
         * - its kind is known when compiling ([untemporal]): a value written, a parameter given as no temporal value, a function
         *   that gives a float, arithmetic of known numbers, a `CASE` of one known kind, a variable bound to one, a text or a list
         *   the statement makes, a truth value, a node or a relationship;
         * - it is `count(*)`, a `COUNT` subquery, or a function that gives a number ([NUMBER_FUNCTIONS]);
         * - it is a field of a temporal value the statement makes, by a function of a temporal kind ([Temporal.ofFunction]) or in its namespace
         *   (`datetime(b.at).minute`, `duration.between(a, b).days`): a number or a text, as no field of a temporal value is one.
         * A field of a value of open kind, `n.m.d`, may be a map's entry that is a tag, so it is tested.
         */
        private fun tagFree(value: Value, written: Expression): Boolean = untemporal(value, written) || when (written) {
            Expression.CountStar -> true
            is Expression.Subquery -> written.kind == Expression.Subquery.Kind.COUNT
            is Expression.Function -> written.name.lowercase() in NUMBER_FUNCTIONS
            is Expression.Property -> written.subject.let { it is Expression.Function && Temporal.ofFunction(it.name.lowercase().substringBefore('.')) != null }
            else -> false
        }

        /**
         * [arithmetic], the generic `+`, `-`, `*` or `/` of [binary]'s sides [x] and [y], where the statement knows neither to be a
         * temporal value: as the statement runs, a side that is one, a tag a property holds (`n.d1 + n.d2`, `n.d * 2`), is worked
         * out by the store's function of temporal arithmetic ([storedArithmetic]), where the generic arithmetic gave null
         * (drivine4j#418), or on SQLite by the host function the library registers; on an Oracle store without it, it fails by
         * name. A pair of kinds Cypher has no arithmetic of, `n.d - 1` or two moments added, is null, though Neo4j fails it: a
         * SQL engine orders conditions as it likes, so a failure here failed statements for rows they exclude
         * (drivine-cypher-spec#455). Temporal
         * arithmetic is written inline only where a side is known to be temporal. A `+` tests only a tag beside a tag or a
         * number: beside a text a temporal value is its text, and beside a list an item, as before, so beside a side known to be
         * a text or a list it is not tested. A side that can't be a tag ([tagFree]) is not tested. The kind a failure names is the
         * tag's on either side: the other may be a number (`n.n * n.d`). A side [truths] marks ([truthRead]) is null where it is
         * a truth value, tested after the tag, in the same `CASE`.
         */
        private fun temporalRefused(
            binary: Expression.Binary, left: Value, right: Value, x: String, y: String, truths: List<Boolean> = listOf(false, false), arithmetic: () -> String,
        ): String {
            val sides = listOf(left, right).map { (it as? Value.Json)?.temporal != null }
            if (sides.any { it }) return arithmetic()
            val open = listOf(!tagFree(left, binary.left), !tagFree(right, binary.right))
            // Of a `+`, a side beside a text or a list is no sum of tags or of a tag and a number.
            val besideTextOrList = listOf(right to binary.right, left to binary.left).map { (value, written) ->
                binary.operator == Operator.ADD && (isText(value) || isList(value) || given(written).let { it is String || it is List<*> })
            }
            val tested = open.zip(besideTextOrList).map { (maybe, beside) -> maybe && !beside }
            // The sides as the row gives them, which a test gathered in a statement that writes reads ([kindTested]): [x] and [y]
            // may be names only the SQL around this one gives.
            // Made only where a statement writes: reading a side again may bind what it reads.
            val rows by lazy { comparable(json(left)) to comparable(json(right)) }
            // A truth value read beside a number, tested at that side alone (see [truthRead]): null in a statement that only reads; in
            // one that writes it fails the statement, as Neo4j fails it (#493). Beside a number the statement makes rather than
            // gives, which may be null (`CASE WHEN c THEN 1 END`, `toFloat(n.x)`), only where that isn't null: a truth value beside
            // null is null, as in Neo4j.
            val others = listOf(binary.right, binary.left)
            val truth = listOf(x, y).zip(truths).withIndex().filter { it.value.second }.joinToString("") { (i, sides) ->
                val side = sides.first
                fun present(other: String) = if (givenNumber(others[i])) "" else " AND NOT ${isJsonNull(other)}"
                val other = if (i == 0) y else x
                val failing = failed(failureOf(TRUTH_ARITHMETIC, literal(OPERATOR_WORDS.getValue(binary.operator)), side))
                val outcome = if (!checking) "NULL" else {
                    val (row, rowOther) = if (i == 0) rows else rows.second to rows.first
                    kindTested(truly("${isTruth(row)}${present(rowOther)}"), "NULL") { failing }
                }
                "WHEN ${isTruth(side)}${present(other)} THEN $outcome "
            }
            if (tested.none { it }) return if (truth.isEmpty()) arithmetic() else "CASE ${truth}ELSE ${arithmetic()} END"
            // Where a side may be a tag: tagged, those [tagged] tests, and whether Cypher works out their kinds, those [defined] tests:
            // a moment and a duration added or taken away, two durations, a duration times a number or divided by one.
            fun tagged(u: String, v: String): String {
                val tag = listOf(u, v).zip(open).map { (json, maybe) -> if (maybe) "${tagKind(json)} IS NOT NULL" else "FALSE" }
                return if (binary.operator == Operator.ADD) {
                    listOf(0 to 1, 1 to 0).filter { (i, _) -> tested[i] }.joinToString(" OR ") { (i, j) ->
                        "(${tag[i]} AND (${tag[j]} OR ${typeOf(listOf(u, v)[j])} = 'number'))"
                    }
                } else {
                    tag.filterIndexed { i, _ -> open[i] }.joinToString(" OR ")
                }
            }
            fun defined(u: String, v: String): String {
                val (ku, kv) = listOf(u, v).zip(open).map { (json, maybe) -> if (maybe) tagKind(json) else null }
                fun duration(kind: String?) = kind?.let { "$it = '${Temporal.DURATION.function}'" }
                fun tag(kind: String?) = kind?.let { "$it IS NOT NULL" }
                fun both(a: String?, b: String?) = if (a != null && b != null) "($a AND $b)" else null
                return when (binary.operator) {
                    Operator.ADD -> listOfNotNull(both(duration(kv), tag(ku)), both(duration(ku), tag(kv)))
                    Operator.SUBTRACT -> listOfNotNull(both(duration(kv), tag(ku)))
                    Operator.MULTIPLY -> listOfNotNull(both(duration(ku), "${typeOf(v)} = 'number'"), both(duration(kv), "${typeOf(u)} = 'number'"))
                    else -> listOfNotNull(both(duration(ku), "${typeOf(v)} = 'number'"))
                }.joinToString(" OR ").ifEmpty { "FALSE" }
            }
            val worked = storedArithmetic(OPERATOR_WORDS.getValue(binary.operator), x, y) ?: run {
                val kind = if (open[0] && open[1]) "COALESCE(${tagKind(x)}, ${tagKind(y)})" else if (open[0]) tagKind(x) else tagKind(y)
                scalar(textFailure(TEMPORAL_ARITHMETIC, kind))
            }
            // Another pair, `n.d - 1` or two moments added, never reaches the store's function, which fails it: null in a statement
            // that only reads, and in one that writes it fails the statement, as Neo4j fails it, where the function fails it: beside
            // null, which the function gives null for, as Neo4j does, nothing fails (`n.d * x` of a null item is no number). [defined]
            // is null, not false, where a side is no tag (`n.d - n.k`, whose tag kind is null), so it is read as [untrue].
            val undefined = if (!checking) "NULL" else rows.let { (p, q) ->
                kindTested(truly("NOT ${isJsonNull(p)} AND NOT ${isJsonNull(q)} AND (${tagged(p, q)}) AND ${untrue(defined(p, q))}"), "NULL") { worked }
            }
            return "CASE WHEN ${defined(x, y)} THEN $worked WHEN ${tagged(x, y)} THEN $undefined ${truth}ELSE ${arithmetic()} END"
        }

        /**
         * Of [binary], `+`, `-`, `*` or `/` of [left] and [right], whether each side is to be tested for a truth value as the
         * statement runs: where it is read there, a property, a variable or an item, of a kind left open, and the other side is a
         * number the statement makes or gives. Such a side is null where it is a truth value. Neo4j fails `n.flag + 1` of a stored
         * truth value as it runs (liberation-data/drivine-cypher-spec#345), but only for a row its other conditions leave, where a
         * SQL engine orders conditions as it likes, so a failure here failed statements for rows they exclude (#455). The test
         * keeps a store's own arithmetic from reading a truth value as a number.
         * One test at the side read, never around arithmetic of arithmetic, so a sum of sums is tested once at each value it reads,
         * as #341's test of every `+` was not: the statement grew at every level.
         */
        private fun truthRead(binary: Expression.Binary, left: Value, right: Value, scope: Map<String, Value>): List<Boolean> {
            if (binary.operator !in TRUTH_TESTED) return listOf(false, false)
            fun number(value: Value, written: Expression) = givenNumber(written) ||
                givenKind(written, scope).let { it == Value.Known.INTEGER || it == Value.Known.FLOAT } ||
                (value as? Value.Json)?.known.let { it == Value.Known.INTEGER || it == Value.Known.FLOAT }
            fun open(value: Value, written: Expression): Boolean {
                if (written !is Expression.Property && written !is Expression.Variable && written !is Expression.Index) return false
                val json = value as? Value.Json ?: return false
                if (json.temporal != null || json.text || json.list || json.known != null || json.identity != null) return false
                return given(written).let { it == null || it is Boolean } && givenKind(written, scope) == null
            }
            return listOf(open(left, binary.left) && number(right, binary.right), open(right, binary.right) && number(left, binary.left))
        }

        /** Whether [written] is a number the statement gives, so never null as it runs: written or bound ([given]), or negated (`-${'$'}n`). */
        private fun givenNumber(written: Expression): Boolean = given(written) is Number ||
            (written as? Expression.Unary)?.takeIf { it.operator == Expression.Unary.Operator.NEGATE }?.operand?.let(::given) is Number

        /**
         * [add] of the JSON [x] and [y], the values [left] and [right]: where the statement makes one a temporal value, it is put
         * together with a text as its text, as Cypher writes it, and added to any other value, a list, as the value it is. [textLeft]
         * and [textRight] say the statement makes that side a text.
         */
        private fun addTagged(x: String, left: Value, y: String, right: Value, textLeft: Boolean, textRight: Boolean, add: (String, String) -> String): String {
            val (l, r) = listOf(left, right).map { (it as? Value.Json)?.takeIf { value -> value.temporal != null } }
            if ((l == null) == (r == null)) return add(x, y)
            val other = if (l != null) y else x
            val text = scalar(tagTextOf(l ?: r!!))
            // The temporal side as its text beside a text, else as its tag: one sum of either.
            val side = if (if (l != null) textRight else textLeft) text else "CASE WHEN ${typeOf(other)} = 'string' THEN $text ELSE ${if (l != null) x else y} END"
            return if (l != null) add(side, y) else add(x, side)
        }

        /** A temporal value of [kind] made by its function of [function]'s [arguments]: the moment, a text, or a map of its fields. */
        private fun temporal(kind: Temporal, function: Expression.Function, arguments: List<Value>, scope: Map<String, Value>): Value {
            fun of(text: String) = tagged(kind, text)
            if (arguments.isEmpty()) {
                if (kind == Temporal.DURATION) throw CompilerException("duration() takes a text or a map of its fields.")
                return of(temporals.now(kind))
            }
            if (arguments.size != 1) throw CompilerException("${function.name}() takes a text or a map of its fields.")
            val written = function.arguments.single()
            // A text the statement writes is worked out here, as the store would work it out.
            if (written is Expression.Literal && written.value is String) {
                // An offset with seconds, which Neo4j takes, is refused as such, not as no value of the kind (drivine4j#424).
                Regex("[+-][0-9]{2}:[0-9]{2}:[0-9]{2}$").find(written.value as String)?.let { unsupported("The offset with seconds '${it.value}'") }
                val canonical = try {
                    Temporals.canonical(written.value as String, kind) ?: throw CompilerException("'${written.value}' is no ${function.name}.")
                } catch (e: NumberFormatException) {
                    throw CompilerException("'${written.value}' is no ${function.name}.", e)
                } catch (e: IllegalArgumentException) {
                    // SPIKE: java.time's DateTimeException was caught here; kotlinx-datetime throws IllegalArgumentException.
                    throw CompilerException("'${written.value}' is no ${function.name}: ${e.message}", e)
                }
                if (kind == Temporal.DURATION && Temporals.pastLongLength(canonical)) throw CompilerException(Temporals.pastRange("'${written.value}'"))
                return taggedLiteral(kind, canonical)
            }
            if (written is Expression.MapLiteral) {
                if (kind != Temporal.DURATION && written.entries.any { it.first in Temporals.SELECTORS }) return of(fromTemporal(kind, function, written, scope))
                val fields = written.entries.associate { (key, value) -> key to expression(value, scope) }
                val dated = kind == Temporal.DATE || kind == Temporal.LOCAL_DATE_TIME || kind == Temporal.DATE_TIME
                val known = if (kind == Temporal.DURATION) DURATION_MAP_FIELDS else if (dated) INSTANT_MAP_FIELDS + Temporals.CALENDAR_FIELDS else INSTANT_MAP_FIELDS
                // A time of day has no date to give, as Neo4j has it.
                if (kind.instant && !dated) fields.keys.firstOrNull { it in Temporals.CALENDAR_FIELDS }?.let { throw CompilerException("${function.name}() takes no field $it.") }
                fields.keys.firstOrNull { it !in known }?.let { unsupported("${function.name}() of a map with $it") }
                // A field of the time beside none of the one above it, as Neo4j refuses it (`{hour: 12, nanosecond: 1}`:
                // "subsecond cannot be specified without minute"), where the stores made it with that one at 0 (#321).
                if (kind.instant && kind != Temporal.DATE) timeFieldsInOrder(function.name, fields.keys)
                // A map of no fields is no value, as Neo4j fails it: "missing temporal unit" (#534).
                if (fields.isEmpty()) throw CompilerException("${function.name}() takes a map of at least one field, as in Neo4j, not {}.")
                if (kind == Temporal.DURATION) {
                    durationPastRange(function, written)?.let { throw CompilerException(it) }
                    return of(durationOfMap(function, written, fields))
                }
                // A field that is null is given as its least, as Neo4j gives it: the year 0, the first month or day, and no time (#534).
                val numbers = written.entries.filter { it.first != "timezone" }.associate { (key, value) ->
                    key to wholeField(function.name, key, value, fields.getValue(key), "${OVER_LEAST[key] ?: 0}")
                }
                // A zone the statement writes or a parameter gives is read here: one by name, which no store's text holds yet,
                // an offset with seconds, and a text that is no zone are refused rather than given as null, or on SQLite failing
                // as the statement runs, so a value made from such a moment, `time({time: other})`, is refused too (#508,
                // drivine4j#424); an offset is given as its id, `+02:00` for `+02:00:00`, which every store's text reads. One an
                // expression gives fails the statement where it is no offset the store reads.
                val zoneWritten = written.entries.firstOrNull { it.first == "timezone" }?.second
                val zoneGiven = zoneWritten?.takeIf { it is Expression.Literal || it is Expression.Parameter }?.let { given(it) } as? String
                val zoneJson = fields["timezone"]?.let { comparable(json(it)) }
                val timezone = zoneGiven?.let { "'${offset(it)}'" } ?: zoneJson?.let { text(it) }
                val guard = zoneGuard(function, zoneWritten, zoneJson)
                if (fields.keys.any { it in Temporals.CALENDAR_FIELDS }) {
                    val date = calendarDate(function, written)
                    if (date != null) {
                        val day = mapOf("year" to "${date.year}", "month" to "${date.month.number}", "day" to "${date.day}")
                        return of(guard(temporals.of(numbers - Temporals.CALENDAR_FIELDS + day, timezone, kind)))
                    }
                    return of(guard(temporals.ofCalendar(numbers, timezone, kind)))
                }
                return of(guard(temporals.of(numbers, timezone, kind)))
            }
            fun refused(noun: String): Nothing = throw CompilerException("${function.name}() takes a text or a map of its fields, not $noun, as in Neo4j.")
            val given = when (val argument = arguments.single()) {
                is Value.Json -> argument.also { if (it.truth) refused("a truth value") }
                is Value.Bool -> refused("a truth value")
                is Value.Entities -> refused("a list")
                else -> throw CompilerException("${function.name}() takes a text or a map of its fields.")
            }
            // The kind the statement makes the argument, or a parameter or its key gives it.
            val value = if (givenAsWritten(written)) given(written) else null
            val known = given.known ?: when (value) {
                is List<*> -> Value.Known.LIST
                is Map<*, *> -> Value.Known.MAP
                is Double, is Float -> Value.Known.FLOAT
                is Number -> Value.Known.INTEGER
                else -> Value.Known.of(value)
            }
            // A map of its fields that a parameter gives or an expression makes, which Neo4j reads as the statement runs, is
            // refused, not read as a text or a tag, which gave null (drivine-cypher-spec#328).
            if (known == Value.Known.MAP) unsupported("${function.name}() of a map a parameter or an expression gives")
            // A list, a number or a truth value, which Neo4j fails as no text and no map of its fields, is refused so, where
            // the SQL stores gave null (drivine-cypher-spec#331). Only one written or given, or arithmetic of such, which is never
            // null: a function, a CASE or a variable may give null, which Neo4j takes, so it fails as it runs, below, where it is not.
            fun neverNull(e: Expression): Boolean = givenAsWritten(e) || e is Expression.ListLiteral ||
                e is Expression.Unary && e.operator == Expression.Unary.Operator.NEGATE && neverNull(e.operand) ||
                e is Expression.Binary && e.operator in ARITHMETIC && neverNull(e.left) && neverNull(e.right)
            if (known != null && known != Value.Known.TEXT && neverNull(written)) refused(known.noun)
            return when {
                given.temporal == Temporal.DURATION && kind == Temporal.DURATION -> given
                given.temporal != null && (kind == Temporal.DURATION || given.temporal == Temporal.DURATION) -> Value.Json(literalJson(null))
                given.temporal != null -> of(temporals.convert(tagTextOf(given), given.temporal, kind))
                // A value of a kind not known here: a text read as its shape tells, or a temporal value's tag by the kind it names.
                else -> of(comparable(inFlight(given)).let { row -> shared(row) { (x) ->
                    val fromText = if (kind == Temporal.DURATION) temporals.duration(text(x)) else temporals.convert(text(x), kind)
                    val fromTag = if (kind == Temporal.DURATION) "CASE WHEN ${tagKind(x)} = '${kind.function}' THEN ${tagText(x)} END"
                        else temporals.byTag(tagKind(x), tagText(x)) { from, t -> temporals.convert(t, from, kind) }
                    // A map read as the statement runs (`UNWIND $l AS m`, `l[0]`) fails it by name, as one the compiler sees is
                    // refused above: it is no text and no tag, and gave null (drivine-cypher-spec#328). A list, a number or a truth
                    // value, which Neo4j fails (drivine-cypher-spec#331), is null in a statement that only reads: Neo4j tests only
                    // the rows its other conditions leave, where a SQL engine orders conditions as it likes, so a failure here failed
                    // statements for rows they exclude (#455). In one that writes it fails the statement, as Neo4j fails it (#493),
                    // tested once of the row ([kindTested]).
                    val gathering = checking && kindErrors != null
                    if (gathering) kindErrors!! += truly("${tagKind(row)} IS NULL AND ${typeOf(row)} IN ('array', 'number', 'boolean')")
                    fun refused(noun: String) = if (!checking || gathering) "NULL" else textFailing(TEMPORAL_OF_KIND, "${function.name}() of $noun", x)
                    "CASE WHEN ${tagKind(x)} IS NOT NULL THEN $fromTag ELSE CASE ${typeOf(x)} WHEN 'object' THEN ${textFailing(TEMPORAL_OF_MAP, "${function.name}()", x)} " +
                        "WHEN 'array' THEN ${refused("a list")} WHEN 'number' THEN ${refused("a number")} WHEN 'boolean' THEN ${refused("a truth value")} ELSE $fromText END END"
                } })
            }
        }

        /**
         * The duration text [function] makes of the map [written], its fields' values [fields], as Neo4j makes one (#534): a field
         * that is null is left out, and one that is no number fails, the first written; then where every field is null it fails,
         * as there is no field ("missing temporal unit"); then a field that is NaN makes `PT0S`, and an infinity fails, as past the
         * duration's range. A field written is tested as the statement compiles, and one read as it runs, as it runs.
         */
        private fun durationOfMap(function: Expression.Function, written: Expression.MapLiteral, fields: Map<String, Value>): String {
            val name = function.name
            val given = mutableMapOf<String, String>()
            val read = mutableListOf<Pair<String, Value>>()
            written.entries.forEach { (key, value) ->
                val literal = writtenLiteral(value)
                when (val number = literal?.value) {
                    null -> if (literal == null) read += key to fields.getValue(key)
                    is Number -> given[key] = number(comparable(json(fields.getValue(key))))
                    else -> throw CompilerException("$name() takes a number for $key, not ${writtenText(number)}.")
                }
            }
            if (given.isEmpty() && read.isEmpty()) throw CompilerException("$name() takes a field that isn't null, as in Neo4j.")
            if (read.isEmpty()) return temporals.duration(given)
            return shared(*read.map { comparable(json(it.second)) }.toTypedArray()) { xs ->
                val keys = read.map { it.first }
                val numbers = given + keys.zip(xs).associate { (key, x) -> key to "COALESCE(${number(x)}, 0)" }
                // A field the statement makes an integer is tested for its null alone.
                val open = read.indices.filter { (read[it].second as? Value.Json)?.known != Value.Known.INTEGER }.map { keys[it] to xs[it] }
                val kinds = open.joinToString("") { (key, x) ->
                    "WHEN NOT ${isJsonNull(x)} AND ${typeOf(x)} <> 'number' THEN ('' || ${failureOf(TEMPORAL_FIELD, "'$name() takes a number for $key, not a ' || ${kindNoun(x)}", x)}) "
                }
                val none = if (given.isNotEmpty()) "" else
                    "WHEN ${xs.joinToString(" AND ") { isJsonNull(it) }} THEN ${textFailing(TEMPORAL_FIELD, "$name() takes a field that isn't null", xs.first())} "
                val nan = open.mapNotNull { nanOf(it.second) }.takeIf { it.isNotEmpty() }?.let { "WHEN ${it.joinToString(" OR ")} THEN 'PT0S' " }.orEmpty()
                val infinite = open.mapNotNull { (key, x) -> infiniteOf(x)?.let { "WHEN $it THEN ${textFailing(Temporals.PAST_LONG, "$name() of an infinity, or a float past its range, for $key", x)} " } }.joinToString("")
                val tests = "$kinds$none$nan$infinite"
                if (tests.isEmpty()) temporals.duration(numbers) else "CASE ${tests}ELSE ${temporals.duration(numbers)} END"
            }
        }

        /**
         * The SQL number of [key], a field of a date or a time [function] makes of a map, [written] and its value [value], as Neo4j
         * reads it (#534): [least] where it is null, and a whole number, else it fails, a float as much as a text, as the statement
         * compiles where it is written, and as it runs where it is read.
         */
        private fun wholeField(function: String, key: String, written: Expression, value: Value, least: String): String {
            val literal = writtenLiteral(written)
            return when (val number = literal?.value) {
                null -> if (literal != null) least else wholeRead(function, key, comparable(json(value)), least, (value as? Value.Json)?.known == Value.Known.INTEGER)
                is Long, is Int -> number(comparable(json(value)))
                else -> throw CompilerException("$function() takes a whole number for $key, not ${writtenText(number)}.")
            }
        }

        /**
         * The SQL number of the JSON [json], the field [key] of a date or a time [function] makes, read as the statement runs: [least]
         * where it is null, and the whole number it is, or the statement fails by name, as Neo4j fails a float, a text or any other
         * value (#534). Where the statement makes it an integer ([integer]), only its null is read.
         */
        private fun wholeRead(function: String, key: String, json: String, least: String, integer: Boolean = false): String =
            if (integer) "COALESCE(${number(json)}, $least)" else shared(json) { (x) ->
                val kind = "CASE WHEN ${typeOf(x)} = 'number' THEN 'float' ELSE ${kindNoun(x)} END"
                "CASE WHEN ${isJsonNull(x)} THEN $least WHEN ${integral(x)} THEN ${number(x)} " +
                    "ELSE ${failureOf(TEMPORAL_FIELD, "'$function() takes a whole number for $key, not a ' || $kind", x)} END"
            }

        /** A value written in the statement as a message quotes it: a text in quotes, else as Java writes it. */
        private fun writtenText(value: Any?) = if (value is String) "'$value'" else org.drivine.cypher.text.JavaText.of(value)

        /**
         * Why the duration the map [written], the argument of [function], makes is refused, where each of its fields is a number
         * the statement writes, and its length passes a Long ([Temporals.pastLongLength]), as Neo4j fails it as it is made: null
         * where it is within one, or a field is worked out as the statement runs, whose duration the SQL tests (#498).
         */
        private fun durationPastRange(function: Expression.Function, written: Expression.MapLiteral): String? {
            fun number(e: Expression): Pair<String, com.ionspin.kotlin.bignum.decimal.BigDecimal>? = when {
                e is Expression.Literal && (e.value is Long || e.value is Int) -> e.value.toString().let { it to com.ionspin.kotlin.bignum.decimal.BigDecimal.parseString(it) }
                // A float as its decimal, written in full, so the refusal names 106751991167300.9 as it is written, not as 1.067519911673009E14.
                e is Expression.Literal && e.value is Double && (e.value as Double).isFinite() ->
                    com.ionspin.kotlin.bignum.decimal.BigDecimal.parseString(org.drivine.cypher.json.jvmDoubleText(e.value as Double)).let { it.toPlainString() to it }
                e is Expression.Unary && e.operator == Expression.Unary.Operator.NEGATE -> number(e.operand)?.let { (text, value) -> "-$text" to value.negate() }
                else -> null
            }
            // A field that is null is left out, as Neo4j leaves it out (#534).
            val fields = written.entries.filter { it.second != Expression.Literal(null) }.map { (key, value) -> key to (number(value) ?: return null) }
            val canonical = Temporals.durationOfFields(fields.associate { (key, value) -> key to value.second })
            if (!Temporals.pastLongLength(canonical)) return null
            return Temporals.pastRange("${function.name}({${fields.joinToString(", ") { (key, value) -> "$key: ${value.first}" }}})")
        }

        /**
         * The date the map [written], the argument of [function], gives by the calendar's other fields beside the year (see
         * [Temporals.ofCalendar]), where it writes the year and each of them as a whole number or null: null where an
         * expression gives any of them, for the store to work out. As Neo4j has them, a field that is null is given as its
         * least (the year 0, the first week, day or quarter), a week runs to 53 and a day of the quarter to 92 in any year,
         * carried into the next where it has fewer, and an ordinal day runs to the year's last. Fails, as Neo4j does, on
         * fields of two calendars (a month beside a week), a day of the week or of the quarter without its week or quarter,
         * a week or a quarter without a year, and a number written that is not whole or is past its field's range.
         */
        private fun calendarDate(function: Expression.Function, written: Expression.MapLiteral): LocalDate? {
            val name = function.name
            val keys = written.entries.map { it.first }.toSet()
            val calendars = calendars(name, keys)
            if ("dayOfWeek" in keys && "week" !in keys) throw CompilerException("$name() takes a day of the week beside a week.")
            if ("dayOfQuarter" in keys && "quarter" !in keys) throw CompilerException("$name() takes a day of the quarter beside a quarter.")
            if ("year" !in keys) {
                // Neo4j makes an ordinal day of no year one of the year 0, which no store's date reaches.
                if ("ordinalDay" in keys) unsupported("$name() of an ordinal day without a year")
                throw CompilerException("$name() takes a year beside ${calendars.single().first}.")
            }
            val numbers = written.entries.filter { (key, _) -> key == "year" || key in Temporals.CALENDAR_FIELDS }.associate { (key, value) ->
                key to when (val literal = (writtenLiteral(value) ?: return null).value) {
                    null -> CALENDAR_LEAST.getValue(key)
                    is Long -> literal
                    is Int -> literal.toLong()
                    else -> throw CompilerException("$name() takes a whole number for $key, not ${writtenText(literal)}.")
                }
            }
            val year = numbers.getValue("year")
            fun field(key: String, label: String, last: Long, of: String = "") = (numbers[key] ?: 1L).also {
                if (it !in 1L..last) throw CompilerException("$name() takes $label from 1 to $last$of, not $it.")
            }
            return try {
                // A year past java.time's, as Neo4j's, fails here, where toInt() would wrap it into range.
                val y = CommonTime.checkYear(year)
                when {
                    "week" in keys -> {
                        val monday = CommonTime.isoWeekOne(y)
                        CommonTime.plusDays(monday, (field("week", "a week", 53) - 1) * 7 + field("dayOfWeek", "a day of the week", 7) - 1)
                    }
                    "ordinalDay" in keys -> {
                        val first = CommonTime.date(y, 1, 1)
                        CommonTime.plusDays(first, field("ordinalDay", "an ordinal day", CommonTime.lengthOfYear(y).toLong(), " in $year") - 1)
                    }
                    else -> {
                        val quarter = field("quarter", "a quarter", 4)
                        CommonTime.plusDays(CommonTime.date(y, ((quarter - 1) * 3 + 1).toInt(), 1), field("dayOfQuarter", "a day of the quarter", 92) - 1)
                    }
                }
            } catch (e: CommonTime.TemporalException) {
                throw CompilerException("$name() takes no year $year: ${e.message}", e)
            }
        }

        /**
         * The calendars a temporal map with the fields [keys] gives a date by, each named and with its fields: a month, a week,
         * an ordinal day or a quarter. Fails where it is more than one, as Neo4j does.
         */
        private fun calendars(name: String, keys: Set<String>): List<Pair<String, Set<String>>> {
            val calendars = listOf(
                "a month" to setOf("month", "day"), "a week" to setOf("week", "dayOfWeek"), "an ordinal day" to setOf("ordinalDay"),
                "a quarter" to setOf("quarter", "dayOfQuarter"),
            ).filter { (_, fields) -> fields.any { it in keys } }
            if (calendars.size > 1) throw CompilerException("$name() takes ${calendars[0].first} or ${calendars[1].first}, not both.")
            return calendars
        }

        /**
         * Refuses a map of a temporal value's fields that gives a field of the time beside none of the one above it, as Neo4j
         * refuses it: a minute needs an hour, a second a minute, and a millisecond, a microsecond or a nanosecond a second.
         * Neo4j names the first missing, `subsecond cannot be specified without minute`; this names the field and the one it needs.
         */
        private fun timeFieldsInOrder(name: String, keys: Set<String>) {
            listOf("minute" to "hour", "second" to "minute", "millisecond" to "second", "microsecond" to "second", "nanosecond" to "second").forEach { (field, above) ->
                if (field in keys && above !in keys) throw CompilerException("$name() takes a $field beside ${FIELD_NOUNS[above] ?: "a $above"}.")
            }
        }

        /**
         * The SQL of a temporal value of [kind] that [function] makes of the map [written] with a `date`, a `time` or a
         * `datetime`, another temporal value whose fields it takes, with the map's others laid over them: see [Temporals.over].
         * Fails as Neo4j fails: on a field [kind] has none of, a `datetime` beside a `date` or a `time`, a value written that is
         * no temporal value or is of a kind that hasn't what it is to give, fields of two calendars, a date of its fields that
         * is not whole (a year, a month and a day; a week and a day of the week; an ordinal day; a quarter and a day of the
         * quarter) beside a value that gives the time, a field of the time without the one above it where no value gives the
         * time, and a number written that is not whole or past its field's range. A zone by name, or an offset with seconds, is
         * refused as [zone] refuses it, or where an expression gives it fails as [zoneGuard] has it.
         */
        private fun fromTemporal(kind: Temporal, function: Expression.Function, written: Expression.MapLiteral, scope: Map<String, Value>): String {
            val name = function.name
            val entries = written.entries.toMap()
            val keys = entries.keys
            val dated = kind == Temporal.DATE || kind == Temporal.LOCAL_DATE_TIME || kind == Temporal.DATE_TIME
            val timed = kind != Temporal.DATE
            val takes = (if (kind == Temporal.DATE) setOf("date") else if (!dated) setOf("time") else Temporals.SELECTORS) +
                (if (dated) setOf("year", "month", "day") + Temporals.CALENDAR_FIELDS else emptySet()) +
                (if (timed) TRUNCATION_TIME_FIELDS else emptySet()) + (if (kind.zoned) setOf("timezone") else emptySet())
            keys.firstOrNull { it !in takes }?.let { throw CompilerException("$name() takes no field $it.") }
            if ("datetime" in keys && ("date" in keys || "time" in keys)) throw CompilerException("$name() takes a datetime, or a date and a time, not both.")
            val calendar = calendars(name, keys).singleOrNull()
            if (dated && "date" !in keys && "datetime" !in keys) {
                val whole = mapOf("a month" to setOf("year", "month", "day"), "a week" to setOf("year", "week", "dayOfWeek"),
                    "an ordinal day" to setOf("year", "ordinalDay"), "a quarter" to setOf("year", "quarter", "dayOfQuarter"))
                if (calendar == null || !keys.containsAll(whole.getValue(calendar.first))) {
                    throw CompilerException("$name() takes a date beside a time: a date, or a year with a month and a day, a week and a day of the week, an ordinal day, or a quarter and a day of the quarter.")
                }
            }
            if (timed && "time" !in keys && "datetime" !in keys) timeFieldsInOrder(name, keys)
            fun base(key: String, kinds: List<Temporal>): Temporals.Base? {
                val value = entries[key] ?: return null
                val nouns = kinds.reversed().map { "a ${it.function}" }
                fun refused(given: String): Nothing =
                    throw CompilerException("$name() takes ${nouns.dropLast(1).joinToString(", ")} or ${nouns.last()} for $key, not $given.")
                if (value is Expression.Literal) refused(when (val v = value.value) { null -> "null"; is String -> "'$v'"; else -> org.drivine.cypher.text.JavaText.of(v) })
                val given = expression(value, scope)
                if (given !is Value.Json || given.truth) refused(if (given is Value.Bool || truthTyped(given)) "a truth value" else "a node, a relationship or a path")
                given.known?.let { refused(it.noun) }
                given.temporal?.let { if (it !in kinds) refused("a ${it.function}") }
                return Temporals.Base(if (given.temporal != null) tagTextOf(given) else tagText(comparable(inFlight(given))), given.temporal?.let { listOf(it) } ?: kinds)
            }
            val datetime = base("datetime", listOf(Temporal.DATE_TIME, Temporal.LOCAL_DATE_TIME))
            val date = datetime ?: base("date", listOf(Temporal.DATE_TIME, Temporal.LOCAL_DATE_TIME, Temporal.DATE))
            val time = datetime ?: base("time", listOf(Temporal.DATE_TIME, Temporal.LOCAL_DATE_TIME, Temporal.TIME, Temporal.LOCAL_TIME))
            var fields = entries.filterKeys { it !in Temporals.SELECTORS && it != "timezone" }.mapValues { (key, value) ->
                when (val literal = writtenLiteral(value)?.value) {
                    null -> if (value is Expression.Literal) "${OVER_LEAST[key] ?: 0}" else wholeRead(name, key, comparable(json(expression(value, scope))), "${OVER_LEAST[key] ?: 0}")
                    is Long, is Int -> {
                        // Beside a millisecond or a microsecond given, a microsecond or a nanosecond runs to the next one's.
                        val beside = when {
                            key == "nanosecond" && "microsecond" in keys -> "microsecond"
                            (key == "microsecond" || key == "nanosecond") && "millisecond" in keys -> "millisecond"
                            else -> null
                        }
                        val range = if (beside == null) OVER_RANGES[key] else if (key == "nanosecond" && beside == "millisecond") 0L..999_999L else 0L..999L
                        if (range != null && (literal as Number).toLong() !in range) {
                            val besides = beside?.let { " beside a $it" } ?: ""
                            throw CompilerException("$name() takes ${FIELD_NOUNS[key] ?: "a $key"} from ${range.first} to ${range.last}$besides, not $literal.")
                        }
                        "$literal"
                    }
                    else -> throw CompilerException("$name() takes a whole number for $key, not ${writtenText(literal)}.")
                }
            }
            val zoneRead = entries["timezone"]?.takeUnless { it is Expression.Parameter && given(it) is String }
            val zoneJson = zoneRead?.takeUnless { it is Expression.Literal }?.let { comparable(json(expression(it, scope))) }
            val timezone = entries["timezone"]?.let { value ->
                when {
                    value == Expression.Literal(null) -> throw CompilerException("$name() takes a time zone, not null.")
                    value is Expression.Literal -> (value.value as? String)?.let { zone(it) } ?: throw CompilerException("$name() takes a time zone, not ${org.drivine.cypher.text.JavaText.of(value.value)}.")
                    value is Expression.Parameter && given(value) is String -> zone(given(value) as String)
                    else -> text(zoneJson!!)
                }
            }
            val guard = zoneGuard(function, zoneRead, zoneJson)
            // A date of fields written as numbers alone is worked out here, as a map of them is (see calendarDate).
            if (date == null && calendar != null && calendar.first != "a month") {
                calendarDate(function, Expression.MapLiteral(written.entries.filter { (key, _) -> key == "year" || key in Temporals.CALENDAR_FIELDS }))?.let { day ->
                    fields = fields - Temporals.CALENDAR_FIELDS + mapOf("year" to "${day.year}", "month" to "${day.month.number}", "day" to "${day.day}")
                }
            }
            return guard(temporals.over(date, time, fields, timezone, kind))
        }

        /**
         * `date.statement()`, `datetime.transaction()` or `localtime.realtime()` and the rest, of [function]: the moment the
         * statement runs, however it is asked for, as one statement is one moment here. Given a time zone, the moment there,
         * as `datetime({datetime: …, timezone: …})` moves it, then of the function's kind; given null, null, as in Neo4j
         * (liberation-data/drivine4j#425). A zone the statement writes or a parameter gives is read here, so one that is
         * none, or one by name, which no store's text holds yet, is refused as [zone] refuses it; one an expression gives is
         * refused, where it could give null in place of the moment.
         */
        private fun now(function: Expression.Function, scope: Map<String, Value>): Value {
            val kind = Temporal.ofFunction(function.name.lowercase().substringBefore('.'))!!
            if (function.arguments.isEmpty()) return tagged(kind, temporals.now(kind))
            if (function.arguments.size != 1) throw CompilerException("${function.name}() takes a time zone, or nothing.")
            val written = function.arguments.single()
            if (written !is Expression.Literal && written !is Expression.Parameter) unsupported("${function.name}() of a time zone an expression gives")
            val given = given(written) ?: return expression(Expression.Literal(null), scope)
            val text = given as? String ?: throw CompilerException("${function.name}() takes a time zone, a text, or nothing.")
            zone(text)
            val moment = Expression.Function("datetime", false, listOf(Expression.MapLiteral(listOf(
                "datetime" to Expression.Function("datetime.${function.name.substringAfter('.')}", false, emptyList()),
                "timezone" to Expression.Literal(text),
            ))))
            return expression(if (kind == Temporal.DATE_TIME) moment else Expression.Function(kind.function, false, listOf(moment)), scope)
        }

        /**
         * The offset's text the time zone [zone] written gives a value, as Neo4j takes one: `Z`, or an offset written `+01:00`.
         * A zone by name or an offset with seconds, which no store's text holds yet, is refused (see [offset]); any other
         * text fails.
         */
        private fun zone(zone: String): String {
            val id = offset(zone)
            if (!Regex("Z|[+-][0-9]{2}:[0-9]{2}").matches(zone)) throw CompilerException("'$zone' is no time zone.")
            return "'$id'"
        }

        /**
         * The offset the zone [zone] is, as `CommonTime.offsetId` writes it. A zone by name, which no store's text holds yet,
         * and an offset with seconds, which no store's text or Oracle's TIMESTAMP WITH TIME ZONE holds, are refused, as is a
         * text that is no zone (drivine4j#424).
         */
        private fun offset(zone: String): String {
            val id = CommonTime.offsetId(zone)
            if (id == null) {
                if (CommonTime.isRegion(zone)) unsupported("The time zone '$zone'")
                throw CompilerException("'$zone' is no time zone.")
            }
            if (id.count { it == ':' } == 2) unsupported("The offset with seconds '$zone'")
            return id
        }

        /**
         * What a temporal value [function] makes in the time zone [written] is passed through, its JSON being [zone]. A
         * zone the statement writes, or a parameter gives, as a text is read with [offset] here, and the value is as it is;
         * one written, or a parameter that gives, as no text is refused. A zone an expression gives, which the store reads as the statement
         * runs, fails the statement where it is given and is no offset the store's text reads, as a zone by name or an
         * offset with seconds is, or as a value that is no text is, rather than give null in its place (drivine4j#424). A zone
         * that is null fails too, as Neo4j fails it, written or given as the statement compiles (#534).
         */
        private fun zoneGuard(function: Expression.Function, written: Expression?, zone: String?): (String) -> String {
            if (written == null || zone == null || written is Expression.Literal) {
                when (val value = (written as? Expression.Literal)?.value) {
                    null -> if (written != null) throw CompilerException("${function.name}() takes a time zone, not null.")
                    is String -> offset(value)
                    else -> throw CompilerException("${function.name}() takes a time zone, not ${org.drivine.cypher.text.JavaText.of(value)}.")
                }
                return { it }
            }
            if (written is Expression.Parameter) {
                when (val given = given(written)) {
                    null -> throw CompilerException("${function.name}() takes a time zone, not null.")
                    is String -> { offset(given); return { it } }
                    else -> throw CompilerException("${function.name}() takes a time zone, not ${org.drivine.cypher.text.JavaText.of(given)}.")
                }
            }
            val read = literal(temporalSql.regex("^${Temporal.OFFSET}"))
            return { made ->
                shared(made, zone) { (value, x) ->
                    shared(text(x)) { (z) ->
                        "CASE WHEN $z IS NOT NULL AND ${temporalSql.matches(z, read)} THEN $value " +
                            "WHEN ${isJsonNull(x)} THEN ${text(scalar(failureOf(TEMPORAL_FIELD, literal("${function.name}() takes a time zone, not null"), x)))} " +
                            "ELSE ${text(scalar(failure(ZONE_NOT_COMPILED, "COALESCE($z, ${typeOf(x)})")))} END"
                    }
                }
            }
        }

        /**
         * The literal [value] writes as a temporal map's field, `-1`, a negated whole number, as much as `1`: null where an
         * expression gives it, for the store to work out.
         */
        private fun writtenLiteral(value: Expression): Expression.Literal? =
            (value as? Expression.Unary)?.takeIf { it.operator == Expression.Unary.Operator.NEGATE }
                ?.let { (it.operand as? Expression.Literal)?.value as? Long }?.let { Expression.Literal(-it) } ?: value as? Expression.Literal

        /**
         * The fields the map [written], the third argument of [function], gives the value of [kind] it truncates, in place
         * of its own, as Neo4j takes them. A field of no such value, a day or a month beside a day of the week, a number
         * that is not whole, or a number written past its field's range (see [TRUNCATION_RANGES]; a microsecond beside a
         * millisecond given or kept by a cut to [unit] runs to 999), fails, where a store would carry it into the next
         * field or fail on it at its own time. A field that is null is given as its least, as a map that leaves
         * it out makes a value: the year 0, the first month, day or day of the week, and no time; a time zone that is null
         * fails. Fields the stores have no SQL for yet (nanoseconds, the fields of a week or a quarter, a time zone by
         * name) are refused.
         */
        private fun truncationFields(function: Expression.Function, unit: String, kind: Temporal, written: Expression, scope: Map<String, Value>): Temporals.Overrides {
            // Null gives no fields, as Neo4j has it.
            if (written == Expression.Literal(null)) return Temporals.Overrides(emptyMap(), null)
            val entries = (written as? Expression.MapLiteral ?: unsupported("A truncation's fields that an expression gives")).entries
            val takes = (if (kind != Temporal.LOCAL_TIME && kind != Temporal.TIME) TRUNCATION_DATE_FIELDS else emptySet()) +
                (if (kind != Temporal.DATE) TRUNCATION_TIME_FIELDS else emptySet()) + (if (kind.zoned) setOf("timezone") else emptySet())
            entries.forEach { (key, _) ->
                if (key !in takes) throw CompilerException("${function.name}() takes no field $key.")
                if (key in TRUNCATION_FIELDS_NOT_COMPILED) unsupported("${function.name}() of a map with $key")
            }
            val keys = entries.map { it.first }.toSet()
            if ("day" in keys && "dayOfWeek" in keys) throw CompilerException("${function.name}() takes a day or a day of the week, not both.")
            if ("month" in keys && "dayOfWeek" in keys) throw CompilerException("${function.name}() takes a month or a day of the week, not both.")
            val millis = "millisecond" in keys || unit == "millisecond"
            val timezone = entries.firstOrNull { it.first == "timezone" }?.let { (_, value) ->
                if (value == Expression.Literal(null)) throw CompilerException("${function.name}() takes a time zone, not null.")
                zone((value as? Expression.Literal)?.value as? String ?: unsupported("A truncation to a time zone an expression gives"))
            }
            val numbers = entries.filter { it.first != "timezone" }.associate { (key, value) ->
                val least = TRUNCATION_LEAST[key] ?: 0
                val number = when (val literal = writtenLiteral(value)?.value) {
                    null -> if (value is Expression.Literal) "$least" else wholeRead(function.name, key, comparable(json(expression(value, scope))), "$least")
                    is Long, is Int -> {
                        val range = if (key == "microsecond" && millis) 0L..999L else TRUNCATION_RANGES[key]
                        if (range != null && (literal as Number).toLong() !in range) {
                            val name = mapOf("dayOfWeek" to "a day of the week", "hour" to "an hour")[key] ?: "a $key"
                            val beside = if (key == "microsecond" && millis) " beside a millisecond" else ""
                            throw CompilerException("${function.name}() takes $name from ${range.first} to ${range.last}$beside, not $literal.")
                        }
                        "$literal"
                    }
                    else -> throw CompilerException("${function.name}() takes a whole number for $key, not ${writtenText(literal)}.")
                }
                key to number
            }
            return Temporals.Overrides(numbers, timezone)
        }

        /** A map projection, its selected properties and its entries read as [member] reads one where it is routed ([routes]). */
        private fun mapProjection(projection: Expression.MapProjection, scope: Map<String, Value>): Value {
            val routed = membersRouted()
            val subject = scope[projection.variable] ?: throw CompilerException("${projection.variable} is not defined.")
            val values = projection.elements.filterNot { it is Expression.MapProjection.Element.All }.map { element ->
                when (element) {
                    is Expression.MapProjection.Element.Selected ->
                        mapsGiven(Expression.Variable(projection.variable), scope).let { maps ->
                            element.key to ((if (routed) storedProperty(subject, element.key, maps) else null) ?: property(subject, element.key, maps))
                        }
                    is Expression.MapProjection.Element.Entry -> element.key to member(element.value, scope, routed)
                    is Expression.MapProjection.Element.Variable -> element.name to (scope[element.name] ?: throw CompilerException("${element.name} is not defined."))
                    Expression.MapProjection.Element.All -> error("filtered")
                }
            }
            val entries = values.map { (key, value) -> key to json(value).sql }
            // A projection of null is null, as in Cypher, and not a map of nulls.
            fun present(map: String) = "CASE WHEN NOT (${isNull(subject)}) THEN $map END"
            val temporals = values.any { hasTemporals(it.second) }
            if (projection.elements.none { it is Expression.MapProjection.Element.All }) {
                val identity = identityHolding(values.map { it.second }) { ids -> present(jsonObject(values.map { it.first }.zip(ids))) }
                return Value.Json(present(jsonObject(entries)), ordered = true, identity = identity, temporals = temporals)
            }
            // Every property, then the entries over them.
            return Value.Json(present(withEntries(comparable(json(subject)), entries)), temporals = temporals || holdsTemporals(subject))
        }

        /**
         * Whether [expression] is written out or given all the way down, so it holds no node or relationship: see [compared].
         * `{a: ms[0]}` and `n {.*, x: r}` hold what may be a node without its identity.
         */
        private fun writtenOut(expression: Expression): Boolean = when (expression) {
            is Expression.Literal, is Expression.Parameter -> true
            is Expression.MapLiteral -> expression.entries.all { writtenOut(it.second) }
            is Expression.ListLiteral -> expression.items.all(::writtenOut)
            is Expression.MapProjection -> expression.elements.all {
                it is Expression.MapProjection.Element.Selected || it is Expression.MapProjection.Element.Entry && writtenOut(it.value)
            }
            is Expression.Case -> (expression.alternatives.map { it.second } + listOfNotNull(expression.otherwise)).all(::writtenOut)
            else -> false
        }

        /**
         * The names of the items of a `UNION`'s queries, each [Projected] of its `RETURN` in [returns], that compare by their
         * properties, not by identity (drivine4j#213): where one query's item holds a node or a relationship by its identity
         * ([identityOf]) and another's may hold one without it, as `head(collect(n))` does, as [compared] compares the two. An
         * item holds none where it is written out all the way down ([writtenOut]) or is a value of one kind, as `{x: 1}` or `count(*)` is.
         */
        fun comparedByProperties(returns: List<Projection>, parts: List<Projected>): Set<String> =
            parts.first().scope.keys.filterTo(mutableSetOf()) { name ->
                val held = parts.map { part -> part.scope[name]?.let { identityOf(it) != null } }
                held.any { it == true } && parts.indices.any { i ->
                    val value = parts[i].scope[name]
                    val expression = returns[i].items.firstOrNull { it.name == name }?.expression
                    held[i] == false && !(value is Value.Bool || expression != null && (writtenOut(expression) || scalar(expression, emptyMap())) ||
                        (value as? Value.Json)?.let { it.text || it.temporal != null || (it.known != null && it.known != Value.Known.LIST && it.known != Value.Known.MAP) } == true)
                }
            }

        /**
         * [left] and [right], the sides of [binary], as compared: where one holds a node or a relationship by identity and the
         * other may hold one without it (an item taken from a list, a collect, a variable), both by their properties, as
         * before identities: only a value the statement writes out or is given, all the way down (a literal, a parameter, a
         * map, a list or a map projection of such, a `CASE` that gives one), holds none where it carries no identity, so
         * `[{x: r}][0] = {x: r}` is true, and `{x: r} = {x: {}}` false. A node or a relationship compared with such a value is
         * compared by its identity, so `r = {}` is false.
         */
        private fun compared(left: Value, right: Value, binary: Expression.Binary): Pair<Value, Value> {
            fun held(value: Value) = (value as? Value.Json)?.identity != null
            fun plain(value: Value) = if (value is Value.Json) value.copy(identity = null) else value
            fun entity(value: Value) = value is Value.Node || value is Value.Relationship
            fun identity(value: Value) = Value.Json(json(value).sql, identity = identityOf(value), flat = true)
            return when {
                entity(left) && right is Value.Json && !held(right) && writtenOut(binary.right) -> identity(left) to right
                entity(right) && left is Value.Json && !held(left) && writtenOut(binary.left) -> left to identity(right)
                held(left) && right is Value.Json && !held(right) && !writtenOut(binary.right) -> plain(left) to right
                held(right) && left is Value.Json && !held(left) && !writtenOut(binary.left) -> left to plain(right)
                else -> left to right
            }
        }

        /**
         * [binary], an `AND`, an `OR` or an `XOR` one side of which is a truth value written ([writtenTruth]), as Neo4j 2026.10.2
         * plans it where it types the other side as any value ([plannedAsAny]) (drivine-cypher-spec#555): `x AND true`, `x OR false`
         * and `x XOR false` are the value of `x`, unchanged, whatever its kind, `n.tags AND true` the list and `n.n OR false` the
         * number; `x AND false` is false and `x OR true` true, with no test of `x`, in a statement that writes too. What it gives
         * is typed as a truth value ([Value.Json.truth]). Null where the statement compiles it as before: `x XOR true`, which is
         * `NOT x`, and a side Neo4j types otherwise, which it reads as a condition or refuses (a list given, a sum, a number made).
         */
        private fun folded(binary: Expression.Binary, scope: Map<String, Value>): Value? {
            val (side, constant) = foldOf(binary, scope) ?: return null
            // A parameter given a float, a truth value or null is planned as any value too, as Neo4j plans `$f AND true` as $f.
            if (side !is Expression.Parameter) requireCondition(side, scope, binary.operator.name)
            if (constant != null) {
                // Compiled beside a constant too, for what Neo4j refuses in it when it plans the statement (`{a: 1} + 1`); no row
                // reads it, so a test of a kind it reads in a statement that writes is dropped ([gathered]), and a parameter unbound.
                gathered { expression(side, scope) }
                parametersIn(side).forEach(parameters::mayLeaveUnread)
                return Value.Bool(if (constant) "TRUE" else "FALSE")
            }
            return when (val value = expression(side, scope)) {
                is Value.Json -> value.copy(truth = true)
                else -> value
            }
        }

        /**
         * The side `x` of [binary] Neo4j plans it as ([folded]), and the truth value written in its place where that decides
         * (`x AND false` is false, `x OR true` true), null where [binary] is `x` itself. Null where [binary] is compiled as
         * before: no `AND`, `OR` or `XOR` folded so, and a side that aggregates beside a truth value that decides, as a constant
         * in its place would read no aggregate, so a `RETURN` of it would give a row of each row it groups.
         */
        private fun foldOf(binary: Expression.Binary, scope: Map<String, Value>): Pair<Expression, Boolean?>? {
            if (binary.operator != Operator.AND && binary.operator != Operator.OR && binary.operator != Operator.XOR) return null
            val (truth, side) = writtenTruth(binary.left, scope)?.let { it to binary.right } ?: writtenTruth(binary.right, scope)?.let { it to binary.left } ?: return null
            if (binary.operator == Operator.XOR && truth || writtenTruth(side, scope) != null || !plannedAsAny(side, scope)) return null
            // `x AND false` and `x OR true` are the truth value written, `x AND true`, `x OR false` and `x XOR false` x.
            if ((binary.operator == Operator.AND) == truth) return side to null
            return if (contains(side, ::isAggregate)) null else side to truth
        }

        /**
         * The truth value [expression] is where the statement writes it as one Neo4j plans away: `true`, `false`, `NOT` of
         * one, an `AND`, an `OR` or an `XOR` of two, and `false AND x` or `true OR x` of an `x` Neo4j types as any value
         * ([plannedAsAny]), as Neo4j plans `x AND NOT false` and `x OR (false AND y)` as `x` (drivine-cypher-spec#555). Null for
         * any other: a comparison of values written, `1 = 1`, is a condition, as is a parameter.
         */
        private fun writtenTruth(expression: Expression, scope: Map<String, Value>): Boolean? = when (expression) {
            is Expression.Literal -> expression.value as? Boolean
            is Expression.Unary -> if (expression.operator == Expression.Unary.Operator.NOT) writtenTruth(expression.operand, scope)?.not() else null
            is Expression.Binary -> {
                val (left, right) = writtenTruth(expression.left, scope) to writtenTruth(expression.right, scope)
                // The side that decides, beside one of any kind that aggregates nothing ([foldOf]): `false AND x` is false, `true OR x` true.
                fun beside(side: Expression) = plannedAsAny(side, scope) && !contains(side, ::isAggregate)
                fun decides(truth: Boolean) = (left == truth && beside(expression.right)) || (right == truth && beside(expression.left))
                when (expression.operator) {
                    Operator.AND -> if (left != null && right != null) left && right else false.takeIf { decides(false) }
                    Operator.OR -> if (left != null && right != null) left || right else true.takeIf { decides(true) }
                    Operator.XOR -> if (left != null && right != null) left != right else null
                    else -> null
                }
            }
            else -> null
        }

        /**
         * Whether Neo4j types [expression] as any value when it plans the statement, so plans `x AND true` as `x` ([folded]),
         * as Neo4j 2026.10.2 does (drivine-cypher-spec#555): a property, a parameter given a float, a truth value or null, null
         * written, a variable bound to such a value, an item of a list or an entry of a map of such values, a `coalesce()`, a
         * `CASE`, `max()` or `min()` with such a value among its values, `head()` or `last()` of a list of them, and an `AND`, an
         * `OR` or an `XOR` folded so. Not one it types as a list, which it reads as a condition (a list given, a sum, which
         * may be one), nor one of another kind, which it refuses (a number made, an item of a list of numbers written, a
         * temporal value made): those are compiled as before.
         */
        private fun plannedAsAny(expression: Expression, scope: Map<String, Value>): Boolean = when (expression) {
            is Expression.Literal -> expression.value == null || expression.value is Boolean
            is Expression.Property -> when (val subject = expression.subject) {
                is Expression.MapLiteral -> subject.entries.firstOrNull { it.first == expression.key }?.second?.let { plannedAsAny(it, scope) } != false
                // A property of a node or a relationship; an entry of a map a variable holds where Neo4j types the map as any value
                // ([Value.Json.planned]), but not one of a temporal kind the statement makes.
                is Expression.Variable -> when (val value = scope[subject.name]) {
                    is Value.Node, is Value.Relationship -> true
                    is Value.Json -> value.planned && (value.entries?.containsKey(expression.key) != true || value.anyTyped)
                    else -> false
                }
                else -> true
            }
            // Not a temporal value given, which Neo4j refuses as a condition when it plans the statement (#451).
            is Expression.Parameter -> givenKind(expression, scope).let { it == null || it == Value.Known.FLOAT || it == Value.Known.BOOLEAN } &&
                Temporal.ofValue(parameters.value(expression.name)) == null
            is Expression.Variable -> when (val value = scope[expression.name]) {
                is Value.Bool -> true
                is Value.Json -> value.planned && value.known.let { it == null || it == Value.Known.BOOLEAN } && value.given !in UNCONDITIONAL_GIVEN &&
                    value.given != Value.Known.LIST && (value.temporal == null || value.anyTyped)
                else -> false
            }
            // A property read by its key, `n['k']`, is one too.
            is Expression.Index -> itemsPlannedAsAny(expression.subject, scope) ||
                (expression.subject as? Expression.Variable)?.let { scope[it.name] }.let { it is Value.Node || it is Value.Relationship }
            is Expression.Case -> (expression.alternatives.map { it.second } + listOfNotNull(expression.otherwise)).any { plannedAsAny(it, scope) }
            is Expression.Function -> when (expression.name.lowercase()) {
                "coalesce", "max", "min" -> expression.arguments.any { plannedAsAny(it, scope) }
                "head", "last" -> expression.arguments.singleOrNull()?.let { itemsPlannedAsAny(it, scope) } == true
                else -> false
            }
            is Expression.Binary -> expression.operator in setOf(Operator.AND, Operator.OR, Operator.XOR) &&
                (writtenTruth(expression.left, scope)?.let { plannedAsAny(expression.right, scope) } ?: writtenTruth(expression.right, scope)?.let { plannedAsAny(expression.left, scope) } ?: false)
            else -> false
        }

        /**
         * Whether Neo4j types the items of [list] as any value ([plannedAsAny]): a list read from the store or given, one written
         * with such an item among its items, or a variable bound to a list whose items' kind the statement leaves open.
         */
        private fun itemsPlannedAsAny(list: Expression, scope: Map<String, Value>): Boolean = when (list) {
            is Expression.Property, is Expression.Parameter -> true
            // Items of two kinds written are of any kind, as Neo4j plans `v AND true` of `UNWIND [1, 'x'] AS v` as v; an integer and a
            // float are both numbers ([itemOf]), as Neo4j types `[1, 2.5]` as a list of numbers.
            is Expression.ListLiteral -> list.items.any { plannedAsAny(it, scope) } ||
                list.items.map { item -> knownKind(item, scope)?.let { itemOf(item, scope) } }.let { kinds -> null !in kinds && kinds.distinct().size > 1 }
            // A list collect() gathers of values of any kind is of one kind or another ([Value.Items.ONE]), its items of any, where a
            // WITH binds it so ([Value.Json.itemsPlanned]).
            is Expression.Variable -> (scope[list.name] as? Value.Json)?.let { it.itemsPlanned && it.itemsKnown.let { k -> k == null || k == Value.Items.ONE } && it.items == null && it.known.let { k -> k == null || k == Value.Known.LIST } } == true
            is Expression.Function -> list.name.lowercase() == "collect" && list.arguments.singleOrNull()?.let { plannedAsAny(it, scope) } == true
            else -> false
        }

        private fun binary(binary: Expression.Binary, scope: Map<String, Value>): Value {
            val filter = filtered
            val conjunct = conjoined
            if (binary.operator == Operator.AND || binary.operator == Operator.OR || binary.operator == Operator.XOR) {
                folded(binary, scope)?.let { return it }
                listOf(binary.left, binary.right).forEach { requireCondition(it, scope, binary.operator.name) }
                val left = bool(expression(binary.left, scope), stored(binary.left, scope))
                val right = bool(expression(binary.right, scope), stored(binary.right, scope))
                return Value.Bool(
                    when (binary.operator) {
                        Operator.AND -> "($left AND $right)"
                        Operator.OR -> "($left OR $right)"
                        // Each side whole: a condition may be several, and `a = b <> c` is no SQL.
                        else -> "(($left) <> ($right))"
                    }
                )
            }
            // A parameter is of its value's kind too, as Neo4j refuses `1 IN ${'$'}l` of 123 when it plans the statement (drivine4j#420).
            if (binary.operator == Operator.IN) givenKind(binary.right, scope)?.takeIf { it != Value.Known.LIST }?.let { kind ->
                throw CompilerException("IN takes a list, not ${kind.noun}, as in Neo4j.")
            }
            if (binary.operator in NUMERIC_ONLY) numbersOfKind(binary, scope)
            // An id in a list written or given, where the row must pass that, is tested by its key beside: see [idKey]. A list
            // read from the store or worked out may be no list, whose items no store's elements of it would read as Cypher does.
            val written = binary.right is Expression.ListLiteral || (binary.right as? Expression.Parameter)?.let { parameterTree(it.name)?.isArray } == true
            val keyIn = idKey(binary.left, scope)?.takeIf { conjunct && binary.operator == Operator.IN && written }
            if (binary.operator == Operator.EQUALS || binary.operator == Operator.NOT_EQUALS || binary.operator == Operator.IN) {
                itemwise(binary, scope)?.let { within ->
                    val keyed = keyIn?.let { keyedIn(it, expression(binary.right, scope), within, binary.right) } ?: within
                    return Value.Bool(if (binary.operator == Operator.NOT_EQUALS) "(NOT $within)" else keyed)
                }
            }
            val (left, right) = compared(expression(binary.left, scope), expression(binary.right, scope), binary)
            if (binary.operator == Operator.ADD) sumOfKind(binary, left, right, scope)
            scaledOfKind(binary, left, right)
            val truthsRead = truthRead(binary, left, right, scope)
            temporalBinary(binary.operator, left, right, binary.left, binary.right)?.let { worked ->
                // A sum with a side Neo4j types as any value is of any kind to it too, where `-`, `*` and `/` of one are temporal (#451).
                val anyTyped = binary.operator == Operator.ADD && (itemAnyTyped(left) || itemAnyTyped(right))
                return if (anyTyped && worked is Value.Json) worked.copy(anyTyped = true) else worked
            }
            val a = comparable(json(left))
            val b = comparable(json(right))
            return when (binary.operator) {
                Operator.EQUALS, Operator.NOT_EQUALS -> {
                    entrywise(binary, left, right, scope)?.let { equal -> return Value.Bool(if (binary.operator == Operator.NOT_EQUALS) "(NOT $equal)" else equal) }
                    val plain = plain(binary.left, binary.right, left, right, scope)
                    val equal = (if (plain) null else givenItemwise(binary.left, left, binary.right, right))
                        ?: equality(
                            left, right, binary.right, plain, stored(binary.left, scope), of = if (conjunct && binary.operator == Operator.EQUALS) indexedOf(binary.left, binary.right, scope) else null,
                            scalarRows = givenRowsScalar(binary.right, scope), leftWritten = binary.left,
                            joins = conjunct && binary.operator == Operator.EQUALS,
                        )
                    val keyed = if (conjunct && binary.operator == Operator.EQUALS) idEquality(binary, left, right, scope) else null
                    // A node equal to a node, where the row must pass that, may be read by its key: see [readByKey].
                    if (conjunct && binary.operator == Operator.EQUALS && left is Value.Node && right is Value.Node) comparedKeys.pairs += left.nid to right.nid
                    Value.Bool(if (binary.operator == Operator.NOT_EQUALS) "NOT ($equal)" else keyed?.let { "($it AND $equal)" } ?: equal)
                }
                // Values of two kinds are not ordered, as in Cypher: the comparison is null. Two lists are, item by item.
                Operator.LESS_THAN, Operator.GREATER_THAN, Operator.LESS_THAN_OR_EQUAL, Operator.GREATER_THAN_OR_EQUAL -> {
                    val operator = mapOf(
                        Operator.LESS_THAN to "<", Operator.GREATER_THAN to ">", Operator.LESS_THAN_OR_EQUAL to "<=", Operator.GREATER_THAN_OR_EQUAL to ">=",
                    ).getValue(binary.operator)
                    if (listed(left, right)) Value.Bool(listCompared(left, a, right, b, operator))
                    // Two temporal values' tags of one kind, not durations, by their sort keys, as Cypher orders them: a side in flight
                    // by the key of its text, where it has none.
                    else {
                        // A number written or given beside a value: as the store compares it, where it compares one so (see Oracle's).
                        // Two integers the statement makes are compared as any two values (see ordered).
                        val integers = integral(left, binary.left) && integral(right, binary.right)
                        if (!integers) listOf(binary.left, binary.right).map { given(it) }.let { (gl, gr) -> orderedPast(a, operator, b, gl, gr) }?.let { return Value.Bool(it) }
                        // Where a side is a text or a truth value the statement makes or is given, the two are no numbers.
                        val numbers = !integers && listOf(left to binary.left, right to binary.right).none { (value, written) -> numberless(value, written) }
                        val flights = listOf(left, right).map { json(it) }
                        fun key(json: String, side: Int) = if (flights[side].inflight != null) keyOf(json) else tagKey(json)
                        // Where a side is known to be no temporal value, a text or a number written or given, no pair of tags is compared.
                        val tags = !untemporal(left, binary.left) && !untemporal(right, binary.right)
                        Value.Bool(sharedCompared(comparable(inFlight(flights[0])), comparable(inFlight(flights[1]))) { (x, y) ->
                            "CASE WHEN ${typeOf(x)} = ${typeOf(y)} AND ${typeOf(x)} IN ('number', 'string', 'boolean') THEN ${ordered(x, operator, y, numbers)} " +
                                (if (tags) "WHEN ${tagKind(x)} = ${tagKind(y)} AND ${tagKind(x)} <> '${Temporal.DURATION.function}' THEN ${key(x, 0)} $operator ${key(y, 1)} " else "") + "END"
                        })
                    }
                }
                // Two lists of nodes, or of relationships, are together a list of them.
                Operator.ADD -> if (left is Value.Entities && right is Value.Entities && left.relationships == right.relationships) {
                    val gathered = if (left.gathered != null || right.gathered != null) shared(a, b) { (x, y) -> add(x, y) } else null
                    Value.Entities(shared(left.ids, right.ids) { (x, y) -> add(x, y) }, left.relationships, gathered)
                } else {
                    // Two lists of items of one kind are, together, a list of that kind, and so of lists of items of one kind. A side the statement makes a text, not given,
                    // is written as its own text; a text put together with a text, or a number given, is a text.
                    val (givenLeft, givenRight) = given(binary.left) to given(binary.right)
                    val (textLeft, textRight) = (isText(left) || givenLeft is String) to (isText(right) || givenRight is String)
                    val truths = !(textLeft && textRight) && !untexted(left, givenLeft) && !untexted(right, givenRight)
                    Value.Json(
                        sharedSum(a, b) { (x, y) ->
                            val given = (givenLeft ?: MadeText.takeIf { textLeft }) to (givenRight ?: MadeText.takeIf { textRight })
                            temporalRefused(binary, left, right, x, y, truthsRead) { addTagged(x, left, y, right, textLeft, textRight) { p, q -> add(p, q, given, truths) } }
                        },
                        items = itemsOf(left)?.takeIf { it == itemsOf(right) }, anyTyped = itemAnyTyped(left) || itemAnyTyped(right), itemItems = itemItemsOf(left)?.takeIf { it == itemItemsOf(right) },
                        temporals = hasTemporals(left) || hasTemporals(right),
                        list = isList(left) || isList(right), itemLists = holdsLists(left) && (holdsLists(right) || !isList(right)),
                        text = (textLeft && (textRight || isGivenNumber(givenRight))) || (textRight && isGivenNumber(givenLeft)),
                        texts = (holdsTexts(left) && (holdsTexts(right) || textRight)) || (textLeft && holdsTexts(right)),
                    )
                }
                // In a statement that writes, a side only the row tells is a text, a list, a map or a truth value fails it, as in Neo4j (drivine4j#420).
                Operator.SUBTRACT -> Value.Json(numbered(binary, left, right, a, b, scope, truthsRead) { shared(a, b) { (x, y) -> temporalRefused(binary, left, right, x, y, truthsRead) { arithmetic(x, y, "-") } } })
                Operator.MULTIPLY -> Value.Json(numbered(binary, left, right, a, b, scope, truthsRead) { shared(a, b) { (x, y) -> temporalRefused(binary, left, right, x, y, truthsRead) { arithmetic(x, y, "*") } } })
                // A whole number divided by one is a whole number, as in Cypher.
                Operator.DIVIDE -> Value.Json(
                    numbered(binary, left, right, a, b, scope, truthsRead) {
                        shared(a, divisor(binary, b)) { (x, y) ->
                            temporalRefused(binary, left, right, x, y, truthsRead) {
                                "CASE WHEN ${integral(x)} AND ${integral(y)} THEN ${scalar(wholeQuotient(number(x), number(y)))} ELSE ${arithmetic(x, y, "/")} END"
                            }
                        }
                    },
                )
                Operator.MODULO -> Value.Json(numbered(binary, left, right, a, b, scope) { remainder(a, divisor(binary, b)) })
                Operator.POWER -> Value.Json(numbered(binary, left, right, a, b, scope) { scalar(float("power(${number(a)}, ${number(b)})")) })
                Operator.IN -> {
                    val (value, list) = kindedIn(left, right, binary)
                    val within = overItems(
                        // A node or a relationship is read as its properties to be compared, and is no list for that.
                        (binary.right as? Expression.Variable)?.let { scope[it.name] }?.takeIf { it is Value.Node || it is Value.Relationship } ?: list,
                        membership(binary, value, list, scope, filter, conjunct).let { within -> keyIn?.let { keyedIn(it, right, within, binary.right) } ?: within }, truth = true, binary.right, scope,
                    )
                    // In a statement that writes, of a list that is null, null, as in Neo4j: Oracle's JSON_TABLE read JSON's null as a list
                    // that holds it, equal to a null value, so a WHERE kept the row and a DELETE took it (#460).
                    Value.Bool(if (!checking || list !is Value.Json || isList(list) || present(binary.right)) within else "CASE WHEN NOT ${isJsonNull(comparable(json(list)))} THEN $within END")
                }
                Operator.STARTS_WITH -> Value.Bool(searchedTexts(a, b) { texts -> shared(*texts.toTypedArray()) { (x, y) -> startsWith(x, y) } })
                // A pattern is short: only the text is read as a long one where it is.
                Operator.MATCHES -> {
                    val given = (known(binary.right) as? String)?.also(::checkPattern)
                    patternGiven = given
                    // A pattern worked out as the statement runs is refused then where it writes a backreference (#236), or one the store
                    // refuses past it ([refusedComputed]: on Oracle, a group of its own syntax, #242).
                    // A pattern given is written as the store reads it, where it doesn't as Java does (#504, #506).
                    val written = given?.let(::writtenPattern)
                    if (written != null) patternGiven = written
                    val pattern = if (written != null) writtenJson(binary.right, written) else if (binary.right is Expression.Literal || binary.right is Expression.Parameter) b else shared(b) { (x) ->
                        val construct = refusedComputed(text(x))?.let { "WHEN $it THEN ${scalar(textFailure(COMPUTED_CONSTRUCT, text(x)))} " } ?: ""
                        val misread = misreadComputed(text(x))?.let { "WHEN $it THEN ${scalar(textFailure(COMPUTED_MISREAD, text(x)))} " } ?: ""
                        "CASE WHEN ${holdsBackreference(text(x))} THEN ${scalar(textFailure(COMPUTED_BACKREFERENCE, text(x)))} $construct$misread" + "ELSE $x END"
                    }
                    Value.Bool(matchedText(a, pattern))
                }
                Operator.ENDS_WITH -> Value.Bool(searchedTexts(a, b) { texts -> shared(*texts.toTypedArray()) { (x, y) -> endsWith(x, y) } })
                Operator.CONTAINS -> Value.Bool(searchedTexts(a, b) { (x, y) -> containsText(x, y) })
                else -> error("logical operators are handled above")
            }
        }

        /** The JSON of the pattern [written], which [given] was written over as: bound beside it where it is bound ([Parameters.derived]), else a literal, as JSON: a line break is escaped there, and the SQL's lines are indented. */
        private fun writtenJson(given: Expression, written: String): String {
            val marker = (given as? Expression.Parameter)?.let { parameters.pattern(it.name, written) }
            return marker?.let { scalar(textOfMarker(it)) } ?: literalJson(written)
        }

        /**
         * Whether `<`, `<=`, `>` or `>=` of [left] and [right] compares two lists, item by item: where the statement makes either
         * a list, of values (a list of nodes or of relationships compares as before). Any other comparison is written as it was.
         */
        private fun listed(left: Value, right: Value): Boolean = left is Value.Json && right is Value.Json && (left.list || right.list)

        /**
         * `<`, `<=`, `>` or `>=`, [operator], of [left] and [right], whose JSON is [a] and [b]: where both are lists, as [listOrder]
         * orders them, their temporal items as [comparedItems] gives them; else null, as a list and a value of another kind are not
         * ordered.
         */
        private fun listCompared(left: Value, a: String, right: Value, b: String, operator: String): String {
            val (x, y) = comparedItems(left, a, right, b)
            return shared(x, y) { (p, q) -> "CASE WHEN ${typeOf(p)} = 'array' AND ${typeOf(q)} = 'array' THEN ${listOrder(p, q)} $operator 0 END" }
        }

        /**
         * [a] and [b], the JSON of the lists [left] and [right], as [listOrder] compares them, where the statement makes the items of
         * both, or the items of their items, temporal: a zoned value as the moment it is, whatever its offset, as `ORDER BY` sorts it
         * (see [momentsKey]); a duration as a map of it alone, equal where it is equal and else not ordered, as in Cypher; and a value
         * of one kind beside one of another as a map of its kind, so the two are not ordered, as is one beside a text, where the
         * statement makes the other list's items texts. A local value is its ISO text, which orders as it does. Each as it is otherwise:
         * a list of temporal values beside one of values of several kinds, a list whose temporal values are deeper, or one whose items
         * the statement does not know, compares its ISO texts. Their items are read by their places ([temporalElements]), as Oracle
         * must read a list of temporal values.
         */
        private fun comparedItems(left: Value, a: String, right: Value, b: String): Pair<String, String> {
            fun kind(list: Value) = itemsOf(list)?.let { it to 1 } ?: itemItemsOf(list)?.takeIf { holdsLists(list) }?.let { it to 2 }
            fun wrapped(of: Temporal): (String) -> String = { item -> ofKind(item, of) }
            val (l, r) = kind(left) to kind(right)
            // A temporal value beside a text: its ISO text would order where Cypher does not.
            if (l?.second == 1 && r == null && holdsTexts(right)) return mappedItems(a, 1, wrapped(l.first)) to b
            if (r?.second == 1 && l == null && holdsTexts(left)) return a to mappedItems(b, 1, wrapped(r.first))
            // A list whose items the statement doesn't know, read from the store or out of a map, beside one of a kind it does:
            // each of its items that is a tag of that kind by its sort key, and any other as a map of it alone, not ordered.
            val known = l ?: r
            if (known != null && known.second == 1 && known.first != Temporal.DURATION && (l == null) != (r == null)) {
                val kind = known.first
                val sorted: (String) -> String = { item -> scalar(tagKey(item)) }
                val open: (String) -> String = { item ->
                    shared(item) { (i) -> "CASE WHEN ${tagKind(i)} = '${kind.function}' THEN ${scalar(tagKey(i))} ELSE ${wrapped(kind)(i)} END" }
                }
                return if (l == null) mappedItems(a, 1, open) to mappedItems(b, 1, sorted) else mappedItems(a, 1, sorted) to mappedItems(b, 1, open)
            }
            if (l == null || r == null || l.second != r.second) return a to b
            val (kind, depth) = l
            // A value of a kind with an order as its tag's sort key, which orders two of it as Cypher does.
            val sorted: (String) -> String = { item -> scalar(tagKey(item)) }
            val (eachOfA, eachOfB) = when {
                kind != r.first -> wrapped(kind) to wrapped(r.first)
                kind == Temporal.DURATION -> wrapped(kind) to wrapped(kind)
                else -> sorted to sorted
            }
            return mappedItems(a, depth, eachOfA) to mappedItems(b, depth, eachOfB)
        }

        /**
         * [left] and [right], the sides of [binary], an `IN`, as it compares them where one is a temporal value, or a list of them, and
         * the other's items, or their items, are known to be of no temporal kind, or the other way round ([kindedItems]): each temporal
         * value as a map of its kind ([kinded]), so it is in no list for a text that spells it, as in Cypher (drivine4j#379). Not beside
         * a value that may be a map, which such a map might be equal to. Else as they are.
         */
        private fun kindedIn(left: Value, right: Value, binary: Expression.Binary): Pair<Value, Value> {
            val l = (left as? Value.Json)?.temporal
            val items = itemKind(left)
            val r = itemKind(right)
            return when {
                l != null && untemporalItems(right, binary.right) -> (left as Value.Json).copy(sql = kinded(comparable(left), l), ordered = false, temporal = null, inflight = null, inflightItems = null) to right
                // A list of temporal values in a list of lists of none.
                items?.second == 1 && untemporalItems(right, binary.right, 2) -> kindedList(left as Value.Json, items) to right
                l == null && r?.second == 1 && left is Value.Json && left.known != Value.Known.MAP && given(binary.left) !is Map<*, *> && untemporal(left, binary.left) ->
                    left to kindedList(right as Value.Json, r)
                items == null && r?.second == 2 && untemporalItems(left, binary.left) -> left to kindedList(right as Value.Json, r)
                else -> left to right
            }
        }

        /** The temporal kind the statement makes each item of the list [list], with 1, or each item of each of its items, lists all, with 2. */
        private fun itemKind(list: Value): Pair<Temporal, Int>? = list.takeIf(::isList)?.let {
            itemsOf(it)?.let { kind -> kind to 1 } ?: itemItemsOf(it)?.takeIf { _ -> holdsLists(it) }?.let { kind -> kind to 2 }
        }

        /** [list], whose items, or their items, are of [kind] ([itemKind]), with each such item as a map of its kind ([ofKind]). */
        private fun kindedList(list: Value.Json, kind: Pair<Temporal, Int>): Value.Json = list.copy(
            sql = mappedItems(comparable(list), kind.second) { ofKind(it, kind.first) }, ordered = false, items = null, itemItems = null, temporals = false,
            inflight = null, inflightItems = null,
        )

        /** The JSON [json], a value of [kind], as a map of its kind, `{"date": …}`: as [comparedItems] has an item beside one of another kind. */
        private fun ofKind(json: String, kind: Temporal): String = comparable(Value.Json(jsonObject(listOf(kind.name.lowercase() to json)), ordered = true))

        /** [json], a value of [kind], as a map of its kind ([ofKind]): null where it is null. */
        private fun kinded(json: String, kind: Temporal): String = shared(json) { (x) -> "CASE WHEN NOT ${isJsonNull(x)} THEN ${ofKind(x, kind)} END" }

        /**
         * [left] and [right], written as [leftWritten] and [rightWritten], as an equality or an `IN` compares them where one is a list
         * the statement makes of temporal values of one kind, or of lists of them ([itemKind]), and the other a list whose items, to the
         * same depth, are known to be of none ([untemporalItems]): the first with each such value as a map of its kind ([kinded]), so
         * none is equal to a text that spells it, as in Cypher (drivine4j#379). Null where they are no such lists.
         */
        private fun kindedItems(left: Value, leftWritten: Expression?, right: Value, rightWritten: Expression?): Pair<Value, Value>? {
            val (l, r) = itemKind(left) to itemKind(right)
            return when {
                l != null && r == null && untemporalItems(right, rightWritten, l.second) -> kindedList(left as Value.Json, l) to right
                r != null && l == null && untemporalItems(left, leftWritten, r.second) -> left to kindedList(right as Value.Json, r)
                else -> null
            }
        }

        /** The JSON list [json] with each item at [depth], 1 its own items and 2 theirs, that is not null as [each] gives it. */
        private fun mappedItems(json: String, depth: Int, each: (String) -> String): String = shared(json) { (x) ->
            fun over(list: String, depth: Int): String {
                val e = alias("lc")
                val mapped = if (depth == 1) each(item(e)) else "CASE WHEN ${typeOf(item(e))} = 'array' THEN ${over(item(e), depth - 1)} ELSE ${item(e)} END"
                val items = aggregateList("CASE WHEN ${isJsonNull(item(e))} THEN ${literalJson(null)} ELSE $mapped END", itemNo(e))
                return comparable(Value.Json("(SELECT $items FROM ${temporalElements(list, e)})", ordered = true))
            }
            "CASE WHEN ${typeOf(x)} = 'array' THEN ${over(x, depth)} END"
        }

        /**
         * The key column [expression] reads, where it is the id of a node or a relationship in [scope], `id(n)` or `elementId(n)`:
         * its `nid` or `eid`. The id is JSON, and compared as JSON gives Cypher's answer for a float, a text, a list or null, but no
         * store's primary key answers that comparison, so `WHERE id(n) = $id` read every node, and an `UNWIND` of ids every node
         * for each (drivine4j#575). Where the row must pass the comparison ([conjoining]), a test of the key stands beside it:
         * true wherever the comparison is, as an id is equal only to the number it is, so the two keep the rows the comparison keeps,
         * and the store reads them by the key.
         */
        private fun idKey(expression: Expression, scope: Map<String, Value>): String? {
            val function = expression as? Expression.Function ?: return null
            if (function.distinct || function.name.lowercase() !in setOf("id", "elementid")) return null
            return when (val subject = (function.arguments.singleOrNull() as? Expression.Variable)?.let { scope[it.name] }) {
                is Value.Node -> subject.nid
                is Value.Relationship -> subject.eid
                else -> null
            }
        }

        /**
         * The key test to stand beside [binary], an equality of [left] and [right] where one side is an id ([idKey]): the two keys
         * the same ([sameKey]), where both are, or the key and the number the other side is ([keyValue]). Null where neither side is an id, or the other is no
         * JSON value, which is no number. Each is noted in [comparedKeys], for [readByKey].
         */
        private fun idEquality(binary: Expression.Binary, left: Value, right: Value, scope: Map<String, Value>): String? {
            val (a, b) = idKey(binary.left, scope) to idKey(binary.right, scope)
            fun keyed(key: String, other: Value) = (other as? Value.Json)?.takeIf(::plainJson)?.let { json ->
                comparedKeys.anchors += key
                comparedKeys.values += key to json.sql
                "$key = ${keyValue(comparable(json))}"
            }
            return when {
                a != null && b != null -> sameKey(a, b).also { comparedKeys.pairs += a to b }
                a != null -> keyed(a, right)
                b != null -> keyed(b, left)
                else -> null
            }
        }

        /**
         * [within], an id's `IN` the list [list], with the test beside it that its [key] is the number an item is ([keyValue]): true
         * wherever [within] is. An item that is no number has a null key, so where none is the id the test is null, not false, as
         * [within] is where the list holds a null: the two together keep the rows [within] keeps. A list of nodes, of temporal values or
         * of values that hold a node is compared otherwise, and has no such test.
         *
         * Where the statement gives the list [written], and each item is a whole number in a long's range or null, the key test
         * alone keeps the rows [within] keeps: such an item is equal to an id only where its key is that number, and a null keeps
         * no row either way. [within] is then left out, as beside the key test it read the list again for each row the key kept,
         * which made `id(n) IN ${'$'}ids` quadratic in the list (#477). A float, a text or another kind keeps it: a float past 2^53 is
         * compared otherwise, and Oracle's key reads a text that holds a number as that number.
         */
        private fun keyedIn(key: String, list: Value, within: String, written: Expression): String {
            if (list !is Value.Json || !plainJson(list)) return within
            comparedKeys.anchors += key
            val i = alias("k")
            val select = fewRows(i)?.let { "SELECT /*+ $it */ " } ?: "SELECT "
            val keyed = "$key IN (${predicateQuery("$select${keyValue(item(i))} FROM ${elementsOf(list, comparable(list), i)}")})"
            val decided = givenItems(written)?.all { it == null || it is Long || it is Int } == true
            return if (decided) "($keyed)" else "($keyed AND $within)"
        }

        /**
         * Whether two values are equal: as JSON, so `'7'` is not `7` and `1` is `1.0`. A node is equal to a
         * node by its row. Where a property is compared with [written], a text or a truth value the statement
         * is given, a test an index answers stands beside it, where the store has one: such a value's text is
         * equal where its JSON is, and a number's is not (`1` and `1.0`). [left] is [stored] where it is a property read from the
         * store, which is SQL's null where it is not there, and so needs no test of its own beside such a value. Where neither
         * is [plain], either may hold a null: see [plain].
         */
        private fun equality(
            left: Value,
            right: Value,
            written: Expression? = null,
            plain: Boolean = true,
            stored: Boolean = true,
            of: IndexedProperty? = null,
            scalarRows: Boolean = false,
            leftWritten: Expression? = null,
            rightWritten: Expression? = written,
            joins: Boolean = false,
        ): String {
            (temporalBinary(Operator.EQUALS, left, right, leftWritten, rightWritten) as? Value.Bool)?.let { return it.sql }
            // A list of temporal values beside a list of values of no temporal kind: each of its items as a map of its kind.
            kindedItems(left, leftWritten, right, rightWritten)?.let { (l, r) -> return equality(l, r, plain = plain, stored = stored) }
            // Through the store's key comparison: on Oracle, a plain `nid = nid` lets it drop the later node's join (#576).
            if (left is Value.Node && right is Value.Node) return sameKey(left.nid, right.nid)
            if (left is Value.Relationship && right is Value.Relationship) return "${left.eid} = ${right.eid}"
            // A map or a list that holds a node or a relationship is equal where what it holds is, by identity.
            if ((left as? Value.Json)?.identity != null || (right as? Value.Json)?.identity != null) {
                if (!plain) return nullableEquals(identified(left), identified(right), ::identityEquals)
                return shared(identified(left), identified(right)) { (x, y) -> "CASE WHEN NOT ${isJsonNull(x)} AND NOT ${isJsonNull(y)} THEN ${identityEquals(x, y)} END" }
            }
            // Two lists of nodes, or of relationships, are equal where their ids are, item by item.
            val entities = left is Value.Entities && right is Value.Entities && left.relationships == right.relationships
            val a = if (entities) (left as Value.Entities).ids else comparable(json(left))
            val b = if (entities) (right as Value.Entities).ids else comparable(json(right))
            // A list or a map, or a text or a truth value, made or given beside any value: no number keys are read (see numberlessEquals).
            val numberless = numberless(left, leftWritten) || numberless(right, rightWritten)
            // A text, a truth value or a temporal value among them, which no list or map that may hold a number is equal to (see
            // numberlessScalarEquals).
            val scalarless = numberless && (scalarKnown(left, leftWritten) || scalarKnown(right, rightWritten))
            val unnumbered: (String, String) -> String = if (scalarless) ::numberlessScalarEquals else ::numberlessEquals
            // Either may hold a null, which makes the comparison null where no item or entry differs.
            if (!plain) return nullableEquals(a, b, if (numberless) unnumbered else ::jsonEquals)
            val given = written?.let(::given)
            // A value the statement is given is known as it compiles; one it isn't, as an unwound row's, may be of any kind,
            // and is compared with the index's text as each of its kinds can be: else the join reads every node for each row (#617).
            // Whether [indexed] is [hashJoin]'s test, which no index answers: the node's labels are then left to the index over them.
            var hashedJoin = false
            val indexed = when {
                // A number and a temporal value too, where the index holds a value's class and key (see ValueLayout).
                given != null && (given is String || given is Boolean || given is Number || Temporal.ofValue(given) != null) && indexHolds(given) ->
                    (if (indexAnswers(of)) boundKey(written, given) else null)?.let { (kind, key) -> indexedKeyEquality(a, kind, key, of) } ?: indexedEquality(a, b, of)
                // A temporal value the statement works out, by its kind and its key.
                given == null && (right as? Value.Json)?.temporal?.takeIf { it != Temporal.DURATION } != null ->
                    (right as Value.Json).let { tag -> indexedTagEquality(a, tag.temporal!!, tagKeyOf(tag), of) }
                        ?: if (written != null && !givenAsWritten(written)) indexedEqualityOfAny(a, b, of, true, numbers = false) else null
                given == null && written != null && !givenAsWritten(written) -> indexedEqualityOfAny(a, b, of, of?.scalar == true || scalarRows || heldCase(written), !numberless)
                    ?: (if (joins && joining) hashJoin(a, b, of) else null)?.let { (test, hint) -> hashJoins += hint; hashedJoin = true; test }
                else -> null
            }
            // Null is equal to nothing, itself included: the comparison is null, as in Cypher. A value the statement
            // is given that is not null needs no test of its own, and a property that is not there is SQL's null.
            val keyed = if (given != null && comparesByKey(a, given)) boundKey(written, given)?.let { (kind, key) -> keyEquals(a, kind, key, given) } else null
            // The parameter's own JSON, which the comparison by its key doesn't read, is bound only where the SQL reads it elsewhere.
            if (keyed != null && written is Expression.Parameter) parameters.mayLeaveUnread(written.name)
            // Two integers the statement makes are compared as the store compares them, which is exact for them (see integerEquals).
            val integers = leftWritten != null && rightWritten != null && integral(left, leftWritten) && integral(right, rightWritten)
            fun equals(x: String, y: String) = when {
                integers -> integerEquals(x, y) { jsonEquals(x, y) }
                numberless -> unnumbered(x, y)
                else -> jsonEquals(x, y)
            }
            val equal = if (given != null) (keyed ?: if (integers) integerEquals(a, b) { givenEquals(a, b, given) } else givenEquals(a, b, given))
                .let { if (stored || keyed != null) it else "CASE WHEN NOT ${isJsonNull(a)} THEN $it END" }
            else sharedCompared(a, b) { (x, y) -> "CASE WHEN NOT ${isJsonNull(x)} AND NOT ${isJsonNull(y)} THEN ${equals(x, y)} END" }
            if (indexed != null && !hashedJoin) indexedEmitted = true
            if (indexed != null && of != null && of.props in labelsOf) implied.getOrPut(of.props) { mutableSetOf() } += impliedLabels(of)
            return if (indexed != null) "($indexed AND $equal)" else equal
        }

        /**
         * Whether an [equality] since this was last set false wrote a test an index answers beside its comparison: the node a
         * pattern's properties are then compared for is found by that index, and is tested for its labels by their text, as a
         * node read by its key is ([keyedLabels]). On Oracle the test the index over labels answers had it read every node of the
         * label, and the property only as a filter on each, even where the property's index was there (#617).
         */
        private var indexedEmitted = false

        /**
         * Whether an [equality] is compiled for the condition a `SELECT` keeps its rows by, [filter]'s or a pattern's
         * properties', which a join of two sources by a hash ([hashJoin]) can answer: not one a `RETURN` gives as a value. Only
         * an equality the row must pass ([conjoined]'s, or a pattern's own), not one under a `NOT`, an `OR` or a `CASE`, is
         * joined so (its `joins`).
         */
        private var joining = false

        /** The hints ([hashJoin]) each [equality] since these were last taken wrote for the `SELECT` it is a condition of. */
        private val hashJoins = linkedSetOf<String>()

        /**
         * [compile], [joining], and the [hashJoins] it writes given to [select] ([Select.hashed]). Those an enclosing condition
         * wrote before it are set aside and kept for that condition's own `SELECT`: a subquery within it, an `EXISTS`, took them
         * and left the statement's `SELECT` without its hint.
         */
        private fun <T> joined(select: Select, compile: () -> T): T {
            val was = joining
            val outer = hashJoins.toList()
            hashJoins.clear()
            joining = true
            try {
                return compile()
            } finally {
                joining = was
                select.hashed += hashJoins
                hashJoins.clear()
                hashJoins += outer
            }
        }

        /**
         * Whether [expression], a value the statement works out from what it is given, is a text, a number or a truth value the
         * store's index holds ([indexHolds]): then it is no list or map, nor a value the index doesn't hold, and is compared as a
         * given one is (#238). Worked out by [worked] from the values given, for the functions that give no list or map;
         * anything else, or a value that may be empty, long or a list, is let through as a value of any kind is.
         */
        private fun heldCase(expression: Expression): Boolean = when (val value = worked(expression)) {
            null -> false
            is String -> indexHolds(value)
            is Boolean, is Number -> indexHolds(value)
            else -> false
        }

        /**
         * What [expression] gives, worked out from the values the statement is given, as far as an index's test needs it: a
         * text, a number or a truth value; null where it is none of those, may be null, or isn't known here. A text another
         * case of is written twice, as a letter's other case takes half as many bytes again at most (Oracle's `LOWER` and
         * `UPPER` map a letter to one letter), so [heldCase] holds it to what the longer could be. A trimmed text is the text
         * as given, as a store's trim takes off less than Kotlin's whitespace (Oracle's spaces alone, so a tab stays): it is
         * no longer, and is empty only where each of its characters is whitespace to Kotlin or a control character.
         */
        private fun worked(expression: Expression): Any? = when (expression) {
            is Expression.Literal, is Expression.Parameter, is Expression.Property -> given(expression)?.takeIf { it is String || it is Number || it is Boolean }
            is Expression.Function -> {
                val arguments = expression.arguments
                when (expression.name.lowercase()) {
                    "tolower", "toupper" -> (arguments.singleOrNull()?.let(::worked) as? String)?.let { it + it }
                    "trim", "ltrim", "rtrim" ->
                        (arguments.singleOrNull()?.let(::worked) as? String)?.takeIf { it.any { c -> !c.isWhitespace() && c > ' ' } }
                    "tostring" -> when (val value = arguments.singleOrNull()?.let(::worked)) {
                        is String -> value
                        is Boolean -> value.toString()
                        is Number -> value.toString() + value.toString()
                        else -> null
                    }
                    // The first argument not given as null decides, a list or a map among them: each before it is known to be null.
                    "coalesce" -> arguments.firstOrNull { !isGivenNull(it) }?.let(::worked)
                    else -> null
                }
            }
            else -> null
        }

        /** Whether [expression] is a value the statement gives as null: a literal null, or a parameter bound to null. */
        private fun isGivenNull(expression: Expression): Boolean = givenAsWritten(expression) && given(expression) == null

        /**
         * Whether the sides [leftWritten] and [rightWritten] of a comparison, compiled as [left] and [right], compare as JSON, as
         * [jsonEquals] compares them: where one is no list or map, or neither holds a null in one (see [Value.Json.flat]). Else
         * a null they hold makes the comparison null where no item or entry differs, as in Cypher.
         */
        private fun plain(leftWritten: Expression, rightWritten: Expression, left: Value, right: Value, scope: Map<String, Value>): Boolean =
            scalar(leftWritten, scope) || scalar(rightWritten, scope) || (isFlat(left) && isFlat(right))

        /** Whether [expression] is a property of a node or a relationship in [scope], read from the store: SQL's null where it is not there. */
        private fun stored(expression: Expression, scope: Map<String, Value>): Boolean =
            expression is Expression.Property && (expression.subject as? Expression.Variable)?.let { scope[it.name] is Value.Node || scope[it.name] is Value.Relationship } == true

        /** Whether [value] is known to hold no null in a list or a map: see [Value.Json.flat]. A node or a relationship is compared by its id. */
        private fun isFlat(value: Value): Boolean = when (value) {
            is Value.Json -> value.flat
            is Value.Entities -> value.flat
            is Value.Bool, is Value.Node, is Value.Relationship -> true
            is Value.Path -> false
        }

        /** Whether [expression] is never null: a value the statement writes, a list or a map among them, or a parameter bound to one. */
        private fun present(expression: Expression): Boolean = when (expression) {
            is Expression.Literal -> expression.value != null
            is Expression.Parameter -> parameters.value(expression.name) != null
            is Expression.ListLiteral, is Expression.MapLiteral -> true
            else -> false
        }

        /** Whether [expression] is a number, a text or a truth value the statement writes, or a parameter bound to one: never null, and no list or map. */
        private fun presentScalar(expression: Expression, scope: Map<String, Value>): Boolean = present(expression) && scalar(expression, scope)

        /** Whether the value [expression] gives in [scope] is known to be no list or map: it may be null. */
        private fun scalar(expression: Expression, scope: Map<String, Value>): Boolean = when (expression) {
            is Expression.Literal, is Expression.Unary, is Expression.HasLabels, is Expression.CountStar, is Expression.PatternPredicate,
            is Expression.Exists, is Expression.Subquery, is Expression.Quantifier -> true
            is Expression.Parameter -> parameterTree(expression.name)?.isContainerNode != true
            is Expression.Variable -> scope[expression.name] is Value.Bool
            // A sum is a list where either side is, and so is `x AND true` of a list x ([foldOf]); every other operator gives a
            // number, a text, a temporal value or a truth value.
            is Expression.Binary -> foldOf(expression, scope)?.let { (side, constant) -> constant != null || scalar(side, scope) }
                ?: (expression.operator != Operator.ADD || (scalar(expression.left, scope) && scalar(expression.right, scope)))
            is Expression.Function -> expression.name.lowercase() in SCALAR_FUNCTIONS
            else -> false
        }

        /**
         * Whether the value [expression] gives in [scope] is known to hold no null in a list or a map, at any depth: see
         * [Value.Json.flat]. Read from what is written, and what [scope] holds, so it compiles nothing.
         */
        private fun flat(expression: Expression, scope: Map<String, Value>): Boolean = when (expression) {
            is Expression.Literal, is Expression.Unary, is Expression.HasLabels, is Expression.CountStar, is Expression.PatternPredicate,
            is Expression.Exists, is Expression.Subquery, is Expression.Quantifier -> true
            is Expression.Parameter -> parameterTree(expression.name)?.let(::holdsNoNull) ?: true
            is Expression.Variable -> scope[expression.name]?.let(::isFlat) ?: false
            // A property of a node or a relationship holds no null, as a graph engine stores none in a list; a parameter's map's, as it is bound.
            is Expression.Property -> (expression.subject as? Expression.Parameter)?.let { parameterTree(it.name)?.get(expression.key)?.let(::holdsNoNull) ?: true }
                ?: flat(expression.subject, scope)
            is Expression.ListLiteral -> expression.items.all { present(it) && flat(it, scope) }
            is Expression.MapLiteral -> expression.entries.all { (_, value) -> present(value) && flat(value, scope) }
            // A list and an item that may be null are a list that holds it; `x AND true` is x ([foldOf]).
            is Expression.Binary -> foldOf(expression, scope)?.let { (side, constant) -> constant != null || flat(side, scope) }
                ?: (expression.operator != Operator.ADD || (flat(expression.left, scope) && flat(expression.right, scope) &&
                    (present(expression.left) || presentScalar(expression.right, scope)) && (present(expression.right) || presentScalar(expression.left, scope))))
            is Expression.Index -> flat(expression.subject, scope)
            is Expression.Slice -> flat(expression.subject, scope)
            is Expression.Function -> expression.name.lowercase().let { name ->
                name in FLAT_FUNCTIONS || (name in CARRYING_FUNCTIONS && expression.arguments.all { flat(it, scope) })
            }
            is Expression.Case -> (expression.alternatives.map { it.second } + listOfNotNull(expression.otherwise)).all { flat(it, scope) }
            else -> false
        }

        /**
         * The class of the value [given] and its key where the store's index holds a property's class and key and they are
         * worked out here ([indexKeyStore], `IndexKey.of`): a parameter's key bound once beside it ([Parameters.derived]), a
         * literal's written as a literal, as the literal is, where Oracle takes it as one. Null where they are not worked out,
         * where the parameters are bound as one map, which has no place for the key, and where [written] is neither, as an
         * entry of a parameter that is a map.
         */
        private fun boundKey(written: Expression?, given: Any): Pair<String, String>? {
            val store = indexKeyStore ?: return null
            val key = org.drivine.cypher.store.IndexKey.of(store, CypherJson.valueToTree(given, encoder)) ?: return null
            val marker = when (written) {
                is Expression.Parameter -> parameters.derived(written.name, key.key) ?: return null
                // Written in one literal, so within the 4,000 bytes Oracle takes of one, its quotes doubled (ORA-01704,
                // drivine4j#419): a longer one is left to the SQL over the literal's JSON, which is written in pieces.
                is Expression.Literal -> textLiteralOf(key.key).takeIf {
                    org.drivine.cypher.text.JavaText.utf8(key.key).size + key.key.count { it == '\'' } <= org.drivine.cypher.store.IndexKey.SHORT_TEXT
                } ?: return null
                else -> return null
            }
            return key.kind to marker
        }

        /** The parameter [name]'s value as the JSON it is bound as; null where it is null. */
        private fun parameterTree(name: String): JsonNode? = parameterTrees.getOrPut(name) {
            CypherJson.valueToTree(parameters.value(name), encoder).takeUnless { it.isNull || it.isMissingNode }
        }

        private val parameterTrees = mutableMapOf<String, JsonNode?>()

        /**
         * The list each item an `UNWIND` reads is taken from, by the item's SQL, where the statement gives the whole of it: a
         * parameter, or a list it writes out of literals, maps, lists and parameters, as APOC's export writes its rows. What
         * [givenRowsScalar] reads.
         */
        private val unwoundGiven = mutableMapOf<String, JsonNode>()

        /** [expression] as the JSON it is, where the statement gives the whole of it ([unwoundGiven]); null where it doesn't. */
        private fun givenTree(expression: Expression): JsonNode? = when (expression) {
            is Expression.Parameter -> parameterTree(expression.name) ?: NullNode.instance
            is Expression.Literal -> CypherJson.valueToTree(expression.value, encoder)
            is Expression.ListLiteral -> JsonNodeFactory.instance.arrayNode().apply { for (item in expression.items) add(givenTree(item) ?: return null) }
            is Expression.MapLiteral -> JsonNodeFactory.instance.objectNode().apply { for ((key, value) in expression.entries) set<JsonNode>(key, givenTree(value) ?: return null) }
            else -> null
        }

        /**
         * Whether [expression] is an item unwound from a list the statement gives ([unwoundGiven]), as `id` of `UNWIND $ids AS id`,
         * a key of one, as `row.s` of `UNWIND $rows AS row`, or a key of a map at one, as `row.start._id`, at which no
         * item of the list it is bound to holds a list or a map, or a text the store's index doesn't hold ([indexHolds]): the value
         * is then no list or map, though it may be null (#617). Nor where a key is read of a list, which Neo4j refuses: Oracle's
         * path reads the key of each of its items, so `row.a.b` of `{a: [{b: [1, 2]}]}` is `[1, 2]` there.
         */
        private fun givenRowsScalar(expression: Expression, scope: Map<String, Value>): Boolean =
            givenRows(expression, scope)?.none { it != null && (it.isContainerNode || it.isTextual && !indexHolds(it.textValue()!!)) } == true

        /**
         * The value [expression] gives for each item of a list the statement gives ([unwoundGiven]), where it is such an item or a
         * key of one, or of a map at one: null where it is not, or where a key is read of a list; an item null where its key is missing.
         */
        private fun givenRows(expression: Expression, scope: Map<String, Value>, given: (String) -> JsonNode? = unwoundGiven::get): List<JsonNode?>? {
            // The keys, outermost first, down to the unwound item: `row.start._id` reads `_id` of `start`.
            val keys = ArrayDeque<String>()
            var subject = expression
            while (subject is Expression.Property) {
                keys.addFirst(subject.key)
                subject = subject.subject
            }
            if (subject !is Expression.Variable) return null
            val rows = (scope[subject.name] as? Value.Json)?.let { given(it.sql) } ?: return null
            val items = if (rows.isArray) rows.toList() else listOf(rows)
            return items.map { item -> keys.fold<String, JsonNode?>(item) { node, key -> if (node?.isArray == true) return null else node?.get(key) } }
        }

        /** Whether the JSON [node] holds no null in a list or a map, at any depth. */
        private fun holdsNoNull(node: JsonNode): Boolean = !node.isContainerNode || node.all { !it.isNull && holdsNoNull(it) }

        /**
         * [binary], an equality or an `IN`, compared item by item where its sides are lists or maps the statement writes out, `[a, b] = [c, d]`,
         * `{x: a} = {x: b}`, `x IN [a, b]`, and one of them may hold a null: each pair compared, and the comparisons taken together as SQL's
         * `AND` (`OR` for an `IN`) takes them, which is as Cypher takes them: false where one is false, else null where one is null. Lists of
         * different lengths, and maps of different keys, are not equal. Null where the sides are not so written, or hold no null, and so
         * compare whole, as JSON.
         */
        private fun itemwise(binary: Expression.Binary, scope: Map<String, Value>): String? {
            val (left, right) = binary.left to binary.right
            if (flat(left, scope) && flat(right, scope)) return null
            fun joined(pairs: List<Pair<Expression, Expression>>, operator: String) =
                grouped(pairs.map { (a, b) -> bool(binary(Expression.Binary(Operator.EQUALS, a, b), scope)) }, operator)
            return when {
                // The item compiled once, and compared with each of the list's. A null the list writes makes its comparison null
                // whatever the value, so the nulls are one null term. A value that compares as JSON is tested at once, as [membership]
                // tests it against a list, against the items that are constants holding no null, where there are two or more: written
                // one by one, a long list of mixed kinds compiled to megabytes on Oracle (#360). A value that may hold a null is tested
                // against the texts, numbers and truth values apart, as one that holds none, which none of them is equal to but for a
                // null; and against the lists and maps as membership tests such a value, item by item where it holds a null.
                binary.operator == Operator.IN -> (right as? Expression.ListLiteral)?.takeIf { it.items.isNotEmpty() }?.let { list ->
                    val item = expression(left, scope)
                    val (nulls, items) = list.items.partition { it is Expression.Literal && it.value == null }
                    val (constants, others) = items.partition { plainJson(item) && constant(it) }
                        .let { (constants, others) -> if (constants.size > 1) constants to others else emptyList<Expression>() to items }
                    val (scalars, containers) = if (isFlat(item)) constants to emptyList()
                        else constants.partition { it !is Expression.ListLiteral && it !is Expression.MapLiteral }
                    val within = listOf(scalars to (item as? Value.Json)?.copy(flat = true), containers to item).filter { it.first.isNotEmpty() }
                        .map { (written, value) ->
                            val listed = Expression.ListLiteral(written)
                            membership(Expression.Binary(Operator.IN, left, listed), requireNotNull(value), expression(listed, scope), scope, false)
                        }
                    val compared = others.map { listed ->
                        val equals = Expression.Binary(Operator.EQUALS, left, listed)
                        val (l, r) = compared(item, expression(listed, scope), equals)
                        equality(l, r, listed, plain(left, listed, l, r, scope), stored(left, scope), leftWritten = left)
                    }
                    val terms = within + compared
                    // A null beside other terms takes its kind from them; alone, it is given one, as Postgres can't make a bare NULL JSON.
                    when {
                        nulls.isEmpty() -> grouped(terms, "OR")
                        terms.isEmpty() -> NO_TRUTH
                        else -> grouped(terms + "NULL", "OR")
                    }
                }
                left is Expression.ListLiteral && right is Expression.ListLiteral ->
                    if (left.items.size != right.items.size) "FALSE" else joined(left.items.zip(right.items), "AND")
                left is Expression.MapLiteral && right is Expression.MapLiteral -> {
                    val (l, r) = left.entries.toMap() to right.entries.toMap()
                    if (l.keys != r.keys) "FALSE" else joined(l.map { (key, value) -> value to r.getValue(key) }, "AND")
                }
                else -> null
            }
        }

        /**
         * An equality of [left] and [right], the sides of [binary], maps the statement writes out with the same keys, where at a key one
         * side's entry is of a temporal kind ([Value.Json.entries]: a constructor's, or a parameter given one) and the other's is known to
         * be no temporal value and no map, a value written or given as a parameter (a text, a number, a truth value or a list): each pair of entries compared, as [itemwise]
         * compares them, so a temporal entry is equal to no text that spells it, as in Cypher (drivine4j#779). Not beside a map, which a
         * temporal value as a map of its kind might be equal to. Null where the sides are no such maps, and compare whole, as JSON.
         */
        private fun entrywise(binary: Expression.Binary, left: Value, right: Value, scope: Map<String, Value>): String? {
            val l = (binary.left as? Expression.MapLiteral)?.entries?.toMap() ?: return null
            val r = (binary.right as? Expression.MapLiteral)?.entries?.toMap() ?: return null
            if (l.keys != r.keys) return null
            val (kindsOfL, kindsOfR) = (left as? Value.Json)?.entries.orEmpty() to (right as? Value.Json)?.entries.orEmpty()
            fun untemporalEntry(entry: Expression) =
                entry is Expression.Literal && entry.value != null || entry is Expression.Parameter && given(entry).let { untemporalGiven(it) && it !is Map<*, *> }
            val apart = l.keys.any { key ->
                kindsOfL[key] != null && kindsOfR[key] == null && untemporalEntry(r.getValue(key)) ||
                    kindsOfR[key] != null && kindsOfL[key] == null && untemporalEntry(l.getValue(key))
            }
            if (!apart) return null
            return grouped(l.map { (key, value) -> bool(binary(Expression.Binary(Operator.EQUALS, value, r.getValue(key)), scope)) }, "AND")
        }

        /**
         * Whether [value] compares as its JSON, as [membership] compares a value with a list's items: no node, relationship or
         * value that holds one, which compares by identity, and no temporal value, which compares by its kind. One that may hold
         * a null [membership] compares as [equality] does, null where an item is equal but for the null.
         */
        private fun plainJson(value: Value): Boolean =
            value is Value.Json && value.identity == null && !holdsTemporals(value) && value.temporal == null

        /** How many list or map literals are being compiled around the expression compiled: one within them is bound by none. */
        private var literalsAround = 0

        /**
         * [compiled], the list or map literal [expression] as it compiles; but where it is one of the statement's
         * [boundLiterals], and no literal is compiled around it, its SQL is a parameter bound to its value
         * ([Parameters.literal]), and what the compile knows of it, its items' kinds and that it is a list, is kept. Nothing
         * compiled within a literal is bound on its own. Nor in a body that reads its parameters from a map it is given
         * (Oracle's `reduce()` step, a function the query declares), which reads no bind.
         */
        private fun literal(expression: Expression, compiled: () -> Value): Value {
            val bound = literalsAround == 0 && givenParameters == null && expression in boundLiterals
            literalsAround++
            val written = try { compiled() } finally { literalsAround-- }
            if (!bound || written !is Value.Json || written.inflightItems != null || written.identity != null || written.temporals) return written
            val sql = parameters.literal(constantValue(expression))
            return written.copy(sql = sql, ordered = written.ordered && (!procedural || procedureLiteralsOrdered))
        }

        /**
         * Whether [expression] is a constant that holds no null: a number, a text or a truth value the statement writes, a
         * negated number, or a list or a map of such. As JSON, it is equal to a value that holds no null where Cypher finds them equal.
         */
        private fun constant(expression: Expression): Boolean = when (expression) {
            is Expression.Literal -> expression.value != null
            is Expression.Unary -> expression.operator == Expression.Unary.Operator.NEGATE && (expression.operand as? Expression.Literal)?.value is Number
            is Expression.ListLiteral -> expression.items.all(::constant)
            is Expression.MapLiteral -> expression.entries.all { constant(it.second) }
            else -> false
        }

        /**
         * The conditions [terms] joined by [operator], in parentheses. SQLite reads `a OR b OR c` as an expression as deep as it
         * is long, and refuses one deeper than 1,000 (#332): past [MOST_ARGUMENTS] terms, each run of them is joined in
         * parentheses of its own, and the runs joined so in turn.
         */
        private fun grouped(terms: List<String>, operator: String): String =
            if (terms.size <= MOST_ARGUMENTS) terms.joinToString(" $operator ", "(", ")")
            else grouped(terms.chunked(MOST_ARGUMENTS) { grouped(it, operator) }, operator)

        /**
         * An equality of [left] and [right], written as [leftWritten] and [rightWritten], where one is a parameter bound to a list
         * that holds a null, lists within it among its items and no map: the other compared with it item by item, each item
         * as the statement is compiled with it, as [itemwise] compares a list written out, so no store walks the two. Null
         * where neither is such a parameter, or the store's own comparison compares a null as Cypher does. Nor where an item is
         * too long to write in the statement (see [short]): such a list is walked as any other.
         */
        private fun givenItemwise(leftWritten: Expression, left: Value, rightWritten: Expression, right: Value): String? {
            if (holdsNull("x") == null) return null
            fun given(expression: Expression) = (expression as? Expression.Parameter)?.let { parameterTree(it.name) }
                ?.takeIf { it.isArray && !holdsNoNull(it) && arrays(it) && short(it) }
            fun other(value: Value) = (value as? Value.Json)?.takeIf { it.identity == null && it.temporal == null }
            // A list of temporal values beside given texts: each of its items as a map of its kind, as [kindedItems] has it.
            val kinded = kindedItems(left, leftWritten, right, rightWritten)
            given(rightWritten)?.let { list -> other(left)?.let { return itemsEqual(comparable(kinded?.first as? Value.Json ?: it), list) } }
            given(leftWritten)?.let { list -> other(right)?.let { return itemsEqual(comparable(kinded?.second as? Value.Json ?: it), list) } }
            return null
        }

        /** Whether the JSON [node] holds no map, at any depth. */
        private fun arrays(node: JsonNode): Boolean = !node.isObject && (!node.isArray || node.all(::arrays))

        /**
         * Whether each text, number and truth value the JSON [node], a list that holds no map, holds is short enough to write in
         * the statement: see [LITERAL_BYTES].
         */
        private fun short(node: JsonNode): Boolean =
            if (node.isArray) node.all(::short)
            else org.drivine.cypher.text.JavaText.utf8(CypherJson.writeValueAsString(scalarOf(node), encoder = encoder)).size <= LITERAL_BYTES

        /**
         * Whether the JSON value [json] is equal to [given], a list that may hold a null and lists, as Cypher compares them: the
         * same length, and each item equal, false where one is not, else null where one is null. A text, a number or a truth value
         * is compared as JSON.
         */
        private fun itemsEqual(json: String, given: JsonNode): String = shared(json) { (x) ->
            if (!given.isArray) return@shared "CASE WHEN NOT ${isJsonNull(x)} THEN ${jsonEquals(x, literalJson(scalarOf(given)))} END"
            val checks = given.withIndex().filter { !it.value.isNull }.map { (i, item) -> itemsEqual(itemAt(x, i), item) }
            val nulls = given.any { it.isNull }
            // A null item makes the whole null where every other item is equal.
            val items = when {
                !nulls -> if (checks.isEmpty()) "TRUE" else checks.joinToString(" AND ", "(", ")")
                checks.isEmpty() -> "NULL"
                else -> "CASE WHEN NOT ${checks.joinToString(" AND ", "(", ")")} THEN FALSE END"
            }
            // Its size read only of a list, in the order a CASE reads its conditions.
            "CASE WHEN ${isJsonNull(x)} THEN NULL WHEN ${typeOf(x)} <> 'array' THEN FALSE WHEN ${listSize(x)} <> ${given.size()} THEN FALSE ELSE $items END"
        }

        /** The text, the number or the truth value [node] holds, as the statement would write it. */
        private fun scalarOf(node: JsonNode): Any? = when {
            node.isTextual -> node.textValue()
            node.isBoolean -> node.booleanValue()
            // A whole number past a long's range is written whole, not as its low 64 bits (#462).
            node is BigIntegerNode -> node.value
            node.isIntegralNumber -> node.longValue()
            node.isNumber -> node.doubleValue()
            else -> null
        }

        /**
         * `x IN list`, of [left] and [right], the sides of [binary], as Cypher has it: null where the list is null; else true where an item is
         * equal to the value, else null where a comparison with one is null (the value is null, an item is, or holds a null where the value
         * holds another), else false. A value that holds no null, in a list that holds none, is in it where an item is equal to it;
         * read by a `WHERE` for its truth alone ([filter]), it is not in it where it is null, as before. Where it is moreover one of
         * the conditions joined by `AND` that a row must pass ([conjunct]), a list a `WITH` of one row binds is read again from that
         * `WITH` ([rereadsOneRowLists]).
         */
        private fun membership(binary: Expression.Binary, left: Value, right: Value, scope: Map<String, Value>, filter: Boolean, conjunct: Boolean = false): String {
            // A node or a relationship is in a list of them where its id is.
            val id = when {
                right !is Value.Entities -> null
                left is Value.Node && !right.relationships -> scalar(left.nid)
                left is Value.Relationship && right.relationships -> scalar(left.eid)
                else -> null
            }
            val identities = (left as? Value.Json)?.identity != null || (right as? Value.Json)?.identity != null
            val list = when {
                id != null -> (right as Value.Entities).ids
                // A map or a list that holds a node or a relationship is in a list where an item holds the same, by identity.
                identities -> identified(right)
                else -> comparable(json(right))
            }
            val x = when {
                id != null -> id
                identities -> identified(left)
                else -> comparable(json(left))
            }
            val equals: (String, String) -> String = if (identities) ::identityEquals else ::jsonEquals
            val items = if (id == null && !identities) givenItems(binary.right) else null
            // Where the store tests the value alone beside such items (see givenItemsTest), it is tested once, beside the EXISTS,
            // and not in each item's comparison, which is then the store's givenItemMatches.
            val test = items?.let(::givenItemsTest)
            // A list written of literals, lists and maps, whose numbers the store may compare more cheaply (see writtenItemEquals).
            val written = (binary.right as? Expression.ListLiteral)?.items?.takeIf { id == null && !identities }
                ?.map { item -> if (item is Expression.Literal) item.value else if (item is Expression.ListLiteral || item is Expression.MapLiteral) emptyList<Any?>() else null }
                ?.takeIf { (binary.right as Expression.ListLiteral).items.all { it is Expression.Literal || it is Expression.ListLiteral || it is Expression.MapLiteral } }
            // The value the statement gives, not null, where it is the list's items that are read: compared as givenEquals compares it.
            val givenValue = if (id == null && !identities) (binary.left as? Expression.Parameter)?.let(::given) else null
            fun matches(item: String, value: String) = when {
                id != null -> "$item = $value"
                test != null -> givenItemMatches(item, value, items!!)
                items != null -> givenItemEquals(item, value, items)
                written != null -> writtenItemEquals(item, value, written)
                givenValue != null && value == x -> givenMemberEquals(item, value, givenValue)
                else -> equals(item, value)
            }
            /** Whether an item of the list [l], read as [i], is equal to the value [v], and [v] meets the store's test where it has one. */
            // A value of one kind, a text, a number or a truth value, read from the store or a variable bound to one, is read as a list of it,
            // as Neo4j reads it (#457): where the statement doesn't make it a list.
            val asList: (String) -> String =
                if (id == null && !isList(right) && (binary.right is Expression.Property || binary.right is Expression.Variable)) { l -> oneAsList(rowItems(right, l)) }
                else { l -> rowItems(right, l) }
            fun found(l: String, v: String, i: String): String {
                val exists = "EXISTS (${predicateQuery("SELECT 1 FROM ${elementsOf(right, asList(l), i)} WHERE ${matches(item(i), v)}")})"
                return test?.let { "(${it(v)} AND $exists)" } ?: exists
            }
            val within = isFlat(right)
            // A node, a relationship or a value of one kind holds no null; nor does an item of a list that holds none.
            val whole = id != null || scalar(binary.left, scope) || isFlat(left)
            val given = (binary.right as? Expression.Parameter)?.let { parameterTree(it.name) }
            val filled = (binary.right as? Expression.ListLiteral)?.items?.isNotEmpty() == true || (given != null && given.size() > 0)
            // Null and false keep no row alike, and a value that holds no null is null beside such a list only where it is null:
            // beside any list, read by a WHERE for its truth alone, it is equal as JSON only to an item Cypher finds equal.
            if (whole && (filter || (present(binary.left) && present(binary.right) && within))) {
                val i = alias("i")
                // But JSON's null is equal as JSON to an item that is, so a value that may be JSON's null (not a property read from
                // the store, which is SQL's null where it is not there) is in a list that may hold a null only where it is not null.
                val nullable = !within && id == null && !present(binary.left) && !stored(binary.left, scope) && holdsNull("x") != null
                // A list that may be JSON's null, written or a map's entry, is in nothing where it is: null, as Cypher has `x IN null` in
                // every context, so a NOT of it keeps no row either. Where the store reads its elements, Oracle read JSON's null as a
                // list of one null, equal to a null value, and kept the row; Postgres refused it as a scalar (drivine-cypher-spec#460).
                val nullList = elementsOfJsonNull && !present(binary.right) && !stored(binary.right, scope)
                fun guarded(l: String, sql: String) = if (nullList) "CASE WHEN ${isJsonNull(l)} THEN NULL ELSE $sql END" else sql
                // A list a WITH of one row binds, read again from that WITH's query apart from the row: the store joins its items to the
                // rows once, where read beside each row it unnested them again for each (see rereadsOneRowLists). The row's own list is
                // still tested for null, and the value, beside the EXISTS, not around it: a CASE around it kept Postgres from joining it.
                val stage = (right as? Value.Json)?.sql?.takeIf { conjunct && test == null && items == null && written == null && id == null && !identities && it == list }
                    ?.takeIf { binary.right is Expression.Variable && isList(right) }?.let { oneRowColumns[it] }
                if (stage != null) {
                    val w = alias("w")
                    val reread = "$w.${list.substringAfter('.')}"
                    val read = "(\n${indent(stage)}\n) $w, ${elementsOf(right, reread, i)}"
                    val exists = rereadMembership(read, item(i), x) { found(list, x, alias("i")) }
                        ?: "EXISTS (${predicateQuery("SELECT 1 FROM $read WHERE ${matches(item(i), x)}")})"
                    val guards = listOfNotNull("NOT (${isJsonNull(list)})".takeIf { nullList }, "NOT (${isJsonNull(x)})".takeIf { nullable })
                    return (guards + exists).joinToString(" AND ").let { if (guards.isEmpty()) it else "($it)" }
                }
                if (!nullable) return if (test == null && !nullList) found(list, x, i) else sharedCompared(list, x) { (l, v) -> guarded(l, found(l, v, i)) }
                return sharedCompared(list, x) { (l, v) -> guarded(l, "(${found(l, v, i)} AND NOT ${isJsonNull(v)})") }
            }
            // A value that may be null, in a list that is not and holds none: in where an item is equal, null where the value is
            // null, else not, written so the store still answers the first as it did, as a semi-join.
            if (present(binary.right) && within && whole && filled) {
                val i = alias("i")
                return sharedCompared(list, x) { (l, v) -> "(${found(l, v, i)} OR CASE WHEN NOT ${isJsonNull(v)} THEN FALSE END)" }
            }
            return sharedCompared(list, x) { (l, v) ->
                val (i, j) = alias("i") to alias("i")
                val cases = mutableListOf<String>()
                if (!present(binary.right)) cases += "WHEN ${isJsonNull(l)} THEN NULL"
                // Null is compared with each item, and is in no empty list.
                if (!present(binary.left)) cases += "WHEN ${isJsonNull(v)} THEN " +
                    if (filled) "NULL" else "CASE WHEN EXISTS (${predicateQuery("SELECT 1 FROM ${elementsOf(right, l, j)}")}) THEN NULL ELSE FALSE END"
                // Beside items the statement gives, the answer where none is equal is known here (see givenItemsDecided): a
                // stored text past 32 KB, taken out as JSON to read its nulls, closed Oracle's session (#475).
                if (items != null && givenItemsDecided) {
                    cases += "WHEN ${found(l, v, i)} THEN TRUE"
                    return@sharedCompared "CASE ${cases.joinToString(" ")} ELSE ${if (null in items) "NULL" else "FALSE"} END"
                }
                // A value that holds a null is equal to no item.
                val held = if (whole) null else holdsNull(v)
                cases += "WHEN ${held?.let { "NOT ($it) AND " }.orEmpty()}${found(l, v, i)} THEN TRUE"
                if (!(within && whole)) {
                    val k = alias("i")
                    val undecided = if (id != null) isJsonNull(item(k)) else "(${nullableEquals(item(k), v, written?.let { w -> { a: String, b: String -> writtenItemEquals(a, b, w) } } ?: equals)}) IS NULL"
                    cases += "WHEN EXISTS (${predicateQuery("SELECT 1 FROM ${elementsOf(right, l, k)} WHERE $undecided")}) THEN NULL"
                }
                "CASE ${cases.joinToString(" ")} ELSE FALSE END"
            }
        }

        /**
         * The items of the list [expression] where the statement writes or is given each, a list literal of literals and parameters,
         * or a parameter: null where it is not so given, or holds a list or a map, whose items [givenItemsTest] doesn't know, and beside
         * which [givenItemsDecided] can't decide: such an item may be null beside a value that holds a null.
         */
        private fun givenItems(expression: Expression): List<Any?>? = when (expression) {
            is Expression.ListLiteral -> expression.items.map { item ->
                when (item) {
                    is Expression.Literal -> item.value
                    is Expression.Parameter -> parameterTree(item.name)?.let { if (it.isContainerNode) return null else scalarOf(it) }
                    else -> return null
                }
            }.takeIf { values -> values.none { it is List<*> || it is Map<*, *> } }
            is Expression.Parameter -> parameterTree(expression.name)?.takeIf { it.isArray && it.none(JsonNode::isContainerNode) }?.map(::scalarOf)
            else -> null
        }

        /**
         * [value] as JSON that compares by identity: a node or a relationship as its id, under a key no property of the graph's has
         * (`" node"`, `" relationship"`), a list of them as the list of their ids, and a map or a list that holds one as its
         * [Value.Json.identity]. Null where the value holds none.
         */
        private fun identityOf(value: Value): String? = when (value) {
            is Value.Node -> "CASE WHEN ${value.nid} IS NOT NULL THEN ${comparable(Value.Json(jsonObject(listOf(" node" to scalar(value.nid))), ordered = true))} END"
            is Value.Relationship -> "CASE WHEN ${value.eid} IS NOT NULL THEN ${comparable(Value.Json(jsonObject(listOf(" relationship" to scalar(value.eid))), ordered = true))} END"
            // Each id as the node or relationship it is, so a list of them is the same as one that holds them among other values.
            is Value.Entities -> idTokens(value.ids, if (value.relationships) " relationship" else " node")
            is Value.Json -> value.identity
            else -> null
        }

        /**
         * What [take] takes of [list]'s identity, where it holds a node or a relationship by one: an item, a key's value, a slice;
         * [taken] is what it takes of the value. Taken from a node or a relationship, a property holds neither, so its identity
         * is [taken] itself. [item] says whether it takes one value, not a slice.
         */
        private fun identityOf(list: Value, taken: String, item: Boolean, take: (String) -> String): String? =
            (list as? Value.Json)?.identity?.let { identity ->
                if (!item) return@let take(identity)
                shared(identity, taken) { (i, t) ->
                    // A map's key, not a list's items' keys, as Oracle's lax path reads them.
                    "CASE WHEN ${typeOf(i)} = 'object' AND COALESCE(${propertyOf(i, " node")}, ${propertyOf(i, " relationship")}) IS NOT NULL THEN $t ELSE ${take(i)} END"
                }
            }

        /** [value] as JSON that compares by identity where it holds a node or a relationship, and as itself where it does not: see [identityOf]. */
        private fun identified(value: Value): String = identityOf(value) ?: comparable(json(value))

        /**
         * The identity of a map or a list of [values], built by [build] of each value's: see [Value.Json.identity]. Null where
         * none of them holds a node or a relationship.
         */
        private fun identityHolding(values: List<Value>, build: (List<String>) -> String): String? {
            if (values.none { identityOf(it) != null }) return null
            return comparable(Value.Json(build(values.map { identityOf(it) ?: json(it).sql }), ordered = true))
        }

        /** Whether [expression] is a value the statement gives, as [given] reads it, whatever it is: written, a parameter or a parameter's key. */
        private fun givenAsWritten(expression: Expression): Boolean = expression is Expression.Literal || expression is Expression.Parameter ||
            (expression is Expression.Property && expression.subject is Expression.Parameter)

        /**
         * Whether the statement makes [value], compiled from [expression], an integer: known as one ([Value.Json.known]), a whole
         * number it is given, or a count (`count()`, `count(*)`, `COUNT { … }`) or a size. Two such values compare as the store compares any two values, which is
         * exact for integers, where a store compares other numbers by keys of their own (see Oracle's [numberKeys]).
         */
        private fun integral(value: Value, expression: Expression): Boolean =
            (value as? Value.Json)?.let { it.known == Value.Known.INTEGER || it.integer } == true ||
                given(expression).let { it is Long || it is Int || it is Short || it is Byte } ||
                (expression is Expression.Function && expression.name.lowercase() in COUNTS) || expression is Expression.CountStar ||
                (expression is Expression.Subquery && expression.kind == Expression.Subquery.Kind.COUNT)

        /**
         * Whether the statement makes [value], compiled from [expression], no number: a text, a truth value, a list or a map, a
         * temporal value, a node or a relationship, one that holds one, a list of them, or one given so.
         */
        private fun numberless(value: Value, expression: Expression?): Boolean = value !is Value.Json ||
            value.known.let { it == Value.Known.TEXT || it == Value.Known.BOOLEAN || it == Value.Known.LIST || it == Value.Known.MAP } ||
            value.text || value.list || value.identity != null || value.temporal != null ||
            expression?.let(::given).let { it is String || it is Boolean || it is List<*> || it is Map<*, *> }

        /**
         * Whether [value] is a text, a truth value or a temporal value the statement makes or is given ([numberless]), no list,
         * and no map but a temporal value's tag, which holds texts alone.
         */
        private fun scalarKnown(value: Value, expression: Expression?): Boolean = value is Value.Json &&
            (value.known.let { it == Value.Known.TEXT || it == Value.Known.BOOLEAN } || value.text || value.temporal != null) ||
            expression?.let(::given).let { it is String || it is Boolean }

        /** The value [expression] is where the statement gives it: written, or bound to a parameter or a parameter's key; null where it is not given, or is null. */
        private fun given(expression: Expression): Any? = when (expression) {
            is Expression.Literal -> expression.value
            is Expression.Parameter -> parameters.value(expression.name)
            is Expression.Property -> (expression.subject as? Expression.Parameter)?.let { (parameters.value(it.name) as? Map<*, *>)?.get(expression.key) }
            else -> null
        }

        private fun unary(unary: Expression.Unary, scope: Map<String, Value>): Value {
            if (unary.operator == Expression.Unary.Operator.NOT) requireCondition(unary.operand, scope, "NOT")
            val operand = expression(unary.operand, scope)
            return when (unary.operator) {
                Expression.Unary.Operator.NOT -> Value.Bool("(NOT (${bool(operand, stored(unary.operand, scope))}))")
                // Taken from 0, so a floating-point number stays one where the store keeps the kind apart.
                // In a statement that writes, a value only the row tells is no number fails it, a duration too, as in Neo4j (drivine4j#420).
                Expression.Unary.Operator.NEGATE -> comparable(json(operand)).let { read ->
                    Value.Json(numbersTested("-", listOf(Triple(operand, unary.operand, read)), scope, shared(read) { (x) -> arithmetic(literalJson(0L), x, "-") }))
                }
                Expression.Unary.Operator.IS_NULL -> Value.Bool("(${isNull(operand)})")
                Expression.Unary.Operator.IS_NOT_NULL -> Value.Bool("(NOT ${isNull(operand)})")
            }
        }

        private fun isNull(value: Value): String = when (value) {
            is Value.Entities -> "${value.ids} IS NULL"
            is Value.Node -> "${value.nid} IS NULL"
            is Value.Relationship -> "${value.eid} IS NULL"
            is Value.Bool -> "(${value.sql}) IS NULL"
            is Value.Path -> "${value.nids} IS NULL"
            // A property stored as JSON's null is no property, as on a graph engine.
            is Value.Json -> isJsonNull(comparable(value))
        }

        private fun case(case: Expression.Case, scope: Map<String, Value>): Value {
            val subject = case.subject?.let { expression(it, scope) }
            // In a statement that writes, a test of a kind in a result or a condition is of the rows it is reached for (#493).
            val resultsReached = (case.alternatives.map { it.second } + listOfNotNull(case.otherwise)).map { lazily { it to expression(it, scope) } }
            val results = resultsReached.map { it.first }
            val conditionsReached = case.alternatives.map { (key, _) ->
                lazily {
                    if (subject != null) expression(key, scope).let { value ->
                        equality(subject, value, plain = plain(case.subject!!, key, subject, value, scope), leftWritten = case.subject, rightWritten = key)
                    }
                    else conditionOf(key, scope)
                }
            }
            val conditions = conditionsReached.map { it.first }
            // Where tests are gathered alone: a statement that only reads works out none of it.
            if (kindErrors != null) {
                fun before(i: Int) = conditions.take(i).map(::untrue).ifEmpty { listOf("1 = 1") }.joinToString(" AND ")
                conditionsReached.forEachIndexed { i, (_, reached) -> reached(before(i)) }
                resultsReached.forEachIndexed { i, (_, reached) -> reached(if (i < conditions.size) "${before(i)} AND ${truly(conditions[i])}" else before(conditions.size)) }
            }
            fun written(value: (Value) -> String): String {
                val alternatives = conditions.zip(results).joinToString(" ") { (condition, result) -> "WHEN $condition THEN ${value(result.second)}" }
                val otherwise = case.otherwise?.let { " ELSE ${value(results.last().second)}" }.orEmpty()
                return "CASE $alternatives$otherwise END"
            }
            // Where a result holds a node or a relationship, the CASE holds it by identity too.
            val identity = if (results.any { identityOf(it.second) != null }) written(::identified) else null
            // On Oracle a list of nodes or relationships, read from their rows in a subquery, beside a result that reads the row, as
            // `CASE WHEN … THEN [r] ELSE [m.title] END`, closes the session (ORA-03113): its results are worked out in a subquery first.
            // Not a CASE that reads an aggregate, which the subquery would aggregate again, over its one row.
            val sql = if (aggregatesCaseSubqueries || results.none { it.second is Value.Entities } || contains(case, ::isAggregate)) written { comparable(json(it)) } else {
                val values = results.map { comparable(json(it.second)) }
                bound(*values.toTypedArray()) { bound ->
                    val byResult = results.map { it.second }.zip(bound).toMap()
                    written { byResult.getValue(it) }
                }
            }
            return Value.Json(
                sql, temporal = kindOf(results), anyTyped = results.any { (written, value) -> written == Expression.Literal(null) || itemAnyTyped(value) }, items = itemKindOf(results), identity = identity, temporals = results.any { hasTemporals(it.second) },
                list = results.all { isList(it.second) }, itemLists = results.all { holdsLists(it.second) },
                text = results.all { isText(it.second) }, texts = results.all { holdsTexts(it.second) }, jsonNull = results.any { mayBeJsonNull(it.second) },
            )
        }

        /**
         * An argument of `coalesce()`, [value] as compiled from [argument], null where it is JSON's null: a property of a node
         * or a relationship a variable names as [coalescedProperty] reads it, which on Oracle reads a long text through its
         * text (#459).
         */
        private fun coalesced(argument: Expression, value: Value, scope: Map<String, Value>): String {
            if (argument is Expression.Property && argument.subject is Expression.Variable) when (val subject = scope[argument.subject.name]) {
                is Value.Node -> if (argument.key != Stamps.PROPERTY) return readOfDeleted(subject, coalescedProperty(subject.props, argument.key))
                is Value.Relationship -> return readOfDeleted(subject, coalescedProperty(subject.props, argument.key))
                else -> {}
            }
            return nullIfJsonNull(comparable(json(value)))
        }

        /** Whether [value] may be JSON's null: see [Value.Json.jsonNull]. */
        private fun mayBeJsonNull(value: Value) = (value as? Value.Json)?.jsonNull == true

        private fun function(function: Expression.Function, scope: Map<String, Value>): Value {
            // A collect() that is an item, or a member of one, reads its argument as [member] reads one (see [routes]).
            val routed = routes(function) && membersRouted()
            // In a statement that writes, a test of a kind in an argument of coalesce() is of the rows it is reached for: where each
            // before it is null (#493).
            val coalescing = function.name.lowercase() == "coalesce"
            val reachedArguments = mutableListOf<(String) -> Unit>()
            val outerCounted = countedComprehension
            countedComprehension = function.arguments.singleOrNull()?.takeIf { function.name.lowercase() == "size" } as? Expression.PatternComprehension
            val arguments = try {
                function.arguments.map { if (coalescing) lazily { member(it, scope, routed) }.let { (value, reached) -> reachedArguments += reached; value } else member(it, scope, routed) }
            } finally {
                countedComprehension = outerCounted
            }
            fun one(): Value = arguments.singleOrNull() ?: throw CompilerException("${function.name}() takes one argument.")
            val distinct = if (function.distinct) "DISTINCT " else ""
            return when (val name = function.name.lowercase()) {
                "properties" -> when (val subject = one()) {
                    is Value.Node, is Value.Relationship -> json(subject)
                    else -> subject.also { requireKind(it, Value.Known.MAP) { kind -> "properties() takes a node, a relationship or a map, not $kind, as in Neo4j." } }
                }
                "labels" -> (one() as? Value.Node)?.let { Value.Json(readOfDeleted(it, it.labels)) } ?: throw CompilerException("labels() takes a node.")
                "type" -> (one() as? Value.Relationship)?.let { Value.Json(scalar(it.type), text = true) } ?: throw CompilerException("type() takes a relationship.")
                "id", "elementid" -> when (val subject = one()) {
                    is Value.Node -> Value.Json(scalar(subject.nid), integer = true)
                    is Value.Relationship -> Value.Json(scalar(subject.eid), integer = true)
                    else -> throw CompilerException("${function.name}() takes a node or a relationship.")
                }
                "length" -> (one() as? Value.Path)?.let { Value.Json(idCount(it.eids)) } ?: throw CompilerException("length() takes a path.")
                "nodes" -> (one() as? Value.Path)?.let { nodeList(it.nids) } ?: throw CompilerException("nodes() takes a path.")
                "relationships" -> (one() as? Value.Path)?.let { relationshipList(it.eids) } ?: throw CompilerException("relationships() takes a path.")
                // Of one argument, that argument alone, read as COALESCE reads it: Oracle and SQLite take no COALESCE of one (drivine4j#530).
                "coalesce" -> Value.Json(
                    function.arguments.zip(arguments).map { (argument, value) -> coalesced(argument, value, scope) }
                        .also { if (it.isEmpty()) throw CompilerException("coalesce() takes at least one argument.") }
                        .also { read -> if (kindErrors != null) reachedArguments.forEachIndexed { i, reached -> reached(read.take(i).joinToString(" AND ") { "$it IS NULL" }.ifEmpty { "1 = 1" }) } }
                        .let { read -> read.singleOrNull() ?: "COALESCE(${read.joinToString(", ")})" },
                    temporal = kindOf(function.arguments.zip(arguments)), anyTyped = function.arguments.any { it == Expression.Literal(null) } || arguments.any(::itemAnyTyped),
                    // A list of one kind where each is, or is null or an empty list written, as `coalesce(l, [])`: so Oracle reads its items
                    // by their places, as it reads l's (#347).
                    items = listKindOf(function.arguments.zip(arguments), ::itemsOf), itemItems = listKindOf(function.arguments.zip(arguments), ::itemItemsOf),
                    temporals = arguments.any(::hasTemporals),
                    text = arguments.all(::isText), texts = arguments.all(::holdsTexts),
                )
                "count" -> Value.Json(scalar(counted(one(), function.distinct)))
                // collect(DISTINCT …) is collected in a WITH of its own, then kept once each: see aggregatesFirst.
                "collect" -> if (function.distinct) error("collect(DISTINCT …) is gathered by aggregatesFirst") else when (val gathered = one()) {
                    // Nodes or relationships are gathered as their ids, so a list of them is still of them.
                    is Value.Node -> Value.Entities(gatheredIds("CASE WHEN ${gathered.nid} IS NOT NULL THEN ${scalar(gathered.nid)} END"), false, collected(gathered))
                    is Value.Relationship -> Value.Entities(gatheredIds("CASE WHEN ${gathered.eid} IS NOT NULL THEN ${scalar(gathered.eid)} END"), true, collected(gathered))
                    // What holds a node or a relationship, a map or a list of them, is gathered beside its identity too.
                    else -> Value.Json(
                        collected(gathered), ordered = true, items = (gathered as? Value.Json)?.temporal, anyTyped = itemAnyTyped(gathered), itemItems = itemsOf(gathered),
                        itemsKnown = listItems(function, scope),
                        itemEntries = (gathered as? Value.Json)?.entries, list = true,
                        itemLists = isList(gathered), texts = isText(gathered), temporals = hasTemporals(gathered),
                        identity = identityOf(gathered)?.let { comparable(Value.Json(collect(it, rowOrder), ordered = true)) },
                    )
                }
                DISTINCT_ITEMS -> when (val list = one()) {
                    // Nodes or relationships once each by their ids, not their properties.
                    is Value.Entities -> Value.Entities(comparable(Value.Json(distinctItems(list.ids), ordered = true)), list.relationships)
                    // What holds a node or a relationship once each by its identity, not its properties.
                    is Value.Json -> list.identity?.let { identity ->
                        Value.Json(
                            firstOfEach(comparable(list), identity), ordered = true, items = list.items, anyTyped = list.anyTyped, identity = comparable(Value.Json(distinctItems(identity), ordered = true)),
                            itemItems = list.itemItems, list = true, itemLists = list.itemLists, texts = list.texts, temporals = list.temporals,
                        )
                    } ?: Value.Json(
                        distinctItems(comparable(list), temporal = holdsTemporals(list), numbers = mayHoldNumbers(list), containers = mayHoldContainers(list)), ordered = true, items = list.items, anyTyped = list.anyTyped, itemItems = list.itemItems, list = true, itemLists = list.itemLists,
                        texts = list.texts, temporals = list.temporals,
                    )
                    else -> Value.Json(distinctItems(comparable(json(list))), ordered = true)
                }
                "sum", "avg" -> {
                    val written = function.arguments.single()
                    val raw = one()
                    // Neo4j sums and averages integers, floats and durations alone, nulls passed by; a store's sum adds the numbers
                    // alone, so it gave 0 or null where an item was any other (#281). A kind the statement knows is refused as it
                    // compiles, a duration as not yet worked out (#282); one it leaves open is tested as it runs.
                    refusedSum(name, raw, written, scope)?.let { throw CompilerException(it) }
                    val value = json(raw)
                    val items = comparable(value)
                    val aggregate = if (name == "sum") sum(items, distinct) else avg(items, distinct)
                    Value.Json(if (summedNumber(value, written, scope)) aggregate else ofNumbers(items, aggregate))
                }
                // Temporal values by their tags' sort keys, a zoned one as the moment it is, then its offset, and lists of them item by
                // item so; of a temporal kind,
                // still of it, and a list of the kinds of list it was. A list the statement makes item by item, as an ORDER BY sorts it: a store's
                // JSON may put the shorter list first.
                "min", "max" -> {
                    val value = json(one())
                    val key = value.temporal?.let { if (it == Temporal.DURATION) tagTextOf(value) else tagKeyOf(value) }
                        ?: value.items?.takeIf { it != Temporal.DURATION && value.list }?.let { momentsKey(comparable(value), it) }
                        ?: value.itemItems?.takeIf { it != Temporal.DURATION && value.itemLists }?.let { momentsKey(comparable(value), it, depth = 2) }
                        ?: if (extremesByListKey && isList(one())) listSortKey(comparable(value)) else null
                    Value.Json(
                        extreme(comparable(value), min = name == "min", key = key), temporal = value.temporal, anyTyped = value.anyTyped, items = value.items, itemItems = value.itemItems,
                        list = value.list, itemLists = value.itemLists, text = isText(value), temporals = value.temporals,
                    )
                }
                "range" -> {
                    if (arguments.size !in 2..3) throw CompilerException("range() takes a start, an end and a step.")
                    arguments.forEach { requireKind(it, Value.Known.INTEGER) { kind -> "range() takes integers, not $kind, as in Neo4j." } }
                    // A step written or given as 0 would never reach the end.
                    if (function.arguments.getOrNull(2)?.let(::known).let { it is Long && it == 0L || it is Int && it == 0 }) {
                        throw CompilerException("range() takes a step other than 0, as in Neo4j.")
                    }
                    val (from, to) = arguments.map { number(comparable(json(it))) }
                    Value.Json(range(from, to, arguments.getOrNull(2)?.let { number(comparable(json(it))) } ?: "1"), list = true)
                }
                "split" -> {
                    if (arguments.size != 2) throw CompilerException("split() takes a text and a separator.")
                    // An empty text is one empty text, as in Cypher; split by an empty separator, it isn't (#416).
                    Value.Json(madeText(*arguments.map { comparable(json(it)) }.toTypedArray(), empty = listOf(""), whereFirstEmpty = true,
                        whereSecondEmpty = { texts: List<String> -> characters(texts[0]) }.takeUnless { (given(function.arguments[1]) as? String).orEmpty().isNotEmpty() }) { (text, separator) -> split(text, separator) }, list = true, texts = true)
                }
                "reverse" -> Value.Json(shared(comparable(json(one()))) { (x) ->
                    val e = alias("e")
                    "CASE ${reversedKind(x)} WHEN 'string' THEN ${madeText(x) { (t) -> reversedText(t) }} " +
                        "WHEN 'array' THEN (SELECT ${comparable(Value.Json(aggregateList(item(e), "${itemNo(e)} DESC"), ordered = true))} FROM ${elementsOf(one(), x, e)}) END"
                }, items = itemsOf(one()), anyTyped = itemAnyTyped(one()), itemItems = itemItemsOf(one()), list = isList(one()), itemLists = holdsLists(one()), text = isText(one()), texts = holdsTexts(one()),
                    temporals = holdsTemporals(one()))
                "tail" -> Value.Json(shared(comparable(json(one()))) { (x) ->
                    val e = alias("e")
                    "CASE WHEN ${typeOf(x)} = 'array' THEN (SELECT ${comparable(Value.Json(aggregateList(item(e), itemNo(e)), ordered = true))} FROM ${elementsOf(one(), x, e)} WHERE ${itemNo(e)} > 1) END"
                }, items = itemsOf(one()), anyTyped = itemAnyTyped(one()), itemItems = itemItemsOf(one()), list = isList(one()), itemLists = holdsLists(one()), texts = holdsTexts(one()),
                    temporals = holdsTemporals(one()))
                // A text is read as Cypher reads it, its case and the spaces around it aside; a number is true but for 0.
                "toboolean" -> {
                    conversionOfEntity(function, one())
                    // Neo4j takes a truth value, an integer or a text, and refuses another kind it knows (#420).
                    val (taken, nouns) = CONVERTED_KINDS.getValue(name)
                    function.arguments.singleOrNull()?.let { givenKind(it, scope) }?.takeIf { it !in taken }?.let { kind ->
                        throw CompilerException("toBoolean() takes $nouns, not ${kind.noun}, as in Neo4j.")
                    }
                    val read = comparable(json(one()))
                    val made = shared(read) { (x) ->
                    "CASE WHEN ${typeOf(x)} = 'boolean' THEN $x " +
                        "WHEN ${typeOf(x)} = 'number' THEN CASE WHEN ${number(x)} = 0 THEN ${literalJson(false)} ELSE ${literalJson(true)} END " +
                        "WHEN LOWER(TRIM(${text(x)})) = 'true' THEN ${literalJson(true)} WHEN LOWER(TRIM(${text(x)})) = 'false' THEN ${literalJson(false)} END"
                    }
                    // In a statement that writes, a value only the row tells is a float, a list or a map fails it, as in Neo4j (drivine4j#420).
                    Value.Json(function.arguments.singleOrNull()?.let { conversionTested(name, one(), it, read, scope, made) } ?: made)
                }
                "isempty" -> Value.Json(shared(comparable(json(one()))) { (x) ->
                    val size = function("size", x)!!
                    boolJson("CASE WHEN ${typeOf(x)} = 'object' THEN ${jsonEquals(x, literalJson(emptyMap<String, Any>()))} WHEN ${typeOf(x)} IN ('array', 'string') THEN ${number(size)} = 0 END")
                })
                // A float, as Cypher gives these; round as Java rounds, half up.
                // The precision is read as a whole number toward zero, as Neo4j reads it: 1.7 places is 1.
                // In a statement that writes, a value only the row tells is no number fails these, as in Neo4j (drivine-cypher-spec#607).
                "round" -> numericTested(function, arguments, scope, (arguments.firstOrNull() ?: one()).let { rounding -> infinitiesKept(rounding, { comparable(json(rounding)) }) { value ->
                    when (arguments.size) {
                        3 -> roundingMode(function.arguments[2])?.let { mode ->
                            Value.Json(scalar(float(rounded(value, arguments[1], function.arguments[1]) { n, p -> roundTo(n, p, mode) })))
                        } ?: Value.Json(literalJson(null))
                        // To 0 places Neo4j rounds as round(x) does, half toward +infinity, as Java's Math.round; to more, half away from zero.
                        2 -> Value.Json(scalar(float(rounded(value, arguments[1], function.arguments[1], { roundWhole(it) }) { n, p -> roundPlaces(n, p) })))
                        // one() fails a round() of more than three arguments, as it did before the value was bound.
                        else -> one().let { Value.Json(scalar(float(roundWhole(number(comparable(json(value))))))) }
                    }
                } }, tested = ROUND_TESTED)
                "floor", "ceil" -> numericTested(function, arguments, scope, Value.Json(scalar(float("${name.uppercase()}(${number(comparable(json(one())))})"))))
                in MATH_FUNCTIONS -> numericTested(function, arguments, scope, Value.Json(scalar(math(name, listOf(number(comparable(json(one()))))))))
                "atan2" -> if (arguments.size == 2) numericTested(function, arguments, scope, Value.Json(scalar(math(name, arguments.map { number(comparable(json(it))) }))))
                    else throw CompilerException("atan2() takes two numbers.")
                // Java's constants, which Neo4j gives, written as the floats they are.
                "e", "pi" -> if (arguments.isEmpty()) Value.Json(literalJson(if (name == "e") kotlin.math.E else kotlin.math.PI))
                    else throw CompilerException("${function.name}() takes no argument.")
                "sign" -> numericTested(function, arguments, scope, Value.Json(scalar(signOf(number(comparable(json(one())))))))
                "ltrim", "rtrim" -> Value.Json(madeText(comparable(json(one()))) { (t) -> scalar("${name.uppercase()}($t)") }, text = true)
                "randomuuid" -> if (arguments.isEmpty()) Value.Json(scalar(uuid())) else throw CompilerException("randomUUID() takes no argument.")
                // A position is counted from 0, as Cypher counts it, and SQL from 1.
                "substring" -> {
                    if (arguments.size !in 2..3) throw CompilerException("substring() takes a text, a start and a length.")
                    Value.Json(madeText(comparable(json(arguments[0])), counts = { length ->
                        listOfNotNull(countOf(function, 1, "start", arguments, length), if (arguments.size == 3) countOf(function, 2, "length", arguments, length) else null)
                    }) { read ->
                        scalar(shared(read.single()) { (text) ->
                            val start = countOf(function, 1, "start", arguments, text)
                            val length = if (arguments.size == 3) ", ${countOf(function, 2, "length", arguments, text)}" else ""
                            // The greatest start is past any text, so it is kept as it is rather than counted past Postgres's integer.
                            val position = shared(start) { (s) -> "CASE WHEN $s < $MAX_COUNT THEN $s + 1 ELSE $s END" }
                            "SUBSTR($text, $position$length)"
                        })
                    }, text = true)
                }
                "left", "right" -> {
                    if (arguments.size != 2) throw CompilerException("${function.name}() takes a text and a length.")
                    Value.Json(madeText(comparable(json(arguments[0])), counts = { listOf(countOf(function, 1, "length", arguments, it)) }) { read ->
                        scalar(shared(read.single()) { (text) ->
                            val count = countOf(function, 1, "length", arguments, text)
                            if (name == "left") "SUBSTR($text, 1, $count)" else rightText(text, count)
                        })
                    }, text = true)
                }
                "replace" -> {
                    if (arguments.size != 3) throw CompilerException("replace() takes a text, what to replace, and what with.")
                    // How long what to replace, and what with, are, in bytes, where the statement gives them.
                    val (searchBytes, replacementBytes) = function.arguments.drop(1).map { (given(it) as? String)?.let(org.drivine.cypher.text.JavaText::utf8)?.size }
                    // The empty text given is not read where [spaced] is all that is written.
                    if (searchBytes == 0) function.arguments[1].let { (it as? Expression.Property)?.subject ?: it }.let { if (it is Expression.Parameter) parameters.mayLeaveUnread(it.name) }
                    Value.Json(madeText(*arguments.map { comparable(json(it)) }.toTypedArray(), guarded = true,
                        whereSecondEmpty = { texts: List<String> -> spaced(texts[0], texts[2]) }.takeUnless { (searchBytes ?: 0) > 0 }) { (text, search, replacement) ->
                        replaced(text, search, replacement, searchBytes, replacementBytes)
                    }, text = true)
                }
                "date", "localtime", "time", "localdatetime", "datetime", "duration" -> temporal(Temporal.ofFunction(name)!!, function, arguments, scope)
                "timestamp" -> if (arguments.isEmpty()) Value.Json(scalar(temporals.field(temporals.now(Temporal.DATE_TIME), Temporal.DATE_TIME, "epochMillis")!!.sql))
                    else throw CompilerException("timestamp() takes no argument.")
                in TEMPORAL_NOW -> now(function, scope)
                in TEMPORAL_TRUNCATE -> {
                    val to = Temporal.ofFunction(name.substringBefore('.'))!!
                    if (arguments.size < 2) throw CompilerException("${function.name}() takes a unit and a value.")
                    if (arguments.size > 3) throw CompilerException("${function.name}() takes a unit, a value and a map of fields.")
                    val unit = (function.arguments[0] as? Expression.Literal)?.value as? String ?: unsupported("A truncation to a unit an expression gives")
                    val given = arguments[1] as? Value.Json ?: throw CompilerException("${function.name}() takes a unit and a value.")
                    val fields = function.arguments.getOrNull(2)?.let { truncationFields(function, unit, to, it, scope) }
                    fun cut(text: String, from: Temporal) = temporals.truncate(unit, text, from, to, fields)
                        ?: throw CompilerException("${function.name}() truncates to ${TemporalSql.UNITS.dropLast(1).joinToString(", ")} or ${TemporalSql.UNITS.last()}, not $unit.")
                    val known = given.temporal?.takeIf { it.instant }
                    if (known != null) tagged(to, cut(tagTextOf(given), known))
                    else tagged(to, shared(comparable(inFlight(given))) { (x) -> temporals.byTag(tagKind(x), tagText(x)) { from, t -> cut(t, from) } })
                }
                "duration.between", "duration.inmonths", "duration.indays", "duration.inseconds" -> {
                    if (arguments.size != 2) throw CompilerException("${function.name}() takes two temporal values.")
                    val unit = mapOf("duration.inmonths" to "months", "duration.indays" to "days", "duration.inseconds" to "seconds")[name]
                    val (from, to) = arguments.map { (it as? Value.Json) ?: throw CompilerException("${function.name}() takes two temporal values.") }
                    // A value whose kind the statement does not make is read as the kind its tag names: where neither's is known, each
                    // as its own tag's beside the other's (drivine-cypher-spec#440).
                    // Worked out by the store's function where [routesTemporalArithmetic], as a `+` or `-` is: inline, the planner
                    // costs it high enough to compile it with JIT, which took over a minute over a thousand rows (drivine-cypher-spec#448).
                    // Its body is the SQL below of two tags of kinds left open ([betweenOfTags]), which reads either side as the
                    // kind its tag names, as a side whose kind the statement knows is.
                    if (routesTemporalArithmetic && !inlineTemporalArithmetic) {
                        val operator = unit ?: TemporalArithmeticFunction.BETWEEN
                        return Value.Json(shared(comparable(inFlight(from)), comparable(inFlight(to))) { (x, y) -> storedArithmetic(operator, x, y)!! }, temporal = Temporal.DURATION)
                    }
                    val (fromKind, toKind) = listOf(from, to).map { side -> side.temporal?.takeIf { it.instant } }
                    fun v(side: Value.Json, kind: Temporal?) = if (kind != null) tagTextOf(side) else tagText(comparable(inFlight(side)))
                    val (a, b) = v(from, fromKind) to v(to, toKind)
                    val between = when {
                        fromKind != null && toKind != null -> temporals.between(a, b, fromKind, unit, toKind)
                        fromKind != null -> shared(comparable(inFlight(to))) { (y) -> temporals.byTag(tagKind(y), tagText(y)) { k, t -> temporals.between(a, t, fromKind, unit, k) } }
                        toKind != null -> shared(comparable(inFlight(from))) { (x) -> temporals.byTag(tagKind(x), tagText(x)) { k, t -> temporals.between(t, b, k, unit, toKind) } }
                        else -> shared(comparable(inFlight(to))) { (y) -> shared(comparable(inFlight(from))) { (x) -> temporals.betweenTags(tagKind(x), tagText(x), tagKind(y), tagText(y), unit) } }
                    }
                    // Known as costly where the store marks such a value: see [marksInlineTemporalArithmetic].
                    markedCostly(tagged(Temporal.DURATION, between))
                }
                else -> {
                    // A function the store has no SQL for is named before its arguments are counted.
                    if (function(name, "NULL") == null) unsupported("The function ${function.name}()")
                    if (name == "tointeger" || name == "tofloat") conversionOfEntity(function, one())
                    if (name == "tointeger") integerOfList(function, one(), scope)?.let { return it }
                    if (name == "tostring") textOfList(function, one(), scope)?.let { return it }
                    conversionOfKind(function, scope)
                    // A temporal value's text is its tag's.
                    if (name == "tostring") (one() as? Value.Json)?.takeIf { it.temporal != null }?.let { return Value.Json(scalar(tagTextOf(it)), text = true) }
                    // A function that gives a number, a text or a truth value of its argument, never the argument, reads it in flight.
                    val argument = comparable(json(one()).let { if (name in READS_IN_FLIGHT) inFlight(it) else it })
                    // An item taken from a list is of the kind its items are.
                    val taken = name == "head" || name == "last"
                    // A value known to be no temporal value, written or given, has no tag to read.
                    val readsTag = name == "tostring" && !untemporal(one(), function.arguments.singleOrNull())
                    // Of open kind, as a store's property or a variable is, a list is written as Neo4j writes one; a map too where one may be.
                    val written = function.arguments.singleOrNull()
                    val maps = name == "tostring" && written != null && openKind(one()) && mayHoldList(written, scope)
                    val open = maps || name == "tostring" && written != null && openKind(one()) && !noList(written, scope) && passesValue(written)
                    val made = shared(argument) { (x) ->
                        val worked = if (readsTag) "CASE WHEN ${tagKind(x)} IS NOT NULL THEN ${scalar(tagText(x))} ELSE ${function(name, x)!!} END" else function(name, x)!!
                        when {
                            maps -> textOfOpen(x, worked)
                            open -> "CASE WHEN ${isArray(x)} THEN ${scalar(listTextOf(x))} ELSE $worked END"
                            else -> worked
                        }
                    }
                    // In a statement that writes, a value only the row tells is of a kind the conversion doesn't take fails it, as in Neo4j (drivine4j#420).
                    val result = written?.let { conversionTested(name, one(), it, argument, scope, made) } ?: made
                    // abs() of a value only the row tells is no number fails a statement that writes, as in Neo4j (drivine-cypher-spec#607).
                    if (name == "abs") return numericTested(function, arguments, scope, Value.Json(result))
                    Value.Json(
                        result,
                        temporal = if (taken) itemsOf(one()) else null, anyTyped = taken && (itemAnyTyped(one()) || itemEntriesOf(one()) != null),
                        items = if (taken) itemItemsOf(one()) else null, entries = if (taken) itemEntriesOf(one()) else null,
                        identity = if (taken) identityOf(one(), result, true) { list -> shared(list) { (x) -> function(name, x)!! } } else null,
                        list = taken && holdsLists(one()), temporals = taken && itemTemporalsOf(one()),
                        text = if (taken) holdsTexts(one()) else name in TEXT_FUNCTIONS, jsonNull = taken && !isFlat(one()),
                    )
                }
            }
        }

        /**
         * Refuses [value], an argument, where the statement writes it as a value of a kind ([Value.Json.known]) other than
         * [allowed], with the [message] of that kind's noun, as Neo4j refuses it when it plans the statement. A value whose
         * kind the statement leaves open is compiled as before.
         */
        private fun requireKind(value: Value, allowed: Value.Known, message: (String) -> String) {
            val kind = (value as? Value.Json)?.known ?: return
            if (kind != allowed) throw CompilerException(message(kind.noun))
        }

        /**
         * Refuses `toInteger`, `toFloat` or `toBoolean` ([function]) of [value] where it is a node or a relationship, as Neo4j
         * refuses it when it plans the statement, even over no rows, naming what it takes as [CONVERTED_KINDS] does; of its
         * properties, a map, the SQL gave null (drivine4j#420).
         */
        private fun conversionOfEntity(function: Expression.Function, value: Value) {
            val entity = when (value) {
                is Value.Node -> "a node"
                is Value.Relationship -> "a relationship"
                else -> return
            }
            throw CompilerException("${function.name}() takes ${CONVERTED_KINDS.getValue(function.name.lowercase()).second}, not $entity, as in Neo4j.")
        }

        /**
         * `toInteger` of [value], the argument of [function], where the statement makes it a list ([givenKind], [isList]): a failure
         * of each row it reads, as Neo4j plans it and fails each row, where the SQL gave null (drivine4j#420); a list that is null
         * gives null. Null where its kind is left open, as for a property, which is compiled as before.
         */
        private fun integerOfList(function: Expression.Function, value: Value, scope: Map<String, Value>): Value.Json? {
            if (function.arguments.singleOrNull()?.let { givenKind(it, scope) } != Value.Known.LIST && !isList(value)) return null
            return Value.Json(shared(comparable(json(value))) { (x) -> "CASE WHEN ${typeOf(x)} = 'array' THEN ${scalar(textFailure(INTEGER_OF_LIST, typeOf(x)))} END" })
        }

        /**
         * `toString` of [value], the argument of [function], where the statement makes it a list or writes it as a map: its text as
         * Neo4j's Cypher 25 writes it, where its Cypher 5 refuses it, and so did this (drivine4j#420); a list it types as narrower
         * than `List<Any>`, of items of one kind, written, `[1, 2]`, `[1, 2.5]` or `[date(…)]`, given by a function such as `keys()`, a
         * comprehension of items of one kind or `collect()` of a property, a node or a value of one kind, or bound by a `WITH` ([listItems], [Value.Json.itemsKnown]), or a list of nodes or
         * relationships, it refuses still, and so does this (liberation-data/drivine-cypher-spec#296). Each item is written as `toString` writes it, a text without quotes, null as `null`, a list or a
         * map within as one is, the items after `, ` and each entry `key: value`, in the order of the keys ([CODE_POINT_ORDER]), as
         * Neo4j orders them: `[1, a]`, `{a: 2, b: x}` of `{b: 'x', a: 2}`. Of a
         * list that is null, null. What the text of is not known here is refused by name: a list or a map that holds a temporal
         * value, a map whose keys the statement doesn't write ([textOf]), or a map read as the statement runs, a node or a
         * relationship among items of other kinds too, which fails as it is read ([itemText]). A list given as a parameter ([givenKind]) is written item by item as it runs,
         * as Neo4j plans a parameter of any kind, and a map given as one is refused by name: both gave the store's JSON text. Null
         * where [value] is no list or map the statement makes or is given: compiled as before.
         */
        private fun textOfList(function: Expression.Function, value: Value, scope: Map<String, Value>): Value.Json? {
            val written = function.arguments.single()
            // Neo4j's Cypher 25 refuses a list it types as narrower than List<Any>, as [1, 2], collect(…) or keys(n), and takes one of many, as [1, 'a'].
            if (listItems(written, scope, value) != null) {
                throw CompilerException("${function.name}() takes a number, a text, a truth value, a temporal value, a map or a list of any items, not a list whose items are all of one kind, as in Neo4j.")
            }
            val map = written is Expression.MapLiteral || written is Expression.MapProjection
            val given = givenKind(written, scope)
            if (!isList(value) && !map && given != Value.Known.LIST) {
                if ((value as? Value.Json)?.known == Value.Known.MAP || given == Value.Known.MAP) unsupported("toString() of a map the statement doesn't write in its argument")
                return null
            }
            if (hasTemporals(value)) unsupported("toString() of a list or a map that holds a temporal value")
            constantText(written)?.let { return Value.Json(literalJson(it), text = true) }
            return Value.Json(scalar(shared(comparable(json(value))) { (x) -> "CASE WHEN ${typeOf(x)} IN ('array', 'object') THEN ${textOf(written, x, scope)} END" }), text = true)
        }

        /**
         * The text, as [textOfList] writes it, of the JSON list or map [json], not null, that [written] gives: of a list or a map the
         * statement writes, item by item, or entry by entry in the order of their keys, as [writtenText] writes each; of any other list,
         * item by item as it runs, as [itemText] writes each.
         */
        private fun textOf(written: Expression, json: String, scope: Map<String, Value>): String = constantText(written)?.let(::literal) ?: when (written) {
            is Expression.ListLiteral -> shared(json) { (x) ->
                written.items.mapIndexed { i, item -> writtenText(item, element(x, literalJson(i.toLong())), scope) }
                    .joinToString(" || ', ' || ", prefix = "'[' || ", postfix = " || ']'")
            }
            is Expression.MapLiteral -> entriesText(written.entries, json, scope)
            is Expression.MapProjection -> entriesText(
                written.elements.map { element ->
                    when (element) {
                        is Expression.MapProjection.Element.Selected -> element.key to null
                        is Expression.MapProjection.Element.Entry -> element.key to element.value
                        is Expression.MapProjection.Element.Variable -> element.name to Expression.Variable(element.name)
                        Expression.MapProjection.Element.All -> unsupported("toString() of a map projection of every property, as n {.*}")
                    }
                },
                json, scope,
            )
            else -> listTextOf(json)
        }

        /**
         * The text of the JSON map [json], not null, whose [entries] the statement writes, each its key and what gives it: in the
         * order of their keys ([CODE_POINT_ORDER]), as Neo4j writes a map, not as written.
         */
        private fun entriesText(entries: List<Pair<String, Expression?>>, json: String, scope: Map<String, Value>): String =
            if (entries.isEmpty()) literal("{}") else shared(json) { (x) ->
                entries.sortedWith(compareBy(CODE_POINT_ORDER) { it.first }).joinToString(" || ', ' || ", prefix = "'{' || ", postfix = " || '}'") { (key, item) -> "${literal("$key: ")} || ${writtenText(item, propertyOf(x, key), scope)}" }
            }

        /**
         * Whether [value] is of a kind the statement leaves open, so that it may turn out a list or a map as
         * it runs: a value read from the store, or a member of a map given or written, not one the statement makes a text, a list,
         * a temporal value or of a known kind, nor one it works out as it runs ([Value.Json.inflight], a temporal value's tag,
         * never a list). A literal or a parameter given as a number, a text or a truth value [mayHoldList] tells apart ([noList]).
         */
        private fun openKind(value: Value): Boolean = value is Value.Json && value.temporal == null && value.inflight == null &&
            !value.text && !value.list && value.known == null

        /**
         * Whether [written], of a kind the statement leaves open, may turn out a list or a map that isn't a store's property as the
         * statement runs, so that `toString()` of it tests for a map too ([textOfOpen]): a member of a map given, written or bound
         * ([holdsMap]), an item of such a map or of a list, `head()` or `last()` of such a list, or `coalesce()`, `head()`, `last()`
         * or a CASE of one or of a list. A variable alone is none: what a WITH or a RETURN binds, an aggregate among it (`count(*) AS
         * c`, read by name in an ORDER BY), keeps no kind to tell a list by. A property of a node or a relationship is none either,
         * as the store holds no map in one. `toString()` of either, of open kind, still writes a list as Neo4j writes one, by the
         * store's function ([listTextOf]), at the cost of one test of the value's kind, where the text written out where it is read
         * would cost every `toString()` of a property thousands of characters of SQL (liberation-data/drivine-cypher-spec#297,
         * #346). None is where it is known to be no list ([noList]), nor an item, `head()` or `last()` of a list whose items are
         * ([noListItems]), so `coalesce($m.n, 1)` of `{n: 1}` and `$l[0]` of `[1, 2]` keep their SQL.
         */
        private fun mayHoldList(written: Expression, scope: Map<String, Value>): Boolean = !noList(written, scope) && when (written) {
            is Expression.Property -> holdsMap(written.subject, scope)
            is Expression.Index -> (holdsMap(written.subject, scope) || written.subject is Expression.ListLiteral) && !noListItems(written.subject, scope)
            is Expression.Function -> written.name.lowercase().let { name ->
                // head() and last() of a list given or bound are read as an item of it is.
                name in LIST_PASSING && written.arguments.any {
                    (name == "coalesce" || !noListItems(it, scope)) &&
                        (knownKind(it, scope) == Value.Known.LIST || mayHoldList(it, scope) || name != "coalesce" && holdsMap(it, scope))
                }
            }
            is Expression.Case -> (written.alternatives.map { it.second } + listOfNotNull(written.otherwise))
                .any { knownKind(it, scope) == Value.Known.LIST || mayHoldList(it, scope) }
            else -> false
        }

        /**
         * Whether [written] gives a value it reads, and so may give a list of open kind as the statement runs: a property, a variable,
         * an item of a list or a map, or `coalesce()`, `head()`, `last()` or a CASE of such values. A function that works a value out,
         * `size()` say, gives none, though the statement may not know its kind.
         */
        private fun passesValue(written: Expression): Boolean = when (written) {
            is Expression.Property, is Expression.Variable, is Expression.Index -> true
            is Expression.Function -> written.name.lowercase() in LIST_PASSING && written.arguments.any(::passesValue)
            is Expression.Case -> (written.alternatives.map { it.second } + listOfNotNull(written.otherwise)).any(::passesValue)
            else -> false
        }

        /** Whether [written] is known to be no list or map: of a known kind ([knownKind]), or given ([given]) as a number, a text or a truth value. */
        private fun noList(written: Expression, scope: Map<String, Value>): Boolean =
            knownKind(written, scope).let { it != null && it != Value.Known.LIST && it != Value.Known.MAP } ||
                given(written).let { it is String || it is Number || it is Boolean }

        /**
         * Whether each item of the list [list] is known to be no list or map, or null: a list written of such items ([noList]), one
         * given as a parameter of numbers, texts and truth values, or a variable bound to a list of one such kind ([Value.Json.itemsKnown]).
         */
        private fun noListItems(list: Expression, scope: Map<String, Value>): Boolean = when (list) {
            is Expression.ListLiteral -> list.items.all { noList(it, scope) || (it is Expression.Literal && it.value == null) }
            is Expression.Parameter -> (given(list) as? List<*>)?.all { it == null || it is String || it is Number || it is Boolean } == true
            is Expression.Variable -> (scope[list.name] as? Value.Json)?.itemsKnown in setOf(Value.Items.NUMBER, Value.Items.TEXT, Value.Items.BOOLEAN)
            else -> false
        }

        /** Whether [subject] is a map, or a list, the statement writes, is given or binds, not a node or a relationship. */
        private fun holdsMap(subject: Expression, scope: Map<String, Value>): Boolean = when (subject) {
            is Expression.MapLiteral, is Expression.Parameter -> true
            is Expression.Variable -> scope[subject.name] is Value.Json
            is Expression.Property -> holdsMap(subject.subject, scope)
            else -> false
        }

        /**
         * `toString` of the JSON [x], bound once, of a kind the statement leaves open ([openKind]), whose text is [worked] where
         * it is no list or map: a list as Neo4j writes one, by the store's function ([listTextOf]), where it gave the store's JSON
         * text; a map, but for a temporal value's tag, a failure by name, as its keys aren't known here
         * (liberation-data/drivine-cypher-spec#297, #301 for the map's text). [x] is the one value [worked] reads, so a value an
         * item's name stands for is written once (#338's multiplier). The failure reads [x] as it runs, so a store that works out a
         * constant as it plans the statement, Postgres's cast of a failure's text, doesn't raise it where the value is no map.
         */
        private fun textOfOpen(x: String, worked: String): String =
            "CASE WHEN ${isArray(x)} THEN ${scalar(listTextOf(x))} WHEN ${typeOf(x)} = 'object' AND ${tagKind(x)} IS NULL " +
                "THEN ${scalar("('' || ${textFailure(TEXT_OF_MAP_HELD, "CASE WHEN ${typeOf(x)} = 'object' THEN ${literal("a map")} END")})")} ELSE $worked END"

        /**
         * The text of the JSON item [json] that [written] gives: a number, a text or a truth value written, as itself; a list or a
         * map it writes as [textOf] writes one, and null as `null`; a value it makes of one kind ([knownKind]) as that kind's text
         * alone; and anything else as [itemText] writes it, so a node or a relationship, held as its properties, a map, fails as it
         * is read. A float written is written by the store, as `toString` writes one.
         */
        private fun writtenText(written: Expression?, json: String, scope: Map<String, Value>): String {
            written?.let(::constantText)?.let { return literal(it) }
            fun orNull(x: String, text: String) = "CASE WHEN COALESCE(${typeOf(x)}, 'null') = 'null' THEN 'null' ELSE $text END"
            return when (written) {
                is Expression.ListLiteral, is Expression.MapLiteral -> textOf(written, json, scope)
                is Expression.MapProjection -> shared(json) { (x) -> orNull(x, textOf(written, x, scope)) }
                null -> itemText(json, 1)
                else -> when (knownKind(written, scope)) {
                    Value.Known.TEXT -> shared(json) { (x) -> orNull(x, wholeText(x)) }
                    Value.Known.INTEGER, Value.Known.FLOAT, Value.Known.BOOLEAN -> shared(json) { (x) -> orNull(x, text(function("tostring", x)!!)) }
                    else -> itemText(json, 1)
                }
            }
        }

        /**
         * The text [writtenText] gives of [written], where the statement writes it out of null, texts, integers and truth values
         * alone, worked out here; null where it writes anything else, a float among it, which the store writes as `toString` does.
         */
        private fun constantText(written: Expression): String? = when (written) {
            is Expression.Literal -> when (val literal = written.value) {
                null -> "null"
                is String -> literal
                is Long, is Int, is Boolean -> literal.toString()
                else -> null
            }
            is Expression.ListLiteral -> written.items.map { constantText(it) ?: return null }.joinToString(", ", "[", "]")
            is Expression.MapLiteral -> written.entries.sortedWith(compareBy(CODE_POINT_ORDER) { it.first })
                .map { (key, item) -> "$key: ${constantText(item) ?: return null}" }.joinToString(", ", "{", "}")
            else -> null
        }

        /** [failureOf] as a SQL text, of [message] and the text [what], as a text's `CASE` that tests [of] gives it. */
        private fun textFailing(message: String, what: String, of: String) = "('' || ${failureOf(message, literal(what), of)})"

        /**
         * The text of the item [json] of a list or a map read as the statement runs, [depth] lists deep: as `toString` writes a
         * number or a truth value, a text as it is, null (JSON's or a missing key) as `null`, a temporal value's tag as its text,
         * as Neo4j writes one in a list (drivine-cypher-spec#346), and a list as [listText] writes it. A map is a failure by name,
         * as its keys are not known here (#301), and so is a list deeper than [TEXT_DEPTH].
         */
        private fun itemText(json: String, depth: Int): String = shared(json) { (x) ->
            val list = if (depth < TEXT_DEPTH) listText(x, depth + 1) else textFailing(TEXT_OF_HELD, "a list $TEXT_DEPTH deep", x)
            "CASE COALESCE(${typeOf(x)}, 'null') WHEN 'null' THEN 'null' WHEN 'string' THEN ${wholeText(x)} WHEN 'array' THEN $list " +
                "WHEN 'object' THEN CASE WHEN ${tagKind(x)} IS NOT NULL THEN ${tagText(x)} ELSE ${textFailing(TEXT_OF_HELD, "a map", x)} END " +
                "ELSE ${text(function("tostring", x)!!)} END"
        }

        /**
         * The text of the JSON list [json], not null, as `toString()` writes it: by the store's function where it keeps one
         * ([storedListText]), whose body is [listText]'s, and else written out here, item by item as it runs.
         */
        fun listTextOf(json: String): String = storedListText(json) ?: listText(json, 1)

        /** [listText] of the JSON list [json], written out here: the body of the store's function ([listTextBody]). */
        fun writtenListText(json: String): String = listText(json, 1)

        /** The text of the JSON list [json], not null, read item by item as the statement runs, as [itemText] writes each. */
        private fun listText(json: String, depth: Int): String {
            val e = alias("ts")
            val joined = joinedTexts("CASE WHEN ${itemNo(e)} > 1 THEN ', ' ELSE '' END || ${itemText(item(e), depth)}", itemNo(e))
            return "(SELECT '[' || COALESCE($joined, '') || ']' FROM ${elements(json, e)})"
        }

        /**
         * The mode [mode] a `round()` names, as Java's `BigDecimal` names it, as Neo4j takes it: null where it is null, as
         * the rounding then is. Written, or a parameter's value: the SQL is worked out for the one mode.
         */
        private fun roundingMode(mode: Expression): RoundingMode? {
            if (mode !is Expression.Literal && mode !is Expression.Parameter) unsupported("A rounding mode an expression gives")
            val name = given(mode) ?: return null
            val known = RoundingMode.entries.firstOrNull { it.name == name }
                ?: throw CompilerException("round() rounds by CEILING, FLOOR, UP, DOWN, HALF_EVEN, HALF_UP, HALF_DOWN or UNNECESSARY, not ${org.drivine.cypher.text.JavaText.of(name)}.")
            // It fails where rounding would change the number, which SQL has no way to say in a query.
            if (known == RoundingMode.UNNECESSARY) unsupported("round() by UNNECESSARY")
            return known
        }

        /**
         * The start or length [what] of `substring()`, `left()` or `right()`, its argument [index], as a SQL whole number,
         * as Neo4j reads it. A float the statement writes or makes ([Value.Json.known]), even a whole one such as 2.0 or
         * `toFloat(2)`, is refused, whatever the text, as Neo4j refuses an argument it knows to be a float; one bound to a
         * parameter or read from data is cut toward zero, as Neo4j cuts it: 2.7 is 2, and -0.5 is 0. A number then below 0
         * or past 2147483647 is refused
         * where the text, [text] in SQL, is not null: when compiling, where the number and the text are given; and else
         * when the row is read, by [failure], on every store alike.
         */
        private fun countOf(function: Expression.Function, index: Int, what: String, arguments: List<Value>, text: String): String {
            val outOfRange = "${function.name}() takes a $what from 0 to $MAX_COUNT, as in Neo4j."
            val count = function.arguments[index]
            val negated = count is Expression.Unary && count.operator == Expression.Unary.Operator.NEGATE
            val written = if (negated) (count as Expression.Unary).operand else count
            val given = given(written)
            if ((arguments[index] as? Value.Json)?.known == Value.Known.FLOAT) throw CompilerException("${function.name}() takes an integer for its $what, not a float, as in Neo4j.")
            if (given is Number) {
                val cut = if (given is Long || given is Int) given.toLong() else kotlin.math.truncate(given.toDouble()).toLong()
                val whole = if (negated) -cut else cut
                if (whole in 0..MAX_COUNT) return "CAST($whole AS INTEGER)"
                val subject = function.arguments[0]
                // Where the text is given, it is null, so the function gives null, or it is refused.
                if (isGiven(subject)) {
                    if (given(subject) == null) return "CAST(NULL AS INTEGER)"
                    throw CompilerException(outOfRange)
                }
                // A failure of constants alone may be worked out before any row: this one reads the text.
                return "CASE WHEN $text IS NOT NULL THEN ${failure(outOfRange, "CASE WHEN $text IS NOT NULL THEN $whole END")} END"
            }
            // Read only beside a text that is not null, so a number past SQL's integer beside a null text is null, and a
            // constant out of range is not worked out before any row.
            return shared("CASE WHEN $text IS NOT NULL THEN ${temporalSql.trunc}(${number(comparable(json(arguments[index])))}) END") { (n) ->
                "CASE WHEN $n < 0 OR $n > $MAX_COUNT THEN ${failure(outOfRange, n)} ELSE CAST($n AS INTEGER) END"
            }
        }

        /** Whether the statement gives the value of [expression], as [given] reads it, null or not. */
        private fun isGiven(expression: Expression): Boolean =
            expression is Expression.Literal || expression is Expression.Parameter || (expression as? Expression.Property)?.subject is Expression.Parameter

        /** [value] as a whole number with its fraction cut off, toward zero, as Neo4j reads `round()`'s precision. */
        private fun truncatedWhole(value: Value): String = "CAST(${temporalSql.trunc}(${number(comparable(json(value)))}) AS INTEGER)"

        /**
         * `round()` of [value] to [precision] places, by [places] over the value as a SQL number and the precision as a whole
         * number toward zero, written in the statement as [written]: -0.5 is 0 places. Given [whole], to 0 places it rounds
         * by that instead. A precision below 0 or past [MAX_COUNT] fails, as Neo4j fails it: only on a row that rounds a
         * number by it, by [failure], on every store alike, whether it is written, negated or not, a parameter's value or
         * read from data. Neo4j reads the precision only when it rounds, so a null value rounds to null by any precision,
         * and with no row, nothing fails.
         *
         * Places known when compiling pick the rounding then, [whole] below 1 place: under an aggregate, where nothing is
         * bound, a CASE of both would write the number out in each, at each round() nested in another. Places from data
         * are told apart as the statement runs, in one CASE over the value and the places, where places out of range are
         * failed before either rounding: so the precision each rounding writes out, more than once on a store, is the places
         * alone, and the value is asked of its kind, whose test writes it out fewer times than its number does.
         */
        private fun rounded(value: Value, precision: Value, written: Expression, whole: ((String) -> String)? = null, places: (String, String) -> String): String {
            val negated = written is Expression.Unary && written.operator == Expression.Unary.Operator.NEGATE
            val given = (given(if (negated) (written as Expression.Unary).operand else written) as? Number)?.toDouble()
            if (given != null) {
                val signed = if (negated) -given else given
                val cut = kotlin.math.truncate(signed)
                // Not `cut in 0..MAX_COUNT`, which NaN fails: Neo4j casts NaN to 0 places, as Java casts it to a long.
                if (cut < 0 || cut > MAX_COUNT) {
                    val named = if (cut.isInfinite()) signed.toString() else CommonTime.exactWhole(cut)
                    return comparable(json(value)).let { x -> outOfPlaces(x, failureOf(PRECISION_OUT_OF_RANGE, literal(named), x)) }
                }
                val number = number(comparable(json(value)))
                // Not `signed < 1`, which NaN fails.
                if (whole != null && !(signed >= 1)) return whole(number)
                return places(number, if (signed.isNaN()) "CAST(0 AS INTEGER)" else truncatedWhole(precision))
            }
            return shared(comparable(json(value)), "${temporalSql.trunc}(${number(comparable(json(precision)))})") { (x, t) ->
                val toWhole = whole?.let { "WHEN $t = 0 THEN ${it(number(x))} " } ?: ""
                // Out of range, places are not cast, which Postgres's integer would fail on beside a null value.
                "CASE ${toWhole}WHEN $t NOT BETWEEN 0 AND $MAX_COUNT THEN ${outOfPlaces(x, failure(PRECISION_OUT_OF_RANGE, t))} ELSE ${places(number(x), "CAST($t AS INTEGER)")} END"
            }
        }

        /**
         * `round()` of the JSON value [x] to places out of range, which [failing] fails by name: it fails where [x] is a number,
         * and is null where it is not, as a null rounds to null by any precision in Neo4j. Places written in the statement
         * fail by [failureOf], reading [x], so that Postgres doesn't work the failure out before any row (drivine-cypher-spec#399).
         */
        private fun outOfPlaces(x: String, failing: String) = "CASE WHEN ${typeOf(x)} = 'number' THEN $failing END"

        /** The values [value] of a group, gathered as `collect` gathers them, as JSON. */
        private fun collected(value: Value) = collect(collectable(value), rowOrder)

        /** The ids [id] of a group, gathered as `collect` gathers them, as JSON that compares. */
        private fun gatheredIds(id: String) = comparable(Value.Json(collect(id, rowOrder), ordered = true))

        /**
         * `count` of [value], with [distinct] once each: a value that is NaN ([bareNaN]), equal to nothing, is counted
         * each time, beside the others once each.
         */
        private fun counted(value: Value, distinct: Boolean): String {
            val counted = countable(value)
            // Not asked of a value the statement makes of a kind that is no float, nor of a temporal value, which is none.
            // Where the store counts a number by keys of its own, as Oracle does, NaN among them.
            // A list or a map that may hold a number too, where the store keys one by them ([keysContainers]).
            if (distinct && value is Value.Json) {
                if (mayBeFloat(value)) distinctCount(identified(value), counted, container = value.known == null && groupsContainers)?.let { return it }
                else if (groupsContainers && value.mayHoldNumberWithin()) containerCount(identified(value), countViewed(counted))?.let { return it }
            }
            val nan = (value as? Value.Json)?.takeIf { distinct && mayBeFloat(it) }?.let { bareNaN(counted) }
                ?: return "count(${if (distinct) "DISTINCT " else ""}$counted)"
            // Asked as WHEN, not NOT: a store's test may be null where a value holds no NaN (SQLite's of a map without its key),
            // and such a value is counted among the others, not left out.
            return "(count(DISTINCT CASE WHEN $nan THEN NULL ELSE $counted END) + count(CASE WHEN $nan THEN 1 END))"
        }

        /**
         * A list or a map [counted] that `count(DISTINCT …)` counts by its numbers' values ([containerCount]), as `alias.v` reads it
         * of a view of its own joined beside the rows ([containerCountView]), which works its keys out once for each row; where
         * there are such rows ([countingBeside]), and it holds no subquery, as a pattern comprehension's, whose walks Oracle
         * (23.26) is known to close the session over in a source of their own (ORA-03113), as a sort's view keeps none
         * ([sortValueView]). Else [counted] as it is, its keys written out over it.
         */
        private fun countViewed(counted: String): String {
            val rows = countViewsBeside?.takeIf { !probing && !SUBQUERY.containsMatchIn(counted) } ?: return counted
            val view = alias("gk")
            val source = containerCountView(counted, view) ?: return counted
            rows.source(source)
            return "$view.v"
        }

        /**
         * Whether the list [list] `collect()` gathered may hold a number ([distinctItems]): not where the statement makes its items
         * texts, lists or temporal values, or of another kind it names ([Value.Json.itemsKnown]). Where the store keys a list or a
         * map by the numbers it holds ([keysContainers]), lists and maps may hold one, but for lists of temporal values.
         */
        private fun mayHoldNumbers(list: Value.Json) = !list.texts && (!list.itemLists || keysContainers && list.itemItems == null) && list.items == null &&
            list.itemsKnown.let { it == null || it == Value.Items.NUMBER || it == Value.Items.ONE || keysContainers && (it == Value.Items.LIST || it == Value.Items.MAP) }

        /**
         * Whether the list [list] `collect()` gathered may hold a list or a map that holds a number ([distinctItems]): where the
         * statement makes its items lists, or lists or maps, or of no kind it knows; not lists of texts or of temporal values.
         */
        private fun mayHoldContainers(list: Value.Json) = !list.texts && list.items == null && list.itemItems == null && !holdsTemporals(list) &&
            (list.itemLists || list.itemsKnown.let { it == null || it == Value.Items.ONE || it == Value.Items.LIST || it == Value.Items.MAP })

        /** Whether [value] may be a float, and so NaN: not where the statement makes it of another kind, a text, a list or a temporal value. */
        private fun mayBeFloat(value: Value.Json) =
            (value.known == null || value.known == Value.Known.FLOAT) && !value.text && !value.list && value.temporal == null

        /** What `count` counts of a value: a node by its row, anything else by its value, nulls not counted. */
        private fun countable(value: Value): String = when (value) {
            is Value.Node -> value.nid
            is Value.Relationship -> value.eid
            is Value.Path -> value.nids
            is Value.Entities -> value.ids
            // What holds a node or a relationship by its identity, so `count(DISTINCT {x: r})` counts each relationship.
            else -> nullIfJsonNull(identified(value))
        }

        /**
         * What `collect` gathers of a value: nulls are left out, as Cypher's `collect` leaves them out, JSON's null
         * among them, as a list's item or a map's entry may be.
         */
        private fun collectable(value: Value): String = when {
            value is Value.Node -> "CASE WHEN ${value.nid} IS NOT NULL THEN ${json(value).sql} END"
            value is Value.Json && !value.ordered -> nullIfJsonNull(value.sql)
            // One that keeps its keys' order and may be JSON's null, as a UNION in a CALL gives beside a list one query builds (drivine4j#516).
            value is Value.Json && value.jsonNull -> "CASE WHEN NOT ${isJsonNull(comparable(value))} THEN ${value.sql} END"
            else -> json(value).sql
        }

        // ----- Conversions -----

        /** A value as JSON, for a projection or a comparison. A node is its properties, its stamp among them, as drivine gives a node. */
        fun json(value: Value): Value.Json = when (value) {
            // A value carried with its number keys: the store reads them, not its column (see carriedKeys).
            is Value.Json -> value.also { v -> v.keys?.let { carriedKeys[v.sql] = it } }
            is Value.Bool -> Value.Json(boolJson(value.sql))
            // One the statement deleted has no properties, as in Neo4j (drivine4j#420).
            is Value.Node -> Value.Json(nodeJson(value).let { if (value.deletable) "CASE WHEN ${isDeleted(value)} THEN ${literalJson(emptyMap<String, Any>())} ELSE $it END" else it })
            is Value.Relationship -> Value.Json(
                if (value.deletable) "CASE WHEN ${isDeleted(value)} THEN ${literalJson(emptyMap<String, Any>())} WHEN ${value.eid} IS NOT NULL THEN ${value.props} END"
                else "CASE WHEN ${value.eid} IS NOT NULL THEN ${value.props} END",
            )
            is Value.Entities -> Value.Json(entitiesJson(value), ordered = true, list = true)
            // Each graph engine's driver gives a path as a value of its own, so a path is given by its parts.
            is Value.Path -> throw CompilerException("A path is not a value drivine gives the same on each store: use nodes(p), relationships(p) and length(p).")
        }

        /**
         * A value as the statement's last `RETURN` gives it compiled [typed]: a node, a relationship, or a list of them, tagged
         * with its labels or type beside its properties, as [ColumnKind] has it; any other value as [json] gives it. Only
         * there: anywhere before it, a node is still read, compared and indexed as [json] gives it.
         */
        private fun output(value: Value): Value.Json = when (value) {
            is Value.Node -> Value.Json(taggedNode(value))
            is Value.Relationship -> Value.Json(taggedRelationship(value))
            is Value.Entities -> Value.Json(entitiesJson(value, tagged = true), ordered = true, list = true)
            else -> json(value)
        }

        /** One the statement deleted ([Value.Node.deletable]) has no labels and no properties, as [json] gives it (drivine4j#420). */
        private fun taggedNode(node: Value.Node): String {
            val labels = if (node.deletable) "CASE WHEN ${isDeleted(node)} THEN ${literalJson(emptyList<Any>())} ELSE ${node.labels} END" else node.labels
            return "CASE WHEN ${node.nid} IS NOT NULL THEN ${jsonObject(listOf(TAG to literalJson("node"), "labels" to labels, "properties" to json(node).sql))} END"
        }

        /** One the statement deleted ([Value.Relationship.deletable]) has no properties, as [json] gives it (drivine4j#420). */
        private fun taggedRelationship(relationship: Value.Relationship): String {
            val properties = if (relationship.deletable) json(relationship).sql else relationship.props
            return "CASE WHEN ${relationship.eid} IS NOT NULL THEN ${jsonObject(listOf(TAG to literalJson("relationship"), "type" to scalar(relationship.type), "properties" to properties))} END"
        }

        /** The columns [names] of a statement's last `RETURN`, their values [read] as its outer query reads them: see [CompiledCypher.columns]. */
        private fun columnsReturned(names: List<String>, read: List<Value>): List<ResultColumn> {
            val columns = names.zip(read).map { (name, value) -> ResultColumn(name, columnKind(value)) }
            columns.forEachIndexed { i, column -> if (column.kind.tagged) taggedReturned += i }
            // A UNION's columns are its first query's, of the kind every query's is, or a value.
            val first = returned ?: return columns
            return first.zip(columns).map { (named, other) -> if (named.kind == other.kind) named else named.copy(kind = ColumnKind.VALUE) }
        }

        private fun columnKind(value: Value): ColumnKind = when (value) {
            is Value.Node -> ColumnKind.NODE
            is Value.Relationship -> ColumnKind.RELATIONSHIP
            is Value.Entities -> if (value.relationships) ColumnKind.RELATIONSHIPS else ColumnKind.NODES
            is Value.Json -> value.temporal?.let(ColumnKind::of) ?: ColumnKind.VALUE
            is Value.Bool, is Value.Path -> ColumnKind.VALUE
        }

        /**
         * A value as a condition: a boolean as itself, JSON's `true` and `false` as theirs, anything else as null. One the statement
         * writes as a value of another kind ([Value.Json.known]) is refused, as Neo4j refuses it when it plans the statement. One
         * whose kind it leaves open is not tested as the statement runs, though Neo4j fails a predicate that turns out a number, a
         * text or a temporal value: it tests only the rows its other conditions leave, where a SQL engine orders conditions as it
         * likes, so a test here failed statements for rows they exclude (drivine-cypher-spec#453). A temporal value the statement makes
         * or a parameter gives, and a parameter given an integer, a text or a map ([Value.Json.given]), are refused, as Neo4j types
         * them when it plans the statement and refuses them there; not one Neo4j types as any value ([Value.Json.anyTyped])
         * (drivine-cypher-spec#451). A list of open kind is read as whether it holds an item, and a map as true, as Neo4j reads
         * them as the row is read (drivine-cypher-spec#445); one Neo4j types as a list or a map when it plans the statement is
         * refused before this ([requireCondition], [conditionOf]). [stored] is whether it is a property the store holds,
         * which is never a map: its object is then a temporal value's tag, read with no map's test ([conditionRead]).
         */
        fun bool(value: Value, stored: Boolean = false): String = when (value) {
            is Value.Bool -> value.sql
            is Value.Json -> value.known?.takeIf { it != Value.Known.BOOLEAN }?.let { throw CompilerException("${it.noun.replaceFirstChar(Char::uppercase)} is not a condition, as in Neo4j.") }
                ?: value.temporal?.takeUnless { value.anyTyped }?.let { throw CompilerException(TEMPORAL_NOT_A_CONDITION) }
                ?: value.given?.takeIf { it in UNCONDITIONAL_GIVEN }?.let { throw CompilerException("${it.noun.replaceFirstChar(Char::uppercase)} is not a condition, as in Neo4j.") }
                ?: if (value.known == Value.Known.BOOLEAN || value.given == Value.Known.BOOLEAN) boolOf(comparable(value)) else comparable(value).let { x ->
                    // A list is true where it holds an item and false where it is empty, and a map true, as Neo4j reads them (#445). In
                    // a statement that writes, a number, a text or a temporal value fails it, as in Neo4j (#493); in one that only reads
                    // it is null, as a SQL engine orders conditions as it likes (#453).
                    if (!checking) return@let conditionRead(x, maps = !stored)
                    val (kind, map) = typeOf(x) to "${typeOf(x)} = 'object' AND ${tagKind(x)} IS NULL"
                    val read = conditionRead(x, maps = !stored)
                    val test = truly("NOT ${isJsonNull(x)} AND NOT ${isTruth(x)} AND NOT $kind = 'array' AND NOT ($map)")
                    kindTested(test, read) { "CASE WHEN $test THEN ${failureOf(NOT_A_CONDITION, kindNoun(x), x)} = 1 ELSE $read END" }
                }
            else -> throw CompilerException("A node, a relationship or a path is not a condition.")
        }

        /**
         * What an order sorts a value by: JSON's order for a value, a node by its properties. JSON's null, as a map
         * or a list the statement builds holds it, is SQL's null, which comes last, as a graph engine orders null.
         */
        private fun sortable(value: Value, view: ((String) -> String?)? = null): List<String> =
            sortTerm(value).let { (carried, numbered, sorts) ->
                when {
                    !numbered -> sorts(carried, emptyList())
                    else -> keyedColumns[carried]?.let { sorts(carried, it) }
                        ?: if (carriesNumberKeys(carried)) sorts(carried, numberKeys(carried))
                        // A long value worked out, or one a subquery works out, is worked out once in a source beside the rows
                        // where [view] gives one, and sorted by its column and the keys read of that column, as an item's are.
                        else view?.invoke(carried)?.let { at -> sorts(at, numberKeys(at)) }
                            // Else it is sorted as the store sorts it, with no keys, which would write it out again for each.
                            ?: sorts(carried, emptyList())
                }
            }

        /**
         * A value as an order sorts it: [carried], the value as a column carries it; [numbered], whether it is sorted by its
         * [numberKeys] too; and [sorts], the terms that sort it, of that column and the keys.
         */
        private inner class SortTerm(val carried: String, val numbered: Boolean, val sorts: (String, List<String>) -> List<String>) {
            operator fun component1() = carried
            operator fun component2() = numbered
            operator fun component3() = sorts
        }

        /** Whether [value] is sorted by the store's [numberKeys]: where it keeps any, and the value may be a number. */
        private fun numbered(value: Value.Json) = keepsNumberKeys && value.mayBeNumber()

        /** A [SortTerm] of a value of one kind, which no number key sorts. */
        private fun sortTerm(carried: String, sorts: (String) -> List<String>) = SortTerm(carried, false) { column, _ -> sorts(column) }

        /**
         * What [sortable] sorts [value] by, in two: the value as a column carries it, and the terms that sort it, of that column.
         * A value whose kind the statement leaves open sorts as [openSortKey] has it, where its kind comes first; one it makes a
         * truth value, a temporal value, a text, a list or a node is of one kind, and sorts by one term alone: a zoned value or a
         * list of them by its moments, another list by [listSortKeys] (on Oracle a key, and the list where the key may tie), any
         * other by [sortKey].
         */
        private fun sortTerm(value: Value): SortTerm = when {
            value is Value.Bool -> sortTerm(value.sql) { listOf(it) }
            // A temporal value the statement makes of a kind sorts by its tag's sort key, a zoned one as the moment it is, then its
            // offset; a duration by its text.
            value is Value.Json && value.temporal != null ->
                sortTerm(comparable(value)) { listOf(if (value.temporal == Temporal.DURATION) tagText(it) else tagKey(it)) }
            // A list of temporal values the statement makes of a kind sorts item by item by their sort keys: of one kind, a list, it
            // needs no rank of its kind.
            value is Value.Json && value.list && value.items != null && value.items != Temporal.DURATION -> sortTerm(comparable(value)) { listOf(momentsKey(it, value.items)) }
            value is Value.Json && value.itemLists && value.itemItems != null && value.itemItems != Temporal.DURATION ->
                sortTerm(comparable(value)) { listOf(momentsKey(it, value.itemItems, depth = 2)) }
            // A list the statement makes sorts as Cypher sorts lists, item by item; any other value as the store sorts its JSON.
            isList(value) -> sortTerm(comparable(json(value))) { listSortKeys(it) }
            // A text has no tag whose key it is sorted by.
            isText(value) -> sortTerm(comparable(json(value))) { listOf(textSortKey(it)) }
            value !is Value.Json || value.temporal != null -> sortTerm(comparable(json(value))) { listOf(sortKey(it)) }
            // A value that may be a number, by the store's number keys too, where it keeps any (see numberKeys).
            mayBeJsonNull(value) -> SortTerm(comparable(json(value)), numbered(value as Value.Json)) { column, keys -> jsonNullSortKey(column, keys) }
            else -> SortTerm(comparable(json(value)), numbered(value as Value.Json)) { column, keys -> openSortKey(column, keys) }
        }
    }

    /** A node as JSON: its properties, its stamp among them, as drivine gives a node; null where there is no node. */
    protected abstract fun nodeJson(node: Value.Node): String

    /**
     * The join of [source] to the sources before it, with no condition of its own (its conditions are in the `WHERE`): a
     * `CROSS JOIN`, which Postgres and Oracle reorder as they would any inner join. SQLite does not: see its compiler.
     */
    protected open fun crossJoin(source: String) = "CROSS JOIN $source"

    /**
     * The join of [source] to the rows an `UNWIND` reads just before it, where a condition reads both, which [crossJoin]
     * gives where the store reads them first unbidden. SQLite does not: see its compiler.
     */
    protected open fun rowsJoin(source: String) = crossJoin(source)

    /** Whether [expression] is a literal or a parameter, or a list or a map of them: the same value on every row. */
    private fun isWritten(expression: Expression): Boolean = when (expression) {
        is Expression.Literal, is Expression.Parameter -> true
        is Expression.ListLiteral -> expression.items.all(::isWritten)
        is Expression.MapLiteral -> expression.entries.all { (_, value) -> isWritten(value) }
        else -> false
    }

    /** The rows a part of a statement reads: its sources and joins, its conditions, and the variables it binds. */
    private inner class Select(private val outer: Map<String, Value>) {
        val sources = mutableListOf<String>()
        val where = mutableListOf<String>()
        val bound = linkedMapOf<String, Value>()

        /** The variables bound around it, which it reads: none where it is a query of its own. */
        val reads: Map<String, Value> get() = outer

        /**
         * In a statement that writes, the tests of kinds only the row tells of its rows, each true where Neo4j fails the statement
         * for the row (drivine-cypher-spec#493), and each of its [where]'s conditions that reads one, by its place, as it keeps a
         * row where only such a kind would drop it: see `guardQuery`.
         */
        val kindTests = mutableListOf<String>()
        val keptBy = mutableMapOf<Int, String>()

        /**
         * Whether a variable-length walk is among its sources, or among those of a `WITH` it reads: a term it sorts by is
         * then bound in no subquery (see `project`).
         */
        var walks = false

        /**
         * Whether it reads the rows of a `WITH` that groups them, as one that aggregates or is `DISTINCT` does, or of a `WITH`
         * that reads those, or is the lateral query of an `OPTIONAL MATCH` or a shortest path read beside such rows: a node a
         * pattern finds here is then tested for its labels as [groupedLabels] tests them.
         */
        var afterGrouping = false

        /** The order its rows are read in, where it has one: each term, and whether it descends. */
        val order = mutableListOf<Pair<String, Boolean>>()

        /** What an expression of this part sees: the variables bound around it, then its own. */
        val scope: Map<String, Value> get() = outer + bound

        fun bind(variable: String, value: Value) {
            bound[variable] = value
        }

        /** The tests of its [where] of the labels of each node, by the node's key, in the order they were added: see [relabel]. */
        private val labelTests = mutableMapOf<String, MutableList<LabelTest>>()

        /** The test [test], of [node]'s labels holding each of [all], among its conditions, kept where [relabel] finds it. */
        fun labelTest(node: Value.Node, all: List<String>, test: String) {
            labelTests.getOrPut(node.nid) { mutableListOf() } += LabelTest(where.size, node.labels, all)
            where += test
        }

        /** Whether the node whose key is [nid] is bound here, not in a part around it. */
        fun bindsNode(nid: String) = bound.values.any { it is Value.Node && it.nid == nid }

        /**
         * The keys of the nodes a pattern of this part finds that no variable names, as `(:Person)`: read here as a node
         * bound here is, and tested for its labels so ([labelled]), but no name of the statement's reads them.
         */
        private val unnamed = mutableSetOf<String>()

        /** The node whose key is [nid], found here by a pattern that names it with no variable: see [unnamed]. */
        fun findsUnnamed(nid: String) {
            unnamed += nid
        }

        /**
         * Where the node whose key is [nid], bound here or found here unnamed ([unnamed]), is first tested for its labels
         * among its conditions; null where it is not. An unnamed node is tested as one bound so would be: on Oracle (23.26)
         * `MATCH (:Person)-[:FOLLOWS]->(p:Person {id: $id})` drove from every `Person`, through the index over labels, and read
         * the key's index once for each edge, 2.1 s over 1.5M edges, where `(a:Person)` took 0.5 ms (#269).
         */
        fun labelled(nid: String): Int? = labelTests[nid]?.first()?.at?.takeIf { bindsNode(nid) || nid in unnamed }

        /** Each test of the labels of the node whose key is [nid] written again, as [test] gives it for its labels and those it tests. */
        fun relabel(nid: String, test: (String, List<String>) -> String) {
            labelTests[nid]?.forEach { where[it.at] = test(it.labels, it.all) }
        }

        /**
         * The alias of the rows of an `UNWIND`, or of those a write left in [ROWS], where they are the last source read, but for
         * joins to them, or of the `WITH` this part reads where they were the last it read: the next source is joined by
         * [rowsJoin] where a condition of this part reads both it and them ([from]).
         */
        var afterRows: String? = null

        /** Each source joined after the rows, by its place in [sources]: its text, and the aliases of the rows and of it. */
        private val afterRowsAt = mutableMapOf<Int, Triple<String, String, String>>()

        fun source(text: String) {
            afterRows?.takeIf { sources.isNotEmpty() }?.let { rows -> afterRowsAt[sources.size] = Triple(text, rows, text.substringAfterLast(' ')) }
            sources += if (sources.isEmpty()) "FROM $text" else crossJoin(text)
            afterRows = null
        }

        fun join(text: String) {
            if (sources.isEmpty()) sources += "FROM (SELECT 1) one"
            sources += text
        }

        /**
         * Its sources and joins. A source joined after the rows ([afterRows]) is joined by [rowsJoin] only where it is read by
         * what they hold: one read alone, as `UNWIND $ids AS id MATCH (c:Config {key: 'k'})`'s, is then read once, not once
         * for each row (5.8 s against 0.007 s for 1,000 rows over 10,000 nodes on SQLite).
         */
        fun from(): List<String> = sources.mapIndexed { i, source ->
            afterRowsAt[i]?.takeIf { (_, rows, alias) -> where.any { reads(it, rows) && reads(it, alias) } }?.let { (text) -> rowsJoin(text) } ?: source
        }

        /**
         * Whether [condition] reads a column of the source [alias], outside its quoted texts: a text written in it, as
         * `{key: 'u1.k'}`'s, or a JSON path, reads no source.
         */
        private fun reads(condition: String, alias: String) =
            Regex("""\b${Regex.escape(alias)}\.""").containsMatchIn(condition.split('\'').filterIndexed { i, _ -> i % 2 == 0 }.joinToString(" "))

        /**
         * The hints the store's planner is given for this part ([fewRows]), in the order added. Each is for a source of this
         * part, by its alias, so it is written in this part's own `SELECT`: see [head].
         */
        val hints = linkedSetOf<String>()

        /** The alias of each list an `UNWIND` reads here, by the item its rows hold: see [unwind]. */
        val unwound = linkedMapOf<String, String>()

        /**
         * The hints [hashJoin] wrote for a join of two of its sources by their properties ([joined]): given only where no
         * relationship is among its sources ([related]), which may join the two already, one node found through it by its key
         * where a hash of the two would read every node of the other's label.
         */
        val hashed = linkedSetOf<String>()

        /** Whether a pattern of this part has a relationship: see [hashed]. */
        var related = false

        /** This part's `SELECT` of [columns], with its [hints], and its [hashed] ones where it may take them. */
        fun head(columns: String): String {
            val all = if (related) hints else hashed + hints
            return if (all.isEmpty()) "SELECT $columns" else "SELECT /*+ ${all.joinToString(" ")} */ $columns"
        }

        fun whereClause(): String? = where.takeIf { it.isNotEmpty() }?.joinToString("\n  AND ", "WHERE ")

        /** How much this part reads: it reads more when a clause adds to it. */
        fun size(): Int = sources.size + where.size + bound.size
    }

    /** What a variable a row holds is. */
    private enum class Kind { NODE, RELATIONSHIP, VALUE, NODES, RELATIONSHIPS, PATH }

    protected companion object {
        /** Why a schema command is not compiled: it is no query, and a PersistenceManager runs it. */
        const val SCHEMA_COMMAND = "The statement is a schema command, which is not compiled to SQL: run it through a PersistenceManager, which applies it to the store's schema."

        /** Stands for the name of the query a `WITH` is read from, before it is named. */
        const val PENDING = "__with__"

        /** The functions that read a value without giving it on, so read it as it is in flight (see [Value.Json.inflight]). */
        val READS_IN_FLIGHT = setOf("size", "length", "tostring", "tointeger", "tofloat", "toboolean")

        /** The functions that give an integer or null, whatever they are given: see `integral`. */
        val COUNTS = setOf("count", "size", "length")

        /**
         * A fragment's row ([FragmentVariable.row]): a name that ends with `_`, as none of the rows and columns the compiler names
         * its own does, so a subquery the fragment writes doesn't take the library's row for one of its own.
         */
        val LIBRARY_ROW = Regex("[A-Za-z][A-Za-z0-9_]*_")

        /** A column of the query [PENDING] stands for. */
        val PENDING_COLUMN = Regex("${PENDING}\\.(\\w+)")

        fun literal(text: String) = "'${text.replace("'", "''")}'"

        /**
         * Whether [value], a parameter's value as the caller gave it, is or holds a float that is [nonFinite], at any depth: by
         * default NaN or an infinity. See [StoreValues.holdsNonFinite].
         */
        fun holdsNonFinite(value: Any?, nonFinite: (Double) -> Boolean = { !it.isFinite() }): Boolean = StoreValues.holdsNonFinite(value, nonFinite)

        /** [holdsNonFinite] of [value] as [encoder] writes it: see [StoreValues.holdsNonFinite]. */
        fun holdsNonFinite(value: Any?, encoder: CypherEncoder?, nonFinite: (Double) -> Boolean = { !it.isFinite() }): Boolean =
            StoreValues.holdsNonFinite(value, encoder, nonFinite)

        /**
         * The most arguments a function takes on Postgres, and on the SQLite Drivine ships: a list or a map written by one
         * call of a function past them, as a literal of more than 100 items or 50 entries is, is written in parts (#332).
         */
        const val MOST_ARGUMENTS = 100

        /** What `keys()` fails with, as Neo4j fails it, of a value that is no map, node or relationship: its kind follows. */
        const val KEYS_OF_NO_MAP = "keys() takes a map, a node or a relationship, as in Neo4j, not a"

        /** What a read of a property or the labels of a node the statement deleted fails with, before its id, as Neo4j fails it (drivine4j#420). */
        const val DELETED_NODE = "A node the statement deleted has no properties or labels to read, as in Neo4j: its id is"

        /** What a read of a property of a relationship the statement deleted fails with, before its id, as Neo4j fails it (drivine4j#420). */
        const val DELETED_RELATIONSHIP = "A relationship the statement deleted has no properties to read, as in Neo4j: its id is"

        /** The functions that give one of their arguments, so may give a list where one is ([mayHoldList]). */
        val LIST_PASSING = setOf("coalesce", "head", "last")

        /**
         * What `toString()` of a map read as the statement runs fails with, where the statement leaves its kind open and its keys
         * aren't known here: see `textOfOpen`. What it is follows.
         */
        const val TEXT_OF_MAP_HELD = "toString() of a map read as the statement runs is not compiled to SQL yet (liberation-data/drivine-cypher-spec#301): it is"

        /**
         * What `toString()` of a list or a map fails with, as it runs, where it holds what its text is not known of here: see
         * `itemText`. What it holds follows.
         */
        const val TEXT_OF_HELD = SqliteCypherValues.LIST_TEXT_HELD

        /**
         * What a temporal function fails with, as it runs, of a map read as the statement runs, which it is not compiled to
         * make (drivine-cypher-spec#328): see `temporal`. The function's name follows.
         */
        const val TEMPORAL_OF_MAP = "A temporal value of a map read as the statement runs is Cypher, and is not compiled to SQL yet:"

        /**
         * What `+`, `-`, `*` or `/` fails with, as it runs, of a truth value read beside a number in a statement that writes, as Neo4j
         * fails it (drivine-cypher-spec#345): see `truthRead`. One that only reads gives null (#455). The operator follows.
         */
        const val TRUTH_ARITHMETIC = "Arithmetic of a truth value and a number fails, as in Neo4j:"

        /**
         * What a temporal function fails with, as it runs, of a list, a number or a truth value read as the statement runs in a
         * statement that writes, as Neo4j fails it (drivine-cypher-spec#331): see `temporal`. One that only reads gives null (#455).
         * The function's name and the value's kind follow.
         */
        const val TEMPORAL_OF_KIND = "A temporal value is made of a text or a map of its fields, as in Neo4j:"

        /**
         * What a temporal function fails with, as it runs, of a map whose field is of a kind it takes none of, as Neo4j fails it
         * (`22N40`), or a duration's whose every field is null (`22N30`) (drivine-cypher-spec#534). The function and the field follow.
         */
        const val TEMPORAL_FIELD = "A temporal value is made of a map whose fields are numbers, a date's and a time's whole numbers, and a duration's not all null, as in Neo4j:"

        /**
         * Texts in the order of their Unicode code points, as Neo4j orders a map's keys where `toString()` writes it: UTF-16's
         * order, which [String.compareTo] is, but for a surrogate, whose code point is past every other's.
         */
        val CODE_POINT_ORDER = Comparator<String> { a, b ->
            val at = (0 until minOf(a.length, b.length)).firstOrNull { a[it] != b[it] } ?: return@Comparator a.length.compareTo(b.length)
            fun rank(c: Char) = if (c.isSurrogate()) c.code + 0x10000 else c.code
            rank(a[at]).compareTo(rank(b[at]))
        }

        /** How many lists deep `toString()` writes a list read as the statement runs: see `itemText`, and SQLite's host function. */
        const val TEXT_DEPTH = SqliteCypherValues.LIST_TEXT_DEPTH

        /** What `toInteger()` of a list fails with as the statement runs, before the kind of JSON the list is, as Neo4j fails it (drivine4j#420). */
        const val INTEGER_OF_LIST = "toInteger() takes a truth value, an integer, a float or a text, not a list, as in Neo4j. Its JSON is an"

        /** What a map, a node or a relationship read by a number fails with, before its kind: see listItem. */
        const val NUMBER_KEY_OF_MAP = "A map, a node or a relationship is read by a text key, as in Neo4j, not a"

        /** Why a pattern of `=~` worked out as the statement runs is refused on Oracle where it writes a group of its own syntax: see `refusedComputed`. */
        const val COMPUTED_CONSTRUCT = "A regular expression worked out as the statement runs writes a group of its own syntax, (?…), which Oracle answers as Java does only in a pattern the statement gives, written or bound (drivine-cypher-spec#242):"

        /** Why a pattern of `=~` worked out as the statement runs is refused where the store reads it as Java doesn't: see `misreadComputed`. */
        const val COMPUTED_MISREAD = "A regular expression worked out as the statement runs writes an escape, a class or a line anchor that this store reads as something else than Java does, and answers as Java does only in a pattern the statement gives, written or bound (drivine-cypher-spec#506):"

        /** Why a pattern of `=~` worked out as the statement runs is refused where it writes a backreference: see [Patterns.refusal]. */
        const val COMPUTED_BACKREFERENCE = "A regular expression worked out as the statement runs writes a backreference, which the SQL stores answer as Java does only in a pattern the statement gives, written or bound:"

        /** Why `+`, `-`, `*` or `/` of a temporal value whose kind the statement doesn't know fails as it runs: see `temporalRefused`. */
        const val TEMPORAL_ARITHMETIC = "Arithmetic on a temporal value read from the store, of a kind the statement doesn't know, isn't compiled to SQL yet (drivine4j#418):"

        /** What an index or a key of another kind than its subject takes fails with as it runs in a statement that writes, before the subject's kind and the key's (#493): see indexFailing. */
        const val INDEX_OF_KIND = "A list is read by a whole number and a map, a node or a relationship by a text, as in Neo4j, not a"

        /** What a text key of a value that is no map, or of a temporal value but for a field of its kind, fails with as it runs in a statement that writes, before the value's kind (#493, #484): see keyTested. */
        const val KEY_OF_KIND = "A text key reads a map, a node, a relationship or a field of a temporal value of its kind, as in Neo4j, not a key of a"

        /** What a value read as a list that is none fails with as it runs in a statement that writes, before its kind (#493): see overItems. */
        const val LIST_OF_KIND = "A list is read for its items, as in Neo4j, not a"

        /** What `-`, `*`, `/`, `%`, `^` or a negation of a value of another kind than a number fails with as it runs in a statement that writes, before the operator and the kind (drivine4j#420): see numbersTested. */
        /** What a numeric function, `abs()`, `round()`, `sqrt()` and the rest, of a value of another kind than a number fails with as it runs in a statement that writes, before the function and the kind (liberation-data/drivine-cypher-spec#607): see numericTested. */
        const val NUMERIC_FUNCTION_OF_KIND = "abs(), sign(), round(), ceil(), floor(), sqrt(), exp(), log(), log10(), the trigonometric functions, degrees(), radians() and haversin() take numbers, as in Neo4j, not"

        /** The arguments of `round()` tested for their kinds in a statement that writes: the value and its precision ([numericTested]). */
        val ROUND_TESTED = listOf(0, 1)

        const val ARITHMETIC_OF_KIND = "Arithmetic takes numbers, and a temporal value where Cypher has arithmetic of it, as in Neo4j, not"

        /** What `toInteger()`, `toFloat()` or `toBoolean()` of a value of a kind it doesn't take fails with as it runs in a statement that writes, before the function and the kind (drivine4j#420): see conversionTested. */
        const val CONVERSION_OF_KIND = "toInteger() takes a truth value, a number or a text, toFloat() a number or a text, and toBoolean() a truth value, an integer or a text, as in Neo4j, not"

        /**
         * What a temporal value the statement makes or a parameter gives, read as a condition, is refused with: Neo4j types it so
         * when it plans the statement, and refuses it there (liberation-data/drivine-cypher-spec#451).
         */
        const val TEMPORAL_NOT_A_CONDITION = "A temporal value is not a condition, as in Neo4j."

        /**
         * The kinds of a parameter's value Neo4j refuses as a condition when it plans the statement (liberation-data/drivine-cypher-spec#451):
         * not a float, which it fails only as a row reads it, nor a list, which it reads by whether it holds an item.
         */
        private val UNCONDITIONAL_GIVEN = setOf(Value.Known.INTEGER, Value.Known.TEXT, Value.Known.MAP)

        /** What a condition that is no truth value fails with as it runs in a statement that writes, before its kind (#493): see bool. */
        const val NOT_A_CONDITION = "A condition is a truth value or null, as in Neo4j, not a"

        /** What a statement that writes fails with where its guard finds a row whose value is of a kind Neo4j fails it for (#493): see guard. */
        const val KIND_ONLY_THE_ROW_TELLS = "A value is of a kind Neo4j fails the statement for, which only the row tells, so the statement writes nothing: " +
            "a condition that is no truth value, an index or a key of another kind, a value read as a list that is none, a truth value beside a number " +
            "in arithmetic, a temporal value of a list, a number or a truth value, temporal arithmetic Cypher has none of, arithmetic of a value that is no number, " +
            "toInteger(), toFloat() or toBoolean() of a kind it doesn't take, or a numeric function, abs(), round(), sqrt() and the rest, of a value that is no number " +
            "(drivine-cypher-spec#493, #455, #607, drivine4j#420)."

        /** What a list read by a text fails with, before its kind: see mapEntry. */
        const val TEXT_INDEX_OF_LIST = "A list is indexed by an integer, as in Neo4j, not a"

        /** Why a node's or a relationship's property read by a text key is refused, as Neo4j refuses it when it plans the statement: see indexOfKind. */
        const val TEXT_KEY_OF_PROPERTY =
            "A property is a list or a single value, never a map, and is indexed by an integer, not a text, as in Neo4j: read a node's or a relationship's property by its name, as n[k]."

        /** What `round()` fails with, as Neo4j fails it, a precision below 0 or past [MAX_COUNT]. */
        const val PRECISION_OUT_OF_RANGE = "round() takes a precision from 0 to 2147483647, as in Neo4j."

        /**
         * What a statement fails with where a time zone an expression gives is no offset a store's text reads (drivine4j#424),
         * named by its text, or by its kind where it is no text.
         */
        const val ZONE_NOT_COMPILED = "A time zone that is not Z or an offset of hours and minutes (+hh:mm), such as a zone by name, an offset with seconds, '+01' or a value that is no text, is not compiled to SQL yet:"

        /** Why a statement that writes [what] as a property fails, as Neo4j fails it, in [NULL_ITEM]'s words (drivine4j#820). */
        fun notProperty(what: String) = "A property is a number, a text, a truth value, a temporal value or a list of them, not $what, as in Neo4j."

        /** Why a statement that writes a property that is a list that holds null fails, as Neo4j fails it (drivine4j#557). */
        const val NULL_ITEM = "A property is a number, a text, a truth value, a temporal value or a list of them, not a list that holds null, as in Neo4j."

        /** Why a statement that sets all of a node's or a relationship's properties from a value that is no map fails, as Neo4j fails it (drivine-cypher-spec#485). */
        const val NO_MAP = "${VariableKinds.NO_MAP}, not null or a value of another kind, as in Neo4j."

        /** The numbers a write's test of a row names what makes its value no property by: see [SqlCypherCompiler.unstorableItem]. */
        const val UNSTORABLE_MAP = 1
        const val UNSTORABLE_NESTED = 2
        const val UNSTORABLE_MIXED = 3
        const val UNSTORABLE_NULL = 4

        /** The kinds of item a list a `WITH` binds may be of and be stored, as Neo4j types it ([Value.Items]): see `knownStorable`. */
        private val STORABLE_ITEMS = setOf(Value.Items.NUMBER, Value.Items.TEXT, Value.Items.BOOLEAN, Value.Items.TEMPORAL)

        /**
         * The greatest start or length `substring()`, `left()` and `right()` take, and the greatest precision `round()`
         * takes, as Neo4j takes them: Java's greatest `int`.
         */
        const val MAX_COUNT = Int.MAX_VALUE.toLong()

        /**
         * The most bytes of JSON's text, in UTF-8, an item of a parameter's list is written in the statement in, as
         * `givenItemwise` writes it: Oracle takes no text literal past 4,000 bytes (ORA-01704), a text's JSON is written in a
         * literal of its own, and each quote in it is doubled there.
         */
        const val LITERAL_BYTES = 1000

        /** [sql] as the select-list entry of the column [name]: the column itself where [sql] reads one of that name. */
        fun named(sql: String, name: String) = if (sql.endsWith(".$name")) sql else "$sql AS $name"

        fun indent(text: String) = text.prependIndent("    ")

        fun unsupported(construct: String): Nothing = throw CompilerException("$construct is Cypher, and is not compiled to SQL yet.")

        /** Whether [clause] writes, which makes its statement a procedure. */
        fun writes(clause: Clause): Boolean =
            clause is Clause.Create || clause is Clause.Merge || clause is Clause.Set || clause is Clause.Remove || clause is Clause.Delete ||
                clause is Clause.Foreach || (clause is Clause.Call && (clause.query.clauses + clause.query.unions.flatMap { it.clauses }).any(::writes))

        // The variables of a procedure.

        /** The parameters, a JSON map. */
        const val PARAMS = "cy_params"

        /** The key a typed node or relationship is tagged by: see [ColumnKind]. */
        const val TAG = "\$t"

        /** The rows, a JSON list of maps, each variable a row holds at its key. */
        const val ROWS = "cy_rows"

        /** The rows a write leaves, as it makes them: a list of the store's that keeps them, [ProcedureStep.Kept]. */
        const val OUT = "cy_out"

        /** The row a write is making, a JSON map. */
        const val ROW = "cy_row"

        /** A JSON value a write has worked out. */
        const val VALUE = "cy_value"

        /** The id of the node or the relationship a write has made. */
        const val ID = "cy_id"

        /** A count. */
        const val COUNT = "cy_count"

        /** Whether a `MERGE` found its pattern. */
        const val FOUND = "cy_found"

        /**
         * The rows a `FOREACH`, or a `CALL { … }` that writes, is written over: what it puts back once its clauses
         * are written, where it returns nothing. Followed by its depth, from 1 to [NESTING].
         */
        const val SAVED = "cy_saved"

        /**
         * The rows and items a `FOREACH` writes for, each one alone, followed by its depth, from 1 to [NESTING]: those a
         * `CALL { … }` gives are [RETURNED].
         */
        const val GATHERED = "cy_gathered"

        /**
         * The row a `CALL { … }` that writes and returns is written for, followed by its depth, from 1 to [NESTING]:
         * each row it gives is that row with what it returns, whatever the call bound to the row's names inside it.
         */
        const val CALLER = "cy_caller"

        /**
         * The rows a `CALL { … }` that writes and returns gives, kept as a write keeps its rows ([ProcedureStep.Kept]),
         * followed by its depth, from 1 to [NESTING].
         */
        const val RETURNED = "cy_returned"

        /** The names of a shortest path's ends where its pattern gives none, which no statement can write unquoted: see [Writer.shortest]. */
        const val SHORTEST_FROM = " shortest from"
        const val SHORTEST_TO = " shortest to"

        /** How deep `FOREACH`es and writing `CALL`s nest. */
        const val NESTING = 3

        /** The record of a write's loop over the rows: its `item` is a row. */
        const val RECORD = "cy_record"

        /** The record of a `MERGE`'s loop over what it found: its `item` is a row. */
        const val MATCHED = "cy_matched"

        /**
         * The format a float from 10^-3 up to 10^7 is written in by `TO_CHAR`, as Java writes a double: no exponent, a digit
         * before the point and one after it at least, and as many more as its shortest decimal has.
         */
        const val PLAIN_FLOAT = "FM9999990.0999999999999999999999"

        /** A column of a row, `n1.props`, as a pattern binds a node's or a relationship's: see [propertyOfRow]. */
        private val COLUMN = Regex("""\w+\.\w+""")

        /** SQL that may hold a subquery, by its word: not a property's path, `'$.selected'`, whose name holds it. */
        private val SUBQUERY = Regex("""\bSELECT\b""", RegexOption.IGNORE_CASE)

        /** The temporal kinds in Cypher's order of them, as it orders values of several kinds ([ValueLayout.ORDER]): see [tagRank]. */
        val TAG_ORDER = ValueLayout.ORDER

        /** How long a value [shared] binds may be written where it is read, in characters. */
        const val SHARED_ABOVE = 200

        /** The functions of a temporal kind that give the moment the statement runs. */
        val TEMPORAL_NOW = listOf("date", "localtime", "time", "localdatetime", "datetime").flatMap { kind -> listOf("statement", "transaction", "realtime").map { "$kind.$it" } }

        /** The fields a map makes a moment or a time of day of. */
        val INSTANT_MAP_FIELDS = setOf("year", "month", "day", "hour", "minute", "second", "millisecond", "microsecond", "nanosecond", "timezone")

        /** The fields a map makes a duration of. */
        val DURATION_MAP_FIELDS = Temporals.DURATION_FIELDS

        /** The functions of a temporal kind that truncate a value to a unit. */
        val TEMPORAL_TRUNCATE = listOf("date", "localtime", "time", "localdatetime", "datetime").map { "$it.truncate" }

        /** The fields of a date a truncation's map may give, as Neo4j takes them. */
        val TRUNCATION_DATE_FIELDS = setOf("year", "month", "day", "dayOfWeek", "week", "weekYear", "quarter", "dayOfQuarter", "ordinalDay")

        /** The fields of a time of day a truncation's map may give, as Neo4j takes them. */
        val TRUNCATION_TIME_FIELDS = setOf("hour", "minute", "second", "millisecond", "microsecond", "nanosecond")

        /** The fields a truncation's map may give that the stores have no SQL for yet: nanoseconds, and the fields of a week or a quarter. */
        val TRUNCATION_FIELDS_NOT_COMPILED = setOf("nanosecond", "week", "weekYear", "quarter", "dayOfQuarter", "ordinalDay")

        /** The values each field a truncation's map gives may take, as Neo4j takes them, but for the year, which runs past what a store's text holds. */
        val TRUNCATION_RANGES = mapOf(
            "month" to 1L..12L, "day" to 1L..31L, "dayOfWeek" to 1L..7L, "hour" to 0L..23L, "minute" to 0L..59L, "second" to 0L..59L,
            "millisecond" to 0L..999L, "microsecond" to 0L..999_999L,
        )

        /** The values each field a map laid over another temporal value gives may take, as Neo4j takes them, but for the year: see [fromTemporal]. */
        val OVER_RANGES = TRUNCATION_RANGES + mapOf(
            "week" to 1L..53L, "ordinalDay" to 1L..366L, "quarter" to 1L..4L, "dayOfQuarter" to 1L..92L, "nanosecond" to 0L..999_999_999L,
        )

        /** The least of each field a map laid over another temporal value gives that is not 0, which a field given as null is. */
        val OVER_LEAST = mapOf("month" to 1, "day" to 1, "week" to 1, "dayOfWeek" to 1, "ordinalDay" to 1, "quarter" to 1, "dayOfQuarter" to 1)

        /** How a message names a field of a temporal value, where not as `a` and its name. */
        val FIELD_NOUNS = mapOf(
            "dayOfWeek" to "a day of the week", "hour" to "an hour", "ordinalDay" to "an ordinal day", "dayOfQuarter" to "a day of the quarter",
        )

        /** The least of the year and each field of a date by the calendar's other fields, which a field given as null is. */
        val CALENDAR_LEAST = mapOf("year" to 0L, "week" to 1L, "dayOfWeek" to 1L, "ordinalDay" to 1L, "quarter" to 1L, "dayOfQuarter" to 1L)

        /** The least of each field a truncation's map gives that is not 0, which a field given as null is. */
        val TRUNCATION_LEAST = mapOf("month" to 1, "day" to 1, "dayOfWeek" to 1)

        val AGGREGATES = setOf("count", "collect", "sum", "avg", "min", "max")

        /** The [AGGREGATES] whose value is the same in any order of their rows: see `orderSeenAfter`. */
        val ORDER_BLIND_AGGREGATES = setOf("count", "sum", "avg", "min", "max")

        /** Why a `sum` or an `avg` of durations fails: see `ofNumbers`. */
        const val DURATION_SUM = "A sum or an average of durations isn't worked out yet (drivine-cypher-spec#281, #282):"

        /** Why a `sum` or an `avg` of a value that is no number nor duration fails, as it fails in Neo4j: see `ofNumbers`. */
        const val NOT_SUMMED = "sum() and avg() take integers, floats and durations alone, as in Neo4j:"


        /** The function that keeps each item of a list once, where it is first: see [Writer.aggregatesFirst]. No statement can name it. */
        const val DISTINCT_ITEMS = "#distinct items"


        /** openCypher's functions of one number that [math] works out, as Neo4j names them, lowered. */
        val MATH_FUNCTIONS = setOf("exp", "log", "log10", "sqrt", "sin", "cos", "tan", "cot", "asin", "acos", "atan", "degrees", "radians", "haversin")

        /** The functions of one value a store writes ([function]) whose result is a text, or null: see [Value.Json.text]. */
        val TEXT_FUNCTIONS = setOf("tostring", "toupper", "tolower", "trim")

        /** The functions whose value, null aside, is a float, whatever they are given, as Neo4j types them: see [Value.Json.known]. */
        val FLOAT_FUNCTIONS = MATH_FUNCTIONS + setOf("tofloat", "tofloatornull", "round", "floor", "ceil", "atan2", "e", "pi", "rand")

        /** The functions whose value is a number, or null: no temporal value, which `temporalRefused` need not test for. */
        val NUMBER_FUNCTIONS = FLOAT_FUNCTIONS + setOf("count", "size", "length", "tointeger", "tointegerornull", "abs", "sign", "timestamp")

        /** The operators of arithmetic, whose value is a number where both operands are: see [Value.Json.known]. */
        val ARITHMETIC = setOf(Operator.ADD, Operator.SUBTRACT, Operator.MULTIPLY, Operator.DIVIDE, Operator.MODULO, Operator.POWER)

        /** The arithmetic a side read as the statement runs is tested for a truth value in, beside a number: see [truthRead]. */
        val TRUTH_TESTED = setOf(Operator.ADD, Operator.SUBTRACT, Operator.MULTIPLY, Operator.DIVIDE)

        /** The operators a store's function of temporal arithmetic is called with, by the text it is told each by: see [storedArithmetic]. */
        val OPERATOR_WORDS = mapOf(Operator.ADD to "+", Operator.SUBTRACT to "-", Operator.MULTIPLY to "*", Operator.DIVIDE to "/")

        /** The arithmetic that takes numbers alone, and temporal values where the store does: `+` puts texts and lists together too. */
        val NUMERIC_ONLY = ARITHMETIC - Operator.ADD

        /** The kinds a `+` puts together with a text as a text ([knownKind]). */
        val TEXT_SUMMED = setOf(Value.Known.TEXT, Value.Known.INTEGER, Value.Known.FLOAT, Value.Known.BOOLEAN)

        /**
         * The kinds `toInteger()`, `toFloat()` and `toBoolean()` take, as Neo4j documents them, and how a refusal names them: see
         * [conversionOfKind], [conversionOfEntity] and `toBoolean`'s own refusal.
         */
        val CONVERTED_KINDS = mapOf(
            "tointeger" to (setOf(Value.Known.BOOLEAN, Value.Known.INTEGER, Value.Known.FLOAT, Value.Known.TEXT) to "a truth value, an integer, a float or a text"),
            "tofloat" to (setOf(Value.Known.INTEGER, Value.Known.FLOAT, Value.Known.TEXT) to "an integer, a float or a text"),
            "toboolean" to (setOf(Value.Known.BOOLEAN, Value.Known.INTEGER, Value.Known.TEXT) to "a truth value, an integer or a text"),
        )

        /** How the statement writes each of [NUMERIC_ONLY], for a refusal to name it. */
        val NUMERIC_SYMBOLS = mapOf(Operator.SUBTRACT to "-", Operator.MULTIPLY to "*", Operator.DIVIDE to "/", Operator.MODULO to "%", Operator.POWER to "^")

        /** The operators that compare two values: equal or not, and in order. */
        val COMPARISONS = setOf(
            Operator.EQUALS, Operator.NOT_EQUALS, Operator.LESS_THAN, Operator.GREATER_THAN, Operator.LESS_THAN_OR_EQUAL, Operator.GREATER_THAN_OR_EQUAL,
        )

        /** A truth value that is null, of the type a condition is: Postgres can't make a bare NULL one. */
        const val NO_TRUTH = "(CASE WHEN 1 = 0 THEN FALSE END)"

        /** The functions whose value, null aside, is a number, a text, a truth value or a temporal value: no list or map. */
        val SCALAR_FUNCTIONS = setOf(
            "size", "length", "count", "sum", "avg", "tostring", "tointeger", "tofloat", "toboolean", "tolower", "toupper", "trim", "ltrim", "rtrim",
            "substring", "left", "right", "replace", "id", "elementid", "type", "round", "floor", "ceil", "sign", "atan2", "e", "pi", "randomuuid",
            "timestamp", "isempty", "date", "localtime", "time", "localdatetime", "datetime", "duration",
            "duration.between", "duration.inmonths", "duration.indays", "duration.inseconds",
        ) + MATH_FUNCTIONS + TEMPORAL_NOW + TEMPORAL_TRUNCATE

        /** The functions whose value holds no null in a list or a map: see [Value.Json.flat]. */
        val FLAT_FUNCTIONS = SCALAR_FUNCTIONS + setOf("labels", "keys", "nodes", "relationships", "range", "split")

        /**
         * The functions whose value, null aside, is no infinity, whatever they are given: no float, or a float [math] works out, which
         * fails where it is not finite, as SQLite's does. See [worksOutNaN].
         */
        val FINITE_FUNCTIONS = FLAT_FUNCTIONS - setOf("sum", "avg", "tofloat", "round", "floor", "ceil") + "collect"

        /** The functions whose value, null aside, is no number: a text, a list or a temporal value. See [worksOutNaN]. */
        val NO_NUMBER_FUNCTIONS = TEXT_FUNCTIONS + setOf("collect", "keys", "labels", "nodes", "relationships", "range", "split")

        /** The functions whose value holds a null in a list or a map only where an argument does: see [Value.Json.flat]. */
        val CARRYING_FUNCTIONS = setOf("collect", "min", "max", "coalesce", "head", "last", "tail", "reverse", "properties", DISTINCT_ITEMS)

        /**
         * The doubles Java's `Math.toDegrees` and `Math.toRadians` multiply by, as Neo4j's `degrees` and `radians` do: a
         * store that works out 180 / π otherwise, or divides, can differ in the last digit, as at `degrees(0.1)`.
         */
        const val RADIANS_TO_DEGREES = "57.29577951308232"
        const val DEGREES_TO_RADIANS = "0.017453292519943295"

        /** Whether [expression] is a call of `randomUUID()`, the one function compiled here that gives a value anew each time it is called. */
        fun isAnew(expression: Expression): Boolean = expression is Expression.Function && expression.name.equals("randomUUID", ignoreCase = true)

        /** What the name of a variable begins with that holds a randomUUID() made first, for each row: see `anewFirst`. Named as no variable is, unless quoted so. */
        const val ANEW = "#anew"

        /**
         * What, in a query, may read other rows or values each time the query is read: a `SKIP` or a `LIMIT` of rows ordered
         * where they may tie, or not at all, the first of rows numbered where they may tie (one of a `shortestPath`'s shortest
         * paths), and the store's values made anew. A `WITH` of one row whose query holds any is not
         * read again ([Writer.oneRowColumns]). Read from the SQL as a word wherever it is, so one in a label or a text keeps
         * a list from being read again too, as it may.
         */
        val MAY_READ_OTHER_ROWS = Regex("\\b(LIMIT|OFFSET|FETCH|TABLESAMPLE|ROWNUM|ROW_NUMBER|SAMPLE|random\\w*|gen_random_uuid|SYS_GUID|clock_timestamp|timeofday|nextval|setval)\\b", RegexOption.IGNORE_CASE)

        /**
         * Whether [expression] holds a call of randomUUID() anywhere: in a comprehension's, a quantifier's, a reduce's or a
         * pattern comprehension's own expressions too, where [contains] does not look. Not in a subquery's query.
         */
        fun holdsAnew(expression: Expression): Boolean = when (expression) {
            is Expression.ListComprehension -> listOfNotNull(expression.list, expression.where, expression.projection).any(::holdsAnew)
            is Expression.Quantifier -> listOfNotNull(expression.list, expression.where).any(::holdsAnew)
            is Expression.Reduce -> listOf(expression.initial, expression.list, expression.expression).any(::holdsAnew)
            is Expression.PatternComprehension -> listOfNotNull(expression.where, expression.projection).any(::holdsAnew)
            else -> isAnew(expression) || children(expression).any(::holdsAnew)
        }

        /** Whether a clause of [query], or of a query it calls, holds a call of randomUUID() ([holdsAnew]) in its expressions. */
        fun holdsAnew(query: Query): Boolean = (listOf(query.clauses) + query.unions.map { it.clauses }).flatten().any { clause ->
            fun projected(projection: Projection) = (projection.items.map { it.expression } + projection.orderBy.map { it.expression }).any(::holdsAnew)
            when (clause) {
                is Clause.With -> projected(clause.projection) || clause.where?.let(::holdsAnew) == true
                is Clause.Return -> projected(clause.projection)
                is Clause.Unwind -> holdsAnew(clause.list)
                is Clause.Match -> clause.where?.let(::holdsAnew) == true
                is Clause.Call -> holdsAnew(clause.query)
                else -> false
            }
        }

        /**
         * [expression] with each randomUUID() in a comprehension's, a quantifier's, a reduce's or a pattern comprehension's own
         * expressions read beside the variable [seed], made anew for each row: `CASE WHEN seed IS NULL THEN null ELSE randomUUID() END`,
         * which is randomUUID() still, as [seed] is never null. So the subquery that works the body out reads the row, and a
         * store works it out again for each row, as it does not for a subquery that reads nothing of it (#412). One so read
         * already, beside one of the variables the compiler [made], is left as it is ([isSeeded]). Each item's variable is read beside [seed] too ([own]), the path's of a pattern
         * comprehension, named here where it has none: read beside the row's alone, a value bound in a subquery ([shared]) reads
         * nothing of the item, and Postgres and Oracle worked it out once for all of them, so `[x IN range(1, 20) WHERE left(randomUUID(), 1) < '8' | x]`
         * kept every item or none; and an aggregate of a pattern comprehension's body that reads only the row's columns is an
         * aggregate of the row's query, which Postgres refuses and SQLite works out over every row.
         */
        fun seeded(expression: Expression, seed: String, made: Set<String>, inBody: Boolean = false, own: List<String> = emptyList()): Expression = replaced(expression) { e ->
            fun body(part: Expression, variable: String) = seeded(part, seed, made, inBody = true, own = own + variable)
            fun same(part: Expression) = seeded(part, seed, made, inBody, own)
            when {
                isSeeded(e, made) -> e
                inBody && isAnew(e) -> {
                    val condition = (listOf(seed) + own).map<String, Expression> { Expression.Unary(Expression.Unary.Operator.IS_NULL, Expression.Variable(it)) }
                        .reduce { a, b -> Expression.Binary(Expression.Binary.Operator.AND, a, b) }
                    Expression.Case(null, listOf(condition to Expression.Literal(null)), e)
                }
                e is Expression.ListComprehension ->
                    e.copy(list = same(e.list), where = e.where?.let { body(it, e.variable) }, projection = e.projection?.let { body(it, e.variable) })
                e is Expression.Quantifier -> e.copy(list = same(e.list), where = e.where?.let { body(it, e.variable) })
                e is Expression.Reduce -> e.copy(initial = same(e.initial), list = same(e.list), expression = body(e.expression, e.variable))
                // Named only where its body holds one, so a statement without randomUUID() is compiled as it was.
                e is Expression.PatternComprehension && listOfNotNull(e.where, e.projection).any(::holdsAnew) -> {
                    val path = e.pattern.variable ?: "$seed path${own.size}"
                    e.copy(pattern = e.pattern.copy(variable = path), where = e.where?.let { body(it, path) }, projection = body(e.projection, path))
                }
                else -> null
            }
        }

        /**
         * Whether [expression] is a randomUUID() read beside a variable made first for the row, as [seeded] reads one: one of
         * those the compiler [made], never a variable of the statement's named alike, `` CASE WHEN `#anew1` IS NULL THEN null ELSE randomUUID() END ``,
         * which was taken for one and not read beside each item (#479).
         */
        fun isSeeded(expression: Expression, made: Set<String>): Boolean {
            if (expression !is Expression.Case) return false
            var condition = expression.alternatives.singleOrNull()?.first
            while (condition is Expression.Binary && condition.operator == Expression.Binary.Operator.AND) condition = condition.left
            return condition is Expression.Unary && condition.operator == Expression.Unary.Operator.IS_NULL &&
                (condition.operand as? Expression.Variable)?.name in made
        }

        fun isAggregate(expression: Expression): Boolean =
            expression == Expression.CountStar || (expression is Expression.Function && expression.name.lowercase() in AGGREGATES)

        /** Whether [aggregate] gives the same value whatever the order of its rows: all but `collect`. */
        fun isOrderBlind(aggregate: Expression): Boolean =
            aggregate == Expression.CountStar || (aggregate is Expression.Function && aggregate.name.lowercase() in ORDER_BLIND_AGGREGATES)

        /**
         * Whether [expression], an item that does not aggregate, is a key that an item that aggregates may read, as Neo4j
         * takes one there: a variable, or a variable's property. Not `x.a.b`, `x['a']` or `toUpper(x.a)`.
         */
        fun isPlainKey(expression: Expression): Boolean =
            expression is Expression.Variable || (expression is Expression.Property && expression.subject is Expression.Variable)

        /**
         * The lists [expression] reads item by item, in a subquery of its own: a comprehension's, a quantifier's or a reduce's,
         * what `IN` searches, what a slice, `reverse` or `tail` takes items of.
         */
        fun iterated(expression: Expression): List<Expression> = when (expression) {
            is Expression.ListComprehension -> listOf(expression.list)
            is Expression.Quantifier -> listOf(expression.list)
            is Expression.Reduce -> listOf(expression.list)
            is Expression.Slice -> listOf(expression.subject)
            is Expression.Binary -> if (expression.operator == Operator.IN) listOf(expression.right) else emptyList()
            is Expression.Function -> if (expression.name.lowercase() in setOf("reverse", "tail")) expression.arguments.take(1) else emptyList()
            else -> emptyList()
        }

        /** Whether [expression] holds an expression [test] holds of, outside a nested query of its own. */
        fun contains(expression: Expression, test: (Expression) -> Boolean): Boolean {
            if (test(expression)) return true
            return children(expression).any { contains(it, test) }
        }

        /**
         * Whether [expression] holds a subquery anywhere: in a comprehension's, a quantifier's or a pattern's
         * condition or properties too, where [contains] does not look.
         */
        fun holdsSubquery(expression: Expression): Boolean = when (expression) {
            is Expression.Subquery -> true
            is Expression.ListComprehension -> listOfNotNull(expression.list, expression.where, expression.projection).any(::holdsSubquery)
            is Expression.Quantifier -> listOfNotNull(expression.list, expression.where).any(::holdsSubquery)
            is Expression.Reduce -> listOf(expression.initial, expression.list, expression.expression).any(::holdsSubquery)
            is Expression.PatternComprehension -> holdsSubquery(expression.pattern) || listOfNotNull(expression.where, expression.projection).any(::holdsSubquery)
            is Expression.PatternPredicate -> holdsSubquery(expression.pattern)
            is Expression.Exists -> expression.patterns.any(::holdsSubquery) || expression.where?.let(::holdsSubquery) == true
            else -> children(expression).any(::holdsSubquery)
        }

        /** Whether [pattern] holds a subquery in its parts' properties or a quantified path pattern's condition. */
        fun holdsSubquery(pattern: Pattern): Boolean =
            pattern.nodes.any { it.properties?.let(::holdsSubquery) == true } ||
                pattern.relationships.any { relationship ->
                    relationship.properties?.let(::holdsSubquery) == true ||
                        relationship.group?.let { holdsSubquery(it.pattern) || it.where?.let(::holdsSubquery) == true } == true
                }

        /**
         * [expression] with each function's name in lower case, in a comprehension's, a quantifier's or a reduce's body too: the
         * same for two expressions that are the same to Neo4j, which names a function in any case. For comparing only.
         */
        fun keyOf(expression: Expression): Expression = replaced(expression) { part ->
            when (part) {
                is Expression.Function -> part.copy(name = part.name.lowercase(), arguments = part.arguments.map(::keyOf))
                is Expression.ListComprehension -> part.copy(list = keyOf(part.list), where = part.where?.let(::keyOf), projection = part.projection?.let(::keyOf))
                is Expression.Quantifier -> part.copy(list = keyOf(part.list), where = part.where?.let(::keyOf))
                is Expression.Reduce -> part.copy(initial = keyOf(part.initial), list = keyOf(part.list), expression = keyOf(part.expression))
                else -> null
            }
        }

        /** Whether [expression], outside its aggregates, holds one of [parts], in a comprehension's, a quantifier's or a reduce's body too. */
        fun readsOutsideAggregates(expression: Expression, parts: Set<Expression>): Boolean = !isAggregate(expression) && (
            expression in parts || (children(expression) + when (expression) {
                is Expression.ListComprehension -> listOfNotNull(expression.where, expression.projection)
                is Expression.Quantifier -> listOfNotNull(expression.where)
                is Expression.Reduce -> listOf(expression.expression)
                else -> emptyList()
            }).any { readsOutsideAggregates(it, parts) }
            )

        /** The variables [expression] names outside its aggregates: what an aggregating projection is grouped by. */
        fun variablesOutsideAggregates(expression: Expression): Set<String> = when {
            isAggregate(expression) -> emptySet()
            expression is Expression.Variable -> setOf(expression.name)
            expression is Expression.MapProjection -> setOf(expression.variable) + children(expression).flatMap(::variablesOutsideAggregates)
            else -> children(expression).flatMap(::variablesOutsideAggregates).toSet()
        }

        /**
         * Every variable [expression] names, its nested queries' and comprehensions' among them: a name a
         * comprehension binds of its own may be among them too, which costs no more than a variable read
         * that is not needed.
         */
        fun variablesIn(expression: Expression): Set<String> = when (expression) {
            is Expression.Variable -> setOf(expression.name)
            is Expression.MapProjection -> setOf(expression.variable) +
                expression.elements.filterIsInstance<Expression.MapProjection.Element.Variable>().map { it.name } + children(expression).flatMap(::variablesIn)
            is Expression.ListComprehension -> listOfNotNull(expression.list, expression.where, expression.projection).flatMap(::variablesIn).toSet()
            is Expression.Quantifier -> listOfNotNull(expression.list, expression.where).flatMap(::variablesIn).toSet()
            is Expression.Reduce -> listOf(expression.initial, expression.list, expression.expression).flatMap(::variablesIn).toSet()
            is Expression.PatternComprehension -> variablesIn(expression.pattern) + listOfNotNull(expression.where, expression.projection).flatMap(::variablesIn)
            is Expression.PatternPredicate -> variablesIn(expression.pattern)
            is Expression.Exists -> expression.patterns.flatMap(::variablesIn).toSet() + (expression.where?.let(::variablesIn) ?: emptySet())
            else -> children(expression).flatMap(::variablesIn).toSet()
        }

        /**
         * The variables [expression] reads of the scope it is in: those [variablesIn] gives, but for a name that a comprehension,
         * a quantifier or a reduce binds of its own and reads only inside, so `[m IN [p.name] | m]` reads `p` alone. A pattern's
         * new variables can't be named so in Cypher, nor a subquery's, so a pattern's are as [variablesIn] gives them.
         */
        fun variablesReadIn(expression: Expression): Set<String> = when (expression) {
            is Expression.Variable -> setOf(expression.name)
            is Expression.MapProjection -> setOf(expression.variable) +
                expression.elements.filterIsInstance<Expression.MapProjection.Element.Variable>().map { it.name } + children(expression).flatMap(::variablesReadIn)
            // A set: a list less a name loses only its first, so a `y` the WHERE and the projection both read would stay.
            is Expression.ListComprehension -> variablesReadIn(expression.list) + (listOfNotNull(expression.where, expression.projection).flatMap(::variablesReadIn).toSet() - expression.variable)
            is Expression.Quantifier -> variablesReadIn(expression.list) + (expression.where?.let(::variablesReadIn).orEmpty() - expression.variable)
            is Expression.Reduce -> variablesReadIn(expression.initial) + variablesReadIn(expression.list) +
                (variablesReadIn(expression.expression) - expression.accumulator - expression.variable)
            is Expression.PatternComprehension -> variablesIn(expression.pattern) + listOfNotNull(expression.where, expression.projection).flatMap(::variablesReadIn)
            is Expression.PatternPredicate -> variablesIn(expression.pattern)
            is Expression.Exists -> expression.patterns.flatMap(::variablesIn).toSet() + expression.where?.let(::variablesReadIn).orEmpty()
            else -> children(expression).flatMap(::variablesReadIn).toSet()
        }

        /** Every parameter [expression] names, in any expression it holds. */
        fun parametersIn(expression: Expression): Set<String> = when (expression) {
            is Expression.Parameter -> setOf(expression.name)
            is Expression.ListComprehension -> listOfNotNull(expression.list, expression.where, expression.projection).flatMap(::parametersIn).toSet()
            is Expression.Quantifier -> listOfNotNull(expression.list, expression.where).flatMap(::parametersIn).toSet()
            is Expression.Reduce -> listOf(expression.initial, expression.list, expression.expression).flatMap(::parametersIn).toSet()
            is Expression.PatternComprehension -> listOfNotNull(expression.where, expression.projection).flatMap(::parametersIn).toSet()
            else -> children(expression).flatMap(::parametersIn).toSet()
        }

        /** Every variable [pattern] names, of its parts or in their properties. */
        fun variablesIn(pattern: Pattern): Set<String> =
            pattern.nodes.flatMap { listOfNotNull(it.variable) + (it.properties?.let(::variablesIn) ?: emptySet()) }.toSet() +
                pattern.relationships.flatMap { relationship ->
                    listOfNotNull(relationship.variable) + (relationship.properties?.let(::variablesIn) ?: emptySet()) +
                        (relationship.group?.let { variablesIn(it.pattern) + (it.where?.let(::variablesIn) ?: emptySet()) } ?: emptySet())
                }

        /** [expression] with each part [replacement] gives a replacement for replaced, among those [children] finds. */
        fun replaced(expression: Expression, replacement: (Expression) -> Expression?): Expression {
            replacement(expression)?.let { return it }
            fun r(part: Expression) = replaced(part, replacement)
            return when (expression) {
                is Expression.Property -> expression.copy(subject = r(expression.subject))
                is Expression.HasLabels -> expression.copy(subject = r(expression.subject))
                is Expression.ListLiteral -> expression.copy(items = expression.items.map(::r))
                is Expression.MapLiteral -> expression.copy(entries = expression.entries.map { (key, value) -> key to r(value) })
                is Expression.MapProjection -> expression.copy(
                    elements = expression.elements.map { if (it is Expression.MapProjection.Element.Entry) it.copy(value = r(it.value)) else it },
                )
                is Expression.Binary -> expression.copy(left = r(expression.left), right = r(expression.right))
                is Expression.Unary -> expression.copy(operand = r(expression.operand))
                is Expression.Index -> expression.copy(subject = r(expression.subject), index = r(expression.index))
                is Expression.Slice -> expression.copy(subject = r(expression.subject), from = expression.from?.let(::r), to = expression.to?.let(::r))
                is Expression.Function -> expression.copy(arguments = expression.arguments.map(::r))
                is Expression.Case -> expression.copy(
                    subject = expression.subject?.let(::r),
                    alternatives = expression.alternatives.map { (condition, result) -> r(condition) to r(result) },
                    otherwise = expression.otherwise?.let(::r),
                )
                is Expression.ListComprehension -> expression.copy(list = r(expression.list))
                is Expression.Reduce -> expression.copy(initial = r(expression.initial), list = r(expression.list))
                is Expression.Quantifier -> expression.copy(list = r(expression.list))
                else -> expression
            }
        }

        fun children(expression: Expression): List<Expression> = when (expression) {
            is Expression.Property -> listOf(expression.subject)
            is Expression.HasLabels -> listOf(expression.subject)
            is Expression.ListLiteral -> expression.items
            is Expression.MapLiteral -> expression.entries.map { it.second }
            is Expression.MapProjection -> expression.elements.mapNotNull { (it as? Expression.MapProjection.Element.Entry)?.value }
            is Expression.Binary -> listOf(expression.left, expression.right)
            is Expression.Unary -> listOf(expression.operand)
            is Expression.Index -> listOf(expression.subject, expression.index)
            is Expression.Slice -> listOfNotNull(expression.subject, expression.from, expression.to)
            is Expression.Function -> expression.arguments
            is Expression.Case -> listOfNotNull(expression.subject, expression.otherwise) + expression.alternatives.flatMap { listOf(it.first, it.second) }
            is Expression.ListComprehension -> listOf(expression.list)
            is Expression.Reduce -> listOf(expression.initial, expression.list)
            is Expression.Quantifier -> listOf(expression.list)
            else -> emptyList()
        }

        /**
         * Each text [query] holds anywhere, as far as its first space, added to [texts]: each of its variables' names, and
         * more (an alias, a label, a key, a parameter's or a function's name, a text it gives), which is as much as a name made
         * for it, with no space, needs to keep clear of: see `Writer.hidden`.
         */
        fun textsIn(query: Query, texts: MutableSet<String>) = Texts(texts).query(query)

        /**
         * Whether [query], with its parameters' values [parameters], may work NaN or an infinity out where it is given none: it
         * divides, or takes `%` of, a value by one that is not a number other than 0, which a float divided by zero gives; or it
         * takes `toFloat` of a value that is not a number, which a text that names one gives (`'NaN'`, `'-Infinity'`). Anywhere
         * in it, as [textsIn] reads it through.
         */
        fun worksOutNonFinite(query: Query, parameters: Map<String, Any?>): Boolean {
            fun given(expression: Expression) = givenValue(expression, parameters)
            fun nonZero(expression: Expression) = (given(expression) as? Number)?.toDouble()?.let { it != 0.0 } == true
            // A value of the application's own class may be a text that names one, as the host's encoder writes it (#334).
            fun number(expression: Expression) = known(expression) && given(expression).let { if (it is String) !nonFiniteText(it) else it is Number || StoreValues.own(it) }
            var found = false
            Texts(mutableSetOf()) { expression ->
                found = found || when {
                    expression is Expression.Binary && (expression.operator == Operator.DIVIDE || expression.operator == Operator.MODULO) -> !nonZero(expression.right)
                    expression is Expression.Function && expression.name.lowercase() == "tofloat" -> expression.arguments.any { !number(it) }
                    else -> false
                }
            }.query(query)
            return found
        }

        /**
         * Whether [query], with its parameters' values [parameters], given no NaN or infinity, may work NaN out of an infinity it
         * reads, where the store holds infinities (drivine4j#668), as [worksOutNonFinite] does not find: it adds or subtracts two
         * values that may be infinities, as `∞ - ∞` is; multiplies one by a value not given as a finite number other than 0, as
         * `∞ * 0` is; takes `%` of one, as `∞ % 2` is; or sums or averages them, as a group that holds both infinities is.
         *
         * A value may be an infinity unless its form says it is none: a literal or a parameter given finite, a value that is no
         * number, a function whose value is none ([FINITE_FUNCTIONS]), or a variable bound only to such values, as the statement
         * binds each name anywhere in it (`UNWIND`, `AS`, `IN`, a `reduce`'s accumulator). So a statement over values it is given
         * compiles as it did, and one over values it reads may work NaN out.
         */
        fun worksOutNaN(query: Query, parameters: Map<String, Any?>): Boolean {
            fun given(expression: Expression) = givenValue(expression, parameters)
            fun finite(expression: Expression) = known(expression) && (given(expression) as? Number)?.toDouble()?.isFinite() != false
            fun finiteNonZero(expression: Expression) = (given(expression) as? Number)?.toDouble()?.let { it.isFinite() && it != 0.0 } == true
            // What each is, kept so that a long chain of `+` is read once: by its form, so a form read again is the same.
            val noNumbers = HashMap<Expression, Boolean>()
            val infinities = HashMap<Expression, Boolean>()
            // A value that is no number, so that `+` of it is none either: a text, a list, a map, or a temporal value.
            // One of the application's own class may be a number, as the host's encoder writes it (#334).
            fun noNumber(expression: Expression): Boolean = noNumbers.getOrPut(expression) {
                when (expression) {
                    is Expression.Literal, is Expression.Parameter -> given(expression).let { it != null && it !is Number && StoreValues.own(it) }
                    is Expression.ListLiteral, is Expression.MapLiteral, is Expression.MapProjection, is Expression.ListComprehension,
                    is Expression.PatternComprehension -> true
                    is Expression.Function -> expression.name.lowercase() in NO_NUMBER_FUNCTIONS
                    is Expression.Binary -> expression.operator == Operator.ADD && (noNumber(expression.left) || noNumber(expression.right))
                    else -> false
                }
            }
            // Each value a name is bound to, and whether it is bound to each item of it, a list, in place of it.
            val bindings = mutableMapOf<String, MutableList<Pair<Expression, Boolean>>>()
            Texts(mutableSetOf(), bind = { name, value, items -> bindings.getOrPut(name) { mutableListOf() } += value to items }).query(query)
            val infiniteNames = mutableSetOf<String>()
            fun infinite(expression: Expression): Boolean = infinities.getOrPut(expression) {
                when (expression) {
                    is Expression.Literal, is Expression.Parameter -> !finite(expression)
                    is Expression.Unary -> expression.operator == Expression.Unary.Operator.NEGATE && infinite(expression.operand)
                    is Expression.Binary -> when (expression.operator) {
                        Operator.ADD -> !noNumber(expression.left) && !noNumber(expression.right) && (infinite(expression.left) || infinite(expression.right))
                        Operator.SUBTRACT, Operator.MULTIPLY -> infinite(expression.left) || infinite(expression.right)
                        Operator.DIVIDE, Operator.POWER -> true
                        else -> false
                    }
                    is Expression.Function -> expression.name.lowercase() !in FINITE_FUNCTIONS
                    is Expression.Case -> expression.alternatives.any { infinite(it.second) } || expression.otherwise?.let(::infinite) == true
                    is Expression.Variable -> expression.name !in bindings || expression.name in infiniteNames
                    is Expression.Reduce -> infinite(expression.initial) || infinite(expression.expression)
                    is Expression.Property, is Expression.Index -> true
                    else -> false
                }
            }
            fun itemsInfinite(list: Expression): Boolean = when (list) {
                is Expression.Literal, is Expression.Parameter -> holdsNonFinite(given(list))
                is Expression.ListLiteral -> list.items.any(::infinite)
                is Expression.ListComprehension -> list.projection?.let(::infinite) ?: itemsInfinite(list.list)
                is Expression.Function -> when (list.name.lowercase()) {
                    "collect" -> list.arguments.any(::infinite)
                    else -> list.name.lowercase() !in NO_NUMBER_FUNCTIONS
                }
                else -> true
            }
            // The names that may be infinities: none to start with, and each bound to one, until no more are.
            do {
                val before = infiniteNames.size
                bindings.forEach { (name, bound) ->
                    if (name !in infiniteNames && bound.any { (value, items) -> if (items) itemsInfinite(value) else infinite(value) }) {
                        infiniteNames += name
                        infinities.clear()
                    }
                }
            } while (infiniteNames.size != before)
            var found = false
            Texts(mutableSetOf()) { expression ->
                found = found || when {
                    expression is Expression.Function -> expression.name.lowercase() in setOf("sum", "avg") && expression.arguments.any(::infinite)
                    expression !is Expression.Binary -> false
                    expression.operator == Operator.ADD || expression.operator == Operator.SUBTRACT -> infinite(expression.left) && infinite(expression.right)
                    expression.operator == Operator.MULTIPLY ->
                        (infinite(expression.left) && !finiteNonZero(expression.right)) || (infinite(expression.right) && !finiteNonZero(expression.left))
                    expression.operator == Operator.MODULO -> infinite(expression.left)
                    else -> false
                }
            }.query(query)
            return found
        }

        /** The value [expression] is, where it is a literal, a parameter or one negated: its parameters' values are [parameters]. */
        private fun givenValue(expression: Expression, parameters: Map<String, Any?>): Any? = when (expression) {
            is Expression.Literal -> expression.value
            is Expression.Parameter -> parameters[expression.name]
            is Expression.Unary -> if (expression.operator == Expression.Unary.Operator.NEGATE) givenValue(expression.operand, parameters) else null
            else -> null
        }

        /** Whether [expression] is a literal, a parameter or one negated: see [givenValue]. */
        private fun known(expression: Expression): Boolean = expression is Expression.Literal || expression is Expression.Parameter ||
            (expression is Expression.Unary && expression.operator == Expression.Unary.Operator.NEGATE && known(expression.operand))

        /**
         * Whether [text] names NaN or an infinity, as Java reads a double, which Neo4j's `toFloat` takes it as, or is a number
         * past a double's range with Cypher's spaces around it ([CYPHER_NUMBER]), which it reads as an infinity too
         * (`'\u00A01e400'`, drivine4j#692): a name with them around it is no name (`'\u00A0NaN'` is null).
         */
        fun nonFiniteText(text: String) = sequenceOf(text.trim { it <= ' ' }, text.takeIf(CYPHER_NUMBER::matches)?.trim { char -> CYPHER_SPACES.any { char.code in it } })
            .any { it != null && org.drivine.cypher.json.parseDoubleOrNull(it)?.isFinite() == false }

        /** The texts `toFloat` takes as NaN, the infinity and the negative one, as Java reads them, spaces around them allowed. */
        const val NAN_NAME = """^\s*[+-]?NaN\s*$"""
        const val INFINITY_NAME = """^\s*\+?Infinity\s*$"""
        const val NEGATIVE_INFINITY_NAME = """^\s*-Infinity\s*$"""

        /** Cypher's spaces, which may come around a number written in Cypher: tab to CR, U+001C to the space, and Unicode's. */
        val CYPHER_SPACES = listOf(0x09..0x0D, 0x1C..0x20, 0x85..0x85, 0xA0..0xA0, 0x1680..0x1680, 0x2000..0x200A, 0x2028..0x2029,
            0x202F..0x202F, 0x205F..0x205F, 0x3000..0x3000)

        /**
         * [CYPHER_SPACES] as a class of a regular expression, each character escaped, as Java, JavaScript, Python and
         * Postgres read it.
         */
        val CYPHER_SPACE = CYPHER_SPACES.joinToString("", "[", "]") { if (it.first == it.last) escaped(it.first) else "${escaped(it.first)}-${escaped(it.last)}" }

        /**
         * A number written in Cypher, with [CYPHER_SPACE] around it, and a minus, as a regular expression that ends in
         * [end], the store's end of a text: a float, with digits after its point or an exponent, or a whole number with no 0
         * before it, which Neo4j reads up to a long's ends, and so only one well in range, up to 8999999999999999999.
         * Cypher's other forms, a minus with a space after it, and a whole number nearer a long's ends are left out, null
         * (drivine4j#696).
         */
        fun cypherNumberText(end: String) = "^$CYPHER_SPACE*-?((0|[1-9][0-9]*)(\\.[0-9]+([eE][+-]?[0-9]+)?|[eE][+-]?[0-9]+)|\\.[0-9]+([eE][+-]?[0-9]+)?|" +
            "0|[1-9][0-9]{0,17}|[1-8][0-9]{18})$CYPHER_SPACE*$end"

        /** [cypherNumberText] as the compiler reads a text it is given, which [nonFiniteText] reads past a double's range. */
        private val CYPHER_NUMBER = Regex(cypherNumberText("$"))

        private fun escaped(code: Int) = if (code < 0x100) "\\x" + code.toString(16).padStart(2, '0') else "\\u" + code.toString(16).padStart(4, '0')

        /**
         * The most ids one list of ids of [query] may hold, its nodes' or its relationships': null where a walk of it has no
         * bound. A list is a path's or a walk's, and holds the ids of one pattern only: the node it starts from, and for each
         * relationship of the pattern its id, or a walk's, each step's (a quantified path pattern's step takes each of its
         * relationships) to its bound. So it is the most any one pattern of the statement holds, anywhere in it.
         */
        fun mostIds(query: Query): Long? {
            var most: Long? = 1
            fun ids(relationship: RelationshipPattern): Long? {
                val range = relationship.range ?: return 1
                val step = relationship.group?.pattern?.relationships?.let { inner -> if (inner.any { it.range != null }) return null else inner.size } ?: 1
                return range.max?.let { it.toLong() * step }
            }
            Texts(mutableSetOf(), patterned = { pattern ->
                val ids = pattern.relationships.fold(1L as Long?) { sum, relationship -> sum?.let { s -> ids(relationship)?.let { s + it } } }
                most = most?.let { m -> ids?.let { maxOf(m, it) } }
            }).query(query)
            return most
        }

        /**
         * What [textsIn] adds each text to, [texts], as it reads a statement through, what it gives each name it binds, with the value
         * bound and whether to each item of it, a list, [bind], each pattern it reads, [patterned], and each expression, [read].
         */
        private class Texts(
            val texts: MutableSet<String>,
            val bind: (String, Expression, Boolean) -> Unit = { _, _, _ -> },
            val patterned: (Pattern) -> Unit = {},
            // Last, as a statement's reads are given as a trailing lambda.
            val read: (Expression) -> Unit = {},
        ) {
            fun text(text: String?) {
                if (text != null) texts += text.substringBefore(' ')
            }

            fun value(value: Any?) {
                when (value) {
                    is String -> text(value)
                    is Iterable<*> -> value.forEach(::value)
                    is Map<*, *> -> value.forEach { (key, item) -> value(key); value(item) }
                    is Array<*> -> value.forEach(::value)
                }
            }

            fun query(query: Query) {
                clauses(query.clauses)
                query.unions.forEach { clauses(it.clauses) }
            }

            fun clauses(clauses: List<Clause>): Unit = clauses.forEach { clause ->
                when (clause) {
                    is Clause.Match -> { clause.patterns.forEach(::pattern); expression(clause.where) }
                    is Clause.Unwind -> { expression(clause.list); text(clause.variable); bind(clause.variable, clause.list, true) }
                    is Clause.With -> { projection(clause.projection); expression(clause.where) }
                    is Clause.Create -> clause.patterns.forEach(::pattern)
                    is Clause.Merge -> { pattern(clause.pattern); (clause.onCreate + clause.onMatch).forEach(::setItem) }
                    is Clause.Set -> clause.items.forEach(::setItem)
                    is Clause.Remove -> clause.items.forEach { item ->
                        when (item) {
                            is RemoveItem.Property -> { text(item.variable); text(item.key) }
                            is RemoveItem.Labels -> { text(item.variable); item.labels.forEach(::text) }
                        }
                    }
                    is Clause.Delete -> clause.expressions.forEach(::expression)
                    is Clause.Call -> { query(clause.query); clause.imports?.forEach(::text) }
                    is Clause.VectorSearch -> {
                        text(clause.index); expression(clause.k); expression(clause.vector); expression(clause.where)
                        clause.node?.let(::text); clause.score?.let(::text)
                    }
                    is Clause.Foreach -> { text(clause.variable); expression(clause.list); bind(clause.variable, clause.list, true); clauses(clause.clauses) }
                    is Clause.Return -> projection(clause.projection)
                }
            }

            fun setItem(item: SetItem) {
                when (item) {
                    is SetItem.Property -> { text(item.variable); text(item.key); expression(item.value) }
                    is SetItem.Replace -> { text(item.variable); expression(item.value) }
                    is SetItem.Add -> { text(item.variable); expression(item.value) }
                    is SetItem.Labels -> { text(item.variable); item.labels.forEach(::text) }
                }
            }

            fun projection(projection: Projection) {
                projection.items.forEach { expression(it.expression); text(it.name); bind(it.name, it.expression, false) }
                projection.orderBy.forEach { expression(it.expression) }
                expression(projection.skip)
                expression(projection.limit)
            }

            fun pattern(pattern: Pattern) {
                patterned(pattern)
                text(pattern.variable)
                pattern.nodes.forEach { node -> text(node.variable); node.labels.forEach(::text); expression(node.properties) }
                pattern.relationships.forEach { relationship ->
                    text(relationship.variable)
                    relationship.types.forEach(::text)
                    expression(relationship.properties)
                    relationship.group?.let { pattern(it.pattern); expression(it.where) }
                }
            }

            fun expression(expression: Expression?) {
                if (expression != null) read(expression)
                when (expression) {
                    null, Expression.CountStar -> {}
                    is Expression.Literal -> value(expression.value)
                    is Expression.Parameter -> text(expression.name)
                    is Expression.Variable -> text(expression.name)
                    is Expression.Property -> { expression(expression.subject); text(expression.key) }
                    is Expression.HasLabels -> { expression(expression.subject); expression.labels.forEach(::text) }
                    is Expression.MapLiteral -> expression.entries.forEach { (key, value) -> text(key); expression(value) }
                    is Expression.MapProjection -> {
                        text(expression.variable)
                        expression.elements.forEach { element ->
                            when (element) {
                                is Expression.MapProjection.Element.Selected -> text(element.key)
                                is Expression.MapProjection.Element.Entry -> { text(element.key); expression(element.value) }
                                is Expression.MapProjection.Element.Variable -> text(element.name)
                                Expression.MapProjection.Element.All -> {}
                            }
                        }
                    }
                    is Expression.Function -> { text(expression.name); expression.arguments.forEach(::expression) }
                    is Expression.ListComprehension -> {
                        text(expression.variable); expression(expression.list); expression(expression.where); expression(expression.projection)
                        bind(expression.variable, expression.list, true)
                    }
                    is Expression.Quantifier -> { text(expression.variable); expression(expression.list); expression(expression.where); bind(expression.variable, expression.list, true) }
                    is Expression.Reduce -> {
                        text(expression.accumulator); text(expression.variable)
                        expression(expression.initial); expression(expression.list); expression(expression.expression)
                        bind(expression.accumulator, expression.initial, false); bind(expression.accumulator, expression.expression, false); bind(expression.variable, expression.list, true)
                    }
                    is Expression.PatternComprehension -> { pattern(expression.pattern); expression(expression.where); expression(expression.projection) }
                    is Expression.PatternPredicate -> pattern(expression.pattern)
                    is Expression.Exists -> { expression.patterns.forEach(::pattern); expression(expression.where) }
                    is Expression.Subquery -> query(expression.query)
                    // No else: a kind of expression added later is not compiled until it is read here too.
                    is Expression.ListLiteral, is Expression.Binary, is Expression.Unary, is Expression.Index, is Expression.Slice, is Expression.Case ->
                        children(expression).forEach(::expression)
                }
            }
        }
    }

    // ----- Columns of a value -----

    /** The select-list entries that carry this value out of a query, under [name]. */
    private fun Value.columns(name: String): List<String> = when (this) {
        // A value in flight is carried so, and made whole where it is read whole (see [columnsOf]).
        is Value.Json -> listOf("${inflight ?: sql} AS $name") + listOfNotNull(identity?.let { "$it AS ${name}_identity" }) +
            keys.orEmpty().mapIndexed { k, key -> "$key AS ${name}k${k + 1}" }
        is Value.Entities -> listOf("$ids AS $name")
        is Value.Bool -> listOf("$sql AS $name")
        is Value.Node -> listOf("$nid AS ${name}_nid", "$labels AS ${name}_labels", "$props AS ${name}_props", "$stamp AS ${name}_stamp")
        is Value.Relationship -> listOf("$eid AS ${name}_eid", "$src AS ${name}_src", "$dst AS ${name}_dst", "$type AS ${name}_type", "$props AS ${name}_props")
        is Value.Path -> listOf("$nids AS ${name}_nids", "$eids AS ${name}_eids")
    }

    /**
     * This value, read from the columns [columns] gave it under [name] in the query named [alias]. Without
     * a [name], a value whose columns were named for a query not yet named ([PENDING]) is read from [alias].
     */
    private fun Value.columnsOf(alias: String, name: String? = null): Value {
        if (name == null) return withAlias(alias)
        val prefix = "$alias."
        val base = name
        return when (this) {
            // Read from its column: the SQL a tag was made by is the query's before it, not this one's. A value in flight is still in
            // flight there, and whole where it is read whole: so a sum carried on and only summed again, or read for a field, is
            // never given its key (see [Value.Json.inflight]).
            is Value.Json -> "$prefix$base".let { column ->
                copy(sql = if (inflight != null) completed(column) else column, identity = identity?.let { "$prefix${base}_identity" }, tagText = null, tagKey = null,
                    inflight = inflight?.let { column }, inflightItems = null, keys = keys?.indices?.map { "$prefix${base}k${it + 1}" })
            }
            is Value.Entities -> Value.Entities("$prefix$base", relationships, flat = flat)
            is Value.Bool -> Value.Bool("$prefix$base")
            is Value.Node -> copy(nid = "$prefix${base}_nid", labels = "$prefix${base}_labels", props = "$prefix${base}_props", stamp = "$prefix${base}_stamp")
            is Value.Relationship -> copy(eid = "$prefix${base}_eid", src = "$prefix${base}_src", dst = "$prefix${base}_dst", type = "$prefix${base}_type", props = "$prefix${base}_props")
            is Value.Path -> Value.Path("$prefix${base}_nids", "$prefix${base}_eids")
        }
    }

    /** This value with [PENDING] read as [alias]. */
    private fun Value.withAlias(alias: String): Value = mapSql { it.replace(PENDING, alias) }

    /**
     * This value, whose columns are named for a query not yet named ([PENDING]), read from the rows named [name] that
     * a [lateral] join gives, of the columns [columns].
     */
    private fun Value.laterally(name: String, columns: List<Pair<String, Boolean>>): Value {
        val json = columns.toMap()
        return mapSql { sql -> PENDING_COLUMN.replace(sql) { lateralColumn(name, it.groupValues[1], json.getValue(it.groupValues[1])) } }
    }

    /** This value with each piece of its SQL [transform]ed. */
    private fun Value.mapSql(transform: (String) -> String): Value = when (this) {
        is Value.Json -> copy(sql = transform(sql), identity = identity?.let(transform), tagText = tagText?.let(transform), tagKey = tagKey?.let(transform), inflight = inflight?.let(transform), inflightItems = inflightItems?.let(transform), keys = keys?.map(transform))
        is Value.Entities -> copy(ids = transform(ids), gathered = gathered?.let(transform))
        is Value.Bool -> copy(sql = transform(sql))
        is Value.Node -> copy(nid = transform(nid), labels = transform(labels), props = transform(props), stamp = transform(stamp))
        is Value.Relationship -> copy(eid = transform(eid), src = transform(src), dst = transform(dst), type = transform(type), props = transform(props))
        is Value.Path -> Value.Path(transform(nids), transform(eids))
    }

    /** The columns [columns] gives this value under [name], each named and whether it holds JSON, in the same order. */
    private fun Value.columnKinds(name: String): List<Pair<String, Boolean>> = when (this) {
        is Value.Json -> listOf(name to true) + listOfNotNull(identity?.let { "${name}_identity" to true }) + keys.orEmpty().indices.map { "${name}k${it + 1}" to false }
        is Value.Entities -> listOf(name to true)
        is Value.Bool -> listOf(name to false)
        is Value.Node -> listOf("${name}_nid" to false, "${name}_labels" to true, "${name}_props" to true, "${name}_stamp" to false)
        is Value.Relationship -> listOf("${name}_eid" to false, "${name}_src" to false, "${name}_dst" to false, "${name}_type" to false, "${name}_props" to true)
        is Value.Path -> listOf("${name}_nids" to false, "${name}_eids" to false)
    }

    /**
     * Whether this value may be a number that is no integer the statement makes: not where it makes it of another kind, a
     * text, a list, a temporal value, a truth value, a map, or an integer, which the store's JSON compares exactly.
     */
    private fun Value.Json.mayBeNumber() = (known == null || known == Value.Known.FLOAT) && !integer && !text && !list && temporal == null && identity == null

    /**
     * Whether this value is grouped, kept distinct and compared in a `UNION` by [groupedValue]: where it [mayBeNumber], or, where
     * the store [keysContainers], where it is a list or a map the statement makes that may hold a number ([mayHoldNumberWithin]).
     */
    private fun Value.Json.keyedByValue() = mayBeNumber() || (keysContainers && mayHoldNumberWithin())

    /**
     * Whether a group or a `DISTINCT` keys this value by [groupedBy]: where it is [keyedByValue], or, where the store
     * [groupsContainers], a list or a map the statement makes that may hold a number ([mayHoldNumberWithin]).
     */
    private fun Value.Json.groupedByValue() = keyedByValue() || (groupsContainers && mayHoldNumberWithin())

    /**
     * The terms a group keys this value by, read as [json], where it is [groupedByValue]: a value that may be a number by
     * [groupedValue], which keys it as a list or a map too where the statement doesn't know its kind; a list or a map the statement
     * makes by [groupedContainer].
     */
    private fun Value.Json.groupedBy(json: String): List<String>? = when {
        mayBeNumber() -> groupedValue(json, container = known == null)
        groupsContainers && mayHoldNumberWithin() -> groupedContainer(json)
        else -> groupedValue(json)
    }

    /** This value, read as [json], as the query that groups by its [groupedBy] reads it: [groupedItem], or [groupedContainerItem]. */
    private fun Value.Json.groupedRead(json: String): String =
        if (!mayBeNumber() && groupsContainers && mayHoldNumberWithin()) groupedContainerItem(json) else groupedItem(json)

    /**
     * Whether this value is a list or a map the statement makes that may hold a number, at any depth: not one of texts, truth
     * values or temporal values ([Value.Json.itemsKnown], [Value.Json.items]), nor one that holds a node or a relationship,
     * which is compared by its identity too.
     */
    private fun Value.Json.mayHoldNumberWithin() = (list || known == Value.Known.LIST || known == Value.Known.MAP) && !texts && items == null &&
        itemItems == null && identity == null && itemsKnown.let { it == null || it == Value.Items.NUMBER || it == Value.Items.LIST || it == Value.Items.MAP || it == Value.Items.ONE }

    /**
     * Whether this value may be a list or a map that holds a number: one the statement makes ([mayHoldNumberWithin]), or a value
     * of a kind it does not know, which may be a number too ([mayBeNumber]).
     */
    private fun Value.Json.mayHoldNumberInside() = mayHoldNumberWithin() || mayBeNumber() && known == null

    /**
     * [numberKeys] of [json] written out, not bound in a subquery: as a query carries them beside the value ([keyed]), and
     * under an aggregate, which binds none.
     */
    protected fun groupedNumberKeys(json: String): List<String> {
        val was = sharing
        sharing = false
        try {
            return numberKeys(json)
        } finally {
            sharing = was
        }
    }

    /**
     * What a projection that aggregates is grouped by, to keep this value: a node by its columns; a value in flight as it is
     * carried ([columns]), which keeps the groups of a whole one; and a value that may be a number as the store groups one by
     * its value ([groupedValue]), where it groups its JSON otherwise.
     */
    private fun Value.groupKeys(): List<String> = when (this) {
        is Value.Json -> (inflight ?: sql).let { value -> (if (groupedByValue()) groupedBy(value) else null) ?: listOf(value) } + listOfNotNull(identity)
        is Value.Entities -> listOf(ids)
        is Value.Bool -> listOf(sql)
        is Value.Node -> listOf(nid, labels, props, stamp)
        is Value.Relationship -> listOf(eid, src, dst, type, props)
        is Value.Path -> listOf(nids, eids)
    }
}
