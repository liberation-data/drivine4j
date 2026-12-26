package sample.caseinsensitive

import org.drivine.annotation.CaseInsensitive
import org.drivine.annotation.Direction
import org.drivine.annotation.GraphProperty
import org.drivine.annotation.GraphRelationship
import org.drivine.annotation.GraphView
import org.drivine.annotation.NodeFragment
import org.drivine.annotation.NodeId
import org.drivine.annotation.NodeStamp
import org.drivine.annotation.PropertyBag
import org.drivine.annotation.Root
import org.drivine.annotation.Unique
import org.drivine.model.Stamps
import org.drivine.query.dsl.NodeReference
import org.drivine.query.dsl.StringPropertyReference

/** An account looked up by its email whatever its case, with a flat bag beside it that must not see the copy. */
@NodeFragment(labels = ["CiAccount"])
data class CiAccount(
    @NodeId val id: String,
    @CaseInsensitive val email: String? = null,
    val name: String? = null,
    @PropertyBag(flat = true) val extra: Map<String, Any?> = emptyMap(),
    @NodeStamp val stamp: String? = null,
)

/** Saved before there were copies: its nodes are written by Cypher of the test's own, which keeps none. */
@NodeFragment(labels = ["CiLate"])
data class CiLate(@NodeId val id: String, @CaseInsensitive val email: String? = null)

/** Holds a letter of Unicode 16, saved before its copies by Cypher of the test's own, then looked up on the copy. */
@NodeFragment(labels = ["CiUnicode"])
data class CiUnicode(@NodeId val id: String, @CaseInsensitive val email: String? = null)

/** Recreated by a test of its own: an index another test ensures is not dropped beneath it. */
@NodeFragment(labels = ["CiRedone"])
data class CiRedone(@NodeId val id: String, @CaseInsensitive val email: String? = null)

/** Saved with a text past what Oracle reads a text as, through a save of Drivine's. */
@NodeFragment(labels = ["CiLong"])
data class CiLong(@NodeId val id: String, @CaseInsensitive val email: String? = null)

/** Saved with a long text before there were copies, by Cypher of the test's own. */
@NodeFragment(labels = ["CiLongLate"])
data class CiLongLate(@NodeId val id: String, @CaseInsensitive val email: String? = null)

/** A member whose email is unique whatever its case. */
@NodeFragment(labels = ["CiMember"])
data class CiMember(@NodeId val id: String, @CaseInsensitive @Unique(ignoreCase = true) val email: String? = null)

/** Its email regains `@CaseInsensitive` after a while without it, written then as [CiReturningPlain]. */
@NodeFragment(labels = ["CiReturning"])
data class CiReturning(@NodeId val id: String, @CaseInsensitive val email: String? = null)

/** [CiReturning] as it is while its email is not `@CaseInsensitive`: a save leaves the copy as it was. */
@NodeFragment(labels = ["CiReturning"])
data class CiReturningPlain(@NodeId val id: String, val email: String? = null)

/** Many of them, for a plan that reads an index. */
@NodeFragment(labels = ["CiPlanned"])
data class CiPlanned(@NodeId val id: String, @CaseInsensitive val email: String? = null)

/** Its email is stored as `$mail`, which Oracle, Postgres and SQLite hold as `$$mail`; its copy is `__drivine.lower.$mail` on every store (#950). */
@NodeFragment(labels = ["CiDollar"])
data class CiDollar(@NodeId val id: String, @CaseInsensitive @GraphProperty("\$mail") val mail: String? = null)

/** [CiDollar]'s property, unique whatever its case. */
@NodeFragment(labels = ["CiDollarMember"])
data class CiDollarMember(@NodeId val id: String, @CaseInsensitive @GraphProperty("\$mail") val mail: String? = null)

/** The spec's `store.yaml` `lowerCopies` node: a place whose name is kept ignoring case (liberation-data/drivine-cypher-spec#953). */
@NodeFragment(labels = ["Place"])
data class CiPlace(@NodeId val id: String, @CaseInsensitive val name: String? = null)

/** Its copies written by an earlier lowering, and recorded without the lowering, then healed by an `ensure` (#960). */
@NodeFragment(labels = ["CiHealed"])
data class CiHealed(@NodeId val id: String, @CaseInsensitive val name: String? = null)

/** An account and those it knows, each a `@CaseInsensitive` account: a lookup on the root reads the copy, one on a friend does not. */
@GraphView
data class CiAccountView(
    @Root val account: CiAccount,
    @GraphRelationship(type = "CI_KNOWS", direction = Direction.OUTGOING)
    val friends: List<CiAccount> = emptyList(),
)

/** Hand-written DSLs mirroring the codegen shape (the test source set does not run KSP). */
class CiAccountQueryDsl(override val nodeAlias: String = "n") : NodeReference {
    val id = StringPropertyReference(nodeAlias, "id")
    val email = StringPropertyReference(nodeAlias, "email")
    val name = StringPropertyReference(nodeAlias, "name")
    val stamp = StringPropertyReference(nodeAlias, Stamps.PROPERTY)

    companion object {
        val INSTANCE = CiAccountQueryDsl()
    }
}

class CiEmailQueryDsl(override val nodeAlias: String = "n") : NodeReference {
    val id = StringPropertyReference(nodeAlias, "id")
    val email = StringPropertyReference(nodeAlias, "email")

    companion object {
        val INSTANCE = CiEmailQueryDsl()
    }
}

class CiDollarQueryDsl(override val nodeAlias: String = "n") : NodeReference {
    val id = StringPropertyReference(nodeAlias, "id")
    val mail = StringPropertyReference(nodeAlias, "\$mail")

    companion object {
        val INSTANCE = CiDollarQueryDsl()
    }
}

class CiNameQueryDsl(override val nodeAlias: String = "n") : NodeReference {
    val id = StringPropertyReference(nodeAlias, "id")
    val name = StringPropertyReference(nodeAlias, "name")

    companion object {
        val INSTANCE = CiNameQueryDsl()
    }
}

class CiAccountViewQueryDsl {
    val account = CiAccountQueryDsl("account")
    val friends = CiAccountQueryDsl("friends")

    companion object {
        val INSTANCE = CiAccountViewQueryDsl()
    }
}
