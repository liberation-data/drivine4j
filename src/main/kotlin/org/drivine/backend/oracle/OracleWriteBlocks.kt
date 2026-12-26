package org.drivine.backend.oracle

import org.drivine.backend.sql.NodeShape
import org.drivine.backend.sql.WriteBlocks
import org.drivine.backend.sql.WriteReturns
import org.drivine.cypher.api.Store

/**
 * Oracle carries out a plan by a PL/SQL block written for the shapes it names: see [OracleWriteBlock]. The block is written
 * twice: [statement] lowers each copy by the graph's `<graph>_lower`, and [casingInline] writes the lowering out, which a
 * session runs where it may not call the graph's functions of casing ([OracleStoredFunctions.casing],
 * drivine-cypher-spec#919).
 */
internal class OracleWriteBlocks(private val graph: OracleGraph) : WriteBlocks {

    override val store = Store.ORACLE

    override fun statement(shapes: List<NodeShape>, returns: WriteReturns, patchedIf: String?): String =
        OracleWriteBlock(graph, shapes, OracleWriteBlock.Returns.valueOf(returns.name), patchedIf).text()

    override fun casingInline(shapes: List<NodeShape>, returns: WriteReturns, patchedIf: String?): Lazy<String> =
        lazy { OracleWriteBlock(graph, shapes, OracleWriteBlock.Returns.valueOf(returns.name), patchedIf, casingStored = false).text() }
}
