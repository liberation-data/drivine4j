package org.drivine.cypher

import org.antlr.v4.kotlinruntime.BailErrorStrategy
import org.antlr.v4.kotlinruntime.BaseErrorListener
import org.antlr.v4.kotlinruntime.CharStreams
import org.antlr.v4.kotlinruntime.CommonTokenStream
import org.antlr.v4.kotlinruntime.RecognitionException
import org.antlr.v4.kotlinruntime.Recognizer
import org.antlr.v4.kotlinruntime.atn.PredictionMode
import org.antlr.v4.kotlinruntime.misc.ParseCancellationException
import org.antlr.v4.kotlinruntime.tree.ParseTree
import org.antlr.v4.kotlinruntime.tree.TerminalNode
import org.drivine.cypher.CompilerException
import org.drivine.cypher.ast.Clause
import org.drivine.cypher.ast.Expression
import org.drivine.cypher.ast.NodePattern
import org.drivine.cypher.ast.Pattern
import org.drivine.cypher.ast.Projection
import org.drivine.cypher.ast.Query
import org.drivine.cypher.ast.RelationshipPattern
import org.drivine.cypher.ast.RemoveItem
import org.drivine.cypher.ast.SetItem
import org.drivine.cypher.ast.Union
import org.drivine.cypher.grammar.CypherLexer
import org.drivine.cypher.grammar.CypherParser
import org.drivine.cypher.grammar.CypherParser.*
import com.ionspin.kotlin.bignum.integer.BigInteger

/**
 * Reads a Cypher statement into a [Query]: parsed with openCypher's grammar, then walked into the
 * syntax tree the compiler works from, which says what the statement means and no more of how it was
 * written. A statement that is not Cypher is refused with where it went wrong. A statement that is
 * Cypher the compiler does not take (a call of a procedure it does not know) is refused by name. A call of
 * one it knows, `CALL db.labels()`, is read as the query that gives its rows: see [Procedure].
 */
object CypherReader {

    /**
     * The statement [cypher], read. It is parsed in ANTLR's two stages (#655): first with SLL prediction, which is
     * faster and gives the tree full LL prediction gives wherever it finds no error, bailing at its first error with no
     * listener to report it; then, only where SLL bails, again from the first token with LL, whose error is the one
     * a statement that is not Cypher is refused with. The lexer is the same in both stages, and refuses as it did.
     */
    fun read(cypher: String): Query = ParserCaches.parsing.locked { readLocked(cypher) }

    private fun readLocked(cypher: String): Query {
        val lexer = lexer(cypher)
        val tokens = CommonTokenStream(lexer)
        val sll = CypherParser(tokens)
        // Through the bounded caches, not the generated classes' own, which grow for as long as the process runs (#179).
        val caches = ParserCaches.of(lexer.atn, sll.atn)
        ParserCaches.reading(lexer, caches)
        try {
            val tree = try {
                sll.apply {
                    ParserCaches.predicting(this, caches)
                    removeErrorListeners()
                    interpreter.predictionMode = PredictionMode.SLL
                    errorHandler = BailErrorStrategy()
                }.oC_Cypher()
            } catch (e: ParseCancellationException) {
                tokens.seek(0)
                fullContext(tokens, caches)
            }
            return query(tree.oC_Statement().oC_Query())
        } finally {
            ParserCaches.parsed(caches, lexer.atn, sll.atn)
        }
    }

    /** The statement [cypher], parsed with LL prediction alone: what [read] gives where SLL bails. */
    internal fun readFullContext(cypher: String): Query = ParserCaches.parsing.locked {
        val lexer = lexer(cypher)
        val tokens = CommonTokenStream(lexer)
        val parser = CypherParser(tokens)
        val caches = ParserCaches.of(lexer.atn, parser.atn)
        ParserCaches.reading(lexer, caches)
        query(fullContext(tokens, caches, parser).oC_Statement().oC_Query())
    }

    private fun fullContext(tokens: CommonTokenStream, caches: ParserCaches.Set, parser: CypherParser = CypherParser(tokens)): OC_CypherContext =
        parser.apply { ParserCaches.predicting(this, caches); removeErrorListeners(); addErrorListener(refusing) }.oC_Cypher()

    private fun lexer(cypher: String) = CypherLexer(CharStreams.fromString(cypher)).apply { removeErrorListeners(); addErrorListener(refusing) }

    /** Refuses a statement that is not Cypher, with where it went wrong. */
    private val refusing = object : BaseErrorListener() {
        override fun syntaxError(
            recognizer: Recognizer<*, *>, offendingSymbol: Any?, line: Int, charPositionInLine: Int, msg: String, e: RecognitionException?,
        ) = throw CompilerException("The statement is not Cypher, at line $line, column ${charPositionInLine + 1}: $msg")
    }

    private fun query(context: OC_QueryContext): Query = context.oC_RegularQuery()?.let(::regular) ?: standalone(context.oC_StandaloneCall()!!)

    /**
     * `CALL db.labels()` as the whole statement: the procedure's rows, each field under the name it is yielded as,
     * or its own where it yields them all, by `YIELD *` or no `YIELD`.
     */
    private fun standalone(call: OC_StandaloneCallContext): Query {
        val invocation = call.oC_ExplicitProcedureInvocation()
        vectorSearch(invocation?.oC_ProcedureName() ?: call.oC_ImplicitProcedureInvocation()!!.oC_ProcedureName())?.let {
            if (invocation == null) throw CompilerException("$VECTOR_SEARCH() is called with its index, its number of neighbours and its vector, as in Cypher: CALL $VECTOR_SEARCH('chunks', 10, \$vector).")
            val items = call.oC_YieldItems()
            if (items?.oC_Where() != null) {
                throw CompilerException("A CALL that is the whole statement takes no WHERE, as in Cypher: follow its YIELD with WITH or RETURN, as in CALL $VECTOR_SEARCH('chunks', 10, \$vector) YIELD node, score WHERE … RETURN node, score.")
            }
            val yields = items?.let(::yields) ?: VECTOR_FIELDS.map { it to it }
            val search = vectorSearch(invocation.oC_Expression(), yields, null)
            val returned = yields.map { (_, variable) -> Projection.Item(Expression.Variable(variable), variable) }
            return Query(listOf(search, Clause.Return(Projection(false, false, returned, emptyList(), null, null))))
        }
        val procedure = procedure(
            invocation?.oC_ProcedureName() ?: call.oC_ImplicitProcedureInvocation()!!.oC_ProcedureName(),
            invocation?.oC_Expression().orEmpty(),
        )
        val items = call.oC_YieldItems()
        // As Neo4j refuses it: a WHERE filters rows a clause after it reads.
        if (items?.oC_Where() != null) {
            throw CompilerException("A CALL that is the whole statement takes no WHERE, as in Cypher: follow its YIELD with WITH or RETURN, as in CALL ${procedure.qualifiedName}() YIELD ${procedure.field} WHERE … RETURN ${procedure.field}.")
        }
        val yields = items?.let(::yields) ?: listOf(procedure.field to procedure.field)
        return procedure.query(invocation?.oC_Expression()?.map(::expression).orEmpty(), yields, null)
    }

    /**
     * `CALL db.labels() YIELD label` within a query: for each row, the procedure's rows, joined to it as a `CALL { … }`'s are,
     * each field yielded bound for the clauses after.
     */
    private fun inQuery(call: OC_InQueryCallContext): Clause {
        val invocation = call.oC_ExplicitProcedureInvocation()
        vectorSearch(invocation.oC_ProcedureName())?.let {
            val items = call.oC_YieldItems()
                ?: throw CompilerException("A CALL of a procedure within a query names what it yields, as in Cypher: CALL $VECTOR_SEARCH('chunks', 10, \$vector) YIELD node, score.")
            return vectorSearch(invocation.oC_Expression(), yields(items), items.oC_Where()?.let { expression(it.oC_Expression()) })
        }
        val procedure = procedure(invocation.oC_ProcedureName(), invocation.oC_Expression())
        // As Neo4j refuses it: within a query, what a procedure gives is named.
        val items = call.oC_YieldItems()
            ?: throw CompilerException("A CALL of a procedure within a query names what it yields, as in Cypher: CALL ${procedure.qualifiedName}() YIELD ${procedure.field}.")
        val where = items.oC_Where()?.let { expression(it.oC_Expression()) }
        return Clause.Call(false, procedure.query(invocation.oC_Expression().map(::expression), yields(items), where), importsAll = true, procedure = true)
    }

    /**
     * The procedure a call names, with [arguments], or the call refused where the compiler does not take it: by name where
     * a SQL store never will ([VectorCypher]).
     */
    private fun procedure(name: OC_ProcedureNameContext, arguments: List<OC_ExpressionContext>): Procedure {
        val qualified = qualified(name)
        VectorCypher.refusal(qualified) { arguments.getOrNull(1)?.let(::expression) }?.let { throw CompilerException(it) }
        return Procedure.named(qualified) ?: refuse("A procedure call (CALL)")
    }

    /** The procedure [name] names, where it is the vector search the compiler takes, `db.index.vector.queryNodes`; else null. */
    private fun vectorSearch(name: OC_ProcedureNameContext): String? =
        qualified(name).takeIf { it == VECTOR_SEARCH }

    /**
     * `db.index.vector.queryNodes(index, k, vector)` with [arguments], yielding [yields]: the index is named by a string, as a
     * SQL store reads the table and the expression it searches when the statement is compiled.
     */
    private fun vectorSearch(arguments: List<OC_ExpressionContext>, yields: List<Pair<String, String>>, where: Expression?): Clause.VectorSearch {
        if (arguments.size != 3) {
            throw CompilerException("$VECTOR_SEARCH() takes its index's name, its number of neighbours and its vector, as in Cypher: CALL $VECTOR_SEARCH('chunks', 10, \$vector).")
        }
        val (index, k, vector) = arguments.map(::expression)
        VectorCypher.refusal(VECTOR_SEARCH) { k }?.let { throw CompilerException(it) }
        val name = (index as? Expression.Literal)?.value as? String
            ?: throw CompilerException("$VECTOR_SEARCH() is compiled to SQL with its index named by a string, as in CALL $VECTOR_SEARCH('chunks', 10, \$vector): a SQL store reads the index's table when the statement is compiled.")
        yields.forEach { (field, _) ->
            if (field !in VECTOR_FIELDS) throw CompilerException("$VECTOR_SEARCH() yields node and score, not $field.")
        }
        yields.groupBy { (_, variable) -> variable }.entries.firstOrNull { it.value.size > 1 }?.let { (variable, _) ->
            throw CompilerException("$VECTOR_SEARCH() yields $variable twice, as Neo4j refuses it: name each field it yields with a variable of its own.")
        }
        val bound = yields.toMap()
        return Clause.VectorSearch(name, k, vector, bound["node"], bound["score"], where)
    }

    /** A procedure's name as Neo4j matches it: its namespace and its name, joined by dots, case and all. */
    private fun qualified(name: OC_ProcedureNameContext): String =
        name.oC_ProcedureNamespace().oC_SchemaName().joinToString("") { name(it) + "." } + symbolic(name.oC_SymbolicName())

    /** Each field a `YIELD` names, and the variable it is bound to: its own name, or the one after `AS`. */
    private fun yields(items: OC_YieldItemsContext): List<Pair<String, String>> = items.oC_YieldItem().map { item ->
        val variable = name(item.oC_Variable())
        (item.oC_ProcedureResultField()?.oC_SymbolicName()?.let(::symbolic) ?: variable) to variable
    }

    private fun regular(regular: OC_RegularQueryContext): Query =
        Query(single(regular.oC_SingleQuery()), regular.oC_Union().map { Union(it.ALL() != null, single(it.oC_SingleQuery()!!)) })

    private fun single(single: OC_SingleQueryContext): List<Clause> {
        val clauses = mutableListOf<Clause>()
        single.oC_MultiPartQuery()?.let { multi ->
            // Its children in order: the reading clauses and updates of each part, in the order written, then the part's WITH.
            for (child in multi.children!!) {
                when (child) {
                    is OC_ReadingClauseContext -> clauses += reading(child)
                    is OC_UpdatingClauseContext -> clauses += updating(child)
                    is OC_WithContext -> clauses += Clause.With(projection(child.oC_ProjectionBody(), with = true), child.oC_Where()?.let { expression(it.oC_Expression()) })
                }
            }
        }
        val last = single.oC_SinglePartQuery() ?: single.oC_MultiPartQuery()!!.oC_SinglePartQuery()
        // Reading clauses and updates in the order written: a reading clause may follow an update.
        for (child in last.children!!) {
            when (child) {
                is OC_ReadingClauseContext -> clauses += reading(child)
                is OC_UpdatingClauseContext -> clauses += updating(child)
                is OC_ReturnContext -> clauses += Clause.Return(projection(child.oC_ProjectionBody()))
            }
        }
        return clauses
    }

    private fun updating(context: OC_UpdatingClauseContext): Clause = when {
        context.oC_Create() != null -> Clause.Create(patterns(context.oC_Create()!!.oC_Pattern()))
        context.oC_Merge() != null -> context.oC_Merge().let { merge ->
            val part = merge!!.oC_PatternPart()
            if (part.oC_AnonymousPatternPart()!!.oC_ShortestPathPattern() != null) refuse("A shortest path in MERGE")
            val actions = merge!!.oC_MergeAction()
            Clause.Merge(
                pattern(part.oC_AnonymousPatternPart()!!.oC_PatternElement()!!, part.oC_Variable()?.let(::name)),
                actions.filter { it.CREATE() != null }.flatMap { set(it.oC_Set()!!) },
                actions.filter { it.MATCH() != null }.flatMap { set(it.oC_Set()!!) },
            )
        }
        context.oC_Set() != null -> Clause.Set(set(context.oC_Set()!!))
        context.oC_Remove() != null -> Clause.Remove(context.oC_Remove()!!.oC_RemoveItem().map(::removeItem))
        context.oC_SubqueryCall() != null -> subquery(context.oC_SubqueryCall()!!)
        context.oC_Foreach() != null -> context.oC_Foreach().let { foreach ->
            Clause.Foreach(name(foreach!!.oC_Variable()), expression(foreach!!.oC_Expression()), foreach!!.oC_UpdatingClause().map(::updating))
        }
        else -> context.oC_Delete().let { delete -> Clause.Delete(delete!!.DETACH() != null, delete!!.oC_Expression().map(::expression)) }
    }

    private fun set(context: OC_SetContext): List<SetItem> = context.oC_SetItem().map { item ->
        when {
            item.oC_PropertyExpression() != null -> property(item.oC_PropertyExpression()!!).let { (variable, key) ->
                SetItem.Property(variable, key, expression(item.oC_Expression()!!))
            }
            item.oC_NodeLabels() != null -> SetItem.Labels(name(item.oC_Variable()!!), labels(item.oC_NodeLabels()!!))
            item.children!!.any { it.isToken("+=") } -> SetItem.Add(name(item.oC_Variable()!!), expression(item.oC_Expression()!!))
            else -> SetItem.Replace(name(item.oC_Variable()!!), expression(item.oC_Expression()!!))
        }
    }

    private fun removeItem(context: OC_RemoveItemContext): RemoveItem = when {
        context.oC_NodeLabels() != null -> RemoveItem.Labels(name(context.oC_Variable()!!), labels(context.oC_NodeLabels()!!))
        else -> property(context.oC_PropertyExpression()!!).let { (variable, key) -> RemoveItem.Property(variable, key) }
    }

    /** `n.key`, as a variable and a key: a property of anything else, or of a property, is not written to. */
    private fun property(context: OC_PropertyExpressionContext): Pair<String, String> {
        val variable = context.oC_Atom().oC_Variable()
        if (variable == null || context.oC_PropertyLookup().size != 1) refuse("A write to a property of anything but a variable")
        return name(variable) to key(context.oC_PropertyLookup(0)!!.oC_PropertyKeyName()!!)
    }

    private fun labels(context: OC_NodeLabelsContext): List<String> = context.oC_NodeLabel().map { name(it.oC_LabelName().oC_SchemaName()) }

    /** `CALL { … }`, with the variables its brackets import where it has them, `CALL (a, b) { … }` or `CALL (*) { … }`. */
    private fun subquery(call: OC_SubqueryCallContext): Clause.Call = Clause.Call(
        call.OPTIONAL() != null,
        regular(call.oC_RegularQuery()),
        imports = if (call.children!!.any { it.isToken("(") }) call.oC_Variable().map(::name) else null,
        importsAll = call.children!!.any { it.isToken("*") },
    )

    private fun reading(context: OC_ReadingClauseContext): Clause = when {
        context.oC_SubqueryCall() != null -> subquery(context.oC_SubqueryCall()!!)
        context.oC_Match() != null -> context.oC_Match().let { match ->
            Clause.Match(match!!.OPTIONAL() != null, patterns(match!!.oC_Pattern()), match!!.oC_Where()?.let { expression(it.oC_Expression()) })
        }
        context.oC_Unwind() != null -> context.oC_Unwind().let { Clause.Unwind(expression(it!!.oC_Expression()), name(it!!.oC_Variable())) }
        else -> inQuery(context.oC_InQueryCall()!!)
    }

    /** Reading clauses that return nothing, the body of an `EXISTS { … }` or a `COUNT { … }`. */
    private fun readings(context: OC_SubqueryReadingsContext): Query = Query(context.oC_ReadingClause().map(::reading))

    /**
     * A `WITH`'s or a `RETURN`'s items, order, `SKIP` and `LIMIT`. Of a `WITH`, [with], an item that is not a variable or a
     * map projection is refused without an alias, as Neo4j refuses it (its 42N21): `WITH a, count(*)`. A `RETURN` names it
     * by its text.
     */
    private fun projection(context: OC_ProjectionBodyContext, with: Boolean = false): Projection {
        val items = context.oC_ProjectionItems()
        return Projection(
            distinct = context.DISTINCT() != null,
            star = items.children!!.firstOrNull()?.isToken("*") == true,
            // As Neo4j names them: an item a variable or a map projection is, unnamed, after its variable, `a` for `` `a` ``, so
            // `ORDER BY p.name` after `RETURN p {.name}, count(*)` reads the item.
            items = items.oC_ProjectionItem().map { item ->
                val expression = expression(item.oC_Expression()!!)
                if (with && item.oC_Variable() == null && expression !is Expression.Variable && expression !is Expression.MapProjection) {
                    throw CompilerException("Expression in WITH must be aliased (use AS), as in Neo4j: ${item.oC_Expression()!!.text} has no alias.")
                }
                Projection.Item(expression, item.oC_Variable()?.let(::name) ?: (expression as? Expression.Variable)?.name ?: (expression as? Expression.MapProjection)?.variable ?: item.oC_Expression()!!.text)
            },
            orderBy = context.oC_Order()?.oC_SortItem()?.map { sort ->
                Projection.SortItem(expression(sort.oC_Expression()), sort.DESC() != null || sort.DESCENDING() != null)
            }.orEmpty(),
            skip = context.oC_Skip()?.let { expression(it.oC_Expression()) },
            limit = context.oC_Limit()?.let { expression(it.oC_Expression()) },
        )
    }

    // ----- Patterns -----

    private fun patterns(context: OC_PatternContext): List<Pattern> = context.oC_PatternPart().map { part ->
        val variable = part.oC_Variable()?.let(::name)
        val anonymous = part.oC_AnonymousPatternPart()
        anonymous!!.oC_ShortestPathPattern()?.let { shortest ->
            pattern(shortest.oC_PatternElement()!!, variable).copy(shortest = if (shortest.SHORTESTPATH() != null) Pattern.Shortest.ONE else Pattern.Shortest.ALL)
        } ?: pattern(anonymous!!.oC_PatternElement()!!, variable)
    }

    private fun pattern(context: OC_PatternElementContext, variable: String?): Pattern {
        // A pattern in parentheses is the pattern.
        context.oC_PatternElement()?.let { return pattern(it, variable) }
        val nodes = mutableListOf<NodePattern>()
        val relationships = mutableListOf<RelationshipPattern>()
        // A quantified path pattern with no node beside it is joined to a node of no label of its own.
        context.children!!.forEach { child ->
            when (child) {
                is OC_NodePatternContext -> {
                    if (nodes.size > relationships.size) throw CompilerException("Two nodes of a path are side by side: a relationship or a quantified path pattern goes between them.")
                    nodes += node(child)
                }
                is OC_PatternElementChainContext -> {
                    // Only after a quantified path pattern: Cypher puts a node between them.
                    if (nodes.size == relationships.size) throw CompilerException("A relationship after a quantified path pattern has a node between them.")
                    relationships += chained(child)
                    nodes += node(child.oC_NodePattern())
                }
                is OC_QuantifiedPathPatternContext -> {
                    if (nodes.size == relationships.size) nodes += NodePattern(null, emptyList(), null)
                    relationships += quantified(child)
                }
            }
        }
        if (nodes.size == relationships.size) nodes += NodePattern(null, emptyList(), null)
        return Pattern(variable, nodes, relationships)
    }

    /** `((a)-[:R]->(b) WHERE …){1,3}`: a relationship of the pattern that repeats its own, between the nodes beside it. */
    private fun quantified(context: OC_QuantifiedPathPatternContext): RelationshipPattern {
        val pattern = pattern(context.oC_PatternElement(), null)
        if (pattern.relationships.isEmpty()) throw CompilerException("A quantified path pattern holds a relationship.")
        pattern.relationships.forEach { relationship ->
            if (relationship.group != null) throw CompilerException("A quantified path pattern holds no quantified path pattern.")
            if (relationship.range != null) refuse("A variable-length relationship in a quantified path pattern")
        }
        val group = RelationshipPattern.Group(pattern, context.oC_Where()?.let { expression(it.oC_Expression()) })
        val range = range(context.oC_PathQuantifier())
        // As in Neo4j: a group that may repeat no times at most matches nothing of its own.
        if (range.max == 0) throw CompilerException("A quantified path pattern's quantifier has a maximum of at least 1.")
        return RelationshipPattern(null, emptyList(), RelationshipPattern.Direction.OUTGOING, range, null, group)
    }

    private fun pattern(context: OC_RelationshipsPatternContext, variable: String?): Pattern =
        pattern(context.oC_NodePattern(), context.oC_PatternElementChain(), variable)

    private fun pattern(first: OC_NodePatternContext, chains: List<OC_PatternElementChainContext>, variable: String?): Pattern {
        val nodes = mutableListOf(node(first))
        val relationships = mutableListOf<RelationshipPattern>()
        chains.forEach { chain ->
            relationships += chained(chain)
            nodes += node(chain.oC_NodePattern())
        }
        return Pattern(variable, nodes, relationships)
    }

    /** The relationship of a link of a path, `-[:R]->` or a quantified relationship, `-[:R]->{1,3}`. */
    private fun chained(chain: OC_PatternElementChainContext): RelationshipPattern {
        val relationship = relationship(chain.oC_RelationshipPattern())
        return chain.oC_PathQuantifier()?.let { quantifier ->
            if (relationship.range != null) refuse("A quantified relationship that has a range of its own")
            relationship.copy(range = range(quantifier))
        } ?: relationship
    }

    /**
     * `+` is one or more, `*` any, `{n}` exactly n, and `{m,n}` from m to n, either bound left out. As in Neo4j,
     * braces with no bound in them, `{}`, and a least bound above the greatest, `{3,1}`, are refused.
     */
    private fun range(context: OC_PathQuantifierContext): RelationshipPattern.Range {
        if (context.children!!.singleOrNull()?.isToken("+") == true) return RelationshipPattern.Range(1, null)
        if (context.children!!.singleOrNull()?.isToken("*") == true) return RelationshipPattern.Range(0, null)
        val comma = context.children!!.indexOfFirst { it.isToken(",") }
        if (comma < 0) {
            val bound = context.oC_IntegerLiteral().singleOrNull()?.let { integer(it).toInt() }
                ?: throw CompilerException("A quantifier in braces has a bound in them, as in {2} or {1,3}.")
            return RelationshipPattern.Range(bound, bound)
        }
        val before = context.oC_IntegerLiteral().firstOrNull { context.children!!.indexOf(it) < comma }?.let { integer(it).toInt() }
        val after = context.oC_IntegerLiteral().firstOrNull { context.children!!.indexOf(it) > comma }?.let { integer(it).toInt() }
        if (before != null && after != null && before > after) {
            throw CompilerException("A quantifier's least bound is at most its greatest, and $before is more than $after.")
        }
        return RelationshipPattern.Range(before ?: 0, after)
    }

    private fun node(context: OC_NodePatternContext) = NodePattern(
        context.oC_Variable()?.let(::name),
        context.oC_NodeLabels()?.let(::labels).orEmpty(),
        context.oC_Properties()?.let(::properties),
    ).also { it.mapped = context.oC_Properties() != null }

    private fun relationship(context: OC_RelationshipPatternContext): RelationshipPattern {
        val left = context.oC_LeftArrowHead() != null
        val right = context.oC_RightArrowHead() != null
        val detail = context.oC_RelationshipDetail()
        val direction = when {
            right && !left -> RelationshipPattern.Direction.OUTGOING
            left && !right -> RelationshipPattern.Direction.INCOMING
            else -> RelationshipPattern.Direction.EITHER
        }
        return RelationshipPattern(
            detail?.oC_Variable()?.let(::name),
            detail?.oC_RelationshipTypes()?.oC_RelTypeName()?.map { name(it.oC_SchemaName()) }.orEmpty(),
            direction,
            detail?.oC_RangeLiteral()?.let(::range),
            detail?.oC_Properties()?.let(::properties),
        )
    }

    /** `*`, `*2`, `*1..3`, `*..3`, `*2..`: a bare number is both bounds. */
    private fun range(context: OC_RangeLiteralContext): RelationshipPattern.Range {
        val bounds = context.oC_IntegerLiteral().map { integer(it).toInt() }
        val dots = context.children!!.any { it.isToken("..") }
        return when {
            !dots && bounds.size == 1 -> RelationshipPattern.Range(bounds[0], bounds[0])
            !dots -> RelationshipPattern.Range(null, null)
            bounds.size == 2 -> RelationshipPattern.Range(bounds[0], bounds[1])
            bounds.isEmpty() -> RelationshipPattern.Range(null, null)
            // One bound and the dots: before them it is the least, after them the most.
            context.children!!.indexOfFirst { it.isToken("..") } < context.children!!.indexOf(context.oC_IntegerLiteral(0)!!) ->
                RelationshipPattern.Range(null, bounds[0])
            else -> RelationshipPattern.Range(bounds[0], null)
        }
    }

    /**
     * A pattern's properties: a map of them, or a parameter's map. An empty map is read as none, as every node and relationship
     * meets it, so a store compiles `(a {})` as it compiles `(a)`, and not to a test with nothing in it (#583).
     */
    private fun properties(context: OC_PropertiesContext): Expression? =
        context.oC_MapLiteral()?.let(::map)?.takeUnless { it.entries.isEmpty() }
            ?: context.oC_Parameter()?.let(::parameter)

    // ----- Expressions -----

    private fun expression(context: OC_ExpressionContext): Expression = or(context.oC_OrExpression())

    private fun or(context: OC_OrExpressionContext): Expression =
        context.oC_XorExpression().map(::xor).reduce { a, b -> Expression.Binary(Expression.Binary.Operator.OR, a, b) }

    private fun xor(context: OC_XorExpressionContext): Expression =
        context.oC_AndExpression().map(::and).reduce { a, b -> Expression.Binary(Expression.Binary.Operator.XOR, a, b) }

    private fun and(context: OC_AndExpressionContext): Expression =
        context.oC_NotExpression().map(::not).reduce { a, b -> Expression.Binary(Expression.Binary.Operator.AND, a, b) }

    private fun not(context: OC_NotExpressionContext): Expression =
        context.NOT().fold(comparison(context.oC_ComparisonExpression())) { operand, _ -> Expression.Unary(Expression.Unary.Operator.NOT, operand) }

    /** `a < b <= c` is `a < b AND b <= c`, as Cypher reads a chain of comparisons. */
    private fun comparison(context: OC_ComparisonExpressionContext): Expression {
        var left = predicate(context.oC_StringListNullPredicateExpression())
        var result: Expression? = null
        for (partial in context.oC_PartialComparisonExpression()) {
            val right = predicate(partial.oC_StringListNullPredicateExpression()!!)
            val operator = when (partial.children!!.first().text) {
                "=" -> Expression.Binary.Operator.EQUALS
                "<>" -> Expression.Binary.Operator.NOT_EQUALS
                "<" -> Expression.Binary.Operator.LESS_THAN
                ">" -> Expression.Binary.Operator.GREATER_THAN
                "<=" -> Expression.Binary.Operator.LESS_THAN_OR_EQUAL
                else -> Expression.Binary.Operator.GREATER_THAN_OR_EQUAL
            }
            val one = Expression.Binary(operator, left, right)
            result = result?.let { Expression.Binary(Expression.Binary.Operator.AND, it, one) } ?: one
            left = right
        }
        return result ?: left
    }

    private fun predicate(context: OC_StringListNullPredicateExpressionContext): Expression {
        var result = additive(context.oC_AddOrSubtractExpression())
        for (child in context.children!!.drop(1)) {
            result = when (child) {
                is OC_StringPredicateExpressionContext -> {
                    val operator = when {
                        child.STARTS() != null -> Expression.Binary.Operator.STARTS_WITH
                        child.ENDS() != null -> Expression.Binary.Operator.ENDS_WITH
                        child.CONTAINS() != null -> Expression.Binary.Operator.CONTAINS
                        else -> Expression.Binary.Operator.MATCHES
                    }
                    Expression.Binary(operator, result, additive(child.oC_AddOrSubtractExpression()))
                }
                is OC_ListPredicateExpressionContext -> Expression.Binary(Expression.Binary.Operator.IN, result, additive(child.oC_AddOrSubtractExpression()))
                is OC_NullPredicateExpressionContext ->
                    Expression.Unary(if (child.NOT() != null) Expression.Unary.Operator.IS_NOT_NULL else Expression.Unary.Operator.IS_NULL, result)
                else -> result
            }
        }
        return result
    }

    private fun additive(context: OC_AddOrSubtractExpressionContext): Expression {
        val operands = context.oC_MultiplyDivideModuloExpression().map(::multiplicative)
        val operators = context.children!!.filter { it.isToken("+") || it.isToken("-") }.map { it.text }
        return operands.drop(1).zip(operators).fold(operands.first()) { left, (right, operator) ->
            Expression.Binary(if (operator == "+") Expression.Binary.Operator.ADD else Expression.Binary.Operator.SUBTRACT, left, right)
        }
    }

    private fun multiplicative(context: OC_MultiplyDivideModuloExpressionContext): Expression {
        val operands = context.oC_PowerOfExpression().map(::power)
        val operators = context.children!!.filter { it.isToken("*") || it.isToken("/") || it.isToken("%") }.map { it.text }
        return operands.drop(1).zip(operators).fold(operands.first()) { left, (right, operator) ->
            val kind = when (operator) {
                "*" -> Expression.Binary.Operator.MULTIPLY
                "/" -> Expression.Binary.Operator.DIVIDE
                else -> Expression.Binary.Operator.MODULO
            }
            Expression.Binary(kind, left, right)
        }
    }

    private fun power(context: OC_PowerOfExpressionContext): Expression =
        context.oC_UnaryAddOrSubtractExpression().map(::unary).reduce { a, b -> Expression.Binary(Expression.Binary.Operator.POWER, a, b) }

    private fun unary(context: OC_UnaryAddOrSubtractExpressionContext): Expression {
        val negated = context.children!!.first().isToken("-")
        val written = context.oC_NonArithmeticOperatorExpression()
        // The least whole number, -9223372036854775808, is written negated: its digits alone are past the greatest.
        if (negated && written!!.childCount == 1) {
            written!!.oC_Atom().oC_Literal()?.oC_NumberLiteral()?.oC_IntegerLiteral()?.let { literal ->
                val magnitude = magnitude(literal)
                if (magnitude == LONG_MIN_MAGNITUDE) return Expression.Literal(Long.MIN_VALUE)
                if (magnitude > LONG_MIN_MAGNITUDE) throw outOfRange("-${literal.text}")
            }
            written!!.oC_Atom().oC_Literal()?.oC_NumberLiteral()?.oC_DoubleLiteral()?.let { float("-${it.text}") }
        }
        val operand = nonArithmetic(written!!)
        return if (negated) Expression.Unary(Expression.Unary.Operator.NEGATE, operand) else operand
    }

    /** An atom, then its property lookups and list operators in the order written, then a label test. */
    private fun nonArithmetic(context: OC_NonArithmeticOperatorExpressionContext): Expression {
        var result = atom(context.oC_Atom())
        for (child in context.children!!.drop(1)) {
            result = when (child) {
                is OC_PropertyLookupContext -> Expression.Property(result, key(child.oC_PropertyKeyName()!!))
                is OC_ListOperatorExpressionContext -> {
                    val dots = child.children!!.any { it.isToken("..") }
                    if (!dots) {
                        Expression.Index(result, expression(child.oC_Expression(0)!!))
                    } else {
                        // Which bound each expression is: before the dots, the start; after them, the end.
                        val split = child.children!!.indexOfFirst { it.isToken("..") }
                        val bounds = child.oC_Expression()
                        val from = bounds.firstOrNull { child.children!!.indexOf(it) < split }?.let(::expression)
                        val to = bounds.firstOrNull { child.children!!.indexOf(it) > split }?.let(::expression)
                        Expression.Slice(result, from, to)
                    }
                }
                is OC_NodeLabelsContext -> Expression.HasLabels(result, labels(child))
                else -> result
            }
        }
        return result
    }

    private fun atom(context: OC_AtomContext): Expression = when {
        context.oC_Literal() != null -> literal(context.oC_Literal()!!)
        context.oC_Parameter() != null -> parameter(context.oC_Parameter()!!)
        context.oC_CaseExpression() != null -> case(context.oC_CaseExpression()!!)
        context.COUNT() != null -> Expression.CountStar
        context.oC_ListComprehension() != null -> context.oC_ListComprehension().let { comprehension ->
            val filter = comprehension!!.oC_FilterExpression()
            Expression.ListComprehension(
                name(filter.oC_IdInColl().oC_Variable()),
                expression(filter.oC_IdInColl().oC_Expression()),
                filter.oC_Where()?.let { expression(it.oC_Expression()) },
                comprehension!!.oC_Expression()?.let(::expression),
            )
        }
        context.oC_PatternComprehension() != null -> context.oC_PatternComprehension().let { comprehension ->
            Expression.PatternComprehension(
                pattern(comprehension!!.oC_RelationshipsPattern(), comprehension!!.oC_Variable()?.let(::name)),
                comprehension!!.oC_Where()?.let { expression(it.oC_Expression()) },
                expression(comprehension!!.oC_Expression()),
            )
        }
        context.oC_Quantifier() != null -> context.oC_Quantifier().let { quantifier ->
            val kind = when {
                quantifier!!.ALL() != null -> Expression.Quantifier.Kind.ALL
                quantifier!!.ANY() != null -> Expression.Quantifier.Kind.ANY
                quantifier!!.NONE() != null -> Expression.Quantifier.Kind.NONE
                else -> Expression.Quantifier.Kind.SINGLE
            }
            val filter = quantifier!!.oC_FilterExpression()
            Expression.Quantifier(
                kind, name(filter!!.oC_IdInColl().oC_Variable()), expression(filter!!.oC_IdInColl().oC_Expression()),
                filter!!.oC_Where()?.let { expression(it.oC_Expression()) },
            )
        }
        context.oC_Reduce() != null -> context.oC_Reduce().let { reduce ->
            Expression.Reduce(
                name(reduce!!.oC_Variable()),
                expression(reduce!!.oC_Expression(0)!!),
                name(reduce!!.oC_IdInColl().oC_Variable()),
                expression(reduce!!.oC_IdInColl().oC_Expression()),
                expression(reduce!!.oC_Expression(1)!!),
            )
        }
        context.oC_PatternPredicate() != null -> Expression.PatternPredicate(pattern(context.oC_PatternPredicate()!!.oC_RelationshipsPattern(), null))
        context.oC_ParenthesizedExpression() != null -> expression(context.oC_ParenthesizedExpression()!!.oC_Expression())
        context.oC_FunctionInvocation() != null -> context.oC_FunctionInvocation().let { function ->
            val namespace = function!!.oC_FunctionName().oC_Namespace().oC_SymbolicName().joinToString("") { symbolic(it) + "." }
            val name = namespace + symbolic(function!!.oC_FunctionName().oC_SymbolicName())
            VectorCypher.functionRefusal(name)?.let { throw CompilerException(it) }
            Expression.Function(
                name,
                function!!.DISTINCT() != null,
                function!!.oC_Expression().map(::expression),
            )
        }
        context.oC_ExistentialSubquery() != null -> context.oC_ExistentialSubquery().let { exists ->
            when {
                exists!!.oC_RegularQuery() != null -> Expression.Subquery(Expression.Subquery.Kind.EXISTS, regular(exists!!.oC_RegularQuery()!!))
                exists!!.oC_SubqueryReadings() != null -> Expression.Subquery(Expression.Subquery.Kind.EXISTS, readings(exists!!.oC_SubqueryReadings()!!))
                else -> Expression.Exists(patterns(exists!!.oC_Pattern()!!), exists!!.oC_Where()?.let { expression(it.oC_Expression()) })
            }
        }
        context.oC_CountSubquery() != null -> context.oC_CountSubquery().let { count ->
            val query = when {
                count!!.oC_RegularQuery() != null -> regular(count!!.oC_RegularQuery()!!)
                count!!.oC_SubqueryReadings() != null -> readings(count!!.oC_SubqueryReadings()!!)
                else -> Query(listOf(Clause.Match(false, patterns(count!!.oC_Pattern()!!), count!!.oC_Where()?.let { expression(it.oC_Expression()) })))
            }
            Expression.Subquery(Expression.Subquery.Kind.COUNT, query)
        }
        context.oC_MapProjection() != null -> context.oC_MapProjection().let { projection ->
            Expression.MapProjection(
                name(projection!!.oC_Variable()),
                projection!!.oC_MapProjectionElement().map { element ->
                    when {
                        element.oC_Expression() != null ->
                            Expression.MapProjection.Element.Entry(key(element.oC_PropertyKeyName()!!), expression(element.oC_Expression()!!))
                        element.oC_PropertyKeyName() != null -> Expression.MapProjection.Element.Selected(key(element.oC_PropertyKeyName()!!))
                        element.oC_Variable() != null -> Expression.MapProjection.Element.Variable(name(element.oC_Variable()!!))
                        else -> Expression.MapProjection.Element.All
                    }
                },
            )
        }
        else -> Expression.Variable(name(context.oC_Variable()!!))
    }

    private fun case(context: OC_CaseExpressionContext): Expression {
        val expressions = context.oC_Expression()
        // A subject is an expression before the first WHEN; ELSE's is after the last alternative.
        val firstWhen = context.children!!.indexOf(context.oC_CaseAlternative(0)!!)
        val subject = expressions.firstOrNull { context.children!!.indexOf(it) < firstWhen }?.let(::expression)
        val otherwise = expressions.firstOrNull { context.children!!.indexOf(it) > firstWhen }?.let(::expression)
        return Expression.Case(
            subject,
            context.oC_CaseAlternative().map { expression(it.oC_Expression(0)!!) to expression(it.oC_Expression(1)!!) },
            otherwise,
        )
    }

    private fun literal(context: OC_LiteralContext): Expression = when {
        context.oC_BooleanLiteral() != null -> Expression.Literal(context.oC_BooleanLiteral()!!.TRUE() != null)
        context.NULL() != null -> Expression.Literal(null)
        context.oC_NumberLiteral() != null -> context.oC_NumberLiteral().let { number ->
            number!!.oC_IntegerLiteral()?.let { Expression.Literal(integer(it)) } ?: Expression.Literal(float(number!!.oC_DoubleLiteral()!!.text))
        }
        context.StringLiteral() != null -> Expression.Literal(string(context.StringLiteral()!!))
        context.oC_ListLiteral() != null -> Expression.ListLiteral(context.oC_ListLiteral()!!.oC_Expression().map(::expression))
        else -> map(context.oC_MapLiteral()!!)
    }

    private fun map(context: OC_MapLiteralContext) = Expression.MapLiteral(
        context.oC_PropertyKeyName().zip(context.oC_Expression()).map { (name, value) -> key(name) to expression(value) }
    )

    /** `$name`, `$1`, or a keyword, `$limit`, which names a parameter as any other word does. */
    private fun parameter(context: OC_ParameterContext) = Expression.Parameter(
        context.oC_SchemaName()?.let(::name) ?: context.DecimalInteger()?.text ?: context.getChild(1)!!.text
    )

    // ----- Names and literals -----

    /** A variable's name: a keyword, as `end`, as it is written (#635). */
    private fun name(context: OC_VariableContext): String = context.oC_SymbolicName()?.let(::symbolic) ?: context.oC_KeywordVariable()!!.text

    /**
     * A map's or a property's key, as a SQL store holds it: one that begins with `$` with another `$` before it, so that a key
     * with one `$` is only ever the store layout's own, a temporal value's tag's (see [org.drivine.cypher.store.ValueLayout]).
     */
    private fun key(context: OC_PropertyKeyNameContext): String = org.drivine.cypher.store.ValueLayout.escape(name(context.oC_SchemaName()))

    /** A name, as written or between backticks, where a doubled backtick is one. */
    private fun name(context: OC_SchemaNameContext): String =
        context.oC_SymbolicName()?.let(::symbolic) ?: context.oC_ReservedWord()!!.text

    private fun symbolic(context: OC_SymbolicNameContext): String {
        val text = context.text
        return if (text.startsWith("`")) text.substring(1, text.length - 1).replace("``", "`") else text
    }

    private fun integer(context: OC_IntegerLiteralContext): Long {
        val magnitude = magnitude(context)
        if (magnitude > LONG_MAX_MAGNITUDE) throw outOfRange(context.text)
        return magnitude.longValue(exactRequired = true)
    }

    /** The number an integer literal writes, decimal, hexadecimal (`0x`) or octal (`0o`, or a leading 0), however large. */
    private fun magnitude(context: OC_IntegerLiteralContext): BigInteger {
        val text = context.text
        return when {
            text.startsWith("0x") -> BigInteger.parseString(text.substring(2), 16)
            text.startsWith("0o") -> BigInteger.parseString(text.substring(2), 8)
            text.length > 1 && text.startsWith("0") -> BigInteger.parseString(text.substring(1), 8)
            else -> BigInteger.parseString(text, 10)
        }
    }

    private fun outOfRange(written: String) =
        CompilerException("$written is past the range of a whole number, from -9223372036854775808 to 9223372036854775807.")

    /** The float [written], refused where it is past a double's range, which Neo4j refuses too: it is no infinity. */
    private fun float(written: String): Double = org.drivine.cypher.json.parseDouble(written).also { if (it.isInfinite()) throw floatOutOfRange(written) }

    private fun floatOutOfRange(written: String) =
        CompilerException("$written is past the range of a float, from -${org.drivine.cypher.json.jvmDoubleText(Double.MAX_VALUE)} to ${org.drivine.cypher.json.jvmDoubleText(Double.MAX_VALUE)}.")

    private val LONG_MAX_MAGNITUDE = BigInteger.fromLong(Long.MAX_VALUE)

    private val LONG_MIN_MAGNITUDE = LONG_MAX_MAGNITUDE + BigInteger.ONE

    /** A string literal's value: its quotes taken off and its escapes read. */
    private fun string(node: TerminalNode): String {
        val text = node.text
        val body = text.substring(1, text.length - 1)
        val out = StringBuilder()
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c != '\\' || i == body.length - 1) {
                out.append(c)
                i++
                continue
            }
            when (val escaped = body[i + 1]) {
                'n' -> out.append('\n')
                't' -> out.append('\t')
                'r' -> out.append('\r')
                'b' -> out.append('\b')
                'f' -> out.append('\u000C')
                'u', 'U' -> {
                    val digits = if (escaped == 'u') 4 else 8
                    // SPIKE: common Kotlin has no appendCodePoint, and its substring's and toInt(16)'s messages off the JVM aren't Java's.
                    org.drivine.cypher.text.JavaText.run { appendCodePoint(out, parseInt(substring(body, i + 2, i + 2 + digits), 16)) }
                    i += digits
                }
                else -> out.append(escaped)
            }
            i += 2
        }
        return out.toString()
    }

    /**
     * Whether [this] is the token [text]. Only a terminal is tested: the text of a rule is rebuilt from its whole subtree
     * each time it is read, so testing an operand's text at each level of precedence was most of the time a statement
     * with a large literal took to read.
     */
    private fun ParseTree.isToken(text: String): Boolean = this is TerminalNode && this.text == text

    /** Cypher the compiler does not take: refused by name, so the caller is told what, and not that the SQL failed. */
    private fun refuse(construct: String): Nothing =
        throw CompilerException("$construct is Cypher, and is not compiled to SQL yet.")
}

/** Neo4j's vector search procedure, which the compiler reads to [Clause.VectorSearch]. */
private const val VECTOR_SEARCH = "db.index.vector.queryNodes"

/** What [VECTOR_SEARCH] yields, as Neo4j names its fields. */
private val VECTOR_FIELDS = listOf("node", "score")
