#!/usr/bin/env python3
"""Generate/check the planner native-fact manifest (stage 13, task 1.1).

Stdlib-only. The logical planner has no oracle corpus: native plan choice depends on statistics
and on `unordered_map` iteration order, so plan text is pinned by reviewed Java goldens instead.
This manifest records the v0.22.1 source lines the planner port relies on. `generate` re-reads
each line with `git show v0.22.1:<path>` from the ladybug/ checkout; `--check` only verifies that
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
MANIFEST = REPO / "fixtures/native-v49/planner/planner-fixture-manifest.json"
SCHEMA = "ladybug4j.planner-fixture-manifest/1"
NATIVE_TARGET = {
    "tag": "v0.22.1",
    "commit": "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928",
    "storageVersion": 49,
}

OPERATOR_H = "src/include/planner/operator/logical_operator.h"
OPERATOR_CPP = "src/planner/operator/logical_operator.cpp"
JOIN_ORDER = "src/planner/plan/plan_join_order.cpp"
PROJECTION = "src/planner/plan/plan_projection.cpp"
FLATTEN = "src/planner/operator/factorization/flatten_resolver.cpp"
OPTIMIZER = "src/optimizer/optimizer.cpp"
SIP_H = "src/include/planner/operator/sip/side_way_info_passing.h"
SIP_OPTIMIZER = "src/optimizer/acc_hash_join_optimizer.cpp"
MASKER_H = "src/include/planner/operator/sip/logical_semi_masker.h"
ORDER_BY = "src/planner/operator/logical_order_by.cpp"
TOP_K = "src/optimizer/top_k_optimizer.cpp"
FILTER_PUSH_DOWN = "src/optimizer/filter_push_down_optimizer.cpp"
COLUMN_PREDICATE = "src/storage/predicate/column_predicate.cpp"
SUBPLANS = "src/planner/subplans_table.cpp"
APPEND_JOIN = "src/planner/plan/append_join.cpp"

# (fact, path, text[, occurrence]); the 1-based occurrence picks among repeated lines.
NATIVE_FACTS = [
    ("operator type enumeration (implicit ordinals 0..62)", OPERATOR_H,
     "enum class LogicalOperatorType : uint8_t {"),
    ("GROUPED_REACHABLE_COUNT follows FLATTEN and shifts every later ordinal", OPERATOR_H,
     "GROUPED_REACHABLE_COUNT,"),
    ("last operator type ordinal", OPERATOR_H, "UNWIND_DEDUPLICATE,"),
    ("DELETE prints as DELETE_NODE", OPERATOR_CPP, 'return "DELETE_NODE";'),
    ("EXTENSION prints as LOAD", OPERATOR_CPP, 'return "LOAD";'),
    ("operator print layout TYPE[expressions]", OPERATOR_CPP,
     'result += LogicalOperatorUtils::logicalOperatorTypeToString(operatorType) + "[" +'),
    ("multi-child print layout", OPERATOR_CPP,
     'result += "\\n" + padding + "CHILD:\\n" + child->toString(depth + 1);'),
    ("encodeJoin hash join form", "src/planner/operator/logical_plan_util.cpp",
     'encodeString += "HJ(" + logicalHashJoin.getExpressionsForPrinting() + ")";'),
    ("encodeJoin primary-key lookup join form", "src/planner/operator/logical_plan_util.cpp",
     'encodeString += "LKP(" + lookup.getExpressionsForPrinting() + ")";'),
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
    ("WCOJ candidates treat endpoints of selected rels as connected", JOIN_ORDER,
     "const auto connectedNodes = subgraph.getNodesSelectorWithRelEndpoints();"),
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
    ("a single-join-node hash join also offers primary-key lookup joins", JOIN_ORDER,
     "tryPlanLookupJoin(subgraph, leftPlan, rightPlan, joinNodes[0], predicates,"),
    ("lookup-join outer side cardinality limit", "src/include/common/constants.h",
     "static constexpr uint64_t LOOKUP_JOIN_MAX_OUTER_CARDINALITY = 1024;"),
    ("lookup-join outer side extend-depth limit", "src/include/common/constants.h",
     "static constexpr uint32_t LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH = 2;"),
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
    # Stage 14: plan shapes the optimizer and physical mapper need.
    ("optimizer strips factorization first", OPTIMIZER, "removeFactorizationRewriter.rewrite(plan);", 1),
    ("filter push-down runs on the flatten-free plan", OPTIMIZER,
     "filterPushDownOptimizer.rewrite(plan);"),
    ("hash-join SIP runs after the join-manipulating passes", OPTIMIZER,
     "hashJoinSIPOptimizer.rewrite(plan);"),
    ("top-k folds limits after SIP", OPTIMIZER, "topKOptimizer.rewrite(plan);"),
    ("distinct removal runs on the unfactorized plan", OPTIMIZER,
     "removeUnnecessaryDistinctOptimizer.rewrite(plan);"),
    ("factorization is re-inserted after distinct removal", OPTIMIZER,
     "factorizationRewriter.rewrite(plan);", 1),
    ("order-by removal runs after factorization", OPTIMIZER,
     "removeUnnecessaryOrderByOptimizer.rewrite(plan);"),
    ("semi-mask position values", SIP_H, "enum class SemiMaskPosition : uint8_t {"),
    ("last semi-mask position", SIP_H, "PROHIBIT = 4,"),
    ("SIP dependency values", SIP_H, "enum class SIPDependency : uint8_t {"),
    ("last SIP dependency", SIP_H, "BUILD_DEPENDS_ON_PROBE = 2,"),
    ("SIP direction values", SIP_H, "enum class SIPDirection {"),
    ("last SIP direction", SIP_H, "FORCE_BUILD_TO_PROBE = 3,"),
    ("SIP info defaults to NONE", SIP_H, "SemiMaskPosition position = SemiMaskPosition::NONE;"),
    ("build-to-probe SIP masks the build side", SIP_OPTIMIZER,
     "sipInfo.position = SemiMaskPosition::ON_BUILD;", 1),
    ("build-to-probe SIP dependency", SIP_OPTIMIZER,
     "sipInfo.dependency = SIPDependency::BUILD_DEPENDS_ON_PROBE;", 1),
    ("probe-to-build SIP masks the probe side", SIP_OPTIMIZER,
     "sipInfo.position = SemiMaskPosition::ON_PROBE;", 1),
    ("probe-to-build SIP accumulates the probe child", SIP_OPTIMIZER,
     "hashJoin.setChild(0, appendAccumulate(probeRoot));"),
    ("probe-to-build SIP may push a limit below the accumulate", SIP_OPTIMIZER,
     "auto limit = std::make_shared<LogicalLimit>(nullptr, probeLimit, std::move(reducer));"),
    ("intersect SIP is probe-to-build", SIP_OPTIMIZER,
     "intersect.setChild(0, appendAccumulate(probeRoot));"),
    ("planner prohibits probe-to-build SIP on a hash join with a large probe", APPEND_JOIN,
     "hashJoin->getSIPInfoUnsafe().position = SemiMaskPosition::PROHIBIT_PROBE_TO_BUILD;"),
    ("planner prohibits probe-to-build SIP on an intersect with a large probe", APPEND_JOIN,
     "intersect->getSIPInfoUnsafe().position = SemiMaskPosition::PROHIBIT_PROBE_TO_BUILD;"),
    ("over-ratio intersects get build-to-probe masks on probe-side scans", SIP_OPTIMIZER,
     "applyIntersectBuildToProbeSIP(plan->getLastOperator().get(), maskedScans);"),
    ("maskers chain per target kind", SIP_OPTIMIZER,
     "// Chain one masker per target kind; each masker passes its input through, so a"),
    ("scan-node mask targets", SIP_OPTIMIZER,
     "result = appendSemiMasker(SemiMaskKeyType::NODE, SemiMaskTargetType::SCAN_NODE, nodeID,"),
    ("extend-neighbour mask targets", SIP_OPTIMIZER,
     "result = appendSemiMasker(SemiMaskKeyType::NODE, SemiMaskTargetType::EXTEND_NBR_NODE,"),
    ("index scans are never mask targets", SIP_OPTIMIZER, "// Do not apply semi mask to index scan."),
    ("SIP accumulate is REGULAR without a mark", SIP_OPTIMIZER,
     "auto accumulate = std::make_shared<LogicalAccumulate>(AccumulateType::REGULAR,"),
    ("semi masker copies its child's schema", MASKER_H,
     "void computeFactorizedSchema() override { copyChildSchema(0); }"),
    ("semi masker prints its key", MASKER_H,
     "std::string getExpressionsForPrinting() const override { return key->toString(); }"),
    ("semi-mask key types", MASKER_H, "enum class SemiMaskKeyType : uint8_t {"),
    ("last semi-mask key type", MASKER_H, "NODE_ID_LIST = 2,"),
    ("accumulate types", "src/include/common/enums/accumulate_type.h", "OPTIONAL_ = 1,"),
    ("accumulate payloads are the child's in-scope expressions",
     "src/include/planner/operator/logical_accumulate.h",
     "return children[0]->getSchema()->getExpressionsInScope();"),
    ("accumulate re-groups its payloads like a sink", "src/planner/operator/logical_accumulate.cpp",
     "SinkOperatorUtil::recomputeSchema(*childSchema, getPayloads(), *schema);"),
    ("order-by prints keys and a space", ORDER_BY,
     'auto result = ExpressionUtil::toString(expressionsToOrderBy) + " ";'),
    ("order-by prints a fused skip", ORDER_BY, 'result += "SKIP " +'),
    ("order-by prints a fused limit without a separator", ORDER_BY, 'result += "LIMIT " +'),
    ("a limit makes an order-by top-k", "src/include/planner/operator/logical_order_by.h",
     "bool isTopK() const { return hasLimitNum(); }"),
    ("top-k folds the limit into the order-by", TOP_K,
     "orderBy->setLimitNum(limit->getLimitNum());"),
    ("top-k returns the projection or order-by", TOP_K, "return projectionOrOrderBy;"),
    ("top-k leaves a skip-only limit alone", TOP_K, "return op; // only skip no limit."),
    ("PK scan pops the single-table PK equality", FILTER_PUSH_DOWN,
     "primaryKeyEqualityComparison = predicateSet.popNodePKEqualityComparison(*nodeID);"),
    ("PK scan needs a PK index and a constant", FILTER_PUSH_DOWN,
     "} else if (table->tryGetPrimaryKeyIndex() != nullptr && isConstantExpression(rhs)) {"),
    ("PK equality is normalized key-first", FILTER_PUSH_DOWN, "// Normalize primary key to LHS."),
    ("secondary index scans exist", FILTER_PUSH_DOWN,
     "scan.setScanType(LogicalScanNodeTableType::SECONDARY_INDEX_SCAN);"),
    ("equality PK scan group is single-state", "src/planner/operator/scan/logical_scan_node_table.cpp",
     "if (!primaryKeyScanInfo.isRange) {"),
    ("encodeJoin prints index scans as IndexScan", "src/planner/operator/logical_plan_util.cpp",
     'encodeString += "IndexScan";'),
    ("scan property predicates are pushed", FILTER_PUSH_DOWN, "scan.setPropertyPredicates("),
    ("extend property predicates are pushed", FILTER_PUSH_DOWN,
     "extend.setPropertyPredicates(std::move(columnPredicates));"),
    ("pushed predicates are still applied as filters", FILTER_PUSH_DOWN,
     "auto root = appendFiltersStatsAware(std::move(predicates), op);"),
    ("column predicates accept comparisons", COLUMN_PREDICATE,
     "if (ExpressionTypeUtil::isComparison(predicate.expressionType)) {"),
    ("constant-first comparisons are reversed", COLUMN_PREDICATE,
     "ExpressionTypeUtil::reverseComparisonDirection(predicate.expressionType);"),
    ("column predicates accept IS NOT NULL", COLUMN_PREDICATE,
     "case common::ExpressionType::IS_NOT_NULL:"),
    ("retention keeps one plan per factorization code", SUBPLANS,
     "if (!encodedPlan2PlanIdx.contains(planCode)) {"),
    ("retention replaces only with a strictly cheaper plan", SUBPLANS,
     "if (plan.getCost() < plans[planIdx].getCost()) {"),
    ("factorization code is the flatness of each selected node's group", SUBPLANS,
     "result[i] = schema->getGroup(schema->getGroupPos(*nodeIDsToEncode[i]))->isFlat();"),
    ("join types", "src/include/common/enums/join_type.h", "enum class JoinType : uint8_t {"),
    ("last join type", "src/include/common/enums/join_type.h", "COUNT = 3,"),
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
