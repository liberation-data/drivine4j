package org.drivine.backend.sqlite

import org.drivine.cypher.host.HostCheck
import org.drivine.cypher.host.HostFunctions
import org.sqlite.Function
import java.sql.Connection
import org.drivine.cypher.store.SqliteFunctions as Shared

/**
 * The functions Drivine registers on each connection to a SQLite store, which its statements call:
 * SQLite keeps no function of its own a statement could, and runs one written in the application's
 * language as readily as its own. Each is registered by [register], on a connection as it is opened
 * (see [SqliteDataSource]).
 *
 * - [WRITE] carries out a plan of steps: see [SqliteWriteFunction].
 * - [DELETE] deletes the nodes a statement selected, and counts them: see [SqliteDeleteFunction].
 * - [LOWER_COPIES] fills in the lowercased copies of a property, and counts the nodes it wrote: see
 *   [SqliteLowerCopiesFunction].
 * - [SIMILARITY] scores an embedding against a vector: see [SqliteSimilarityFunction].
 * - [REGEXP_COUNT] counts the matches of a regular expression: see [SqliteRegexpCountFunction].
 * - [LOWER] lowers text as Unicode does: see [SqliteLowerFunction].
 * - [EPOCH] reads a moment as nanoseconds since the epoch: see [SqliteEpochFunction].
 *
 * Compiled Cypher calls the rest, for what Cypher does with its values, JSON text each, that SQLite does not:
 *
 * - The shared module's host functions, [HostFunctions.all]: [EQUAL], [CANONICAL] and [ADD] compare, group and add
 *   them, and [Shared.VALUE_KEY] keys a list or a map as Cypher compares it, `[1]` as `[1.0]`; [ROUND] rounds by a mode,
 *   as Neo4j does; [REGEXP], SQLite's `REGEXP` operator, [REGEX_GROUP] and [REGEX_REPLACE] match, read and replace a
 *   regular expression; [FLOAT_TEXT] writes a float as Java does, for `toString`, [Shared.LIST_TEXT] a list as `toString`
 *   does, `[1, a]`, where Postgres and Oracle call the graph's `<graph>_list_text`, [Shared.TO_FLOAT] reads a text as
 *   `toFloat` does, `'1_000'` and `'0x10'`, where Postgres calls the graph's `<graph>_to_float` and Oracle its
 *   `<graph>_text_float`, [SORT_KEY]
 *   orders a list as Cypher does, and [LIST_ORDER] compares two lists as Cypher does; [TRUNC], [TO_CHAR] and [TEMPORAL]
 *   work out temporal values; and `drivine_host_version`, their version, which [register] checks is the compiler's
 *   ([HostCheck]). Each is registered through [SqliteHostFunction], as the module declares it.
 * - [UPPER], [SPLIT], [REVERSE] and [UUID] are Cypher's `toUpper`, `split`, `reverse` and `randomUUID`: see
 *   [SqliteUpperFunction], [SqliteSplitFunction], [SqliteReverseFunction] and [SqliteUuidFunction].
 * - [MATH] works out Cypher's functions of numbers, `exp`, `log`, `sin` …: see [SqliteMathFunction].
 * - [CYPHER] carries out the procedure a statement that writes compiles to: see [SqliteCypherFunction].
 * - [FAIL] fails the statement with its text, where Neo4j fails on a value it reads: see [SqliteFailFunction].
 *
 * A function that reads only its arguments is registered as deterministic, so SQLite may index an
 * expression over it.
 */
internal object SqliteFunctions {

    // The functions' names, which the compiler's SQL calls too: see [Shared].
    const val WRITE = Shared.WRITE
    const val DELETE = Shared.DELETE
    const val LOWER_COPIES = Shared.LOWER_COPIES
    const val SIMILARITY = Shared.SIMILARITY
    const val REGEXP_COUNT = Shared.REGEXP_COUNT
    const val LOWER = Shared.LOWER
    const val EPOCH = Shared.EPOCH
    const val EQUAL = Shared.EQUAL
    const val ADD = Shared.ADD
    const val CANONICAL = Shared.CANONICAL
    const val CYPHER = Shared.CYPHER
    const val UPPER = Shared.UPPER
    const val SPLIT = Shared.SPLIT
    const val REVERSE = Shared.REVERSE
    const val UUID = Shared.UUID
    const val REGEX_GROUP = Shared.REGEX_GROUP
    const val REGEX_REPLACE = Shared.REGEX_REPLACE
    const val TRUNC = Shared.TRUNC
    const val TO_CHAR = Shared.TO_CHAR
    const val TEMPORAL = Shared.TEMPORAL
    const val FLOAT_TEXT = Shared.FLOAT_TEXT
    const val SORT_KEY = Shared.SORT_KEY
    const val LIST_ORDER = Shared.LIST_ORDER
    const val MATH = Shared.MATH
    const val ROUND = Shared.ROUND
    const val FAIL = Shared.FAIL

    /** The name SQLite's `X REGEXP Y` calls, as `regexp(Y, X)`: as [Shared.REGEXP]. */
    const val REGEXP = Shared.REGEXP

    /**
     * Registers every function on [connection], a connection of xerial's driver, for the statements run on it, and checks
     * the host functions are of the version the compiler's SQL calls ([SqliteHostFunction.check]).
     */
    fun register(connection: Connection) {
        Function.create(connection, WRITE, SqliteWriteFunction(connection), 6, 0)
        Function.create(connection, DELETE, SqliteDeleteFunction(connection), 2, 0)
        Function.create(connection, LOWER_COPIES, SqliteLowerCopiesFunction(connection), 4, 0)
        Function.create(connection, CYPHER, SqliteCypherFunction(connection), 2, 0)
        Function.create(connection, SIMILARITY, SqliteSimilarityFunction(), 3, Function.FLAG_DETERMINISTIC)
        Function.create(connection, REGEXP_COUNT, SqliteRegexpCountFunction(), 2, Function.FLAG_DETERMINISTIC)
        Function.create(connection, LOWER, SqliteLowerFunction(), 1, Function.FLAG_DETERMINISTIC)
        Function.create(connection, EPOCH, SqliteEpochFunction(), 1, Function.FLAG_DETERMINISTIC)
        Function.create(connection, UPPER, SqliteUpperFunction(), 1, Function.FLAG_DETERMINISTIC)
        Function.create(connection, SPLIT, SqliteSplitFunction(), 2, Function.FLAG_DETERMINISTIC)
        Function.create(connection, REVERSE, SqliteReverseFunction(), 1, Function.FLAG_DETERMINISTIC)
        Function.create(connection, UUID, SqliteUuidFunction(), 0, 0)
        // Not deterministic: SQLite must not work it out before a row that needs it.
        Function.create(connection, FAIL, SqliteFailFunction(), 1, 0)
        // Of as many arguments as its operation takes.
        Function.create(connection, MATH, SqliteMathFunction(), -1, Function.FLAG_DETERMINISTIC)
        HostFunctions.all.forEach { SqliteHostFunction.register(connection, it) }
        SqliteHostFunction.check(connection)
    }
}
