package org.drivine.backend.oracle

import org.drivine.cypher.api.Store
import org.drivine.cypher.store.IdSql
import org.drivine.backend.sql.NodeShape
import org.drivine.backend.sql.StepKind
import org.drivine.backend.sql.WritePlan
import org.drivine.backend.oracle.OracleSql.hasLabels
import org.drivine.model.LowerCopies
import org.drivine.model.Stamps
import org.drivine.query.PatchOutcomes

/**
 * The one block that writes to a graph kept by Oracle. It is given a plan, a JSON array of steps, and
 * carries them out in turn; what a save, `relate` or `unrelate` writes is in the plan, so the block's
 * text depends only on the kinds of node the plan names, and the database compiles it once for each.
 *
 * A block is one statement: one that fails is rolled back to where it began, so a save is applied
 * whole or not at all, with or without a transaction around it.
 *
 * The plan is read as extended JSON (`JSON(… EXTENDED)`): its values are written as the store layout holds them
 * (`WritePlan.bindings`), every float as extended JSON's double, `{"$numberDouble": "2.0"}`, which is read so as a binary
 * double, NaN and the infinities among them (liberation-data/drivine4j#830). The properties are kept as `JSON` from there to
 * the node or relationship they are written to, read and written back as `JSON` too, so each float stays one: as text, a
 * binary double `2.0` would be read back as the number 2, an integer.
 *
 * The steps, each an object with its kind under `op`:
 *
 * - `node` saves a node: found by its labels and id and locked, or made. `set` holds the properties to
 *   write and `unset` those to remove; `add` and `drop` are labels. With `expect`, the node must carry
 *   that stamp, or the block returns no row and writes nothing; with `absent`, the node must not be
 *   there, or the same. The node gets a new first token only if the step changes it.
 *   With `lower`, the step writes the lowercased copy of each property it names, from what the node
 *   holds once the step's writes are done; the copies are no part of whether it changed the node.
 * - `ref` finds a node that must be there, and locks it.
 * - `patch` writes `set` and removes `unset` on a node that is there, and does nothing for one that is
 *   not, nor for one that does not meet the block's predicate when it has one. The node gets a new
 *   first token only if the step changes it, and then the copies `lower` names, as a `node` step writes them.
 * - `link` joins two nodes; `unlink` removes a field's relationships to some of its targets; `cut`
 *   removes the relationships of a type to one node, or with no node named, to every node in a
 *   direction. Each gives the nodes at both ends a new second token when it changes what joins them.
 *
 * A node is locked before it is read, so what a step compares is what the last writer committed; a
 * relationship is written only by a step that holds the lock of the node at each end. A lock is always
 * taken by the node's key, never through an index over its properties: see `find`. A node that is not
 * there is made, and nothing stops two writers each making it at the same moment unless a uniqueness
 * constraint on its id does, as nothing stops two `MERGE`s on a graph engine without one.
 *
 * A stamp is two tokens of 16 characters with a colon between them, 33 in all, and the block reads
 * one by position: the first token is its first 16 characters, or 17 with the colon, and the second
 * begins at the 18th.
 *
 * The text is one PL/SQL block, written here one procedure at a time, in the order they appear in it:
 * a procedure is declared before the one that calls it. The procedure of each kind of step is named
 * by its [StepKind].
 *
 * @param returns what the block gives back when its steps have run
 * @param patchedIf the query a `patch` step asks whether to write to the node it found, when it
 *   writes only to one that meets a predicate: it counts the node whose `nid` is its parameter
 *   [OracleSelect.NID], if the node meets the predicate. A predicate is SQL, and cannot
 *   be data in a plan, so it is in the text; null for a block whose `patch` steps write wherever
 *   the node is. See [OracleSelect.meeting]
 * @param casingStored whether the block lowers each copy by the graph's `<graph>_lower`, the compiler flag of that name,
 *   or writes the lowering out, for a session that may not call the graph's functions of casing (drivine-cypher-spec#919):
 *   see [lowering] and [OracleWriteBlocks]
 */
internal class OracleWriteBlock(
    private val graph: OracleGraph,
    private val shapes: List<NodeShape>,
    private val returns: Returns,
    private val patchedIf: String? = null,
    private val casingStored: Boolean = true,
) {

    /**
     * What a block gives back when its steps have run: each way of returning gathers its own result,
     * and returns its own rows.
     *
     * @param row the query the block returns the rows of
     */
    enum class Returns(internal val row: String) {
        /**
         * One row: the stamps a save hands back, the root's first, then `index/found=stamp` for each node
         * whose stamp is handed back, `found` being the stamp it had before the save. The root's keeps
         * the object's own token wherever the node had another when the save began: see
         * `Stamps.handedBack`. A node the save made has no stamp to differ from, so an object that
         * carried a stamp without a relationship token is handed the new one. No row when a checked root is stale.
         */
        STAMPS("SELECT v_result FROM dual WHERE v_result IS NOT NULL") {
            override fun gathering(nodes: String): String = """
        SELECT stamp INTO v_stamp FROM $nodes WHERE nid = v_root;
        IF v_carried IS NULL THEN
            -- An object that carried no stamp is handed the whole stamp only of a node its save made.
            IF NOT v_root_made THEN
                v_stamp := SUBSTR(v_stamp, 1, 17);
            END IF;
        ELSIF v_was = v_carried THEN
            NULL; -- found exactly as loaded: the node's stamp is handed back whole
        ELSE
            v_stamp := CASE WHEN SUBSTR(v_was, 1, 16) = SUBSTR(v_carried, 1, 16) THEN SUBSTR(v_stamp, 1, 16) ELSE SUBSTR(v_carried, 1, 16) END || ':' ||
                CASE WHEN SUBSTR(v_was, 18) = SUBSTR(v_carried, 18) OR (v_root_made AND SUBSTR(v_carried, 18) IS NULL) THEN SUBSTR(v_stamp, 18) ELSE SUBSTR(v_carried, 18) END;
        END IF;
        v_result := v_stamp;
        FOR i IN 0 .. v_h_node.COUNT - 1 LOOP
            SELECT stamp INTO v_stamp FROM $nodes WHERE nid = v_h_node(i);
            v_result := v_result || ',' || v_h_index(i) || '/' || v_h_found(i) || '=' || v_stamp;
        END LOOP;"""
        },

        /**
         * A row for each node whose stamp is handed back, `index/found=stamp`: what a batch of fragments
         * returns. A `patch` step puts where `found` goes whether it changed the node, or that the node
         * did not meet the block's predicate: see [PatchOutcomes].
         */
        EACH_STAMP("SELECT v FROM JSON_TABLE(v_result, '\$[*]' COLUMNS (v VARCHAR2(400) PATH '\$'))") {
            override fun gathering(nodes: String): String = """
        v_each := JSON_ARRAY_T();
        FOR i IN 0 .. v_h_node.COUNT - 1 LOOP
            SELECT stamp INTO v_stamp FROM $nodes WHERE nid = v_h_node(i);
            v_each.append(v_h_index(i) || '/' || v_h_found(i) || '=' || v_stamp);
        END LOOP;
        v_result := v_each.to_clob;"""
        },

        /** One row: the number of relationships the steps counted, which is gathered as they run. */
        COUNT("SELECT v_count FROM dual") {
            override fun gathering(nodes: String): String = ""
        };

        /** The statements that leave the result in `v_result`, run when every step has; [nodes] is the node table. */
        internal abstract fun gathering(nodes: String): String
    }

    /**
     * The statement. Its parameters are [PLAN] and [MARK]. Of what the block is asked to do, only the
     * shapes and what it returns are in the text.
     */
    fun text(): String =
        listOf(declarations(), finding(), joining(), relinking(), spanning(), members(), owning(), writingProperties(), lowering(), clearingBags(), owningLabels(), relabelling(), savingNode(), findingNode(), linking(), unlinking(), cutting(), patchingNode())
            .joinToString("\n\n") + "\n" + main()

    /** The block's types, variables and exceptions. */
    private fun declarations(): String = """
DECLARE
    TYPE t_numbers IS TABLE OF NUMBER INDEX BY PLS_INTEGER;
    TYPE t_texts IS TABLE OF VARCHAR2(4000) INDEX BY PLS_INTEGER;
    TYPE t_set IS TABLE OF BOOLEAN INDEX BY VARCHAR2(4000);
    TYPE t_counts IS TABLE OF PLS_INTEGER INDEX BY VARCHAR2(40);
    TYPE t_ids IS TABLE OF NUMBER;
    TYPE t_keys IS TABLE OF VARCHAR2(4000);
    TYPE t_flags IS TABLE OF BOOLEAN INDEX BY PLS_INTEGER;
    v_given   CLOB := ${'$'}$PLAN;
    v_read    JSON;
    v_plan    JSON_ARRAY_T;
    v_mark    VARCHAR2(33) := ${'$'}$MARK;
    v_op      JSON_OBJECT_T;
    v_nodes   t_numbers;
    v_h_index t_texts;
    v_h_found t_texts;
    v_h_node  t_numbers;
    v_relinks t_flags;
    v_root    NUMBER;
    v_root_made BOOLEAN := FALSE;
    v_was     VARCHAR2(33);
    v_carried VARCHAR2(33);
    v_stamp   VARCHAR2(33);
    v_count   NUMBER := 0;
    v_result  CLOB;
    v_each    JSON_ARRAY_T;
    v_rows    SYS_REFCURSOR;
    e_stale   EXCEPTION;
    e_absent  EXCEPTION;
""".trim('\n')

    /** `id_of` and `find`: a node of a shape by its id, locked. */
    private fun finding(): String = """
    -- The id a step finds its node by, as the JSON the node holds it as: a temporal value as its tag, a float a binary
    -- double, as the plan was read. Null where the step gives none, or gives JSON's null, which finds no node.
    FUNCTION id_of(op JSON_OBJECT_T) RETURN JSON IS
    BEGIN
        IF NOT op.has('id') OR op.get('id').is_null THEN
            RETURN NULL;
        END IF;
        RETURN op.get('id').to_json;
    END;

    -- Finds the node of a shape by its id, p_id, the JSON it holds its id as, and locks it. A null o_nid says there is none.
    -- The id's class and key are compared with the property's, as the index over the property of every node is made over
    -- them, so that index answers the lookup, and a temporal id's tag is equal only to the same value's.
    --
    -- The node is found without a lock, then locked by its key and looked at again. To lock it as it
    -- is found would wait for another writer's lock while holding the page of the index it was found
    -- through, and that writer, whose update keeps the same index, would wait for the page: each for
    -- the other, and the database sees no deadlock in a held page.
    PROCEDURE find(p_shape NUMBER, p_id JSON, o_nid OUT NUMBER, o_stamp OUT VARCHAR2, o_labels OUT VARCHAR2, o_props OUT JSON) IS
        v_nid   NUMBER;
        v_still NUMBER;
    BEGIN
        LOOP
            CASE p_shape
${eachShape(::finder)}
            END CASE;
            IF v_nid IS NULL THEN
                o_nid := NULL;
                RETURN;
            END IF;
            BEGIN
                SELECT n.nid, n.stamp, JSON_SERIALIZE(n.labels), n.props
                INTO o_nid, o_stamp, o_labels, o_props
                FROM ${graph.nodes} n WHERE n.nid = v_nid FOR UPDATE;
                -- Locked: is it still the node that was looked for? Another writer may have changed it meanwhile.
                CASE p_shape
${eachShape(::verifier)}
                END CASE;
                IF v_still > 0 THEN
                    RETURN;
                END IF;
            EXCEPTION WHEN NO_DATA_FOUND THEN
                NULL; -- deleted between the two: look again
            END;
        END LOOP;
    END;
""".trim('\n')

    /** `joined`: the targets of a shape a node is joined to. */
    private fun joining(): String = """
    -- The targets of a shape that a node is joined to by relationships of a type, with each relationship.
    -- Each direction is a statement of its own, so each reads the index on its end of a relationship.
    PROCEDURE joined(p_shape NUMBER, p_from NUMBER, p_type VARCHAR2, p_dir VARCHAR2, o_eids OUT t_ids, o_nids OUT t_ids, o_keys OUT t_keys) IS
        v_eids t_ids := t_ids();
        v_nids t_ids := t_ids();
        v_keys t_keys := t_keys();
    BEGIN
        o_eids := t_ids();
        o_nids := t_ids();
        o_keys := t_keys();
        IF p_dir IN ('OUT', 'BOTH') THEN
            CASE p_shape
${eachShape { index, shape -> joiner(index, shape, outgoing = true) }}
            END CASE;
            o_eids := v_eids; o_nids := v_nids; o_keys := v_keys;
        END IF;
        IF p_dir IN ('IN', 'BOTH') THEN
            CASE p_shape
${eachShape { index, shape -> joiner(index, shape, outgoing = false) }}
            END CASE;
            o_eids := o_eids MULTISET UNION ALL v_eids; o_nids := o_nids MULTISET UNION ALL v_nids; o_keys := o_keys MULTISET UNION ALL v_keys;
        END IF;
    END;
""".trim('\n')

    /** `relink` and `relink_marked`: the nodes whose relationships changed get a new second token. */
    private fun relinking(): String = """
    -- Marks a node for a new second token: a relationship of it was made, removed or changed.
    -- It is given once, when every step has run, however many of the node's relationships changed.
    PROCEDURE relink(p_nid NUMBER) IS
    BEGIN
        v_relinks(p_nid) := TRUE;
    END;

    PROCEDURE relink_marked IS
        v_nid PLS_INTEGER := v_relinks.FIRST;
    BEGIN
        WHILE v_nid IS NOT NULL LOOP
            -- A stamp that is not two tokens, which no save leaves, is replaced whole.
            UPDATE ${graph.nodes} SET stamp = NVL(SUBSTR(${twoTokens("stamp")}, 1, 17), SUBSTR(v_mark, 1, 17)) || SUBSTR(v_mark, 18) WHERE nid = v_nid;
            v_nid := v_relinks.NEXT(v_nid);
        END LOOP;
    END;
""".trim('\n')

    /** `spanning`: the relationships of a type between two nodes. */
    private fun spanning(): String = """
    -- The relationships of a type from one node to another. `link` reads the properties of each it compares, as JSON.
    PROCEDURE spanning(p_src NUMBER, p_dst NUMBER, p_type VARCHAR2, o_eids IN OUT NOCOPY t_ids) IS
        v_eids  t_ids;
    BEGIN
        SELECT eid BULK COLLECT INTO v_eids
        FROM ${graph.edges} WHERE src = p_src AND dst = p_dst AND type = p_type;
        o_eids := o_eids MULTISET UNION ALL v_eids;
    END;
""".trim('\n')

    /** `members`: a JSON array as a set. */
    private fun members(): String = """
    FUNCTION members(p_array JSON_ARRAY_T) RETURN t_set IS
        v_set t_set;
    BEGIN
        IF p_array IS NOT NULL THEN
            FOR i IN 0 .. p_array.get_size - 1 LOOP
                v_set(p_array.get_string(i)) := TRUE;
            END LOOP;
        END IF;
        RETURN v_set;
    END;
""".trim('\n')

    /** `owns`: whether a property bag owns a stored key. */
    private fun owning(): String = """
    -- Whether a property bag owns a stored key: by its prefix, or for a flat bag by its being no one else's.
    FUNCTION owns(p_bag JSON_OBJECT_T, p_key VARCHAR2) RETURN BOOLEAN IS
        v_prefix   VARCHAR2(4000) := p_bag.get_string('prefix');
        v_reserved JSON_ARRAY_T;
    BEGIN
        IF NOT NVL(p_bag.get_boolean('flat'), FALSE) THEN
            RETURN LENGTH(p_key) > NVL(LENGTH(v_prefix), 0) AND (v_prefix IS NULL OR SUBSTR(p_key, 1, LENGTH(v_prefix)) = v_prefix);
        END IF;
        IF members(p_bag.get_array('reservedKeys')).EXISTS(p_key) THEN
            RETURN FALSE;
        END IF;
        v_reserved := p_bag.get_array('reservedPrefixes');
        IF v_reserved IS NOT NULL THEN
            FOR i IN 0 .. v_reserved.get_size - 1 LOOP
                IF SUBSTR(p_key, 1, LENGTH(v_reserved.get_string(i))) = v_reserved.get_string(i) THEN
                    RETURN FALSE;
                END IF;
            END LOOP;
        END IF;
        RETURN TRUE;
    END;
""".trim('\n')

    /** `write_props`: the properties a `node` step sets and unsets. */
    private fun writingProperties(): String = """
    -- Writes to a node's properties those the step sets, and removes those it unsets.
    PROCEDURE write_props(op JSON_OBJECT_T, p_props IN OUT NOCOPY JSON_OBJECT_T) IS
        v_set   JSON_OBJECT_T := op.get_object('set');
        v_unset JSON_ARRAY_T := op.get_array('unset');
        v_keys  JSON_KEY_LIST;
    BEGIN
        IF v_set IS NOT NULL THEN
            v_keys := v_set.get_keys;
            IF v_keys IS NOT NULL THEN
                FOR i IN 1 .. v_keys.COUNT LOOP
                    p_props.put(v_keys(i), v_set.get(v_keys(i)));
                END LOOP;
            END IF;
        END IF;
        IF v_unset IS NOT NULL THEN
            FOR i IN 0 .. v_unset.get_size - 1 LOOP
                p_props.remove(v_unset.get_string(i));
            END LOOP;
        END IF;
    END;
""".trim('\n')

    /**
     * `lower_props`: the lowercased copy of each property a step names under `lower`, from what the
     * node holds once the step has written it, and none where it holds nothing. The store's `<graph>_lower`
     * ([OracleGraph.lower]) lowercases it, compiled `toLower()`'s lowering, as a lookup lowercases what it compares the
     * copy with, never Oracle's own `LOWER` (liberation-data/drivine-cypher-spec#953): the module's
     * [org.drivine.cypher.store.ddl.OracleDdl.loweredInto] writes it with [casingStored], a call of the function, or the
     * lowering written out, the same SQL a lookup compiled without the functions lowers its value by, for a session that
     * may not call them (drivine-cypher-spec#919). It is read and written as a `CLOB`, so a
     * text past what a `VARCHAR2` holds has its copy too. See [LowerCopies].
     *
     * The step names each property as the node holds it, `$$mail` for `$mail`; the copy is named for the user's name, one
     * `$` fewer where the key begins with two ([org.drivine.cypher.store.ValueLayout.unescape]), as every lookup and the
     * index over the copy read it (#950).
     */
    private fun lowering(): String = """
    -- Writes to a node's properties the lowercased copy of each property the step names, from the
    -- property as it now is, and removes the copy of one that has no value.
    PROCEDURE lower_props(p_keys JSON_ARRAY_T, p_props IN OUT NOCOPY JSON_OBJECT_T) IS
        v_key   VARCHAR2(4000);
        v_copy  VARCHAR2(4000);
        v_text  CLOB;
        v_lower CLOB;
    BEGIN
        IF p_keys IS NULL THEN
            RETURN;
        END IF;
        FOR i IN 0 .. p_keys.get_size - 1 LOOP
            v_key := p_keys.get_string(i);
            -- The key is the property as the node holds it; its copy is named for the user's name, ${'$'}mail for ${'$'}${'$'}mail.
            v_copy := '${LowerCopies.PREFIX}' || CASE WHEN SUBSTR(v_key, 1, 2) = '${'$'}${'$'}' THEN SUBSTR(v_key, 2) ELSE v_key END;
            v_lower := NULL;
            IF p_props.has(v_key) AND NOT p_props.get(v_key).is_null THEN
                v_text := p_props.get_clob(v_key);
                ${graph.store.loweredInto("v_lower", "v_text", casingStored)}
            END IF;
            -- Oracle keeps an empty text as null, so an empty property has no copy.
            IF v_lower IS NULL OR LENGTH(v_lower) = 0 THEN
                p_props.remove(v_copy);
            ELSE
                p_props.put(v_copy, v_lower);
            END IF;
        END LOOP;
    END;
""".trim('\n')

    /** `clear_bags`: the stale keys of the property bags a `node` step names. */
    private fun clearingBags(): String = """
    -- Removes from a node's properties the keys of each property bag that the object no longer holds.
    PROCEDURE clear_bags(p_bags JSON_ARRAY_T, p_props IN OUT NOCOPY JSON_OBJECT_T) IS
        v_bag  JSON_OBJECT_T;
        v_keep t_set;
        v_keys JSON_KEY_LIST;
    BEGIN
        IF p_bags IS NULL THEN
            RETURN;
        END IF;
        FOR b IN 0 .. p_bags.get_size - 1 LOOP
            v_bag := TREAT(p_bags.get(b) AS JSON_OBJECT_T);
            v_keep := members(v_bag.get_array('keep'));
            v_keys := p_props.get_keys;
            IF v_keys IS NOT NULL THEN
                FOR i IN 1 .. v_keys.COUNT LOOP
                    IF NOT v_keep.EXISTS(v_keys(i)) AND owns(v_bag, v_keys(i)) THEN
                        p_props.remove(v_keys(i));
                    END IF;
                END LOOP;
            END IF;
        END LOOP;
    END;
""".trim('\n')

    /** `own_labels`: the record a node keeps of the labels an open label field gave it. */
    private fun owningLabels(): String = """
    -- Records on a node the labels an open label field holds, so the node knows which are its own.
    -- A step that clears replaces the record, and drops the labels recorded that the field no longer
    -- holds, but for those of the class; one that does not adds to the record what it adds to the node.
    PROCEDURE own_labels(op JSON_OBJECT_T, p_props IN OUT NOCOPY JSON_OBJECT_T, p_add t_set, p_drop IN OUT NOCOPY t_set) IS
        v_owned    JSON_OBJECT_T := op.get_object('owned');
        v_recorded t_set;
        v_base     t_set;
        v_record   JSON_ARRAY_T;
        v_label    VARCHAR2(4000);
    BEGIN
        IF v_owned IS NULL THEN
            RETURN;
        END IF;
        v_recorded := members(p_props.get_array(v_owned.get_string('prop')));
        IF NVL(v_owned.get_boolean('clear'), FALSE) THEN
            v_base := members(v_owned.get_array('base'));
            v_label := v_recorded.FIRST;
            WHILE v_label IS NOT NULL LOOP
                IF NOT p_add.EXISTS(v_label) AND NOT v_base.EXISTS(v_label) THEN
                    p_drop(v_label) := TRUE;
                END IF;
                v_label := v_recorded.NEXT(v_label);
            END LOOP;
            IF p_add.COUNT = 0 THEN
                p_props.remove(v_owned.get_string('prop'));
            ELSE
                p_props.put(v_owned.get_string('prop'), op.get_array('add'));
            END IF;
        ELSIF p_add.COUNT > 0 THEN
            v_record := JSON_ARRAY_T();
            v_label := v_recorded.FIRST;
            WHILE v_label IS NOT NULL LOOP
                IF NOT p_add.EXISTS(v_label) THEN
                    v_record.append(v_label);
                END IF;
                v_label := v_recorded.NEXT(v_label);
            END LOOP;
            FOR i IN 0 .. op.get_array('add').get_size - 1 LOOP
                v_record.append(op.get_array('add').get_string(i));
            END LOOP;
            p_props.put(v_owned.get_string('prop'), v_record);
        END IF;
    END;
""".trim('\n')

    /** `relabel`: a node's labels with those a `node` step adds and without those it drops. */
    private fun relabelling(): String = """
    -- Gives a node's labels those the step adds, and takes from them those it drops. o_changed says
    -- whether that left them other than they were: labels that are as they were are not written again.
    PROCEDURE relabel(p_add t_set, p_drop t_set, p_labels IN OUT VARCHAR2, o_changed OUT BOOLEAN) IS
        v_have  t_set;
        v_label VARCHAR2(4000);
        v_now   JSON_ARRAY_T;
    BEGIN
        o_changed := FALSE;
        IF p_add.COUNT = 0 AND p_drop.COUNT = 0 THEN
            RETURN;
        END IF;
        v_have := members(JSON_ARRAY_T.parse(p_labels));
        v_label := p_add.FIRST;
        WHILE v_label IS NOT NULL LOOP
            IF NOT v_have.EXISTS(v_label) THEN
                v_have(v_label) := TRUE;
                o_changed := TRUE;
            END IF;
            v_label := p_add.NEXT(v_label);
        END LOOP;
        v_label := p_drop.FIRST;
        WHILE v_label IS NOT NULL LOOP
            IF v_have.EXISTS(v_label) THEN
                v_have.DELETE(v_label);
                o_changed := TRUE;
            END IF;
            v_label := p_drop.NEXT(v_label);
        END LOOP;
        IF o_changed THEN
            v_now := JSON_ARRAY_T();
            v_label := v_have.FIRST;
            WHILE v_label IS NOT NULL LOOP
                v_now.append(v_label);
                v_label := v_have.NEXT(v_label);
            END LOOP;
            p_labels := v_now.to_string;
        END IF;
    END;
""".trim('\n')

    /** `save_node`: the `node` step. */
    private fun savingNode(): String = """
    -- Saves a node: found and locked, or made. What the step writes is worked out over the node as it
    -- was found, and the node is written only where that differs from what it holds.
    PROCEDURE save_node(op JSON_OBJECT_T) IS
        v_nid       NUMBER;
        v_stamp     VARCHAR2(33);
        v_found     VARCHAR2(33);
        v_two       VARCHAR2(33);
        v_labels    VARCHAR2(4000);
        v_props     JSON;
        v_new_props JSON;
        v_expect    VARCHAR2(33) := op.get_string('expect');
        v_fresh     VARCHAR2(33) := op.get_string('fresh');
        v_o         JSON_OBJECT_T;
        v_add       t_set;
        v_drop      t_set;
        v_made      BOOLEAN;
        v_dup       PLS_INTEGER := 0;
        v_relabel   BOOLEAN;
        v_same      NUMBER;
        v_kept      NUMBER;
    BEGIN
        LOOP
            find(op.get_number('s'), id_of(op), v_nid, v_stamp, v_labels, v_props);
            v_made := v_nid IS NULL;
            IF v_made THEN
                -- A checked save does not make the node again: it is gone, and the object is stale.
                -- Nor does a step that makes no node: the block gives no row, and has written nothing.
                IF v_expect IS NOT NULL OR NOT NVL(op.get_boolean('create'), TRUE) THEN
                    RAISE e_stale;
                END IF;
                v_labels := op.get_array('labels').to_string;
                v_o := JSON_OBJECT_T();
                v_o.put(op.get_string('key'), op.get('id'));
                v_stamp := NULL;
            ELSIF NVL(op.get_boolean('absent'), FALSE) THEN
                -- A step that only makes the node writes nothing to one that is there: one that was there
                -- before, or one another writer made as a uniqueness constraint refused this one's. The
                -- block gives no row.
                RAISE e_stale;
            ELSE
                v_o := JSON_OBJECT_T(v_props);
            END IF;
            v_found := v_stamp;
            IF v_expect IS NOT NULL AND (v_stamp IS NULL OR
                    CASE WHEN NVL(op.get_boolean('whole'), FALSE) THEN v_stamp ELSE SUBSTR(v_stamp, 1, 16) END <> v_expect) THEN
                RAISE e_stale;
            END IF;

            write_props(op, v_o);
            clear_bags(op.get_array('bags'), v_o);
            v_add := members(op.get_array('add'));
            v_drop := members(op.get_array('drop'));
            own_labels(op, v_o, v_add, v_drop);
            relabel(v_add, v_drop, v_labels, v_relabel);

            v_new_props := v_o.to_json;
            -- The copies are written from what the step leaves, and are no part of whether it changed the node.
            IF op.has('lower') THEN
                lower_props(op.get_array('lower'), v_o);
            END IF;
            IF v_made THEN
                -- A node that is made is written once, whole, with a stamp of its own.
                v_stamp := v_fresh;
                v_new_props := v_o.to_json;
                BEGIN
                    INSERT INTO ${graph.nodes} (labels, props, stamp) VALUES (v_labels, v_new_props, v_stamp) RETURNING nid INTO v_nid;
                    EXIT;
                EXCEPTION WHEN DUP_VAL_ON_INDEX THEN
                    -- A uniqueness constraint refused the node. Once, it may be that another writer made the
                    -- node at this moment: find theirs, lock it, and write to that. Found again or not, the
                    -- constraint is on something other than this node's key, and refuses this save.
                    v_dup := v_dup + 1;
                    IF v_dup > 1 THEN RAISE; END IF;
                END;
            ELSE
                -- A new first token only if the step changes the node, or the node has no stamp yet.
                SELECT CASE WHEN JSON_EQUAL(v_props, v_new_props) THEN 1 ELSE 0 END INTO v_same FROM dual;
                -- Whether the properties, copies and all, are as they were.
                v_kept := v_same;
                IF op.has('lower') THEN
                    v_new_props := v_o.to_json;
                    SELECT CASE WHEN JSON_EQUAL(v_props, v_new_props) THEN 1 ELSE 0 END INTO v_kept FROM dual;
                END IF;
                -- A stamp that is not two tokens, which no save leaves, counts as none.
                v_two := ${twoTokens("v_stamp")};
                IF v_two IS NULL OR v_same = 0 OR v_relabel THEN
                    v_stamp := SUBSTR(v_fresh, 1, 16) || NVL(SUBSTR(v_two, 17), SUBSTR(v_fresh, 17));
                    -- Each column is written only when it changes: the labels and the properties are each indexed.
                    IF v_relabel THEN
                        UPDATE ${graph.nodes} SET labels = v_labels WHERE nid = v_nid;
                    END IF;
                    IF v_kept = 0 THEN
                        UPDATE ${graph.nodes} SET props = v_new_props, stamp = v_stamp WHERE nid = v_nid;
                    ELSE
                        UPDATE ${graph.nodes} SET stamp = v_stamp WHERE nid = v_nid;
                    END IF;
                ELSIF v_kept = 0 THEN
                    -- Only a copy was out of step with its property: the node keeps its stamp.
                    UPDATE ${graph.nodes} SET props = v_new_props WHERE nid = v_nid;
                END IF;
                EXIT;
            END IF;
        END LOOP;

        v_nodes(op.get_number('r')) := v_nid;
        IF op.has('i') THEN
            v_h_index(v_h_index.COUNT) := op.get_string('i');
            -- Nothing for a node the step made, and a mark for one that was there without a stamp.
            v_h_found(v_h_found.COUNT) := CASE WHEN v_made THEN NULL ELSE NVL(v_found, '$NEVER_STAMPED') END;
            v_h_node(v_h_node.COUNT) := v_nid;
        END IF;
        IF NVL(op.get_boolean('root'), FALSE) THEN
            v_root := v_nid;
            v_root_made := v_made;
            v_was := v_found;
            v_carried := op.get_string('carried');
        END IF;
    END;
""".trim('\n')

    /** `find_node`: the `ref` step. */
    private fun findingNode(): String = """
    PROCEDURE find_node(op JSON_OBJECT_T) IS
        v_nid    NUMBER;
        v_stamp  VARCHAR2(33);
        v_labels VARCHAR2(4000);
        v_props  JSON;
    BEGIN
        find(op.get_number('s'), id_of(op), v_nid, v_stamp, v_labels, v_props);
        IF v_nid IS NULL THEN
            RAISE e_absent;
        END IF;
        v_nodes(op.get_number('r')) := v_nid;
    END;
""".trim('\n')

    /** `link`: the `link` step. */
    private fun linking(): String = """
    -- Joins two nodes. The relationship is as the step says only if every one of its type between them is.
    PROCEDURE link(op JSON_OBJECT_T) IS
        v_from   NUMBER := v_nodes(op.get_number('from'));
        v_to     NUMBER := v_nodes(op.get_number('to'));
        v_type   VARCHAR2(128) := op.get_string('type');
        v_dir    VARCHAR2(4) := op.get_string('dir');
        v_props  JSON_OBJECT_T := op.get_object('props');
        v_clear  JSON_ARRAY_T := op.get_array('clear');
        v_keys   JSON_KEY_LIST;
        v_eids   t_ids := t_ids();
        v_doc    JSON;
        v_x      JSON_OBJECT_T;
        v_text   JSON;
        v_same   PLS_INTEGER := 0;
        v_match  BOOLEAN;
    BEGIN
        IF v_props IS NULL THEN
            v_props := JSON_OBJECT_T();
        END IF;
        IF v_clear IS NULL THEN
            v_clear := JSON_ARRAY_T();
        END IF;
        v_keys := v_props.get_keys;
        IF NOT NVL(op.get_boolean('always'), FALSE) THEN
            IF v_dir IN ('OUT', 'BOTH') THEN
                spanning(v_from, v_to, v_type, v_eids);
            END IF;
            -- A node's relationship to itself is one relationship, whichever way it is read.
            IF v_dir = 'IN' OR (v_dir = 'BOTH' AND v_from <> v_to) THEN
                spanning(v_to, v_from, v_type, v_eids);
            END IF;
            FOR e IN 1 .. v_eids.COUNT LOOP
                v_match := TRUE;
                IF (v_keys IS NOT NULL AND v_keys.COUNT > 0) OR v_clear.get_size > 0 THEN
                    SELECT props INTO v_doc FROM ${graph.edges} WHERE eid = v_eids(e);
                    v_x := JSON_OBJECT_T(v_doc);
                    IF v_keys IS NOT NULL THEN
                        FOR i IN 1 .. v_keys.COUNT LOOP
                            IF NOT v_x.has(v_keys(i)) OR v_x.get(v_keys(i)).to_string <> v_props.get(v_keys(i)).to_string THEN
                                v_match := FALSE;
                                v_x.put(v_keys(i), v_props.get(v_keys(i)));
                            END IF;
                        END LOOP;
                    END IF;
                    FOR i IN 0 .. v_clear.get_size - 1 LOOP
                        IF v_x.has(v_clear.get_string(i)) THEN
                            v_match := FALSE;
                            v_x.remove(v_clear.get_string(i));
                        END IF;
                    END LOOP;
                END IF;
                IF v_match THEN
                    v_same := v_same + 1;
                ELSE
                    v_text := v_x.to_json;
                    UPDATE ${graph.edges} SET props = v_text WHERE eid = v_eids(e);
                END IF;
            END LOOP;
        END IF;
        IF v_eids.COUNT = 0 THEN
            -- An undirected field is satisfied by a relationship either way, and makes one from the first node.
            v_text := v_props.to_json;
            INSERT INTO ${graph.edges} (src, dst, type, props)
            VALUES (CASE WHEN v_dir = 'IN' THEN v_to ELSE v_from END, CASE WHEN v_dir = 'IN' THEN v_from ELSE v_to END, v_type, v_text);
        END IF;
        IF v_eids.COUNT = 0 OR v_same < v_eids.COUNT THEN
            relink(v_from);
            relink(v_to);
        END IF;
        v_count := v_count + GREATEST(v_eids.COUNT, 1);
    END;
""".trim('\n')

    /** `unlink`: the `unlink` step. */
    private fun unlinking(): String = """
    -- Removes a field's relationships to the targets whose ids the step names, or to every target but those.
    PROCEDURE unlink(op JSON_OBJECT_T) IS
        v_from    NUMBER := v_nodes(op.get_number('from'));
        v_dir     VARCHAR2(4) := op.get_string('dir');
        v_ids     t_set := members(op.get_array('ids'));
        v_held    t_set := members(op.get_array('held'));
        v_keep    BOOLEAN := NVL(op.get_boolean('keep'), FALSE);
        v_delete  BOOLEAN := NVL(op.get_boolean('delete'), FALSE);
        v_eids    t_ids;
        v_nids    t_ids;
        v_keys    t_keys;
        v_gone    t_ids := t_ids();
        v_removed t_counts;
        v_key_of  t_texts;
        v_target  VARCHAR2(40);
        v_refs    PLS_INTEGER;
        v_lock    NUMBER;
    BEGIN
        joined(op.get_number('s'), v_from, op.get_string('type'), v_dir, v_eids, v_nids, v_keys);
        FOR i IN 1 .. v_eids.COUNT LOOP
            IF v_keys(i) IS NOT NULL AND v_ids.EXISTS(v_keys(i)) <> v_keep THEN
                v_gone.EXTEND;
                v_gone(v_gone.COUNT) := v_eids(i);
                v_target := TO_CHAR(v_nids(i));
                v_removed(v_target) := CASE WHEN v_removed.EXISTS(v_target) THEN v_removed(v_target) ELSE 0 END + 1;
                v_key_of(v_nids(i)) := v_keys(i);
            END IF;
        END LOOP;
        IF v_gone.COUNT = 0 THEN
            RETURN;
        END IF;
        v_target := v_removed.FIRST;
        WHILE v_target IS NOT NULL LOOP
            -- A target gone since the relationships were read has nothing left to remove or count.
            BEGIN
                SELECT nid INTO v_lock FROM ${graph.nodes} WHERE nid = TO_NUMBER(v_target) FOR UPDATE;
            EXCEPTION WHEN NO_DATA_FOUND THEN
                v_target := v_removed.NEXT(v_target);
                CONTINUE;
            END;
            -- What refers to a target is a relationship on the side this field reaches it from: counted before any is removed.
            v_refs := 0;
            IF v_delete THEN
                IF v_dir IN ('OUT', 'BOTH') THEN
                    SELECT COUNT(*) INTO v_refs FROM ${graph.edges} WHERE dst = v_lock;
                END IF;
                IF v_dir IN ('IN', 'BOTH') THEN
                    -- A relationship from the node to itself is counted once.
                    SELECT v_refs + COUNT(*) INTO v_refs FROM ${graph.edges} WHERE src = v_lock AND (v_dir = 'IN' OR dst <> v_lock);
                END IF;
            END IF;
            -- The root is never deleted, and nor is a node the object still holds in another field.
            IF v_delete AND v_lock <> v_from AND v_refs = v_removed(v_target) AND NOT v_held.EXISTS(v_key_of(v_lock)) THEN
                v_relinks.DELETE(v_lock);
                DELETE FROM ${graph.nodes} WHERE nid = v_lock;
            ELSE
                relink(v_lock);
            END IF;
            v_target := v_removed.NEXT(v_target);
        END LOOP;
        FORALL i IN 1 .. v_gone.COUNT
            DELETE FROM ${graph.edges} WHERE eid = v_gone(i);
        relink(v_from);
        v_count := v_count + v_gone.COUNT;
    END;
""".trim('\n')

    /** `cut`: the `cut` step. */
    private fun cutting(): String = """
    -- Removes the relationships of a type from one node to another, or with no other node named to any in a direction.
    PROCEDURE cut(op JSON_OBJECT_T) IS
        v_from  NUMBER := v_nodes(op.get_number('from'));
        v_to    NUMBER := CASE WHEN op.has('to') THEN v_nodes(op.get_number('to')) END;
        v_type  VARCHAR2(128) := op.get_string('type');
        v_dir   VARCHAR2(4) := op.get_string('dir');
        v_eids  t_ids := t_ids();
        v_ends  t_ids := t_ids();
        v_more  t_ids;
        v_far   t_ids;
        v_lock  NUMBER;
    BEGIN
        IF v_dir IN ('OUT', 'BOTH') THEN
            SELECT eid, dst BULK COLLECT INTO v_eids, v_ends FROM ${graph.edges}
            WHERE src = v_from AND type = v_type AND (v_to IS NULL OR dst = v_to);
        END IF;
        IF v_dir IN ('IN', 'BOTH') THEN
            SELECT eid, src BULK COLLECT INTO v_more, v_far FROM ${graph.edges}
            WHERE dst = v_from AND type = v_type AND (v_to IS NULL OR src = v_to) AND (v_dir = 'IN' OR src <> v_from);
            v_eids := v_eids MULTISET UNION ALL v_more;
            v_ends := v_ends MULTISET UNION ALL v_far;
        END IF;
        IF v_eids.COUNT = 0 THEN
            RETURN;
        END IF;
        FOR i IN 1 .. v_ends.COUNT LOOP
            -- An end gone since the relationships were read took them with it, and has no token to change.
            BEGIN
                SELECT nid INTO v_lock FROM ${graph.nodes} WHERE nid = v_ends(i) FOR UPDATE;
                relink(v_lock);
            EXCEPTION WHEN NO_DATA_FOUND THEN
                NULL;
            END;
        END LOOP;
        FORALL i IN 1 .. v_eids.COUNT
            DELETE FROM ${graph.edges} WHERE eid = v_eids(i);
        relink(v_from);
        v_count := v_count + v_eids.COUNT;
    END;
""".trim('\n')

    /** `patch_node`: the `patch` step. */
    private fun patchingNode(): String = """
    -- Writes properties to a node that is there, and makes none: `save_node` without the making of a
    -- node. One that is not there is left out of what the block hands back. Where `save_node` hands
    -- back the stamp a node was found with, this hands back whether the step changed the node, or that
    -- the node does not meet the block's predicate, which is then left as it is.
    PROCEDURE patch_node(op JSON_OBJECT_T) IS
        v_nid       NUMBER;
        v_stamp     VARCHAR2(33);
        v_two       VARCHAR2(33);
        v_labels    VARCHAR2(4000);
        v_props     JSON;
        v_new_props JSON;
        v_fresh     VARCHAR2(33) := op.get_string('fresh');
        v_o         JSON_OBJECT_T;
        v_same      NUMBER;
        v_met       NUMBER := 1;
    BEGIN
        find(op.get_number('s'), id_of(op), v_nid, v_stamp, v_labels, v_props);
        IF v_nid IS NULL THEN
            RETURN;
        END IF;${patchedIf?.let { "\n${meeting(it)}" }.orEmpty()}
        v_o := JSON_OBJECT_T(v_props);
        IF v_met > 0 THEN
            write_props(op, v_o);
        END IF;
        v_new_props := v_o.to_json;
        SELECT CASE WHEN JSON_EQUAL(v_props, v_new_props) THEN 1 ELSE 0 END INTO v_same FROM dual;
        -- A node the step changes has its copies written from what it now holds.
        IF v_same = 0 AND op.has('lower') THEN
            lower_props(op.get_array('lower'), v_o);
            v_new_props := v_o.to_json;
        END IF;
        -- A new first token only if the step changes the node, or the node has no stamp of two tokens yet.
        v_two := ${twoTokens("v_stamp")};
        IF v_two IS NULL OR v_same = 0 THEN
            v_stamp := SUBSTR(v_fresh, 1, 16) || NVL(SUBSTR(v_two, 17), SUBSTR(v_fresh, 17));
            IF v_same = 0 THEN
                UPDATE ${graph.nodes} SET props = v_new_props, stamp = v_stamp WHERE nid = v_nid;
            ELSE
                UPDATE ${graph.nodes} SET stamp = v_stamp WHERE nid = v_nid;
            END IF;
        END IF;
        v_h_index(v_h_index.COUNT) := op.get_string('i');
        v_h_found(v_h_found.COUNT) := CASE WHEN v_met = 0 THEN '${PatchOutcomes.UNMET}' WHEN v_same = 0 THEN '${PatchOutcomes.CHANGED}' ELSE '${PatchOutcomes.UNCHANGED}' END;
        v_h_node(v_h_node.COUNT) := v_nid;
    END;
""".trim('\n')

    /**
     * The statement of `patch_node` that leaves in `v_met` whether the node it found meets the
     * predicate of [query]. The query is run as a statement of its own, since a predicate on a
     * relationship cannot be in the block's own SQL: see [OracleSql.immediate].
     */
    private fun meeting(query: String): String =
        "        -- The node is locked: what the predicate reads of it is what the last writer committed.\n" +
            OracleSql.immediate(query, into = "v_met", given = mapOf(OracleSelect.NID to "v_nid")).prependIndent("        ") + ";"

    /** The block itself: each step in turn, then what [returns] asks for. */
    private fun main(): String = """
BEGIN
    BEGIN
        -- Read as extended JSON, so each float the plan holds as {"${'$'}numberDouble": …} is a binary double.
        SELECT JSON(v_given EXTENDED) INTO v_read FROM dual;
        v_plan := JSON_ARRAY_T(v_read);
        FOR i IN 0 .. v_plan.get_size - 1 LOOP
            v_op := TREAT(v_plan.get(i) AS JSON_OBJECT_T);
            CASE v_op.get_string('op')
${StepKind.entries.joinToString("\n") { "                WHEN '${it.op}' THEN ${it.procedure}(v_op);" }}
            END CASE;
        END LOOP;
        relink_marked;
${returns.gathering(graph.nodes)}
    EXCEPTION
        WHEN e_stale THEN v_result := NULL; -- raised before anything was written
        WHEN e_absent THEN v_count := 0; -- a node the plan refers to is not there: nothing was written
    END;
    OPEN v_rows FOR ${returns.row};
    DBMS_SQL.RETURN_RESULT(v_rows);
END;
""".trim('\n')

    /** An arm for each shape the plan names, under the number the plan gave it: a `CASE` on a step's shape finds its own. */
    private fun eachShape(arm: (Int, NodeShape) -> String): String =
        shapes.withIndex().joinToString("\n") { (index, shape) -> arm(index, shape) }

    /**
     * Whether the node [alias] is the one of [shape] whose id is `p_id`, the `JSON` the node holds it as: its class and key
     * compared with the property's ([OracleSql.hasId]), which the index over the property of every node answers.
     */
    private fun identified(alias: String, shape: NodeShape): String =
        listOfNotNull(OracleSql.hasId(alias, shape.key, "p_id"), hasLabels(alias, shape.labels)).joinToString(" AND ")

    /** [stamp] where it is two tokens, as every save leaves one, and null where it is not. */
    private fun twoTokens(stamp: String): String = "CASE WHEN LENGTH($stamp) = 33 AND SUBSTR($stamp, 17, 1) = ':' THEN $stamp END"

    /** The arm of `find` that looks for the node of [shape], without a lock. */
    private fun finder(index: Int, shape: NodeShape): String = """
                WHEN $index THEN
                    SELECT MIN(n.nid) INTO v_nid FROM ${graph.nodes} n WHERE ${identified("n", shape)};
    """.trimEnd().trimStart('\n')

    /** The arm of `find` that says whether the node it locked is still the one of [shape] it looked for. */
    private fun verifier(index: Int, shape: NodeShape): String = """
                    WHEN $index THEN
                        SELECT COUNT(*) INTO v_still FROM ${graph.nodes} n WHERE n.nid = v_nid AND ${identified("n", shape)};
    """.trimEnd().trimStart('\n')

    /**
     * The arm of `joined` that reads the relationships to the targets of [shape]: those that leave the
     * node when [outgoing], else those that reach it. A relationship from the node to itself is read
     * as leaving it, and so once when both directions are read. Each target's id is read as the text the
     * plan keys it by in `ids` and `held` ([IdSql.planKey]): a text id marked apart from a temporal value's tag, read as its
     * text, or a number that reads alike (drivine-cypher-spec#391).
     */
    private fun joiner(index: Int, shape: NodeShape, outgoing: Boolean): String = """
                WHEN $index THEN
                    SELECT e.eid, t.nid, ${IdSql.planKey(Store.ORACLE, "t", shape.key)} BULK COLLECT INTO v_eids, v_nids, v_keys
                    FROM ${graph.edges} e JOIN ${graph.nodes} t ON t.nid = e.${if (outgoing) "dst" else "src"}
                    WHERE e.${if (outgoing) "src" else "dst"} = p_from AND e.type = p_type${hasLabels("t", shape.labels)?.let { " AND $it" }.orEmpty()}${if (outgoing) "" else " AND (p_dir = 'IN' OR e.src <> p_from)"};
    """.trimEnd().trimStart('\n')

    companion object {
        /** The parameter the plan is bound as: the steps, a JSON array. */
        const val PLAN = WritePlan.PLAN

        /** The parameter that carries the stamp the steps take a new relationship token from: see [WritePlan.mark]. */
        const val MARK = WritePlan.MARK

        /** What `save_node` records as the stamp it found on a node that was there without one. */
        private const val NEVER_STAMPED = Stamps.NEVER_STAMPED
    }
}
