# Plan and access-path facts at Ladybug v0.22.1 (change 127)

Sources:
- The tag `v0.22.1` checkout (`ladybug/`, `git describe` `v0.22.1`).
- `PROFILE` of the LDBC regression queries (`benchmark/harness/workload/queries/q*.cypher`) on the LDBC SF0.1 and SF1 databases built by `benchmark/harness/datasets/datasets.py ldbc`, run with the released `lbug` v0.22.1 (`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256 `554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version `Lbug 0.22.1`). The plans below are the same at both scales.

## Property reads after a lookup join

- `QueryPrimaryKeyLookup::getNextTuplesInternal` (`src/processor/operator/query_primary_key_lookup.cpp:41-104`) resolves each selected key through `NodeTable::lookupPK`, then reads the properties of all resolved rows with `NodeTable::lookupMultiple`.
- `NodeTable::lookupMultiple` (`src/storage/table/node_table.cpp:386-418`) re-initializes the scan state only when the node group changes and calls `NodeGroup::lookup` once per row.
- `NodeGroup::lookupNoLock` (`src/storage/table/node_group.cpp:361-372`) finds the chunked group of the row. `ChunkedNodeGroup::lookup` (`src/storage/table/chunked_node_group.cpp:488-515`) checks the row's version visibility and reads each projected column at that single row. No other row of the row's vector window is decoded.
- q17 (`(p)-[:hasInterest]->(t:Tag)`, `RETURN t.name, count(*)`): native plans `FLATTEN` then `QUERY_PRIMARY_KEY_LOOKUP` with `Table: Tag, Key: t._ID, Properties: t.name`. The property of the extended node is read through the lookup join, not through a column gather in the extension.
- q03: `PRIMARY_KEY_SCAN_NODE_TABLE` (`Index: HASH`, `post.ID`), two `SCAN_REL_TABLE`, `FLATTEN`, and two `QUERY_PRIMARY_KEY_LOOKUP` (Person `firstName`/`lastName`, Organisation `name`). The Post ID `962077547172` is absent at SF0.1 and present at SF1.

## Secondary ART index scans

- `FilterPushDownOptimizer::visitScanNodeTableReplace` (`src/optimizer/filter_push_down_optimizer.cpp:262-329`) tries, for a scan of one table without a primary-key equality or range rewrite, `popSecondaryARTEqualityComparison` (lines 216-260). It takes the first equality predicate between a non-primary-key property of the scanned node and a constant expression. The property's table must have a non-primary index of type ART on it. The predicate is removed from the predicate set, so no `FILTER` evaluates it, and the scan becomes `LogicalScanNodeTableType::SECONDARY_INDEX_SCAN` with the index name and the constant.
- The physical operator is `PRIMARY_KEY_SCAN_NODE_TABLE`. Its print info (`src/processor/operator/scan/primary_key_scan_node_table.cpp:14-28`) shows `Key: <constant>` and `Index: <index type>`, so a secondary ART scan prints as `PRIMARY_KEY_SCAN_NODE_TABLE … Index: ART`.
- The LDBC dataset build (`benchmark/harness/datasets/datasets.py`, `CREATE ART INDEX <table>_<property>_art`) declares the ART indexes `Place_name_art`, `Tag_name_art`, `Person_firstName_art`, `Person_lastName_art`, `Person_birthday_art` and `Comment_length_art`. At SF1, 12 of the 15 queries q01, q02, q03, q04, q07, q09, q10, q13, q16, q17, q18, q19, q21, q25 and q29 start from such a scan. The exceptions are q03 (hash primary key), q17 and q19 (no constant equality on an indexed column).
- q09 starts from `Key: Tallinn` on `Place.name` and `Key: Johansson` on `Person.lastName`. q29 starts from `Key: Justine` on `Person.firstName` and keeps `FILTER EQUALS(p.lastName)`, because only the first matching equality is popped. Its Post side is `SCAN_NODE_TABLE` under `SEMI_MASKER` with `FILTER CONTAINS(post.browserUsed)` and a hash join, not an extension from the person's posts.
- Which equality is popped follows the written order of the conjuncts: on `fixtures/native-v49/indexes/index-db`, `EXPLAIN MATCH (n:Person) WHERE n.firstName = 'Alice' AND n.lastName = 'Smith' RETURN n.ID` scans `Key: Alice` and filters `EQUALS(n.lastName)`. With the conjuncts swapped it scans `Key: Smith` and filters `EQUALS(n.firstName)` (released `lbug` v0.22.1, change 129.3).
