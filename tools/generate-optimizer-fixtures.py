#!/usr/bin/env python3
"""Generate/check the optimizer fixtures (stage 17, tasks 1.1 and 1.2).

Stdlib-only. Two kinds of facts:

* `nativeFacts`: the v0.22.1 source lines the optimizer port relies on (pass order, constants,
  cost and estimator formulas, range selectivity, column ranges, statistics, SIP, lookup joins,
  pushdown, top-k, counts), each located with `git show v0.22.1:<path>` in the ladybug/ checkout.
* `database`: a small benchmark-schema database, `benchmark-small-db`, built by the released
  `lbug_cli` v0.22.1 from seeded skewed CSV files, and the native facts read back from it through
  the released `liblbug` C API (exact query text): row and edge counts, per-column native
  distinct-value estimates (`CALL STATS_INFO`, cross-checked against `EXPLAIN LOGICAL`
  equality-filter cardinalities), per-column persisted minimums and maximums (native MIN/MAX in
  the physical domain, raw IEEE double bits, found byte-for-byte in the database file and
  cross-checked against `EXPLAIN LOGICAL` range-filter cardinalities), per-direction degree
  facts, the `Cardinality:` line of every operator of a fixed list of small `EXPLAIN LOGICAL`
  queries (ranges and lookup joins included), and the native plans of the benchmark queries and
  of three recorded workload shapes.

Usage:
    python3 tools/generate-optimizer-fixtures.py                  # rebuild the database, rewrite the manifest
    python3 tools/generate-optimizer-fixtures.py --check          # re-cite every line at the tag and rerun the oracle
    python3 tools/generate-optimizer-fixtures.py --check-offline  # manifest, hash, size, and coverage only
    python3 tools/generate-optimizer-fixtures.py --refresh-facts  # re-read facts from the committed database
    python3 tools/generate-optimizer-fixtures.py --worker <lib> <db>  # internal: oracle queries, JSON on stdin/stdout
"""

from __future__ import annotations

import csv
import hashlib
import json
import random
import shutil
import struct
import subprocess
import sys
import tempfile
from datetime import date, datetime, timedelta
from pathlib import Path

# The worker runs isolated (-I), so name the shared helper's directory explicitly.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from lbug_oracle import (  # noqa: E402
    NATIVE_TARGET,
    ORACLE_ASSET,
    REPO,
    SCHEMA_FILE,
    benchmark_schema,
    oracle_library,
    sha,
)

ROOT = REPO / "fixtures/native-v49/optimizer"
DB_NAME = "benchmark-small-db"
MANIFEST = ROOT / "optimizer-fixture-manifest.json"
SCHEMA = "ladybug4j.optimizer-fixture-manifest/1"
CLI_IDENTITY = REPO / ".build-cache/oracle-v0.22.1/oracle-identity.json"
CLI_VERSION = "Lbug 0.22.1"
SIZE_BUDGET_BYTES = 8 * 1024 * 1024
SEED = 170017

OPTIMIZER = "src/optimizer/optimizer.cpp"
CONSTANTS = "src/include/common/constants.h"
TYPES = "src/include/common/types/types.h"
COST = "src/planner/join_order/cost_model.cpp"
ESTIMATOR = "src/planner/join_order/cardinality_estimator.cpp"
JOIN_UTIL = "src/planner/join_order/join_order_util.cpp"
APPEND_EXTEND = "src/planner/plan/append_extend.cpp"
APPEND_JOIN = "src/planner/plan/append_join.cpp"
APPEND_FLATTEN = "src/planner/plan/append_flatten.cpp"
APPEND_FILTER = "src/planner/plan/append_filter.cpp"
APPEND_CROSS = "src/planner/plan/append_cross_product.cpp"
UPDATER = "src/optimizer/cardinality_updater.cpp"
SCHEMA_H = "src/include/planner/operator/schema.h"
OPERATOR_H = "src/include/planner/operator/logical_operator.h"
LOGICAL_OPERATOR = "src/planner/operator/logical_operator.cpp"
LIMIT_H = "src/include/planner/operator/logical_limit.h"
PLAN_H = "src/include/planner/operator/logical_plan.h"
FACTORIZATION = "src/optimizer/factorization_rewriter.cpp"
HLL_H = "src/include/storage/stats/hyperloglog.h"
HLL = "src/storage/stats/hyperloglog.cpp"
COLUMN_STATS = "src/include/storage/stats/column_stats.h"
COLUMN_STATS_CPP = "src/storage/stats/column_stats.cpp"
PLANNER_STATS = "src/storage/stats/planner_stats.cpp"
REL_TABLE = "src/storage/table/rel_table.cpp"
NODE_GROUPS = "src/storage/table/node_group_collection.cpp"
STATS_INFO = "src/function/table/stats_info.cpp"
PROPERTY = "src/binder/expression/property_expression.cpp"
SIP = "src/optimizer/acc_hash_join_optimizer.cpp"
FILTER = "src/optimizer/filter_push_down_optimizer.cpp"
PROJECTION = "src/optimizer/projection_push_down_optimizer.cpp"
LIMIT = "src/optimizer/limit_push_down_optimizer.cpp"
TOP_K = "src/optimizer/top_k_optimizer.cpp"
COUNT = "src/optimizer/count_rel_table_optimizer.cpp"
COUNT_H = "src/include/planner/operator/scan/logical_count_rel_table.h"
COUNT_CPP = "src/planner/operator/scan/logical_count_rel_table.cpp"
DISTINCT_H = "src/include/planner/operator/logical_distinct.h"
DISTINCT_CPP = "src/planner/operator/logical_distinct.cpp"
BOOL = "src/optimizer/bool_folding_optimizer.cpp"
JOIN_REMOVAL = "src/optimizer/remove_unnecessary_join_optimizer.cpp"
DISTINCT_REMOVAL = "src/optimizer/remove_unnecessary_distinct_optimizer.cpp"
ORDER_REMOVAL = "src/optimizer/remove_unnecessary_order_by_optimizer.cpp"
CONFIG = "src/include/main/client_config.h"
PRINTER = "src/main/plan_printer.cpp"
JOIN_ORDER = "src/planner/plan/plan_join_order.cpp"

# The native optimizer pass order; the Java pass list is pinned against it (task 4.1).
PASS_ORDER = [
    "RemoveFactorizationRewriter",
    "CorrelatedSubqueryUnnestSolver",
    "RemoveUnnecessaryJoinOptimizer",
    "UnwindDedupOptimizer",
    "CountRelTableOptimizer",
    "ForeignJoinPushDownOptimizer",
    "BoolFoldingOptimizer",
    "GroupKeyPredicatePushDownOptimizer",
    "FilterPushDownOptimizer",
    "ProjectionPushDownOptimizer",
    "OrderByPushDownOptimizer",
    "LimitPushDownOptimizer",
    "HashJoinSIPOptimizer",
    "TopKOptimizer",
    "CountRelTableOptimizer",
    "AggKeyDependencyOptimizer",
    "RemoveUnnecessaryDistinctOptimizer",
    "FactorizationRewriter",
    "RemoveUnnecessaryOrderByOptimizer",
    "CardinalityUpdater",
]

# (fact, path, text[, occurrence]); the 1-based occurrence picks among repeated lines.
NATIVE_FACTS = [
    # Pass order (optimizer.cpp), one citation per pass in native order.
    ("pass 1 strips factorization", OPTIMIZER, "removeFactorizationRewriter.rewrite(plan);", 1),
    ("pass 2 unnests correlated subqueries", OPTIMIZER,
     "correlatedSubqueryUnnestSolver.solve(plan->getLastOperator().get());", 1),
    ("pass 3 removes unnecessary joins", OPTIMIZER, "removeUnnecessaryJoinOptimizer.rewrite(plan);"),
    ("pass 4 deduplicates unwinds", OPTIMIZER, "unwindDedupOptimizer.rewrite(plan);"),
    ("pass 5 rewrites relationship counts (first run)", OPTIMIZER,
     "countRelTableOptimizer.rewrite(plan);", 1),
    ("pass 6 pushes foreign joins down", OPTIMIZER, "foreignJoinPushDownOptimizer.rewrite(plan);"),
    ("pass 7 folds booleans", OPTIMIZER, "boolFoldingOptimizer.rewrite(plan);"),
    ("pass 8 pushes group-key predicates down", OPTIMIZER,
     "groupKeyPredicatePushDownOptimizer.rewrite(plan);"),
    ("pass 9 pushes filters down", OPTIMIZER, "filterPushDownOptimizer.rewrite(plan);"),
    ("pass 10 pushes projections down", OPTIMIZER, "projectionPushDownOptimizer.rewrite(plan);"),
    ("pass 11 pushes order-by down", OPTIMIZER, "orderByPushDownOptimizer.rewrite(plan);"),
    ("pass 12 pushes limits down", OPTIMIZER, "limitPushDownOptimizer.rewrite(plan);"),
    ("pass 13 SIP only with semi masks enabled", OPTIMIZER,
     "if (context->getClientConfig()->enableSemiMask) {"),
    ("pass 13 places hash-join SIP", OPTIMIZER, "hashJoinSIPOptimizer.rewrite(plan);"),
    ("pass 14 folds top-k", OPTIMIZER, "topKOptimizer.rewrite(plan);"),
    ("pass 15 rewrites relationship counts (second run, degree top-k)", OPTIMIZER,
     "countRelTableOptimizer.rewrite(plan);", 2),
    ("pass 16 resolves aggregate key dependencies", OPTIMIZER,
     "aggKeyDependencyOptimizer.rewrite(plan);"),
    ("pass 17 removes unnecessary distincts on the unfactorized plan", OPTIMIZER,
     "removeUnnecessaryDistinctOptimizer.rewrite(plan);"),
    ("pass 18 reconstructs factorization", OPTIMIZER, "factorizationRewriter.rewrite(plan);", 1),
    ("pass 19 removes unnecessary order-bys", OPTIMIZER,
     "removeUnnecessaryOrderByOptimizer.rewrite(plan);"),
    ("pass 20 updates cardinalities for EXPLAIN LOGICAL only", OPTIMIZER,
     "cardinalityUpdater.rewrite(plan);"),
    ("semi masks are enabled by default", "src/include/main/client_config.h",
     "bool enableSemiMask = ClientConfigDefault::ENABLE_SEMI_MASK;"),
    ("packed path extend is disabled by default", CONFIG,
     "static constexpr bool ENABLE_PACKED_PATH_EXTEND = false;"),
    # Constants.
    ("non-equality selectivity", CONSTANTS,
     "static constexpr double NON_EQUALITY_PREDICATE_SELECTIVITY = 0.1;"),
    ("equality selectivity", CONSTANTS,
     "static constexpr double EQUALITY_PREDICATE_SELECTIVITY = 0.01;"),
    ("hash-join build penalty", CONSTANTS, "static constexpr uint64_t BUILD_PENALTY = 2;"),
    ("SIP ratio", CONSTANTS, "static constexpr uint64_t SIP_RATIO = 5;"),
    ("lookup-join outer cardinality limit", CONSTANTS,
     "static constexpr uint64_t LOOKUP_JOIN_MAX_OUTER_CARDINALITY = 1024;"),
    ("lookup-join outer extend-depth limit", CONSTANTS,
     "static constexpr uint32_t LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH = 2;"),
    ("probe-to-build extension-target threshold", SIP,
     "static constexpr cardinality_t MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP = 10000;"),
    ("cardinality_t is an unsigned 64-bit integer", TYPES, "using cardinality_t = uint64_t;"),
    ("operators start with cardinality 1", OPERATOR_H, ": operatorType{operatorType}, cardinality{1} {}"),
    # Cost model.
    ("extend cost: child cost + child cardinality + output", COST,
     "return childPlan.getCost() + childPlan.getCardinality() + estimatedOutputCardinality;"),
    ("hash-join cost adds the probe cardinality", COST, "cost += probe.getCardinality();"),
    ("hash-join cost adds the output cardinality", COST, "cost += estimatedOutputCardinality;"),
    ("hash-join cost adds the build penalty times the flat key cardinality", COST,
     "cost += PlannerKnobs::BUILD_PENALTY *"),
    ("intersect cost adds the probe cardinality", COST, "cost += probePlan.getCardinality();"),
    ("intersect cost adds every build cost", COST, "cost += buildPlan.getCost();"),
    ("lookup-join cost is the outer cost plus the number of probes", COST,
     "return outerPlan.getCost() + numProbes;"),
    ("cross-product cost is probe plus build cardinality without child costs", APPEND_CROSS,
     "resultPlan.setCost(probePlan.getCardinality() + buildPlan.getCardinality());"),
    ("flat key cardinality multiplies unflat key-group multipliers", JOIN_UTIL,
     "cardinality *= schema->getGroup(groupPos)->getMultiplier();"),
    # Cardinality estimator.
    ("estimates are at least one", ESTIMATOR, "return x == 0 ? 1 : x;"),
    ("node domain sums table cardinalities", ESTIMATOR,
     "numNodes += stats.storageStats->getTableCard();"),
    ("non-range primary-key scan estimates one row", ESTIMATOR, "return primaryKeyScanInfo.isRange ?"),
    ("plain scan estimates the node domain", ESTIMATOR,
     "return atLeastOne(getNodeIDDom(scan.getNodeID()->getUniqueName()));", 2),
    ("keyless aggregate estimates one row", ESTIMATOR, "if (op.getKeys().empty()) {"),
    ("aggregate estimate stops at the input cardinality", ESTIMATOR,
     "if (domainProduct >= childCard) {"),
    ("aggregate estimate is the key-domain product", ESTIMATOR,
     "return atLeastOne(static_cast<cardinality_t>(std::min(domainProduct, childCard)));"),
    ("group-key domains multiply over LIST_CREATION keys (unreachable: no list creation binds)",
     ESTIMATOR, "function::ListCreationFunction::name) {"),
    ("extension multiply truncates rate times cardinality", ESTIMATOR,
     "return atLeastOne(extensionRate * card);"),
    ("node-ID hash join divides by the key-domain product", ESTIMATOR,
     "JoinOrderUtil::getJoinKeysFlatCardinality(joinKeys, buildOp) /"),
    ("intersect formula 1: probe times non-equality selectivity", ESTIMATOR,
     "probeOp.getCardinality() * PlannerKnobs::NON_EQUALITY_PREDICATE_SELECTIVITY;"),
    ("intersect formula 2 uses integer division", ESTIMATOR,
     "auto estCardinality2 = numerator / atLeastOne(denominator);"),
    ("intersect takes the smaller formula", ESTIMATOR,
     "return atLeastOne(std::min<uint64_t>(estCardinality1, estCardinality2));"),
    ("cross product multiplies cardinalities", ESTIMATOR,
     "return atLeastOne(probeOp.getCardinality() * buildOp.getCardinality());"),
    ("flatten multiplies by the group multiplier", ESTIMATOR,
     "return atLeastOne(childOp.getCardinality() * group->cardinalityMultiplier);"),
    ("a property is primary key only if it is on every table", PROPERTY,
     "if (!info.isPrimaryKey) {"),
    ("distinct counts need a single-label property", ESTIMATOR,
     "if (!isSingleLabelledProperty(propertyExpr)) {", 1),
    ("a column without HyperLogLog reports zero distinct values, raised to one", ESTIMATOR,
     "return atLeastOne(stats.getNumDistinctValues(columnID));"),
    ("primary-key equality estimates one row", ESTIMATOR,
     "if (isPrimaryKey(*predicate.getChild(0)) || isPrimaryKey(*predicate.getChild(1))) {"),
    ("equality with a distinct count divides by it (integer division)", ESTIMATOR,
     "return atLeastOne(childPlan.getCardinality() / numDistinctValues.value());"),
    ("equality without a distinct count uses 0.01", ESTIMATOR,
     "childPlan.getCardinality() * PlannerKnobs::EQUALITY_PREDICATE_SELECTIVITY);"),
    ("ordered comparisons with a folded literal use the persisted column range", ESTIMATOR,
     "if (const auto selectivity = getRangeSelectivity(context, predicate, tableStats)) {"),
    ("range estimate truncates child cardinality times selectivity, raised to one", ESTIMATOR,
     "return atLeastOne(childPlan.getCardinality() * *selectivity);"),
    ("range selectivity covers only >, >=, <, <=", ESTIMATOR,
     "if (op != ExpressionType::GREATER_THAN && op != ExpressionType::GREATER_THAN_EQUALS &&"),
    ("a literal on the left mirrors the comparison", ESTIMATOR,
     "} else if (isSingleLabelledProperty(*rhs) && lhs->expressionType == ExpressionType::LITERAL) {"),
    ("binder casts are stripped by function-name prefix", ESTIMATOR,
     'if (std::string(name).rfind("CAST", 0) != 0) {'),
    ("INT64 literals widen to double", ESTIMATOR,
     "return static_cast<double>(value.getValue<int64_t>());"),
    ("DATE literals convert to days", ESTIMATOR, "return value.getValue<date_t>().days;"),
    ("a single-valued column decides the predicate", ESTIMATOR,
     "selectivity = keeps ? 1.0 : 0.0;"),
    ("greater-than forms take the fraction above the constant", ESTIMATOR,
     "selectivity = (maxValue - c) / (maxValue - minValue);"),
    ("less-than forms take the fraction below the constant", ESTIMATOR,
     "selectivity = (c - minValue) / (maxValue - minValue);"),
    ("range selectivity is clamped to [0, 1]", ESTIMATOR,
     "return std::min(1.0, std::max(0.0, selectivity));"),
    ("the range comes from the column statistics", ESTIMATOR,
     "return tableStats.at(tableID).storageStats.value().getColumnMinMax(columnID);"),
    ("any other predicate uses 0.1", ESTIMATOR,
     "childPlan.getCardinality() * PlannerKnobs::NON_EQUALITY_PREDICATE_SELECTIVITY);"),
    ("extension rate divides by every bound-table row", ESTIMATOR,
     "numBoundNodes += tableStats.at(tableID).storageStats.value().getTableCard();"),
    ("extension rate sums relationship rows per direction", ESTIMATOR,
     "numRels += relStats.numRows;"),
    ("extension rate is capped at one when every bound key is unique", ESTIMATOR,
     "return sawRelStats && allBoundKeysUnique ? std::min<double>(rate, 1) : rate;"),
    ("an undirected extension adds both directions", ESTIMATOR,
     "boundNode.getTableIDs(), RelDataDirection::FWD) +"),
    # Planner-time estimates (join-order selection).
    ("planner extend keeps its input cardinality", APPEND_EXTEND,
     "extend->setCardinality(plan.getLastOperator()->getCardinality());", 1),
    ("planner extend sets the neighbour multiplier to the rate", APPEND_EXTEND,
     "group->setMultiplier(extensionRate);", 1),
    ("planner extend costs the rate-multiplied output", APPEND_EXTEND,
     "plan.setCost(CostModel::computeExtendCost(plan, outputCardinality));", 1),
    ("planner flatten estimates through the group multiplier", APPEND_FLATTEN,
     "cardinalityEstimator.estimateFlatten(plan.getLastOperatorRef(), groupPos));"),
    ("planner filter estimate", APPEND_FILTER,
     "cardinalityEstimator.estimateFilter(plan.getLastOperatorRef(), *predicate));"),
    ("planner prohibits probe-to-build SIP above the SIP ratio", APPEND_JOIN,
     "if (probePlan.getCardinality() > buildPlan.getCardinality() * PlannerKnobs::SIP_RATIO) {"),
    ("planner intersect ratio uses integer division", APPEND_JOIN,
     "auto ratio = probePlan.getCardinality() / buildPlans[i].getCardinality();"),
    ("planner intersect checks the SIP ratio per build", APPEND_JOIN,
     "if (ratio > PlannerKnobs::SIP_RATIO) {"),
    ("planner intersect prohibits only probe-to-build SIP above the SIP ratio", APPEND_JOIN,
     "intersect->getSIPInfoUnsafe().position = SemiMaskPosition::PROHIBIT_PROBE_TO_BUILD;"),
    ("group multipliers default to one", SCHEMA_H,
     "FactorizationGroup() : flat{false}, singleState{false}, cardinalityMultiplier{1} {}"),
    ("factorization recomputes every schema bottom-up", FACTORIZATION,
     "op->computeFactorizedSchema();"),
    ("a planned single-child operator copies its child's cardinality", LOGICAL_OPERATOR,
     "cardinality{cardinality.has_value() ? cardinality.value() : child->getCardinality()} {"),
    ("a planned limit is a default single-child operator", LIMIT_H,
     ": LogicalOperator{type_, std::move(child)}, skipNum{std::move(skipNum)},"),
    ("plan cost is a plan field the planner sets; no optimizer pass updates it", PLAN_H,
     "void setCost(uint64_t cost_) { cost = cost_; }"),
    # CardinalityUpdater: the EXPLAIN LOGICAL estimates of the final plan.
    ("final scan estimate", UPDATER, "op->setCardinality(cardinalityEstimator.estimateScanNode(*op));"),
    ("final extend estimate multiplies by the rate", UPDATER,
     "cardinalityEstimator.multiply(extensionRate, op->getChild(0)->getCardinality()));"),
    ("final single-child default keeps the child cardinality", UPDATER,
     "op->setCardinality(op->getChild(0)->getCardinality());"),
    ("final literal limit estimates the limit", UPDATER,
     "limit.setCardinality(binder::ExpressionUtil::evaluateAsSkipLimit(*limit.getLimitNum()));"),
    ("final aggregate estimate", UPDATER,
     "aggregate.setCardinality(cardinalityEstimator.estimateAggregate(aggregate));"),
    ("EXPLAIN LOGICAL prints one cardinality per operator", PRINTER,
     'std::vector<std::string>{"Cardinality: " + std::to_string(op->getCardinality())});'),
    # Statistics.
    ("HyperLogLog precision", HLL_H, "static constexpr common::cardinality_t P = 6;"),
    ("HyperLogLog register count", HLL_H, "static constexpr common::cardinality_t M = 1 << P;"),
    ("HyperLogLog alpha", HLL_H, "static constexpr double ALPHA = 0.721347520444481703680;"),
    ("HyperLogLog registers are bytes", HLL_H, "std::array<uint8_t, M> k;"),
    ("HyperLogLog counts registers by value", HLL, "c[k[i]]++;"),
    ("HyperLogLog tau term", HLL,
     "auto z = M * HLLTau((static_cast<double>(M) - c[Q]) / static_cast<double>(M));"),
    ("HyperLogLog halves per register level", HLL, "z *= 0.5;"),
    ("HyperLogLog sigma term", HLL, "z += M * HLLSigma(c[0] / static_cast<double>(M));"),
    ("HyperLogLog rounds half away from zero", HLL, "return llroundl(ALPHA * M * M / z);"),
    ("nested columns have no HyperLogLog", "src/storage/stats/column_stats.cpp",
     "if (!common::LogicalTypeUtils::isNested(dataType)) {"),
    ("column ranges skip nulls", COLUMN_STATS_CPP, "if (vector->isNull(selPos)) {"),
    ("INT64 column values widen to double", COLUMN_STATS_CPP,
     "track(static_cast<double>(vector->getValue<int64_t>(selVector[i])), selVector[i]);"),
    ("DATE column values are tracked as days", COLUMN_STATS_CPP,
     "track(vector->getValue<common::date_t>(selVector[i]).days, selVector[i]);"),
    ("TIMESTAMP column values are tracked as microseconds", COLUMN_STATS_CPP,
     "track(static_cast<double>(vector->getValue<common::timestamp_t>(selVector[i]).value),"),
    ("column statistics persist a range flag after the HyperLogLog", COLUMN_STATS,
     "serializer.serializeValue(minValue.has_value());"),
    ("the persisted range is min then max", COLUMN_STATS, "serializer.serializeValue(*maxValue);"),
    ("missing HyperLogLog reports zero distinct values", COLUMN_STATS,
     "common::cardinality_t getNumDistinctValues() const { return hll ? hll->count() : 0; }"),
    ("table statistics are persisted with the node groups", NODE_GROUPS,
     'ser.writeDebuggingInfo("stats");'),
    ("relationship row count", PLANNER_STATS, "stats.numRows = relTable.getNumTotalRows(transaction);", 1),
    ("degree statistics come from the visible degree summary", PLANNER_STATS,
     "const auto degrees = relTable.getDegreeSummary(transaction, direction);"),
    ("active bound nodes are the nodes with degree", PLANNER_STATS,
     "stats.numActiveBoundNodes = degrees.numActiveBoundNodes;"),
    ("maximum degree", REL_TABLE, "summary.maxDegree = std::max(summary.maxDegree, degree);"),
    ("average degree is total degree over active bound nodes", PLANNER_STATS,
     "static_cast<double>(degrees.totalDegree) / degrees.numActiveBoundNodes;"),
    ("unique bound keys mean a maximum degree of one", PLANNER_STATS,
     "stats.boundKeysUnique = degrees.maxDegree <= 1;"),
    ("degrees are read from the CSR length column", REL_TABLE,
     "*relTableData.getCSRLengthColumn(), numNodes);", 1),
    ("deleted rows are taken off their node's degree", REL_TABLE, "degrees[node]--;"),
    ("only positive degrees count", REL_TABLE, "if (nodeGroupDegrees[i] > 0) {"),
    ("STATS_INFO reports per-column distinct counts", STATS_INFO,
     "output.getValueVectorMutable(i + 1).setValue(0, stats.getNumDistinctValues(i));"),
    # SIP.
    ("SIP skips prohibited joins", SIP, "if (hashJoin.getSIPInfo().position == SemiMaskPosition::PROHIBIT) {"),
    ("SIP tries build-to-probe first", SIP, "if (tryBuildToProbeHJSIP(op)) { // Try build to probe SIP first."),
    ("SIP probe-to-build respects the planner prohibition", SIP,
     "if (hashJoin.getSIPInfo().position == SemiMaskPosition::PROHIBIT_PROBE_TO_BUILD) {"),
    ("build-to-probe needs a qualified or small build", SIP,
     "!isBuildSideQualified(op->getChild(1).get()) && !isBuildSmallRelativeToProbe(op)) {"),
    ("a build with a filter or index scan qualifies", SIP,
     "if (!filterCollector.hasOperators() && !indexScanNodeCollector.hasOperators()) {"),
    ("a small build has probe / SIP_RATIO above its cardinality", SIP,
     "return probeCard / PlannerKnobs::SIP_RATIO > buildCard;"),
    ("probe-to-build needs a qualified probe", SIP, "if (!isProbeSideQualified(op->getChild(0).get())) {", 1),
    ("an accumulated probe does not qualify", SIP,
     "if (probeRoot->getOperatorType() == LogicalOperatorType::ACCUMULATE) {"),
    ("a probe with a rel scan or a node-scan root qualifies", SIP,
     "return subPlanContainsRelScan(probeRoot) ||"),
    ("probe-to-build needs a smaller probe", SIP,
     "hashJoin.getChild(0)->getCardinality() >= hashJoin.getChild(1)->getCardinality()) {"),
    ("index scans are never mask targets", SIP, "// Do not apply semi mask to index scan."),
    ("extend targets carry the neighbour ID", SIP,
     "nodeID.getUniqueName() == extend.getNbrNode()->getInternalID()->getUniqueName()) {"),
    ("probe-to-build drops small extension targets", SIP,
     "return op->getCardinality() < MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP;"),
    ("an unprohibited intersect gets probe-to-build node-scan masks", SIP,
     "for (auto& op_ : getScanNodeCandidates(*nodeID, buildRoot.get())) {"),
    ("over-ratio intersects get build-to-probe masks after every other SIP decision", SIP,
     "applyIntersectBuildToProbeSIP(plan->getLastOperator().get(), maskedScans);"),
    ("intersect build-to-probe masks target probe-side scans of each build's key node", SIP,
     "auto candidates = getScanNodeCandidates(*keyNodeID, probeRoot);"),
    ("intersect build-to-probe skips scans already masked", SIP,
     "[&](const LogicalOperator* op) { return maskedScans.contains(op); });"),
    ("intersect build-to-probe appends a scan-node masker on the build", SIP,
     "intersect.setChild(i, appendSemiMasker(SemiMaskKeyType::NODE, SemiMaskTargetType::SCAN_NODE,"),
    ("intersect build-to-probe sets ON_BUILD", SIP, "sipInfo.position = SemiMaskPosition::ON_BUILD;", 2),
    ("intersect build-to-probe runs only for PROHIBIT_PROBE_TO_BUILD", SIP,
     "SemiMaskPosition::PROHIBIT_PROBE_TO_BUILD) {", 2),
    # Primary-key lookup join (join-order enumeration).
    ("lookup join is offered for a single join node beside the hash joins", JOIN_ORDER,
     "tryPlanLookupJoin(subgraph, leftPlan, rightPlan, joinNodes[0], predicates,"),
    ("lookup join is offered flipped as well", JOIN_ORDER,
     "tryPlanLookupJoin(otherSubgraph, rightPlan, leftPlan, joinNodes[0], predicates,"),
    ("lookup inner side is a bare single-table node scan", JOIN_ORDER,
     "if (scan.getScanType() != LogicalScanNodeTableType::SCAN) {"),
    ("lookup needs a single-table join node", JOIN_ORDER,
     "if (joinNode->getTableIDs().size() != 1) {"),
    ("lookup factorized outer cardinality limit", JOIN_ORDER,
     "if (outerCard > PlannerKnobs::LOOKUP_JOIN_MAX_OUTER_CARDINALITY) {"),
    ("lookup needs a primary-key index", JOIN_ORDER,
     "if (table == nullptr || table->tryGetPrimaryKeyIndex() == nullptr) {"),
    ("lookup key is the join node's internal ID", JOIN_ORDER,
     "auto key = joinNode->getInternalID();"),
    ("lookup probes once per flat outer row", JOIN_ORDER,
     "appendFlattens(plan.getSchema()->getGroupsPosInScope(), plan);"),
    ("lookup flat outer row limit", JOIN_ORDER,
     "if (numProbes > PlannerKnobs::LOOKUP_JOIN_MAX_OUTER_CARDINALITY) {"),
    ("lookup needs unfetched properties", JOIN_ORDER, "if (properties.empty()) {"),
    ("lookup outer side trusts only listed operators", JOIN_ORDER, "case T::NODE_LABEL_FILTER:"),
    ("lookup outer side trusts only inner hash joins", JOIN_ORDER,
     "if (op->constCast<LogicalHashJoin>().getJoinType() != common::JoinType::INNER) {"),
    ("lookup outer extends need degree statistics", JOIN_ORDER,
     "if (stats == nullptr || stats->maxDegree == 0) {"),
    ("lookup extend uncertainty is max degree over average degree", JOIN_ORDER,
     "static_cast<double>(stats->maxDegree) / std::max<double>(stats->avgDegree, 1.0));"),
    ("lookup outer extend depth limit", JOIN_ORDER,
     "analysis.maxExtendDepth > PlannerKnobs::LOOKUP_JOIN_MAX_OUTER_EXTEND_DEPTH) {"),
    ("lookup probes times uncertainty must stay below the inner cardinality", JOIN_ORDER,
     "if (!(discountedOuter < static_cast<double>(innerPlan.getCardinality()))) {"),
    ("lookup cost must stay below the current maximum cost", JOIN_ORDER,
     "if (lookupCost >= maxCost) {"),
    ("lookup cardinality is the number of probes", JOIN_ORDER,
     "lookup->setCardinality(numProbes);"),
    # Filter pushdown.
    ("filter pushdown visits filter, cross product, extend, and scan", FILTER,
     "case LogicalOperatorType::EXTEND: {"),
    ("a literal false or null filter becomes an empty result", FILTER,
     "if (literalExpr.isNull() || !literalExpr.getValue().getValue<bool>()) {"),
    ("extend attaches column predicates and stops the pushdown", FILTER,
     "extend.setPropertyPredicates(std::move(columnPredicates));"),
    ("column predicates come from tryConvert", FILTER,
     "auto columnPredicate = ColumnPredicateUtil::tryConvert(column, *predicate);", 1),
    ("PK lookup needs a single-table scan", FILTER,
     "primaryKeyEqualityComparison = predicateSet.popNodePKEqualityComparison(*nodeID);"),
    ("PK lookup needs an index and a constant", FILTER,
     "} else if (table->tryGetPrimaryKeyIndex() != nullptr && isConstantExpression(rhs)) {"),
    ("predicates order equalities first", FILTER,
     "result.insert(result.end(), equalityPredicates.begin(), equalityPredicates.end());"),
    ("filters are re-applied by ascending estimate, first on ties", FILTER,
     "if (cardinality < bestCardinality) {"),
    ("re-applied filters carry their estimate", FILTER, "root->setCardinality(bestCardinality);"),
    # Projection pushdown.
    ("projection pushdown prunes hash-join build payloads", PROJECTION,
     "auto expressionsBeforePruning = hashJoin.getExpressionsToMaterialize();"),
    ("projection pushdown records whether an extend scans the neighbour ID", PROJECTION,
     "extend.setScanNbrID(propertiesInUse.contains(nbrNodeID));"),
    # Limit pushdown and distinct.
    ("limits pass only row-preserving operators", LIMIT, "case LogicalOperatorType::MULTIPLICITY_REDUCER:"),
    ("a distinct is capped at skip and limit", LIMIT, "distinctOp.setLimitNum(limitNumber);"),
    ("the distinct cap checks overflow", LIMIT,
     "if (limitNumber == INVALID_LIMIT || skipNumber >= INVALID_LIMIT - limitNumber) {", 2),
    ("distinct skip and limit default to unset", DISTINCT_H,
     "payloads{std::move(payloads)}, skipNum{UINT64_MAX}, limitNum{UINT64_MAX} {}"),
    ("distinct prints keys only", DISTINCT_CPP,
     "return binder::ExpressionUtil::toString(getKeysAndPayloads());"),
    # Top-k.
    ("top-k needs a limit", TOP_K, "return op; // only skip no limit. No need to rewrite"),
    ("top-k folds the limit", TOP_K, "orderBy->setLimitNum(limit->getLimitNum());"),
    # Counts.
    ("count rewrite needs a non-distinct COUNT or COUNT_STAR", COUNT,
     "functionName != function::CountFunction::name) {"),
    ("count rewrite rejects BOTH", COUNT, "if (extend.getDirection() == ExtendDirection::BOTH) {"),
    ("count rewrite needs one label", COUNT, "if (rel->isMultiLabeled()) {"),
    ("count rewrite needs a property-free scan", COUNT, "if (!scanNode.getProperties().empty()) {"),
    ("count rewrite needs the extend directly over the scan", COUNT,
     "if (extendChild->getOperatorType() != LogicalOperatorType::SCAN_NODE_TABLE) {", 2),
    ("COUNT_REL_TABLE replaces the aggregate", COUNT, "auto countRelTable = std::make_shared<LogicalCountRelTable>(relGroupEntry,", 1),
    ("COUNT_REL_TABLE prints its count expression", COUNT_H,
     "std::string getExpressionsForPrinting() const override { return countExpr->toString(); }"),
    ("COUNT_REL_TABLE estimates one row", COUNT_H, "cardinality = 1; // Always returns exactly one row"),
    ("COUNT_REL_TABLE output group is single-state", COUNT_CPP, "schema->setGroupAsSingleState(groupPos);"),
    # Boolean folding and removals.
    ("boolean folding replaces a false or null filter", BOOL,
     "return std::make_shared<LogicalEmptyResult>(*op->getSchema());", 1),
    ("native AND folding treats null as false", BOOL, "return boolLiteral(false); // false ∧ … ≡ false"),
    ("unnecessary join removal drops a property-free build scan", JOIN_REMOVAL,
     "// Build side is trivial. Prune build side."),
    ("unnecessary distinct removal runs before factorization", DISTINCT_REMOVAL,
     "result->computeFlatSchema();"),
    ("unnecessary distinct removal needs primary-key or ID keys", DISTINCT_REMOVAL,
     "if (!property.isPrimaryKey() && !property.isInternalID()) {"),
    ("unnecessary distinct removal needs a non-multiplying chain to a scan", DISTINCT_REMOVAL,
     "return isChildMultiplicityOne(distinct.getChild(0));"),
    ("unnecessary order-by removal needs a keyless aggregate", ORDER_REMOVAL,
     "if (aggregate.hasKeys()) {"),
    ("unnecessary order-by removal needs only COUNT(*) aggregates", ORDER_REMOVAL,
     "if (!countsRowsOnly(aggregate)) {"),
    ("unnecessary order-by removal stops at a filter", ORDER_REMOVAL,
     "case LogicalOperatorType::FILTER:"),
    ("unnecessary order-by removal reduces multiplicity below a kept limit", ORDER_REMOVAL,
     "auto reducer = std::make_shared<LogicalMultiplicityReducer>(grandChild);"),
    ("unnecessary order-by removal keeps a fused limit above the reducer", ORDER_REMOVAL,
     "auto limitOp = std::make_shared<LogicalLimit>(skipExpr, limitExpr, reducer);"),
]

# ---------------------------------------------------------------------------------------------
# Seeded skewed data over the benchmark schema

NODE_COUNTS = {
    "Person": 250, "Comment": 400, "Post": 300, "Forum": 60, "Organisation": 50,
    "Place": 50, "Tag": 120, "Tagclass": 25,
}
ID_BASE = {
    "Person": 1_000_000, "Comment": 2_000_000, "Post": 3_000_000, "Forum": 4_000_000,
    "Organisation": 5_000_000, "Place": 6_000_000, "Tag": 7_000_000, "Tagclass": 8_000_000,
}
EPOCH = datetime(2010, 1, 1)


def zipf_pick(rng: random.Random, values: list, skew: float = 1.2):
    """A heavy-headed choice: index floor(n * u^skew') concentrates on the first values."""
    index = int(len(values) * (rng.random() ** (1.0 + skew)))
    return values[min(index, len(values) - 1)]


def timestamp(rng: random.Random) -> str:
    return (EPOCH + timedelta(seconds=rng.randrange(0, 3 * 365 * 86400))).strftime(
        "%Y-%m-%d %H:%M:%S")


def maybe(rng: random.Random, probability: float, value):
    return "" if rng.random() < probability else value


def node_rows(rng: random.Random) -> dict:
    first = [f"First{i:03d}" for i in range(150)]
    last = [f"Last{i:03d}" for i in range(400)]
    addresses = [".".join(str(rng.randrange(256)) for _ in range(4)) for _ in range(500)]
    browsers = ["Firefox", "Chrome", "Safari", "Opera", "InternetExplorer"]
    phrases = [f"phrase {i} about topic {i % 37}" for i in range(300)]
    languages = [f"lang{i}" for i in range(10)]
    rows = {}
    rows["Person"] = [
        [ID_BASE["Person"] + i, zipf_pick(rng, first), zipf_pick(rng, last, 2.0),
         rng.choice(["male", "female"]),
         maybe(rng, 0.05, (date(1960, 1, 1) + timedelta(days=rng.randrange(16000))).isoformat()),
         timestamp(rng), rng.choice(addresses), zipf_pick(rng, browsers)]
        for i in range(NODE_COUNTS["Person"])]
    rows["Comment"] = [
        [ID_BASE["Comment"] + i, timestamp(rng), rng.choice(addresses), zipf_pick(rng, browsers),
         maybe(rng, 0.1, zipf_pick(rng, phrases)), maybe(rng, 0.05, int(2000 * rng.random() ** 3))]
        for i in range(NODE_COUNTS["Comment"])]
    rows["Post"] = [
        [ID_BASE["Post"] + i, maybe(rng, 0.8, f"photo{i}.jpg"), timestamp(rng),
         rng.choice(addresses), zipf_pick(rng, browsers), zipf_pick(rng, languages),
         maybe(rng, 0.3, zipf_pick(rng, phrases)), int(3000 * rng.random() ** 2)]
        for i in range(NODE_COUNTS["Post"])]
    rows["Forum"] = [
        [ID_BASE["Forum"] + i, f"Forum title {zipf_pick(rng, list(range(200)))}", timestamp(rng)]
        for i in range(NODE_COUNTS["Forum"])]
    rows["Organisation"] = [
        [ID_BASE["Organisation"] + i, zipf_pick(rng, ["company", "university", "school"]),
         f"Org_{i}", f"http://org/{i}"]
        for i in range(NODE_COUNTS["Organisation"])]
    rows["Place"] = [
        [ID_BASE["Place"] + i, f"Place_{i}", f"http://place/{i}",
         "continent" if i < 6 else "country" if i < 50 else "city"]
        for i in range(NODE_COUNTS["Place"])]
    rows["Tag"] = [[ID_BASE["Tag"] + i, f"Tag_{i}", f"http://tag/{i}"]
                   for i in range(NODE_COUNTS["Tag"])]
    rows["Tagclass"] = [[ID_BASE["Tagclass"] + i, f"Class_{i}", f"http://class/{i}"]
                        for i in range(NODE_COUNTS["Tagclass"])]
    return rows


def node_id(table: str, offset: int) -> int:
    return ID_BASE[table] + offset


def edge_rows(rng: random.Random) -> dict:
    """Edges as (src offset, dst offset, *properties) per rel table, honouring multiplicities."""
    n = NODE_COUNTS
    people = list(range(n["Person"]))
    edges: dict[str, list] = {}

    def one_each(src: str, dst: str, skew: float = 1.0, share: float = 1.0) -> list:
        targets = list(range(n[dst]))
        return [(s, zipf_pick(rng, targets, skew)) for s in range(n[src]) if rng.random() < share]

    def many(src: str, dst: str, max_degree: int, skew: float = 1.0, hub: int | None = None,
             hub_degree: int = 0) -> list:
        targets = list(range(n[dst]))
        result = []
        for s in range(n[src]):
            degree = hub_degree if s == hub else int(max_degree * rng.random() ** 2)
            chosen = set()
            for _ in range(degree):
                chosen.add(zipf_pick(rng, targets, skew))
            if src == dst:
                chosen.discard(s)
            result.extend((s, d) for d in sorted(chosen))
        return result

    containers = list(range(n["Forum"]))
    edges["containerOf"] = [(zipf_pick(rng, containers, 1.5), p) for p in range(n["Post"])]
    edges["commentHasCreator"] = one_each("Comment", "Person", 2.0)
    edges["postHasCreator"] = one_each("Post", "Person", 2.0)
    edges["hasInterest"] = many("Person", "Tag", 6, 1.5)
    edges["hasMember"] = [(f, p, timestamp(rng)) for f, p in many("Forum", "Person", 40, 1.0,
                                                                     hub=3, hub_degree=400)]
    edges["hasModerator"] = one_each("Forum", "Person", 1.0)
    edges["commentHasTag"] = many("Comment", "Tag", 3, 1.5)
    edges["forumHasTag"] = many("Forum", "Tag", 5, 1.0)
    edges["postHasTag"] = many("Post", "Tag", 4, 1.5)
    edges["hasType"] = one_each("Tag", "Tagclass", 1.5)
    edges["commentIsLocatedIn"] = one_each("Comment", "Place", 1.0)
    edges["organisationIsLocatedIn"] = one_each("Organisation", "Place", 1.0)
    edges["personIsLocatedIn"] = one_each("Person", "Place", 1.0)
    edges["postIsLocatedIn"] = one_each("Post", "Place", 1.0)
    edges["isPartOf"] = [(p, 0 if p < 6 else rng.randrange(6) if p < 50 else 6 + rng.randrange(44))
                         for p in range(1, n["Place"])]
    edges["isSubclassOf"] = [(c, rng.randrange(c)) for c in range(1, n["Tagclass"])]
    edges["knows"] = [(a, b, timestamp(rng)) for a, b in many("Person", "Person", 8, 1.0, hub=7,
                                                              hub_degree=300)]
    edges["likeComment"] = [(a, b, timestamp(rng)) for a, b in many("Person", "Comment", 6, 2.0)]
    edges["likePost"] = [(a, b, timestamp(rng)) for a, b in many("Person", "Post", 6, 2.0)]
    replies_to_comment = []
    replies_to_post = []
    for c in range(n["Comment"]):
        if c > 0 and rng.random() < 0.3:
            replies_to_comment.append((c, rng.randrange(c)))
        else:
            replies_to_post.append((c, zipf_pick(rng, list(range(n["Post"])), 1.0)))
    edges["replyOfComment"] = replies_to_comment
    edges["replyOfPost"] = replies_to_post
    edges["studyAt"] = [(p, o, 1990 + rng.randrange(30)) for p, o in
                        one_each("Person", "Organisation", 1.0, share=0.5)]
    edges["workAt"] = [(p, o, 1995 + rng.randrange(25)) for p, o in
                       many("Person", "Organisation", 3, 1.0)]
    return edges


REL_ENDPOINTS = {
    "containerOf": ("Forum", "Post"), "commentHasCreator": ("Comment", "Person"),
    "postHasCreator": ("Post", "Person"), "hasInterest": ("Person", "Tag"),
    "hasMember": ("Forum", "Person"), "hasModerator": ("Forum", "Person"),
    "commentHasTag": ("Comment", "Tag"), "forumHasTag": ("Forum", "Tag"),
    "postHasTag": ("Post", "Tag"), "hasType": ("Tag", "Tagclass"),
    "commentIsLocatedIn": ("Comment", "Place"), "organisationIsLocatedIn": ("Organisation", "Place"),
    "personIsLocatedIn": ("Person", "Place"), "postIsLocatedIn": ("Post", "Place"),
    "isPartOf": ("Place", "Place"), "isSubclassOf": ("Tagclass", "Tagclass"),
    "knows": ("Person", "Person"), "likeComment": ("Person", "Comment"),
    "likePost": ("Person", "Post"), "replyOfComment": ("Comment", "Comment"),
    "replyOfPost": ("Comment", "Post"), "studyAt": ("Person", "Organisation"),
    "workAt": ("Person", "Organisation"),
}


def write_csvs(directory: Path) -> dict:
    rng = random.Random(SEED)
    nodes = node_rows(rng)
    edges = edge_rows(rng)
    files = {}
    for table, rows in nodes.items():
        path = directory / f"{table}.csv"
        with path.open("w", newline="") as out:
            csv.writer(out).writerows(rows)
        files[table] = path
    for rel, rows in edges.items():
        src, dst = REL_ENDPOINTS[rel]
        path = directory / f"{rel}.csv"
        with path.open("w", newline="") as out:
            writer = csv.writer(out)
            for row in rows:
                writer.writerow([node_id(src, row[0]), node_id(dst, row[1]), *row[2:]])
        files[rel] = path
    return files


# ---------------------------------------------------------------------------------------------
# Oracle: the released CLI builds the database, the released library reads facts back


def cli_binary() -> tuple[Path, dict]:
    identity = json.loads(CLI_IDENTITY.read_text())
    binary = REPO / identity["binaryPath"]
    if not binary.is_file():
        raise SystemExit(f"oracle binary missing: {binary}")
    reported = subprocess.run([str(binary), "--version"], capture_output=True, text=True,
                              stdin=subprocess.DEVNULL, timeout=60)
    lines = (reported.stdout + reported.stderr).strip().splitlines()
    if not lines:
        raise SystemExit(f"oracle binary {binary} printed no version (exit {reported.returncode})")
    first = lines[0]
    if first != CLI_VERSION:
        raise SystemExit(f"oracle binary reports {first!r}, expected {CLI_VERSION!r}")
    return binary, identity


def build_database(scratch: Path) -> Path:
    binary, _ = cli_binary()
    files = write_csvs(scratch)
    history = scratch / "history"
    history.mkdir()
    db = scratch / DB_NAME
    # One loader thread keeps COPY's offset assignment, and so the recorded facts, deterministic.
    statements = ["CALL THREADS=1;"] + benchmark_schema()
    for table in NODE_COUNTS:
        statements.append(f"COPY {table} FROM '{files[table]}' (HEADER=false);")
    for rel in REL_ENDPOINTS:
        statements.append(f"COPY {rel} FROM '{files[rel]}' (HEADER=false);")
    script = scratch / "build.txt"
    script.write_text("\n".join(statements + ["CHECKPOINT;", ":quit"]) + "\n")
    result = subprocess.run([str(binary), str(db), "-i", str(script), "-p", str(history)],
                            capture_output=True, text=True, stdin=subprocess.DEVNULL, timeout=600)
    output = result.stdout + result.stderr
    if result.returncode != 0 or "Error" in output:
        raise SystemExit(f"oracle build failed rc={result.returncode}: {output[-800:]}")
    leftovers = sorted(p.name for p in scratch.glob(DB_NAME + ".*"))
    if leftovers:
        raise SystemExit(f"pending artifacts after checkpoint: {leftovers}")
    return db


def worker(library_path: str, db_path: str) -> None:
    """Run each query of the JSON request on the read-only database; print rows as JSON."""
    import ctypes

    from lbug_capi import FlatTuple, Handle, QueryResult, Value, load, string_result, version

    queries = json.loads(sys.stdin.read())
    lib = load(library_path)
    config = lib.lbug_default_system_config()
    config.buffer_pool_size = 256 << 20
    config.max_num_threads = 1
    config.max_db_size = 1 << 30
    config.read_only = True
    database = Handle()
    connection = Handle()
    if lib.lbug_database_init(db_path.encode(), config, ctypes.byref(database)) != 0:
        raise SystemExit("lbug_database_init failed")
    if lib.lbug_connection_init(ctypes.byref(database), ctypes.byref(connection)) != 0:
        raise SystemExit("lbug_connection_init failed")
    answers = []
    for query in queries:
        result = QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), query.encode(), ctypes.byref(result))
        if not lib.lbug_query_result_is_success(ctypes.byref(result)):
            message = string_result(lib, lib.lbug_query_result_get_error_message(ctypes.byref(result)))
            raise SystemExit(f"oracle query failed: {query}: {message}")
        columns = lib.lbug_query_result_get_num_columns(ctypes.byref(result))
        rows = []
        while lib.lbug_query_result_has_next(ctypes.byref(result)):
            row = FlatTuple()
            lib.lbug_query_result_get_next(ctypes.byref(result), ctypes.byref(row))
            values = []
            for index in range(columns):
                value = Value()
                lib.lbug_flat_tuple_get_value(ctypes.byref(row), ctypes.c_uint64(index),
                                              ctypes.byref(value))
                values.append(None if lib.lbug_value_is_null(ctypes.byref(value)) else
                              string_result(lib, lib.lbug_value_to_string(ctypes.byref(value))))
                lib.lbug_value_destroy(ctypes.byref(value))
            lib.lbug_flat_tuple_destroy(ctypes.byref(row))
            rows.append(values)
        lib.lbug_query_result_destroy(ctypes.byref(result))
        answers.append(rows)
    lib.lbug_connection_destroy(ctypes.byref(connection))
    lib.lbug_database_destroy(ctypes.byref(database))
    print(json.dumps({"version": version(lib), "answers": answers}))


def run_oracle(library: Path, db: Path, queries: list[str]) -> list:
    """Runs the queries on a scratch copy of `db`, so the committed file is never opened."""
    with tempfile.TemporaryDirectory(prefix="optimizer-oracle-") as scratch:
        copy = Path(scratch) / DB_NAME
        shutil.copyfile(db, copy)
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--worker", str(library),
             str(copy)],
            input=json.dumps(queries), text=True, capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        raise SystemExit(f"oracle worker failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        raise SystemExit(f"wrong oracle version {answer['version']!r}")
    return answer["answers"]


# ---------------------------------------------------------------------------------------------
# EXPLAIN LOGICAL parsing: the plan printer lays boxes out on a grid, one row per depth, the
# first child below its parent and later children to the right of the first child's subtree.


def parse_boxes(text: str) -> dict:
    lines = text.splitlines()
    boxes = {}
    width = None
    for row, line in enumerate(lines):
        for column, char in enumerate(line):
            if char != "┌" or (row + 1 < len(lines) and lines[row + 1][column:column + 2] == "│┌"):
                continue
            end = line.index("┐", column)
            body = []
            bottom = row + 1
            while not lines[bottom][column:].startswith("└"):
                body.append(lines[bottom][column + 1:end].strip())
                bottom += 1
            if "Logical Plan" in body:
                continue  # the title frame
            width = end - column + 2 if width is None else width
            boxes[(row, column)] = [line for line in body if line and set(line) != {"-"}]
    if not boxes:
        raise SystemExit(f"no plan boxes in EXPLAIN output:\n{text}")
    rows = sorted({row for row, _ in boxes})
    grid = {}
    for (row, column), body in boxes.items():
        grid[(rows.index(row), column // width)] = body
    return grid


def plan_tree(grid: dict, row: int = 0, column: int = 0, end: int | None = None) -> dict:
    """The subtree at (row, column), whose leaves span grid columns [column, end).

    A box's children are the boxes of the next row inside its span, so any arity (an intersect
    has one probe and several builds) parses without an operator table.
    """
    if end is None:
        end = max(c for _, c in grid) + 1
    body = grid[(row, column)]
    cardinality = [line for line in body if line.startswith("Cardinality: ")]
    node = {
        "operator": body[0],
        "details": [line for line in body[1:] if not line.startswith("Cardinality: ")],
        "cardinality": int(cardinality[0].split(": ")[1]),
        "children": [],
    }
    starts = sorted(c for r, c in grid if r == row + 1 and column <= c < end)
    if starts and starts[0] != column:
        raise SystemExit(f"{body[0]}: first child is not below its parent")
    for index, start in enumerate(starts):
        child_end = starts[index + 1] if index + 1 < len(starts) else end
        node["children"].append(plan_tree(grid, row + 1, start, child_end))
    return node


def preorder(node: dict) -> list:
    """The operators in preorder; each records its child count, so the tree can be rebuilt."""
    result = [{"operator": node["operator"], "details": node["details"],
               "cardinality": node["cardinality"], "children": len(node["children"])}]
    for child in node["children"]:
        result.extend(preorder(child))
    return result


# ---------------------------------------------------------------------------------------------
# Facts read back from the database

NODE_COLUMN_TYPES = {
    table: [tuple(part.split()[:2]) for part in statement[statement.index("(") + 1:-2].split(", ")]
    for table, statement in ((s.split()[3].split("(")[0], s) for s in benchmark_schema()
                             if s.startswith("CREATE NODE TABLE"))
}
NODE_COLUMNS = {table: [name for name, _ in columns] for table, columns in NODE_COLUMN_TYPES.items()}
# Column types whose statistics carry a persisted [min, max] in this schema (column_stats.cpp
# updateMinMax); every other column persists no range.
RANGE_TYPES = {"INT64", "DATE", "TIMESTAMP"}
EPOCH_DATE = date(1970, 1, 1)
EPOCH_TIMESTAMP = datetime(1970, 1, 1)

# Equality filters whose EXPLAIN LOGICAL cardinality cross-checks a STATS_INFO distinct count.
EQUALITY_CHECKS = [
    ("Person", "firstName", '"First001"'), ("Person", "lastName", '"Last001"'),
    ("Person", "gender", '"male"'), ("Comment", "browserUsed", '"Chrome"'),
    ("Comment", "length", "100"), ("Post", "language", '"lang1"'),
    ("Organisation", "type", '"university"'), ("Tag", "name", '"Tag_1"'),
]

# The fixed small queries whose per-operator estimates the Java estimator must reproduce.
ESTIMATE_QUERIES = [
    ("scan", "MATCH (p:Person) RETURN p.firstName;"),
    ("scan-equality", 'MATCH (p:Person) WHERE p.lastName = "Last002" RETURN p.firstName;'),
    ("scan-range", "MATCH (c:Comment) WHERE c.length > 100 RETURN c.browserUsed;"),
    ("primary-key", "MATCH (p:Person) WHERE p.ID = 1000005 RETURN p.firstName;"),
    ("extend", "MATCH (f:Forum)-[:hasMember]->(p:Person) RETURN f.title;"),
    ("extend-unique", "MATCH (c:Comment)-[:commentIsLocatedIn]->(pl:Place) RETURN c.length;"),
    ("hash-join", "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) RETURN c.length, p.firstName;"),
    ("aggregate", "MATCH (p:Person) RETURN p.gender, COUNT(*);"),
    ("count-rel-table", "MATCH (a:Person)-[:knows]->(b:Person) RETURN COUNT(*);"),
    ("cross-product", "MATCH (t:Tagclass), (o:Organisation) RETURN t.name, o.name;"),
    ("limit", "MATCH (p:Person) RETURN p.firstName LIMIT 7;"),
    ("two-hop", "MATCH (f:Forum)-[:hasMember]->(p:Person)-[:knows]->(q:Person)"
                " RETURN f.title, q.firstName;"),
    ("intersect", "MATCH (f:Forum)-[:hasMember]->(p:Person), (f)-[:forumHasTag]->(t:Tag),"
                  " (p)-[:hasInterest]->(t) RETURN COUNT(*);"),
    # Ordered comparisons estimated from the persisted column range (INT64 and DATE, literal on
    # either side, out-of-range and covering constants, two-sided, primary key, under a join).
    ("range-int64-greater-equal", "MATCH (p:Post) WHERE p.length >= 1500 RETURN p.language;"),
    ("range-int64-less", "MATCH (c:Comment) WHERE c.length < 50 RETURN c.browserUsed;"),
    ("range-int64-less-equal", "MATCH (p:Post) WHERE p.length <= 200 RETURN p.language;"),
    ("range-literal-left", "MATCH (c:Comment) WHERE 100 < c.length RETURN c.browserUsed;"),
    ("range-literal-left-greater-equal",
     "MATCH (p:Post) WHERE 1500 >= p.length RETURN p.language;"),
    ("range-out-of-range", "MATCH (c:Comment) WHERE c.length > 1000000 RETURN c.browserUsed;"),
    ("range-covering", "MATCH (c:Comment) WHERE c.length >= 0 RETURN c.browserUsed;"),
    ("range-date-greater",
     'MATCH (p:Person) WHERE p.birthday > DATE("1990-01-01") RETURN p.firstName;'),
    ("range-date-less-equal",
     'MATCH (p:Person) WHERE p.birthday <= DATE("1970-06-15") RETURN p.firstName;'),
    ("range-date-literal-left",
     'MATCH (p:Person) WHERE DATE("1980-01-01") < p.birthday RETURN p.firstName;'),
    ("range-two-sided",
     "MATCH (c:Comment) WHERE c.length >= 10 AND c.length < 500 RETURN c.browserUsed;"),
    ("range-primary-key", "MATCH (p:Person) WHERE p.ID > 1000100 RETURN p.firstName;"),
    ("range-under-join", "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)"
                         " WHERE c.length > 1000 RETURN p.firstName;"),
    # Timestamp ranges (change 135.8, design D4): native converts the literal to its stored count.
    ("range-timestamp-greater", "MATCH (c:Comment) WHERE c.creationDate >"
                                " timestamp('2012-06-01 00:00:00') RETURN c.browserUsed;"),
    ("range-timestamp-two-sided", "MATCH (p:Person) WHERE p.creationDate >="
                                  " timestamp('2011-01-01 00:00:00') AND p.creationDate <"
                                  " timestamp('2011-07-01 00:00:00') RETURN p.firstName;"),
    ("range-date-timestamp-literal", "MATCH (p:Person) WHERE p.birthday >"
                                     " timestamp('1990-01-01 00:00:00') RETURN p.firstName;"),
    # Small outer sides joined to a bare node scan with properties to fetch: primary-key
    # lookup-join candidates (one and two extends, a skewed extend, no properties to fetch).
    ("lookup-one-extend", "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)"
                          " WHERE c.ID = 2000005 RETURN p.firstName, p.lastName;"),
    ("lookup-two-extends", "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)"
                           "-[:personIsLocatedIn]->(pl:Place) WHERE c.ID = 2000005 RETURN pl.name;"),
    ("lookup-moderator", "MATCH (f:Forum)-[:hasModerator]->(p:Person)"
                         " WHERE f.ID = 4000003 RETURN p.firstName;"),
    ("lookup-skewed-extend", "MATCH (p:Person)-[:knows]->(q:Person)"
                             " WHERE p.ID = 1000007 RETURN q.firstName;"),
    ("lookup-no-properties", "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)"
                             " WHERE c.ID = 2000005 RETURN COUNT(*);"),
    # A recursive extend (change 111): native's EXPLAIN LOGICAL records the extension estimate and
    # the recursive probe plan's source cost term.
    ("recursive-extend", "MATCH (a:Person)-[:knows*1..3]->(b:Person) RETURN b.firstName;"),
]

# Range filters whose EXPLAIN LOGICAL cardinality cross-checks the recorded column range with the
# native formula: (estimate name, table, column, effective operator, constant in the physical
# domain). The constant is the literal of the named estimate query.
RANGE_CHECKS = [
    ("scan-range", "Comment", "length", ">", 100.0),
    ("range-int64-greater-equal", "Post", "length", ">=", 1500.0),
    ("range-int64-less", "Comment", "length", "<", 50.0),
    ("range-int64-less-equal", "Post", "length", "<=", 200.0),
    ("range-literal-left", "Comment", "length", ">", 100.0),
    ("range-literal-left-greater-equal", "Post", "length", "<=", 1500.0),
    ("range-out-of-range", "Comment", "length", ">", 1000000.0),
    ("range-covering", "Comment", "length", ">=", 0.0),
    ("range-date-greater", "Person", "birthday", ">", float((date(1990, 1, 1) - EPOCH_DATE).days)),
    ("range-date-less-equal", "Person", "birthday", "<=",
     float((date(1970, 6, 15) - EPOCH_DATE).days)),
    ("range-date-literal-left", "Person", "birthday", ">",
     float((date(1980, 1, 1) - EPOCH_DATE).days)),
]

# The benchmark queries, whose native EXPLAIN LOGICAL plans on this database record native join
# order, SIP placement, and lookup joins.
BENCHMARK_QUERIES = REPO / "benchmark/harness/workload/queries"


# Workload shapes whose native join order Ladybug4j once missed (change 124.5), written over this
# database's schema: LSQB q3 (a knows triangle of persons located in cities of one country), LSQB
# q6 (a two-hop knows path with an interest hop), and temporal b02_fan_in_window_ctl (a fan-in
# that projects a property of the middle node).
SHAPE_QUERIES = [
    ("lsqb-q3",
     "MATCH (country:Place) "
     "MATCH (person1:Person)-[:personIsLocatedIn]->(city1:Place)-[:isPartOf]->(country) "
     "MATCH (person2:Person)-[:personIsLocatedIn]->(city2:Place)-[:isPartOf]->(country) "
     "MATCH (person3:Person)-[:personIsLocatedIn]->(city3:Place)-[:isPartOf]->(country) "
     "MATCH (person1)-[:knows]->(person2)-[:knows]->(person3)-[:knows]->(person1) "
     "RETURN count(*) AS count;"),
    ("lsqb-q6",
     "MATCH (person1:Person)-[:knows]->(person2:Person)-[:knows]->(person3:Person)"
     "-[:hasInterest]->(tag:Tag) WHERE id(person1) <> id(person3) RETURN count(*) AS count;"),
    ("temporal-b02",
     "MATCH (s:Person)-[t1:knows]->(m:Person)<-[t2:knows]-(o:Person) WHERE o.id <> s.id "
     "WITH m.id AS account, t1.creationDate AS opened, count(DISTINCT o) AS followers "
     "WHERE followers >= 2 RETURN count(DISTINCT account) AS accounts;"),
]


def double_bits(value: float) -> str:
    return f"{struct.unpack('<Q', struct.pack('<d', value))[0]:016x}"


def physical_double(column_type: str, rendered: str) -> float:
    """A rendered native MIN/MAX value in the physical domain native widens to double."""
    if column_type == "INT64":
        return float(int(rendered))
    if column_type == "DATE":
        return float((date.fromisoformat(rendered) - EPOCH_DATE).days)
    stamp = datetime.fromisoformat(rendered)
    delta = stamp - EPOCH_TIMESTAMP
    return float((delta.days * 86400 + delta.seconds) * 1_000_000 + delta.microseconds)


def range_selectivity(minimum: float, maximum: float, op: str, constant: float) -> float:
    """cardinality_estimator.cpp getRangeSelectivity for an effective (property-left) operator."""
    if minimum >= maximum:
        keeps = {">": minimum > constant, ">=": minimum >= constant, "<": minimum < constant,
                 "<=": minimum <= constant}[op]
        return 1.0 if keeps else 0.0
    if op in (">", ">="):
        selectivity = (maximum - constant) / (maximum - minimum)
    else:
        selectivity = (constant - minimum) / (maximum - minimum)
    return min(1.0, max(0.0, selectivity))


def benchmark_queries() -> list[tuple[str, str]]:
    return [(path.stem.lower(), str(path.relative_to(REPO)))
            for path in sorted(BENCHMARK_QUERIES.glob("*.cypher"), key=lambda p: p.name.lower())]


def database_facts(library: Path, db: Path) -> dict:
    queries = []
    range_columns = {table: [(name, kind) for name, kind in columns if kind in RANGE_TYPES]
                     for table, columns in NODE_COLUMN_TYPES.items()}
    for table in NODE_COUNTS:
        queries.append(f"CALL STATS_INFO('{table}') RETURN *;")
        queries.append(f"MATCH (n:{table}) RETURN COUNT(*);")
    for rel, (src, dst) in REL_ENDPOINTS.items():
        queries.append(f"MATCH (a:{src})-[r:{rel}]->(b:{dst}) RETURN offset(id(a)), offset(id(b));")
    for table, column, value in EQUALITY_CHECKS:
        queries.append(f"EXPLAIN LOGICAL MATCH (n:{table}) WHERE n.{column} = {value} RETURN n.ID;")
    for _, query in ESTIMATE_QUERIES:
        queries.append(f"EXPLAIN LOGICAL {query}")
    for table in NODE_COUNTS:
        aggregates = ", ".join(f"MIN(n.{name}), MAX(n.{name})" for name, _ in range_columns[table])
        queries.append(f"MATCH (n:{table}) RETURN {aggregates};")
    benchmarks = benchmark_queries()
    for _, path in benchmarks:
        queries.append("EXPLAIN LOGICAL " + " ".join((REPO / path).read_text().split()))
    for _, query in SHAPE_QUERIES:
        queries.append(f"EXPLAIN LOGICAL {query}")
    answers = iter(run_oracle(library, db, queries))

    node_tables = {}
    for table in NODE_COUNTS:
        stats = next(answers)[0]
        count = int(next(answers)[0][0])
        if int(stats[0]) != count:
            raise SystemExit(f"{table}: STATS_INFO cardinality {stats[0]} differs from {count} rows")
        columns = NODE_COLUMNS[table]
        if len(stats) != len(columns) + 1:
            raise SystemExit(f"{table}: STATS_INFO reports {len(stats) - 1} columns")
        node_tables[table] = {
            "rows": count,
            "distinctValues": {column: int(value) for column, value in zip(columns, stats[1:])},
        }
    relationships = {}
    for rel, (src, dst) in REL_ENDPOINTS.items():
        pairs = [(int(a), int(b)) for a, b in next(answers)]
        directions = {}
        for direction, side in (("fwd", 0), ("bwd", 1)):
            degree: dict[int, int] = {}
            for pair in pairs:
                degree[pair[side]] = degree.get(pair[side], 0) + 1
            max_degree = max(degree.values(), default=0)
            directions[direction] = {
                "boundTable": src if side == 0 else dst,
                "numRows": len(pairs),
                "numActiveBoundNodes": len(degree),
                "maxDegree": max_degree,
                # planner_stats.cpp: total degree over active bound nodes, as a double.
                "avgDegree": len(pairs) / len(degree) if degree else 0.0,
                "boundKeysUnique": max_degree <= 1,
            }
        relationships[rel] = {"src": src, "dst": dst, "edges": len(pairs), "directions": directions}
    equality = []
    for table, column, value in EQUALITY_CHECKS:
        operators = preorder(plan_tree(parse_boxes(next(answers)[0][0])))
        scan = next(op for op in operators if op["operator"] == "SCAN_NODE_TABLE")
        filtered = next(op for op in operators if op["operator"] == "FILTER")
        ndv = node_tables[table]["distinctValues"][column]
        if filtered["cardinality"] != max(1, scan["cardinality"] // max(1, ndv)):
            raise SystemExit(f"{table}.{column}: EXPLAIN filter estimate {filtered['cardinality']}"
                             f" disagrees with STATS_INFO distinct count {ndv}")
        equality.append({"table": table, "column": column, "value": value,
                         "scanCardinality": scan["cardinality"],
                         "filterCardinality": filtered["cardinality"]})
    estimates = []
    for name, query in ESTIMATE_QUERIES:
        estimates.append({"name": name, "query": query,
                          "operators": preorder(plan_tree(parse_boxes(next(answers)[0][0])))})
    db_bytes = db.read_bytes()
    for table in NODE_COUNTS:
        row = next(answers)[0]
        ranges = {}
        for index, (name, kind) in enumerate(range_columns[table]):
            low, high = row[2 * index], row[2 * index + 1]
            if (low is None) != (high is None):
                raise SystemExit(f"{table}.{name}: native MIN and MAX disagree on emptiness")
            if low is None:
                ranges[name] = None
                continue
            minimum, maximum = physical_double(kind, low), physical_double(kind, high)
            # Native persists the flag byte 1, then min and max, as little-endian doubles.
            if b"\x01" + struct.pack("<dd", minimum, maximum) not in db_bytes:
                raise SystemExit(f"{table}.{name}: range [{minimum}, {maximum}] is not persisted")
            ranges[name] = {"type": kind, "min": low, "max": high,
                            "minDouble": minimum, "maxDouble": maximum,
                            "minBits": double_bits(minimum), "maxBits": double_bits(maximum)}
        for name, kind in NODE_COLUMN_TYPES[table]:
            if kind not in RANGE_TYPES:
                ranges[name] = None
        node_tables[table]["columnRanges"] = {name: ranges[name] for name in NODE_COLUMNS[table]}
    by_name = {entry["name"]: entry["operators"] for entry in estimates}
    range_checks = []
    for name, table, column, op, constant in RANGE_CHECKS:
        operators = by_name[name]
        scan = next(op_ for op_ in operators if op_["operator"] == "SCAN_NODE_TABLE")
        filtered = next(op_ for op_ in operators if op_["operator"] == "FILTER")
        recorded = node_tables[table]["columnRanges"][column]
        selectivity = range_selectivity(recorded["minDouble"], recorded["maxDouble"], op, constant)
        expected = max(1, int(scan["cardinality"] * selectivity))
        if filtered["cardinality"] != expected:
            raise SystemExit(f"{name}: EXPLAIN filter estimate {filtered['cardinality']} disagrees"
                             f" with the recorded {table}.{column} range (expected {expected})")
        range_checks.append({"estimate": name, "table": table, "column": column, "operator": op,
                             "constant": constant, "scanCardinality": scan["cardinality"],
                             "filterCardinality": filtered["cardinality"]})
    benchmark_plans = []
    for name, path in benchmarks:
        benchmark_plans.append({"name": name, "queryFile": path,
                                "operators": preorder(plan_tree(parse_boxes(next(answers)[0][0])))})
    shape_plans = []
    for name, query in SHAPE_QUERIES:
        shape_plans.append({"name": name, "query": query,
                            "operators": preorder(plan_tree(parse_boxes(next(answers)[0][0])))})
    return {"nodeTables": node_tables, "relationships": relationships,
            "equalityCrossChecks": equality, "rangeCrossChecks": range_checks,
            "estimates": estimates, "benchmarkPlans": benchmark_plans,
            "shapePlans": shape_plans}


# ---------------------------------------------------------------------------------------------
# Native-fact citations


def native_facts() -> list[dict]:
    """Locate every cited source line at the pinned tag (needs the ladybug/ checkout)."""
    facts = []
    sources: dict[str, list[str]] = {}
    for fact, path, text, *occurrence in NATIVE_FACTS:
        if path not in sources:
            shown = subprocess.run(
                ["git", "-C", str(REPO / "ladybug"), "show", f"{NATIVE_TARGET['tag']}:{path}"],
                capture_output=True, text=True, timeout=60)
            if shown.returncode:
                raise SystemExit(f"git show {NATIVE_TARGET['tag']}:{path} failed: {shown.stderr}")
            sources[path] = shown.stdout.splitlines()
        lines = [n for n, line in enumerate(sources[path], 1) if text in line]
        wanted = occurrence[0] if occurrence else 1
        if len(lines) < wanted or (not occurrence and len(lines) != 1):
            raise SystemExit(f"native fact {fact!r}: {len(lines)} matching lines in {path}")
        facts.append({"fact": fact, "path": path, "line": lines[wanted - 1], "text": text})
    return facts


# ---------------------------------------------------------------------------------------------
# Manifest


def manifest(facts: list[dict], database: dict, db_file: dict, cli_identity: dict) -> dict:
    return {
        "schema": SCHEMA,
        "generator": "python3 tools/generate-optimizer-fixtures.py",
        "checker": "python3 tools/generate-optimizer-fixtures.py --check",
        "offlineChecker": "python3 tools/generate-optimizer-fixtures.py --check-offline",
        "factRefresher": "python3 tools/generate-optimizer-fixtures.py --refresh-facts",
        "nativeTarget": NATIVE_TARGET,
        "buildOracle": {
            "assetUrl": cli_identity["assetUrl"],
            "assetSha256": cli_identity["assetSha256"],
            "assetSizeBytes": cli_identity["assetSizeBytes"],
            "reportedVersion": cli_identity["reportedVersion"],
            "source": "released lbug_cli binary used as-is; no compilation performed",
        },
        "factOracle": {
            **ORACLE_ASSET,
            "entryPoint": "lbug_connection_query on a read-only scratch copy of the database",
            "source": "released binary used as-is; no compilation performed",
        },
        "passOrder": PASS_ORDER,
        "seed": SEED,
        "schemaInput": {"path": str(SCHEMA_FILE.relative_to(REPO)), "sha256": sha(SCHEMA_FILE)},
        "build": {
            "load": "seeded skewed CSV files loaded with CALL THREADS=1 and COPY ... "
                    "(HEADER=false) in schema order, then CHECKPOINT",
            "nodeCounts": NODE_COUNTS,
            "reproducibility": "regeneration reproduces every recorded fact; the file bytes "
                               "differ in the page-zero database ID",
        },
        "sizeBudgetBytes": SIZE_BUDGET_BYTES,
        "dbFile": db_file,
        "walOrShadowFiles": [],
        "database": database,
        "nativeFacts": facts,
    }


def db_file_record(db: Path) -> dict:
    return {"path": DB_NAME, "size": db.stat().st_size, "sha256": sha(db)}


def coverage(document: dict) -> list[str]:
    problems = []
    if document["dbFile"]["size"] > SIZE_BUDGET_BYTES:
        problems.append(f"database exceeds the {SIZE_BUDGET_BYTES}-byte budget")
    database = document["database"]
    if set(database["nodeTables"]) != set(NODE_COUNTS):
        problems.append("node tables differ from the benchmark schema")
    if set(database["relationships"]) != set(REL_ENDPOINTS):
        problems.append("relationship tables differ from the benchmark schema")
    for rel, facts in database["relationships"].items():
        if facts["edges"] == 0:
            problems.append(f"{rel} has no edges")
    uniques = [rel for rel, facts in database["relationships"].items()
               if facts["directions"]["fwd"]["boundKeysUnique"]]
    if not uniques:
        problems.append("no relationship direction has unique bound keys")
    if [entry["name"] for entry in database["estimates"]] != [name for name, _ in ESTIMATE_QUERIES]:
        problems.append("estimate queries differ from the generator's list")
    if [entry["estimate"] for entry in database["rangeCrossChecks"]] != [c[0] for c in RANGE_CHECKS]:
        problems.append("range cross-checks differ from the generator's list")
    if [entry["name"] for entry in database["benchmarkPlans"]] != [n for n, _ in benchmark_queries()]:
        problems.append("benchmark plans differ from the benchmark query files")
    if [(e["name"], e["query"]) for e in database.get("shapePlans", [])] != SHAPE_QUERIES:
        problems.append("shape plans differ from the generator's list")
    for table, facts in database["nodeTables"].items():
        if list(facts["columnRanges"]) != NODE_COLUMNS[table]:
            problems.append(f"{table}: column ranges do not cover every column")
        for name, kind in NODE_COLUMN_TYPES[table]:
            if (facts["columnRanges"][name] is None) == (kind in RANGE_TYPES):
                problems.append(f"{table}.{name}: a {kind} column must have a range exactly when"
                                " native tracks one")
    if [fact["path"] for fact in document["nativeFacts"]] != [fact[1] for fact in NATIVE_FACTS]:
        problems.append("nativeFacts do not match the generator's cited facts")
    return problems


def generate() -> None:
    library = oracle_library()
    _, identity = cli_binary()
    facts = native_facts()
    ROOT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="optimizer-fixture-") as scratch:
        db = build_database(Path(scratch))
        target = ROOT / DB_NAME
        shutil.copyfile(db, target)
    database = database_facts(library, target)
    document = manifest(facts, database, db_file_record(target), identity)
    problems = coverage(document)
    if problems:
        raise SystemExit("; ".join(problems))
    MANIFEST.write_text(json.dumps(document, indent=2) + "\n")
    print(f"wrote {target.relative_to(REPO)} ({document['dbFile']['size']} bytes) and "
          f"{MANIFEST.relative_to(REPO)} ({len(facts)} facts)")


def refresh_facts() -> None:
    """Re-read every fact from the committed database without rebuilding it.

    For a changed query list or citation list: the database bytes stay as committed, and the
    oracle runs on a scratch copy. `--check` verifies the result the same way.
    """
    recorded = json.loads(MANIFEST.read_text())
    db = ROOT / recorded["dbFile"]["path"]
    if db_file_record(db) != recorded["dbFile"]:
        raise SystemExit("database size or sha256 differs from the manifest; refusing to refresh")
    database = database_facts(oracle_library(), db)
    document = manifest(native_facts(), database, recorded["dbFile"], recorded["buildOracle"])
    problems = coverage(document)
    if problems:
        raise SystemExit("; ".join(problems))
    MANIFEST.write_text(json.dumps(document, indent=2) + "\n")
    print(f"refreshed {MANIFEST.relative_to(REPO)} from the committed {db.name}")


def check(offline: bool) -> None:
    recorded = json.loads(MANIFEST.read_text())
    db = ROOT / recorded["dbFile"]["path"]
    problems = coverage(recorded)
    if not db.is_file():
        problems.append(f"missing database {db}")
    elif db_file_record(db) != recorded["dbFile"]:
        problems.append("database size or sha256 differs from the manifest")
    for suffix in (".wal", ".wal.checkpoint", ".shadow"):
        if Path(str(db) + suffix).exists():
            problems.append(f"pending artifact {db.name}{suffix} beside the fixture")
    cited = [(fact["fact"], fact["path"], fact["text"]) for fact in recorded["nativeFacts"]]
    if cited != [tuple(fact[:3]) for fact in NATIVE_FACTS]:
        problems.append("manifest nativeFacts do not match the generator's cited facts")
    if recorded != manifest(recorded["nativeFacts"], recorded["database"], recorded["dbFile"],
                            recorded["buildOracle"]):
        problems.append("manifest is stale or was hand-edited")
    if not offline and not problems:
        if native_facts() != recorded["nativeFacts"]:
            problems.append("cited native lines moved or changed at the tag")
        if database_facts(oracle_library(), db) != recorded["database"]:
            problems.append("the oracle no longer reproduces the recorded database facts")
    for problem in problems:
        print(f"FAIL {problem}")
    if problems:
        raise SystemExit(1)
    mode = "offline" if offline else "cited lines and oracle facts reproduced"
    print(f"optimizer fixtures OK ({len(cited)} facts, {mode})")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--worker"]:
        worker(sys.argv[2], sys.argv[3])
    elif sys.argv[1:] == ["--check"]:
        check(offline=False)
    elif sys.argv[1:] == ["--check-offline"]:
        check(offline=True)
    elif sys.argv[1:] == ["--refresh-facts"]:
        refresh_facts()
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
