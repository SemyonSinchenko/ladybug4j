#!/usr/bin/env python3
"""Generate/check the planner native-fact manifest (stage 13, task 1.1).

Stdlib-only. The logical planner has no oracle corpus: native plan choice depends on statistics
and on `unordered_map` iteration order, so plan text is pinned by reviewed Java goldens instead.
This manifest records the v0.21.1 source lines the planner port relies on. `generate` re-reads
each line with `git show v0.21.1:<path>` from the ladybug/ checkout; `--check` only verifies that
the committed manifest matches the facts cited here, so it runs without the checkout.

Usage:
    python3 tools/generate-planner-fixtures.py            # re-locate every fact, rewrite manifest
    python3 tools/generate-planner-fixtures.py --check    # verify the committed manifest
"""

from __future__ import annotations

import json
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
MANIFEST = REPO / "fixtures/native-v47/planner/planner-fixture-manifest.json"
SCHEMA = "ladybug4j.planner-fixture-manifest/1"
NATIVE_TARGET = {
    "tag": "v0.21.1",
    "commit": "17a70e51c31b50d30231da32154d9ff4bef0d95f",
    "storageVersion": 47,
}

OPERATOR_H = "src/include/planner/operator/logical_operator.h"
OPERATOR_CPP = "src/planner/operator/logical_operator.cpp"
JOIN_ORDER = "src/planner/plan/plan_join_order.cpp"
PROJECTION = "src/planner/plan/plan_projection.cpp"
FLATTEN = "src/planner/operator/factorization/flatten_resolver.cpp"

# (fact, path, text[, occurrence]); the 1-based occurrence picks among repeated lines.
NATIVE_FACTS = [
    ("operator type enumeration (implicit ordinals 0..61)", OPERATOR_H,
     "enum class LogicalOperatorType : uint8_t {"),
    ("last operator type ordinal", OPERATOR_H, "UNWIND_DEDUPLICATE,"),
    ("DELETE prints as DELETE_NODE", OPERATOR_CPP, 'return "DELETE_NODE";'),
    ("EXTENSION prints as LOAD", OPERATOR_CPP, 'return "LOAD";'),
    ("operator print layout TYPE[expressions]", OPERATOR_CPP,
     'result += LogicalOperatorUtils::logicalOperatorTypeToString(operatorType) + "[" +'),
    ("multi-child print layout", OPERATOR_CPP,
     'result += "\\n" + padding + "CHILD:\\n" + child->toString(depth + 1);'),
    ("encodeJoin hash join form", "src/planner/operator/logical_plan_util.cpp",
     'encodeString += "HJ(" + logicalHashJoin.getExpressionsForPrinting() + ")";'),
    ("encodeJoin extend form uses the neighbour rendering",
     "src/planner/operator/logical_plan_util.cpp",
     'encodeString += "E(" + logicalExtend.getNbrNode()->toString() + ")";'),
    ("encodeJoin scan form uses the raw variable name",
     "src/planner/operator/logical_plan_util.cpp",
     '"(" + scan.getNodeID()->constCast<PropertyExpression>().getRawVariableName() + ")";'),
    ("node-ID-only hash join prints sorted ID renderings",
     "src/planner/operator/logical_hash_join.cpp",
     "return binder::ExpressionUtil::toStringOrdered(getJoinNodeIDs());"),
    ("extend direction values", "src/include/common/enums/extend_direction.h",
     "enum class ExtendDirection : uint8_t { FWD = 0, BWD = 1, BOTH = 2 };"),
    ("scan node table types", "src/include/planner/operator/scan/logical_scan_node_table.h",
     "enum class LogicalScanNodeTableType : uint8_t {"),
    ("extend prints bound-rel-nbr with arrows", "src/planner/operator/extend/base_logical_extend.cpp",
     'result += "->";', 1),
    ("extend flattens its bound group inside its own schema",
     "src/planner/operator/extend/logical_extend.cpp", "schema->flattenGroup(boundGroupPos);"),
    ("extend writes the neighbour ID and rel properties into a new group",
     "src/planner/operator/extend/logical_extend.cpp", "nbrGroupPos = schema->createGroup();"),
    ("FlattenAllButOne keeps the first unflat candidate", FLATTEN,
     "// Keep the first group as unFlat."),
    ("dependency analysis of patterns visits properties then internal ID", FLATTEN,
     "visit(node.getInternalID());"),
    ("distinct flattens all dependent groups", "src/planner/operator/logical_distinct.cpp",
     "return FlattenAll::getGroupsPosToFlatten(getKeysAndPayloads(), *childSchema);"),
    ("order by flattens keys only with more than one group",
     "src/planner/operator/logical_order_by.cpp", "if (childSchema->getNumGroups() > 1) {"),
    ("aggregate flattens distinct-aggregate groups other than the unflat key group",
     "src/planner/operator/logical_aggregate.cpp", "if (funcExpr->isDistinct()) {"),
    ("hash join flattens probe keys for several keys",
     "src/planner/operator/logical_hash_join.cpp", "if (joinConditions.size() > 1) {"),
    ("hash join build key uniqueness walks to the node scan",
     "src/planner/operator/logical_hash_join.cpp",
     "return *op->constCast<LogicalScanNodeTable>().getNodeID() == joinNodeID;"),
    ("intersect writes the intersect node into a new group",
     "src/planner/operator/logical_intersect.cpp", "auto outGroupPos = schema->createGroup();"),
    ("scan node table drops the internal ID from scanned properties",
     "src/planner/plan/append_scan_node_table.cpp",
     "if (expr->constCast<PropertyExpression>().isInternalID()) {"),
    ("properties are collected from the match predicate",
     "src/binder/visitor/property_collector.cpp", "collectProperties(matchClause.getPredicate());"),
    ("property collector stores an unordered expression set",
     "src/include/binder/visitor/property_collector.h", "expression_set properties;"),
    ("predicates split on AND", "src/include/binder/query/reading_clause/bound_reading_clause.h",
     "splitOnAND()"),
    ("variable-free predicates are left to the remaining-predicate pass", JOIN_ORDER,
     "if (!dependsOnAnyVariable(info.predicates[j])) {"),
    ("query graphs combine by cross product left to right", JOIN_ORDER,
     "appendCrossProduct(plan, planPerQueryGraph[i], plan);"),
    ("remaining predicates become filters on top", JOIN_ORDER,
     "for (auto& predicate : remainingPredicates) {"),
    ("empty query graph appends EmptyResult", JOIN_ORDER, "appendEmptyResult(bestPlan);"),
    ("exact planning up to level 7, approximate above", JOIN_ORDER,
     "if (level > MAX_LEVEL_TO_PLAN_EXACTLY) {"),
    ("approximate level is left-deep", JOIN_ORDER, "planInnerJoin(1, level - 1);"),
    ("WCOJ needs at least two rels", JOIN_ORDER, "if (leftLevel > 1) { // wcoj requires at least 2 rels"),
    ("rel scans run per allowed extend direction", JOIN_ORDER,
     "for (const auto direction : rel->getExtendDirections()) {"),
    ("rel scans read the bound node ID only", JOIN_ORDER,
     "appendScanNodeTable(boundNode->getInternalID(), boundNode->getTableIDs(), {}, plan,", 2),
    ("undirected rel extends in BOTH directions", JOIN_ORDER,
     "if (relExpression.getDirectionType() == binder::RelDirectionType::BOTH) {"),
    ("closing rels are left to the inner join", JOIN_ORDER,
     "// Closing rel should be handled with inner join."),
    ("WCOJ skipped when the intersect node is in the probe scope", JOIN_ORDER,
     "if (leftPlan.getSchema()->isExpressionInScope(*intersectNode->getInternalID())) {"),
    ("INL extend continues only from a sequential node", JOIN_ORDER,
     "if (isNodeSequentialOnPlan(prevPlan, *boundNode)) {"),
    ("sequential check: an extend-bound node needs a filter inside the chain", JOIN_ORDER,
     "return filterInsideChain;"),
    ("INL join needs exactly one join node", JOIN_ORDER, "if (joinNodes.size() > 1) {"),
    ("INL success prunes the hash join", JOIN_ORDER,
     "if (tryPlanINLJoin(rightSubgraph, nbrSubgraph, joinNodes)) {"),
    ("implicit joins are pruned", JOIN_ORDER,
     "if (needPruneImplicitJoins(nbrSubgraph, rightSubgraph, joinNodes.size())) {"),
    ("hash join is tried flipped only across levels", JOIN_ORDER,
     "planInnerHashJoin(rightSubgraph, nbrSubgraph, joinNodes, leftLevel != rightLevel);"),
    ("best plan is the first with strictly lower cost", JOIN_ORDER,
     "if (plans[i].getCost() < plans[bestIdx].getCost()) {"),
    ("newly matched predicates require explicit variable bits", "src/binder/query/query_graph.cpp",
     "!queryNodesSelector[queryGraph.getQueryNodeIdx(var)]) {"),
    ("join nodes include rel-implied endpoints", "src/binder/query/query_graph.cpp",
     "const auto thisNodePos = getNodePositionsIgnoringNodeSelector();"),
    ("exact planning limit", "src/include/planner/subplans_table.h",
     "const uint64_t MAX_LEVEL_TO_PLAN_EXACTLY = 7;"),
    ("plans per subgraph cap", "src/include/planner/subplans_table.h",
     "constexpr static uint32_t MAX_NUM_PLANS = 16;"),
    ("subgraphs per level cap", "src/include/planner/subplans_table.h",
     "constexpr static uint32_t MAX_NUM_SUBGRAPH = 128;"),
    ("plan cap checked with greater-than", "src/planner/subplans_table.cpp",
     "if (plans.size() > MAX_NUM_PLANS) {"),
    ("enumeration limit message", JOIN_ORDER,
     '"Query planning exceeded the join enumeration limits. Try simplifying the MATCH "'),
    ("statement without reading clause starts from a dummy scan", PROJECTION,
     "if (plan.isEmpty()) { // e.g. RETURN 1, COUNT(2)"),
    ("aggregate input projection skips child-less aggregates", PROJECTION,
     ".empty()) { // skip COUNT(*)"),
    ("distinct with order by sequence", PROJECTION,
     "if (projectionBody->isDistinct() && projectionBody->hasOrderByExpressions()) {"),
    ("skip/limit appends multiplicity reducer then limit", PROJECTION,
     "appendMultiplicityReducer(plan);"),
    ("order by projects order keys missing from the projection", PROJECTION,
     "expressionsToProjectBeforeOrderBy.push_back(expression);"),
    ("primary-key index scans are introduced by the optimizer",
     "src/optimizer/filter_push_down_optimizer.cpp", "LogicalScanNodeTableType::PRIMARY_KEY_SCAN", 1),
]


def native_facts() -> list[dict]:
    """Locate every cited source line at the pinned tag (needs the ladybug/ checkout)."""
    facts = []
    sources: dict[str, list[str]] = {}
    for fact, path, text, *occurrence in NATIVE_FACTS:
        if path not in sources:
            shown = subprocess.run(
                ["git", "-C", str(REPO / "ladybug"), "show", f"{NATIVE_TARGET['tag']}:{path}"],
                capture_output=True,
                text=True,
                timeout=60,
            )
            if shown.returncode:
                raise SystemExit(f"git show {NATIVE_TARGET['tag']}:{path} failed: {shown.stderr}")
            sources[path] = shown.stdout.splitlines()
        lines = [n for n, line in enumerate(sources[path], 1) if text in line]
        wanted = occurrence[0] if occurrence else 1
        if len(lines) < wanted or (not occurrence and len(lines) != 1):
            raise SystemExit(f"native fact {fact!r}: {len(lines)} matching lines in {path}")
        facts.append({"fact": fact, "path": path, "line": lines[wanted - 1], "text": text})
    return facts


def manifest(facts: list[dict]) -> dict:
    return {
        "schema": SCHEMA,
        "checker": "python3 tools/generate-planner-fixtures.py --check",
        "generator": "python3 tools/generate-planner-fixtures.py",
        "nativeTarget": NATIVE_TARGET,
        "planGoldens": (
            "main/src/test/resources/golden/planner/benchmark/qNN.logical, reviewed and "
            "regenerated only with -Dladybug4j.updateGoldens=true; native plan choice is "
            "statistics- and hash-order-dependent, so no native plan text is compared"
        ),
        "nativeFacts": facts,
    }


def generate() -> None:
    MANIFEST.parent.mkdir(parents=True, exist_ok=True)
    MANIFEST.write_text(json.dumps(manifest(native_facts()), indent=2) + "\n")
    print(f"wrote {MANIFEST.relative_to(REPO)} ({len(NATIVE_FACTS)} facts)")


def check() -> None:
    recorded = json.loads(MANIFEST.read_text())
    if recorded != manifest(recorded.get("nativeFacts", [])):
        raise SystemExit("FAIL: planner fixture manifest is stale or was hand-edited")
    cited = [(fact["fact"], fact["path"], fact["text"]) for fact in recorded["nativeFacts"]]
    if cited != [tuple(fact[:3]) for fact in NATIVE_FACTS]:
        raise SystemExit("FAIL: manifest nativeFacts do not match the generator's cited facts")
    print(f"planner fixtures OK ({len(cited)} facts)")


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        check()
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
