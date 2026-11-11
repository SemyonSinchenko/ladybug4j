#!/usr/bin/env python3
"""Generate/check the physical pipeline runtime fixtures (stage 19 tasks 1.1 and 1.3, stage 20
tasks 1.1 and 1.4, change 43 tasks 1.1 and 1.2, change 44 task 1.1, change 45 task 1.1).

Stdlib-only. Three kinds of facts:

* `nativeFacts`: the v0.22.1 source lines the pipeline runtime mirrors (mapping and
  descriptors, the children[0] init/finalize recursion, cutting at sinks, single-threaded tasks,
  finalize-once and first-error rules, node-scan and FTable-scan morsels, extend drain and skip,
  source-mode extend, flatten, limit/skip counters, the multiplicity reducer, the result
  collector merge, the primary-key scan, and the profiler) and the ID-keyed hash join and semi
  masks (hash, slot directory, null-key discard, flat and unflat probe output, the flatten
  rule, build-to-probe and probe-to-build dependencies, mask producers and consumers), and the
  aggregates (result types, operator mapping, multiplicity chunks, null results, null key hash,
  INT128 overflow, and AVG's long double conversion), and the distinct (a hash aggregate without
  aggregates, the limit cap, and its worker-local early stop), and the order-by (the top-k and
  full-sort operator pairs, key encoding, the top-k reduction threshold, and the single-threaded
  scans), each located with `git show v0.22.1:<path>` in the ladybug/ checkout.
* `oracle`: canonical sorted result rows of a fixed list of benchmark-shaped queries (without
  and with ID-keyed hash joins and semi maskers, aggregates, and distincts), and native-ordered
  rows of ordered queries (`ordered` entries, change 45), run by the
  released `liblbug` v0.22.1 through its C API on a read-only scratch copy of the optimizer
  fixture database `benchmark-small-db`.
* `aggregateEdgeValues`: SUM, AVG, and COUNT of fixed INT64 literal lists and the INT128
  overflow message, run by the same library on an in-memory database; change 123 adds
  `typedValues` (SUM, AVG, COUNT, MIN and MAX of lists cast to an unsigned or 128-bit type) and
  `typedOverflows` (sums leaving the INT128 or UINT128 range in processing order, and the UINT128
  sum `(2^128 - 1) + (2^128 - 1)`, which native's unsigned add check misses and wraps while
  Ladybug4j fails, recorded with `ladybug4j: "fail"`).

Usage:
    python3 tools/generate-pipeline-fixtures.py                  # re-cite facts, rerun the oracle, rewrite the manifest
    python3 tools/generate-pipeline-fixtures.py --check          # re-cite every line at the tag and rerun the oracle
    python3 tools/generate-pipeline-fixtures.py --check-offline  # manifest staleness and coverage only
    python3 tools/generate-pipeline-fixtures.py --worker <lib> <db>  # internal: JSON on stdin/stdout
    python3 tools/generate-pipeline-fixtures.py --edge-worker <lib>  # internal: JSON on stdin/stdout
"""

from __future__ import annotations

import hashlib
import json
import shutil
import struct
import subprocess
import sys
import tempfile
from pathlib import Path

# The worker runs isolated (-I), so name the shared helper's directory explicitly.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from lbug_oracle import (  # noqa: E402
    NATIVE_TARGET,
    ORACLE_ASSET,
    REPO,
    oracle_library,
)

ROOT = REPO / "fixtures/native-v49/pipeline"
MANIFEST = ROOT / "pipeline-fixture-manifest.json"
SCHEMA = "ladybug4j.pipeline-fixture-manifest/1"
DATABASE = REPO / "fixtures/native-v49/optimizer/benchmark-small-db"
DATABASE_NAME = "benchmark-small-db"

# ---------------------------------------------------------------------------------------------
# Native-fact citations: (fact, path, line text[, occurrence]). Without an occurrence the text
# must match exactly one line of the file at the tag.

NATIVE_FACTS = [
    ("map-root-first", "src/processor/map/plan_mapper.cpp",
     "auto root = mapOperator(logicalPlan->getLastOperator().get());"),
    ("map-root-result-collector", "src/processor/map/plan_mapper.cpp",
     "root = createResultCollector(AccumulateType::REGULAR, expressions,"),
    ("map-one-switch", "src/processor/map/plan_mapper.cpp",
     "switch (logicalOperator->getOperatorType()) {"),
    ("map-children-before-id", "src/processor/map/map_filter.cpp",
     "auto prevOperator = mapOperator(logicalOperator->getChild(0).get());"),
    ("map-id-counter", "src/include/processor/plan_mapper.h",
     "uint32_t getOperatorID() { return physicalOperatorID++; }"),
    ("data-pos-chunk-vector", "src/include/processor/data_pos.h",
     "explicit DataPos(data_chunk_pos_t dataChunkPos, value_vector_pos_t valueVectorPos)"),
    ("descriptor-chunk-per-group", "src/processor/result/result_set_descriptor.cpp",
     "auto dataChunkDescriptor = std::make_unique<DataChunkDescriptor>(group->isSingleState());"),
    ("init-global-children0", "src/processor/operator/physical_operator.cpp",
     "children[0]->initGlobalState(context);"),
    ("init-local-children0", "src/processor/operator/physical_operator.cpp",
     "children[0]->initLocalState(resultSet_, context);"),
    ("finalize-children0", "src/processor/operator/physical_operator.cpp",
     "children[0]->finalize(context);"),
    ("get-next-tuple-interrupt", "src/processor/operator/physical_operator.cpp",
     "if (context->clientContext->interrupted()) {"),
    ("get-next-tuple-timed", "src/processor/operator/physical_operator.cpp",
     "auto result = getNextTuplesInternal(context);"),
    ("self-time-subtracts-children0", "src/processor/operator/physical_operator.cpp",
     "executionTime -= profiler.sumAllTimeMetricsWithKey(children[0]->getTimeMetricKey());"),
    ("operator-copy-per-thread", "src/include/processor/operator/physical_operator.h",
     "virtual std::unique_ptr<PhysicalOperator> copy() = 0;"),
    ("operator-parallel-default", "src/include/processor/operator/physical_operator.h",
     "virtual bool isParallel() const { return true; }"),
    ("sink-is-sink", "src/include/processor/operator/sink.h",
     "bool isSink() const override { return true; }"),
    ("decompose-cut-at-sink", "src/processor/processor.cpp",
     "if (op->isSink()) {"),
    ("decompose-right-to-left", "src/processor/processor.cpp",
     "// Schedule the right most side (e.g., build side of the hash join) first."),
    ("task-single-threaded", "src/processor/processor.cpp",
     "task->setSingleThreadedTask();", 1),
    ("order-by-three-tasks", "src/processor/map/map_order_by.cpp",
     "orderByMerge->addChild(std::move(orderBy));"),
    ("aggregate-three-tasks", "src/processor/map/map_aggregate.cpp",
     "std::make_unique<HashAggregateFinalize>(sharedState, getOperatorID(), printInfo->copy());"),
    ("task-global-init-once", "src/processor/processor_task.cpp",
     "sink->initGlobalState(executionContext);"),
    ("task-copy-sink-pipeline", "src/processor/processor_task.cpp",
     "auto taskRoot = sink->copy();"),
    ("task-pooled-result-set", "src/processor/processor_task.cpp",
     "clientContext->getDatabase()->getQueryProcessor()->getResultSetPool().getOrCreate(desc,"),
    ("task-finalize-last-finisher", "src/common/task_system/task.cpp",
     "if (!hasExceptionNoLock() && isCompletedNoLock()) {"),
    ("task-first-exception-only", "src/include/common/task_system/task.h",
     "if (exceptionsPtr == nullptr) {"),
    ("task-no-register-after-finish", "src/include/common/task_system/task.h",
     "return 0 == numThreadsFinished && maxNumThreads > numThreadsRegistered;"),
    ("scheduler-dependencies-serial", "src/common/task_system/task_scheduler.cpp",
     "scheduleTaskAndWaitOrError(dependency, clientContext, false, beforeRun);", 1),
    ("scheduler-interrupt-on-error", "src/common/task_system/task_scheduler.cpp",
     "// Interrupt tasks that errored, so other threads can stop working on them early."),
    ("scheduler-rethrow", "src/common/task_system/task_scheduler.cpp",
     "std::rethrow_exception(task->getExceptionPtr());", 1),
    ("node-morsels-per-thread", "src/processor/operator/scan/scan_node_table.cpp",
     "static constexpr double MORSELS_PER_THREAD_TARGET = 8.0;"),
    ("node-morsel-fewer-groups", "src/processor/operator/scan/scan_node_table.cpp",
     "if (numCommittedNodeGroups < maxNumThreads) {"),
    ("node-morsel-aligned", "src/processor/operator/scan/scan_node_table.cpp",
     "morselSize = (morselSize + alignment - 1) / alignment * alignment;"),
    ("node-morsel-alignment", "src/processor/operator/scan/scan_node_table.cpp",
     "const auto alignment = common::StorageConfig::CHUNKED_NODE_GROUP_CAPACITY;"),
    ("chunked-node-group-capacity", "cmake/templates/system_config.h.in",
     "(std::min)(static_cast<uint64_t>(2048), NODE_GROUP_SIZE);"),
    ("node-morsel-one-group", "src/processor/operator/scan/scan_node_table.cpp",
     "// One node group per morsel."),
    ("node-scan-non-empty-only", "src/processor/operator/scan/scan_node_table.cpp",
     "if (outputSize > 0) {"),
    ("node-scan-tables-in-order", "src/processor/operator/scan/scan_node_table.cpp",
     "currentTableIdx++;"),
    ("ftable-scan-morsel", "src/processor/operator/table_scan/ftable_scan_function.cpp",
     "auto numTuplesToScan = std::min(morselSize, table->getNumTuples() - nextTupleIdx);"),
    ("ftable-morsel-size", "src/processor/map/map_accumulate.cpp",
     "auto maxMorselSize = table->hasUnflatCol() ? 1 : DEFAULT_VECTOR_CAPACITY;"),
    ("accumulate-collector-child", "src/processor/map/map_accumulate.cpp",
     "children.push_back(std::move(resultCollector));"),
    ("extend-drain-then-pull", "src/processor/operator/scan/scan_rel_table.cpp",
     "if (!children[0]->getNextTuple(context)) {"),
    ("extend-skip-empty", "src/processor/operator/scan/scan_rel_table.cpp",
     "const auto outputSize = scanState->outState->getSelVector().getSelSize();", 2),
    ("extend-source-mode-not-parallel", "src/include/processor/operator/scan/scan_rel_table.h",
     "bool isParallel() const override { return !sourceMode; }"),
    ("extend-both-forward-then-backward", "src/processor/map/map_extend.cpp",
     "case ExtendDirection::BOTH: {"),
    ("flatten-save-selection", "src/processor/operator/flatten.cpp",
     "saveSelVector(*dataChunkState);"),
    ("flatten-restore-selection", "src/processor/operator/flatten.cpp",
     "restoreSelVector(*dataChunkState);"),
    ("flatten-one-position", "src/processor/operator/flatten.cpp",
     "sel_t selPos = prevSelVector->operator[](localState->currentIdx++);"),
    ("limit-shared-counter", "src/processor/operator/limit.cpp",
     "auto numTupleProcessedBefore = counter->fetch_add(numTupleAvailable);"),
    ("limit-truncate", "src/processor/operator/limit.cpp",
     "dataChunkToSelect->state->getSelVectorUnsafe().setSelSize("),
    ("limit-stops-own-thread", "src/processor/operator/limit.cpp",
     "// end of execution due to limit has reached"),
    ("skip-shared-counter", "src/processor/operator/skip.cpp",
     "numTupleSkippedBefore = counter->fetch_add(numTuplesAvailable);"),
    ("multiplicity-reducer-repeat", "src/processor/operator/multiplicity_reducer.cpp",
     "if (numRepeat == prevMultiplicity) {"),
    ("multiplicity-reducer-one", "src/processor/operator/multiplicity_reducer.cpp",
     "resultSet->multiplicity = 1;"),
    ("result-collector-multiplicity", "src/processor/operator/result_collector.cpp",
     "for (auto i = 0u; i < resultSet->multiplicity; i++) {"),
    ("result-collector-merge", "src/processor/operator/result_collector.cpp",
     "sharedState->mergeLocalTable(*localTable);"),
    ("result-collector-merge-mutex", "src/include/processor/operator/result_collector.h",
     "table->merge(localTable);"),
    ("primary-key-scan-source", "src/include/processor/operator/scan/primary_key_scan_node_table.h",
     "bool isSource() const override { return true; }"),
    ("primary-key-scan-not-parallel", "src/include/processor/operator/scan/primary_key_scan_node_table.h",
     "bool isParallel() const override { return false; }"),
    ("primary-key-scan-lookup", "src/processor/operator/scan/primary_key_scan_node_table.cpp",
     "if (!table.lookupPK(transaction, indexVector, pos, nodeOffset)) {"),
    ("profiler-mutex-metrics", "src/include/common/profiler.h",
     "mutable std::mutex mtx;"),
    ("profiler-disabled-default", "src/include/common/profiler.h",
     "bool enabled = false;"),
    ("metric-noop-unless-enabled", "src/common/metric.cpp",
     "if (!enabled) {", 1),
    ("profile-attributes", "src/processor/operator/physical_operator.cpp",
     'result.insert({"NumOutputTuples", std::to_string(getNumOutputTuples(profiler))});'),
    # Stage 20: ID-keyed hash join and semi masks.
    ("hash-murmur64-multiply", "src/include/function/hash/hash_functions.h",
     "x *= 0xd6e8feb86659fd93U;", 1),
    ("hash-internal-id", "src/include/function/hash/hash_functions.h",
     "result = murmurhash64(key.offset) ^ murmurhash64(key.tableID);"),
    ("hash-combine", "src/include/function/hash/hash_functions.h",
     "return (a * UINT64_C(0xbf58476d1ce4e5b9)) ^ b;"),
    ("join-slot-index-modulo", "src/include/processor/result/base_hash_table.h",
     "uint64_t getSlotIdxForHash(common::hash_t hash) const { return hash % maxNumHashSlots; }"),
    ("join-slots-two-per-tuple", "src/processor/operator/hash_join/join_hash_table.cpp",
     "setMaxNumHashSlots(nextPowerOfTwo(numTuples * 2));"),
    ("join-insert-lifo", "src/processor/operator/hash_join/join_hash_table.cpp",
     "*slot = tuple;"),
    ("join-build-discards-null-keys", "src/processor/operator/hash_join/join_hash_table.cpp",
     "if (!discardNullFromKeys(keyVectors)) {", 1),
    ("join-probe-discards-null-keys", "src/processor/operator/hash_join/join_hash_table.cpp",
     "if (!discardNullFromKeys(keyVectors)) {", 2),
    ("join-probe-empty-table", "src/processor/operator/hash_join/join_hash_table.cpp",
     "if (getNumEntries() == 0) {"),
    ("join-flat-match-vector-capacity", "src/processor/operator/hash_join/join_hash_table.cpp",
     "if (numMatchedTuples == DEFAULT_VECTOR_CAPACITY) {"),
    ("join-unflat-first-match", "src/processor/operator/hash_join/join_hash_table.cpp",
     "matchedTuplesSelVector[numMatchedTuples] = pos;"),
    ("join-build-multiplicity", "src/processor/operator/hash_join/hash_join_build.cpp",
     "for (auto i = 0u; i < resultSet->multiplicity; ++i) {"),
    ("join-build-merge-mutex", "src/processor/operator/hash_join/hash_join_build.cpp",
     "sharedState->mergeLocalHashTable(*hashTable);"),
    ("join-build-finalize-once", "src/processor/operator/hash_join/hash_join_build.cpp",
     "sharedState->getHashTable()->allocateHashSlots(numTuples);"),
    ("join-probe-flat-one-tuple", "src/processor/operator/hash_join/hash_join_probe.cpp",
     "auto numTuplesToRead = 1;"),
    ("join-probe-unflat-refines-key", "src/processor/operator/hash_join/hash_join_probe.cpp",
     "keySelVector.setToFiltered(numTuplesToRead);"),
    ("join-probe-skips-empty", "src/processor/operator/hash_join/hash_join_probe.cpp",
     "} while (numPopulatedTuples == 0);"),
    ("ftable-unflat-lookup-one-tuple", "src/processor/result/factorized_table.cpp",
     "DASSERT(!vector->state->isFlat() && numTuplesToRead == 1);"),
    ("ftable-flat-to-unflat-count", "src/processor/result/factorized_table.cpp",
     "vector.state->getSelVectorUnsafe().setSelSize(numTuplesToRead);"),
    ("flatten-rule-multi-key", "src/planner/operator/logical_hash_join.cpp",
     "if (joinConditions.size() > 1) {"),
    ("flatten-rule-unique-build", "src/planner/operator/logical_hash_join.cpp",
     "return !JoinNodeIDUniquenessAnalyzer::isUnique(children[1].get(), *buildKey);"),
    ("flatten-rule-build-all-but-one", "src/planner/operator/logical_hash_join.cpp",
     "return FlattenAllButOne::getGroupsPosToFlatten(joinNodesGroupPos, *buildSchema);"),
    ("join-schema-key-group-merge", "src/planner/operator/logical_hash_join.cpp",
     "schema->insertToGroupAndScopeMayRepeat(expression, probeKeyGroupPos);"),
    ("join-schema-flat-payloads-single-state", "src/planner/operator/factorization/sink_util.cpp",
     "resultSchema.setGroupAsSingleState(groupPos);"),
    ("join-build-keys-flat-columns", "src/processor/map/map_hash_join.cpp",
     "// Keys are always stored in flat column."),
    ("join-build-unflat-payload-list", "src/processor/map/map_hash_join.cpp",
     "ColumnSchema(true /* isUnFlat */, pos.dataChunkPos, sizeof(overflow_value_t));"),
    ("join-map-sip-side-first", "src/processor/map/map_hash_join.cpp",
     "if (hashJoin->getSIPInfo().dependency == SIPDependency::PROBE_DEPENDS_ON_BUILD) {"),
    ("join-probe-build-child", "src/processor/map/map_hash_join.cpp",
     "hashJoinProbe->addChild(std::move(hashJoinBuild));"),
    ("join-probe-to-build-rewire", "src/processor/map/map_hash_join.cpp",
     "mapSIPJoin(hashJoinProbe.get());"),
    ("sip-accumulate-child-of-join", "src/processor/map/map_acc_hash_join.cpp",
     "joinRoot->addChild(std::move(resultCollector));"),
    ("semi-masker-targets-mapped-first", "src/processor/map/map_semi_masker.cpp",
     "auto it = logicalOpToPhysicalOpMap.find(op);"),
    ("semi-masker-enables-target", "src/processor/map/map_semi_masker.cpp",
     "mask->enable();"),
    ("semi-masker-multi-table", "src/processor/map/map_semi_masker.cpp",
     "return std::make_unique<MultiTableSemiMasker>(keyPos, sharedState,"),
    ("semi-masker-local-mask-per-worker", "src/processor/operator/semi_masker.cpp",
     "auto newOne = SemiMaskUtil::createMask(mask->getMaxOffset());"),
    ("semi-masker-union-merge", "src/processor/operator/semi_masker.cpp",
     "auto mergedMask = std::make_shared<roaring::Roaring>(roaring::Roaring::fastunion("),
    ("semi-masker-merge-at-finalize", "src/processor/operator/semi_masker.cpp",
     "sharedState->mergeToGlobal();"),
    ("semi-masker-marks-selected-keys", "src/processor/operator/semi_masker.cpp",
     "localState->maskSingleTable(nodeID.offset);"),
    ("semi-masker-passes-through", "src/processor/operator/semi_masker.cpp",
     "metrics->numOutputTuple.increase(selVector.getSelSize());", 1),
    ("node-scan-mask-per-table", "src/processor/operator/scan/scan_node_table.cpp",
     "scanState->semiMask = sharedStates[currentTableIdx]->getSemiMask();"),
    ("node-scan-mask-precheck", "src/storage/table/node_group.cpp",
     "// Cheap chunk pre-check: skip column I/O entirely when the chunk holds no masked"),
    ("node-scan-mask-intersect", "src/storage/table/node_table.cpp",
     "applySemiMaskFilter(state.semiMask->range(startOffset, startOffset + numRowsToScan),"),
    ("extend-neighbour-mask", "src/processor/operator/scan/scan_rel_table.cpp",
     "const auto filteredSize = getFilteredOutputSize();", 2),
    ("extend-neighbour-mask-test", "src/processor/operator/scan/scan_table.cpp",
     "nbrSingleEnabledMask->isMasked(nbrVector->getValue<nodeID_t>(pos).offset);"),
    ("extend-neighbour-mask-skip-empty", "src/processor/operator/scan/scan_rel_table.cpp",
     "if (filteredSize == 0) {", 2),
    # Aggregates (change 43): result types, operator mapping, multiplicity, nulls, arithmetic.
    ("sum-signed-returns-int128", "src/function/aggregate_function.cpp",
     "UnsignedIntegerTypes<T> ? LogicalTypeID::UINT128 : LogicalTypeID::INT128;"),
    ("avg-returns-double", "src/function/aggregate_function.cpp",
     "resultType = LogicalTypeID::DOUBLE;"),
    ("min-max-comparable-types", "src/function/aggregate/min_max.cpp",
     "for (auto& type : LogicalTypeUtils::getAllValidComparableLogicalTypes()) {"),
    ("min-max-returns-input-type", "src/function/aggregate/min_max.cpp",
     "func = std::make_unique<AggregateFunction>(name, inputTypes, type,"),
    ("map-grouped-hash-aggregate", "src/processor/map/map_aggregate.cpp",
     "return createHashAggregate(agg.getKeys(), agg.getDependentKeys(), aggregates, inSchema,"),
    ("map-ungrouped-simple-aggregate", "src/processor/map/map_aggregate.cpp",
     "auto aggregate = make_unique<SimpleAggregate>(sharedState, std::move(aggFunctions),"),
    ("aggregate-multiplicity-chunks", "src/processor/map/map_aggregate.cpp",
     "if (groupPos != aggregateVectorPos.dataChunkPos) {"),
    ("aggregate-result-null-when-unseen", "src/processor/map/map_aggregate.cpp",
     "auto isNull = aggregateState->constCast<AggregateStateWithNull>().isNull;"),
    ("null-key-hash", "src/include/function/hash/hash_functions.h",
     "constexpr const uint64_t NULL_HASH = UINT64_MAX;"),
    ("int128-add-overflow", "src/common/types/int128_t.cpp",
     "throw common::OverflowException(\"INT128 is out of range: cannot add.\");"),
    ("int128-to-long-double-negative", "src/common/types/int128_t.cpp",
     "result = -REAL_T(function::NumericLimits<uint64_t>::maximum() - input.low) - 1;"),
    ("int128-to-long-double-default", "src/common/types/int128_t.cpp",
     "result = REAL_T(input.high) * REAL_T(function::NumericLimits<uint64_t>::maximum()) +"),
    ("avg-finalize-long-double", "src/include/function/aggregate/avg.h",
     "avg = ResultType::template cast<long double>(sum) /"),
    ("distinct-hash-aggregate-no-aggregates", "src/processor/map/map_aggregate.cpp",
     "return createHashAggregate(keys, payloads, expression_vector{} /* aggregates */, inSchema,"),
    ("distinct-limit-default-uncapped", "src/processor/map/map_distinct.cpp",
     "uint64_t limitNum = UINT64_MAX;"),
    ("distinct-limit-skip-overflow-uncapped", "src/processor/map/map_distinct.cpp",
     "if (distinct->getSkipNum() >= UINT64_MAX - limitNum) {"),
    ("distinct-limit-plus-skip", "src/processor/map/map_distinct.cpp",
     "limitNum += distinct->getSkipNum();"),
    ("distinct-limit-zero-uncapped", "src/processor/map/map_distinct.cpp",
     "if (limitNum == 0) {"),
    ("distinct-limit-worker-local-stop", "src/processor/operator/aggregate/hash_aggregate.cpp",
     "if (localState.aggregateHashTable->getNumEntries() >="),
    ("distinct-limit-print", "src/processor/operator/aggregate/hash_aggregate.cpp",
     "result += \", Distinct Limit: \" + std::to_string(limitNum);"),
    # Order-by (change 45): operator pairs, key encoding, top-k reduction, and the scans.
    ("order-by-key-in-payload", "src/processor/map/map_order_by.cpp",
     "keyInPayloadPos.push_back(payloadToColIdx.at(expression));"),
    ("order-by-limit-maps-top-k", "src/processor/map/map_order_by.cpp",
     "std::make_unique<TopKScan>(outPos, topKSharedState, getOperatorID(), printInfo->copy());"),
    ("order-by-full-sort-merge", "src/processor/map/map_order_by.cpp",
     "auto orderByMerge = make_unique<OrderByMerge>(orderBySharedState, std::move(dispatcher),"),
    ("order-by-desc-inverts-key", "src/processor/operator/order_by/order_by_key_encoder.cpp",
     "*(tuplePtr + byte) = ~*(tuplePtr + byte);"),
    ("order-by-null-fills-ff", "src/processor/operator/order_by/order_by_key_encoder.cpp",
     "*(tuplePtr + j) = UINT8_MAX;", 1),
    ("order-by-long-string-flag", "src/processor/operator/order_by/order_by_key_encoder.cpp",
     "resultPtr[12] = UINT8_MAX;"),
    ("top-k-reduce-threshold", "src/processor/operator/order_by/top_k.cpp",
     "OrderByConstants::MIN_LIMIT_RATIO_TO_REDUCE * (limit + skip));"),
    ("top-k-print-skip-limit", "src/processor/operator/order_by/top_k.cpp",
     "result += \", Skip: \";"),
    ("order-by-print", "src/processor/operator/order_by/order_by.cpp",
     "result += \", Expressions: \";"),
    ("order-by-scan-not-parallel", "src/include/processor/operator/order_by/order_by_scan.h",
     "bool isParallel() const override { return false; }"),
    ("top-k-scan-not-parallel", "src/include/processor/operator/order_by/top_k_scanner.h",
     "bool isParallel() const override { return false; }"),
    # Primary-key lookup join (change 88): per flat outer row, resolve the internal-ID key
    # directly to an offset, then read the remaining properties of the matched offsets.
    ("lookup-join-skips-null-keys", "src/processor/operator/query_primary_key_lookup.cpp",
     "if (keyVector->isNull(keyPos)) {"),
    ("lookup-join-resolves-each-key", "src/processor/operator/query_primary_key_lookup.cpp",
     "if (!table->lookupPK(transaction, keyVector, keyPos, offset)) {"),
    ("lookup-join-pulls-until-a-match", "src/processor/operator/query_primary_key_lookup.cpp",
     "} while (outputSize == 0);"),
    ("lookup-join-reads-matched-properties", "src/processor/operator/query_primary_key_lookup.cpp",
     "table->lookupMultiple(transaction, *scanState);"),
    ("internal-id-key-resolves-without-index", "src/storage/table/node_table.cpp",
     "if (keyVector->dataType.getLogicalTypeID() == LogicalTypeID::INTERNAL_ID) {"),
    ("internal-id-key-other-table-misses", "src/storage/table/node_table.cpp",
     "if (nodeID.tableID != tableID || nodeID.offset == INVALID_OFFSET) {"),
    ("internal-id-key-past-committed-rows-misses", "src/storage/table/node_table.cpp",
     "if (nodeID.offset >= nodeGroups->getNumTotalRows()) {"),
    ("internal-id-key-deleted-row-misses", "src/storage/table/node_table.cpp",
     "if (!isVisibleNoLock(transaction, nodeID.offset)) {", 1),
]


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
# Oracle query list: benchmark-shaped queries. Every row value is rendered by the native value
# printer; internal IDs print as `tableId:offset`. The Java test maps each query and asserts that
# no deferred operator appears. The `hj-` queries plan ID-keyed hash joins with semi maskers:
# a neighbour-property join, duplicate build keys (an unflat build key group), two-key cycles,
# stacked joins, a two-key join among joins with at least two maskers, and an empty build side.
# The Java test asserts that each `hj-` plan maps at least one hash join and one semi masker, a
# two-key join for the `two-key` and `multi-key` names, and two maskers for `two-maskers`.

QUERIES = [
    ("scan-filter-string",
     "MATCH (p:Person) WHERE p.firstName = 'First001' RETURN p.ID, p.lastName;"),
    ("scan-filter-int64", "MATCH (c:Comment) WHERE c.length > 1500 RETURN c.ID, c.length;"),
    ("scan-filter-contains",
     "MATCH (f:Forum) WHERE f.title CONTAINS 'title 1' RETURN f.ID, f.title;"),
    ("scan-filter-date",
     "MATCH (p:Person) WHERE p.birthday > date('1995-01-01') RETURN p.ID, p.gender;"),
    ("scan-all-strings", "MATCH (t:Tag) RETURN t.ID, t.name, t.url;"),
    ("primary-key-hit", "MATCH (p:Person) WHERE p.ID = 1000042 RETURN p.firstName, p.lastName;"),
    ("primary-key-miss", "MATCH (p:Person) WHERE p.ID = 7 RETURN p.firstName;"),
    ("one-hop-forward-rel-property",
     "MATCH (a:Person)-[s:studyAt]->(o:Organisation) WHERE a.firstName = 'First002' "
     "RETURN a.ID, s.classYear;"),
    ("one-hop-backward-rel-property",
     "MATCH (o:Organisation)<-[w:workAt]-(p:Person) RETURN o.ID, w.workFrom;"),
    ("one-hop-backward-multiplicity",
     "MATCH (p:Person)<-[:commentHasCreator]-(c:Comment) WHERE p.firstName = 'First003' "
     "RETURN p.ID;"),
    ("knows-both-directions",
     "MATCH (a:Person)-[:knows]-(b:Person) WHERE a.firstName = 'First001' RETURN a.ID;"),
    ("two-hop-knows",
     "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person) WHERE a.firstName = 'First001' "
     "RETURN a.ID;"),
    ("two-hop-rel-property",
     "MATCH (a:Person)-[:knows]->(b:Person)-[s:studyAt]->(o:Organisation) "
     "WHERE a.firstName = 'First001' RETURN a.ID, s.classYear;"),
    ("limit", "MATCH (p:Person) RETURN p.ID LIMIT 5;"),
    ("skip-limit", "MATCH (p:Person) RETURN p.ID SKIP 3 LIMIT 4;"),
    # The always-true ID filters keep the joined node from being a bare scan, so native
    # v0.22.1 plans a hash join instead of a primary-key lookup join (change 88).
    ("hj-neighbour-property",
     "MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'Place_7' AND p.ID > 0 "
     "RETURN p.ID, p.firstName, pl.name;"),
    ("hj-duplicate-build-keys",
     "MATCH (p:Person)-[:hasInterest]->(t:Tag) WHERE t.name CONTAINS 'a' "
     "RETURN p.firstName, t.name;"),
    ("hj-two-key-cycle",
     "MATCH (a:Person)-[:knows]->(b:Person), (a)-[:workAt]->(o:Organisation)<-[:workAt]-(b) "
     "WHERE a.ID > 0 AND b.ID > 0 RETURN a.ID, b.ID, o.ID;"),
    ("hj-two-key-triangle",
     "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person)-[:knows]->(a) "
     "RETURN a.ID, b.ID, c.ID;"),
    ("hj-stacked-joins",
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:personIsLocatedIn]->(pl:Place) "
     "WHERE pl.name = 'Place_7' AND c.ID > 0 AND p.ID > 0 RETURN c.ID, p.ID;"),
    ("hj-multi-key-two-maskers",
     "MATCH (a:Person)-[:knows]->(b:Person)-[:knows]->(c:Person), "
     "(a)-[:studyAt]->(o:Organisation)<-[:studyAt]-(c) WHERE a.firstName = 'First000' "
     "RETURN a.ID, b.ID, c.ID, o.ID;"),
    ("hj-empty-build",
     "MATCH (p:Person)-[:personIsLocatedIn]->(pl:Place) WHERE pl.name = 'NoSuchPlace' AND p.ID > 0 "
     "RETURN p.ID, pl.name;"),
    # Primary-key lookup joins (change 88): native v0.22.1 plans each of these with a
    # QUERY_PRIMARY_KEY_LOOKUP on this database (optimizer manifest `lookup-*` estimates).
    ("lkp-one-extend",
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) WHERE c.ID = 2000005 "
     "RETURN c.ID, p.firstName, p.lastName;"),
    ("lkp-two-extends",
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:personIsLocatedIn]->(pl:Place) "
     "WHERE c.ID = 2000005 RETURN c.ID, pl.name;"),
    ("lkp-range-outer",
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person) WHERE c.length > 1000 "
     "RETURN c.ID, p.firstName;"),
    ("lkp-skewed-extend",
     "MATCH (p:Person)-[:knows]->(q:Person) WHERE p.ID = 1000007 RETURN p.ID, q.firstName;"),
    # Aggregates (change 43): the runnable LDBC shapes, grouped, ungrouped, DISTINCT, factorized,
    # and empty input. AVG renders as native `std::to_string(double)` does (six decimals).
    ("agg-ldbc-q12",
     "MATCH (c:Comment)-[:commentHasCreator]->(p:Person)-[:personIsLocatedIn]->(l:Place) "
     "WHERE c.content IS NOT NULL AND l.name = \"Berlin\" "
     "RETURN COUNT(DISTINCT c.ID) AS num_comments;"),
    ("agg-ldbc-q16",
     "MATCH (p:Person)-[:personIsLocatedIn]->(l:Place), (p)<-[:postHasCreator]-(post:Post) "
     "WHERE l.name = \"Mumbai\" AND post.content CONTAINS \"Copernicus\" "
     "RETURN COUNT(post.ID) AS num_posts;"),
    ("agg-ldbc-q20",
     "MATCH (c:Comment) WHERE c.content CONTAINS \"World War II\" AND c.length > 1000 "
     "RETURN COUNT(c.ID) AS long_comment_count;"),
    ("agg-ldbc-q21",
     "MATCH (p:Post)<-[:likePost]-(p2:Person) "
     "WHERE p2.firstName = \"Bill\" AND p2.lastName = \"Moore\" AND p.ID = 1649268446863 "
     "RETURN COUNT(p.ID) > 0 AS liked;"),
    ("agg-grouped-count-star", "MATCH (p:Person) RETURN p.gender, COUNT(*);"),
    ("agg-every-function-ungrouped",
     "MATCH (p:Person) RETURN COUNT(*), COUNT(p.ID), SUM(p.ID), AVG(p.ID), MIN(p.ID), MAX(p.ID), "
     "MIN(p.birthday), MAX(p.birthday), MIN(p.firstName), MAX(p.firstName);"),
    ("agg-bool-and-distinct-ungrouped",
     "MATCH (p:Person) RETURN MIN(p.ID > 1000020), MAX(p.ID > 1000020), MIN(DISTINCT p.gender), "
     "MAX(DISTINCT p.gender), COUNT(DISTINCT p.gender), SUM(DISTINCT p.ID), AVG(DISTINCT p.ID);"),
    ("agg-every-function-grouped",
     "MATCH (p:Person) RETURN p.gender, COUNT(*), COUNT(p.ID), SUM(p.ID), AVG(p.ID), "
     "MIN(p.birthday), MAX(p.birthday), MIN(p.firstName), MAX(p.firstName);"),
    ("agg-grouped-distinct-knows",
     "MATCH (a:Person)-[:knows]->(b:Person) "
     "RETURN a.gender, COUNT(DISTINCT b.ID), SUM(DISTINCT b.ID), COUNT(*);"),
    ("agg-factorized-knows",
     "MATCH (p:Person)-[:knows]->(f:Person) RETURN p.ID, COUNT(*), COUNT(f.ID);"),
    ("agg-empty-ungrouped",
     "MATCH (p:Person) WHERE p.ID < 0 "
     "RETURN COUNT(*), COUNT(DISTINCT p.ID), SUM(p.ID), MIN(p.firstName);"),
    ("agg-empty-grouped",
     "MATCH (p:Person) WHERE p.ID < 0 "
     "RETURN p.gender, COUNT(*), COUNT(DISTINCT p.ID), SUM(p.ID), MIN(p.firstName);"),
    # Distinct (change 44): the LDBC shapes, single and multi-key, null keys (only
    # Person.birthday holds nulls in the fixture data), factorized input, over an aggregate,
    # empty input, and capped queries. A capped entry is compared by row count, distinct rows,
    # and inclusion in its uncapped entry (CAPPED), never by exact rows.
    ("distinct-ldbc-q05",
     "MATCH (f:Forum)-[:hasMember]->(p:Person) "
     "WHERE f.title CONTAINS \"John Brown\" AND p.lastName CONTAINS \"Choi\" "
     "RETURN DISTINCT p.firstName, p.lastName LIMIT 10;"),
    ("distinct-ldbc-q05-uncapped",
     "MATCH (f:Forum)-[:hasMember]->(p:Person) "
     "WHERE f.title CONTAINS \"John Brown\" AND p.lastName CONTAINS \"Choi\" "
     "RETURN DISTINCT p.firstName, p.lastName;"),
    ("distinct-ldbc-q07",
     "MATCH (p:Person {ID: 1786706544494})<-[:commentHasCreator]-(c:Comment)"
     "-[:replyOfPost]->(post:Post)-[:postHasTag]->(t:Tag), "
     "(c)-[:commentIsLocatedIn]->(place:Place) "
     "WHERE t.name = \"Jamaica\" RETURN DISTINCT place.name;"),
    ("distinct-ldbc-q08",
     "MATCH (p:Person)<-[:hasModerator]-(f:Forum) "
     "WHERE p.birthday > DATE(\"1990-01-01\") AND f.title CONTAINS \"Emilio Fernandez\" "
     "RETURN DISTINCT p.ID;"),
    ("distinct-ldbc-q10",
     "MATCH (c:Comment)-[:replyOfPost]->(post:Post)-[:postHasTag]->(t:Tag), "
     "(c)-[:commentHasCreator]->(p:Person) "
     "WHERE t.name = \"Cate_Blanchett\" RETURN DISTINCT p.ID;"),
    ("distinct-single-string", "MATCH (p:Person) RETURN DISTINCT p.gender;"),
    ("distinct-multi-key", "MATCH (p:Person) RETURN DISTINCT p.gender, p.birthday;"),
    ("distinct-nullable", "MATCH (p:Person) RETURN DISTINCT p.birthday;"),
    ("distinct-factorized-knows",
     "MATCH (a:Person)-[:knows]->(b:Person) RETURN DISTINCT a.gender, b.gender;"),
    ("distinct-over-aggregate", "MATCH (p:Person) RETURN DISTINCT p.gender, COUNT(*);"),
    ("distinct-empty", "MATCH (p:Person) WHERE p.ID < 0 RETURN DISTINCT p.gender;"),
    ("distinct-capped", "MATCH (p:Person) RETURN DISTINCT p.firstName SKIP 2 LIMIT 3;"),
    ("distinct-capped-uncapped", "MATCH (p:Person) RETURN DISTINCT p.firstName;"),
    # Order-by (change 45): the LDBC ordered shapes (q17 and q19 are empty on this fixture), full
    # sorts and top-k over every key type, nulls (only Person.birthday holds nulls), mixed
    # directions, long strings with equal 12-byte prefixes, factorized input, windows, over an
    # aggregate and a distinct, and empty input. Rows keep native order (ORDERED); an entry whose
    # window can cut a tie names the same query without SKIP and LIMIT (FULL).
    ("order-ldbc-q11",
     "MATCH (p:Person)-[:workAt]->(o:Organisation) WHERE o.type <> \"university\" "
     "RETURN COUNT(DISTINCT p.ID) AS num_e, o.name ORDER BY num_e DESC LIMIT 1;"),
    ("order-ldbc-q11-full",
     "MATCH (p:Person)-[:workAt]->(o:Organisation) WHERE o.type <> \"university\" "
     "RETURN COUNT(DISTINCT p.ID) AS num_e, o.name ORDER BY num_e DESC;"),
    ("order-ldbc-q17",
     "MATCH (p:Person)-[:studyAt]->(o:Organisation), (p)-[:hasInterest]->(t:Tag) "
     "WHERE o.name = \"Indian_Institute_of_Science\" "
     "RETURN t.name, COUNT(*) AS tag_count ORDER BY tag_count DESC LIMIT 1;"),
    ("order-ldbc-q19",
     "MATCH (c:Comment)-[:commentHasTag]->(t:Tag), (c)-[:commentIsLocatedIn]->(l:Place) "
     "WHERE t.name CONTAINS \"Copernicus\" "
     "RETURN l.name, COUNT(c.ID) AS comment_count ORDER BY comment_count DESC LIMIT 1;"),
    ("order-int64-desc", "MATCH (p:Person) RETURN p.ID ORDER BY p.ID DESC;"),
    ("order-string-ties", "MATCH (p:Person) RETURN p.firstName, p.ID ORDER BY p.firstName;"),
    ("order-nullable-asc", "MATCH (p:Person) RETURN p.ID, p.birthday ORDER BY p.birthday;"),
    ("order-nullable-desc", "MATCH (p:Person) RETURN p.ID, p.birthday ORDER BY p.birthday DESC;"),
    ("order-mixed-directions",
     "MATCH (p:Person) RETURN p.gender, p.birthday, p.ID ORDER BY p.gender, p.birthday DESC;"),
    ("order-bool-expression",
     "MATCH (p:Person) RETURN p.ID < 1000100 AS young, p.ID ORDER BY young, p.ID DESC;"),
    ("order-long-strings", "MATCH (t:Tag) RETURN t.url ORDER BY t.url LIMIT 15;"),
    ("order-long-strings-full", "MATCH (t:Tag) RETURN t.url ORDER BY t.url;"),
    ("order-factorized-knows",
     "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID ORDER BY a.ID;"),
    ("order-factorized-window",
     "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID < 1000003 "
     "RETURN a.ID, b.ID ORDER BY a.ID SKIP 1 LIMIT 3;"),
    ("order-factorized-window-full",
     "MATCH (a:Person)-[:knows]->(b:Person) WHERE a.ID < 1000003 "
     "RETURN a.ID, b.ID ORDER BY a.ID;"),
    ("order-skip-limit",
     "MATCH (p:Person) RETURN p.lastName, p.ID ORDER BY p.lastName SKIP 5 LIMIT 7;"),
    ("order-skip-limit-full", "MATCH (p:Person) RETURN p.lastName, p.ID ORDER BY p.lastName;"),
    ("order-skip-only", "MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 245;"),
    ("order-limit-zero", "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 0;"),
    ("order-over-aggregate",
     "MATCH (p:Person) RETURN p.firstName, COUNT(*) AS c ORDER BY c DESC, p.firstName LIMIT 4;"),
    ("order-over-distinct",
     "MATCH (p:Person) RETURN DISTINCT p.lastName ORDER BY p.lastName DESC LIMIT 5;"),
    ("order-empty", "MATCH (p:Person) WHERE p.ID < 0 RETURN p.ID ORDER BY p.ID;"),
    # Variable-length patterns (change 111): walk, trail and acyclic counts from one source,
    # every bound form, both directions, two relationship tables, a relationship predicate, a
    # node predicate, a false comprehension conjunct and a limit. `rec-limit` keeps only its row
    # count (a limit over an unordered pattern may return any rows).
    ("rec-walk-1-3",
     "MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1000007 RETURN count(*);"),
    ("rec-walk-2-2",
     "MATCH (a:Person)-[:knows*2..2]->(b:Person) WHERE a.ID = 1000007 RETURN count(*);"),
    ("rec-walk-0-2",
     "MATCH (a:Person)-[:knows*0..2]->(b:Person) WHERE a.ID = 1000007 RETURN count(*);"),
    # `*` is the default upper bound 30. A bare 30-level walk from any fixture person exhausts the
    # native buffer pool, so a comprehension node predicate prunes the search to the one node the
    # default bound is checked against.
    ("rec-walk-star",
     "MATCH (a:Person)-[:knows* (r, n | WHERE n.ID = 1000007)]->(b:Person) "
     "WHERE a.ID = 1000009 RETURN count(*);"),
    ("rec-trail-1-3",
     "MATCH (a:Person)-[:knows* TRAIL 1..3]->(b:Person) WHERE a.ID = 1000007 RETURN count(*);"),
    ("rec-acyclic-1-3",
     "MATCH (a:Person)-[:knows* ACYCLIC 1..3]->(b:Person) WHERE a.ID = 1000007 RETURN count(*);"),
    ("rec-backward-1-3",
     "MATCH (a:Person)<-[:knows*1..3]-(b:Person) WHERE a.ID = 1000007 RETURN count(*);"),
    ("rec-undirected-1-2",
     "MATCH (a:Person)-[:knows*1..2]-(b:Person) WHERE a.ID = 1000007 RETURN count(*);"),
    ("rec-endpoint-length",
     "MATCH p = (a:Place)-[:isPartOf*1..3]->(b:Place) WHERE a.name = 'Place_7' "
     "RETURN b.name, length(p);"),
    ("rec-two-rel-tables",
     "MATCH (c:Comment)-[:replyOfComment|replyOfPost*1..3]->(m) WHERE c.ID = 2000005 "
     "RETURN count(*);"),
    ("rec-rel-predicate",
     "MATCH (p:Person)-[e:studyAt*1..3 (r, n | WHERE r.classYear > 2000)]->(o:Organisation) "
     "WHERE p.ID = 1000007 RETURN count(*);"),
    ("rec-node-predicate",
     "MATCH (p:Person)-[:knows*1..2 (r, n | WHERE n.ID > 1000000)]->(q:Person) "
     "WHERE p.ID = 1000007 RETURN count(*);"),
    ("rec-where-false",
     "MATCH (p:Person)-[e:knows*0..1 (r, n | WHERE false)]->(q) WHERE p.ID = 1000007 "
     "RETURN count(*);"),
    ("rec-limit",
     "MATCH (p:Person)-[:knows*1..2]->(q:Person) WHERE p.ID = 1000007 RETURN q.ID LIMIT 5;"),
]

# Entries whose rows are unordered and limited: only their row count is comparable.
COUNT_ONLY = {"rec-limit"}

# Each ordered entry's keys: the result column and whether it is descending. Its rows keep native
# order and are checked to be ordered by these keys, nulls last ascending and first descending.
ORDERED = {
    "order-ldbc-q11": [(0, True)],
    "order-ldbc-q11-full": [(0, True)],
    "order-ldbc-q17": [(1, True)],
    "order-ldbc-q19": [(1, True)],
    "order-int64-desc": [(0, True)],
    "order-string-ties": [(0, False)],
    "order-nullable-asc": [(1, False)],
    "order-nullable-desc": [(1, True)],
    "order-mixed-directions": [(0, False), (1, True)],
    "order-bool-expression": [(0, False), (1, True)],
    "order-long-strings": [(0, False)],
    "order-long-strings-full": [(0, False)],
    "order-factorized-knows": [(0, False)],
    "order-factorized-window": [(0, False)],
    "order-factorized-window-full": [(0, False)],
    "order-skip-limit": [(0, False)],
    "order-skip-limit-full": [(0, False)],
    "order-skip-only": [(0, False)],
    "order-limit-zero": [(0, False)],
    "order-over-aggregate": [(1, True), (0, False)],
    "order-over-distinct": [(0, True)],
    "order-empty": [(0, False)],
}

# Each windowed ordered entry whose window can cut a tie names its query without SKIP and LIMIT.
FULL = {
    "order-ldbc-q11": "order-ldbc-q11-full",
    "order-long-strings": "order-long-strings-full",
    "order-factorized-window": "order-factorized-window-full",
    "order-skip-limit": "order-skip-limit-full",
}

# Each capped distinct entry names the entry of the same query without SKIP and LIMIT.
CAPPED = {
    "distinct-ldbc-q05": "distinct-ldbc-q05-uncapped",
    "distinct-capped": "distinct-capped-uncapped",
}

# Aggregate edge values (change 43), captured on an in-memory database with UNWIND literal lists,
# which native supports although Ladybug4j does not yet. Each list is INT64 unless noted: SUM is
# recorded as native prints INT128, AVG as the IEEE-754 bits of the native DOUBLE. The AVG lists
# cover sums in the INT64 range, sums of at least 2^64 and below -2^64 (where native converts
# the sum as `high * (2^64 - 1) + low`), and sums where rounding the x87 quotient twice differs
# from rounding the exact quotient once. The overflow entry sums an INT128 list, because an INT64
# list cannot reach 2^127, to pin native's overflow message.

INT64_MAX = (1 << 63) - 1
INT64_MIN = -(1 << 63)
EDGE_VALUES = [
    ("avg-small", [1, 2, 4]),
    ("sum-int64-max-thrice", [INT64_MAX, INT64_MAX, INT64_MAX]),
    ("sum-int64-min-thrice", [INT64_MIN, INT64_MIN, INT64_MIN]),
    ("sum-int64-extremes", [INT64_MAX, INT64_MIN]),
    ("sum-two-pow-62-four-times", [1 << 62] * 4),
    ("sum-two-pow-62-eight-times", [1 << 62] * 8),
    ("avg-high-positive",
     [7871123068344015561, 6297814711562625950, 5683354281254408091]),
    ("avg-high-negative",
     [-7239560342166898241, -6669646316899014997, -6217649574973154925]),
    ("avg-high-negative-quirk",
     [-7145740049690030612, -7946700866685443565, -8109592542278147244, -7234060288966555391,
      -8611720505142173274]),
    ("avg-double-rounding-positive",
     [6250570501195518914, 7009940666989708334, 4995843088433769327, 4855959879502095522]),
    ("avg-double-rounding-negative",
     [-5962774821839198722, -4726402774406465094, -5822072561534859440, -6420769553524072246,
      -5070071515480840659]),
]
EDGE_OVERFLOW = ("sum-int128-overflow",
                 "UNWIND [170141183460469231731687303715884105727, 1] AS x RETURN SUM(x);")

# Change 123: lists of an unsigned or 128-bit type, with MIN and MAX. Sums stay in range; the AVG
# lists reach 2^64 (where native converts an unsigned sum through long double) and the 128-bit
# limits.
UINT64_MAX = (1 << 64) - 1
INT128_MAX = (1 << 127) - 1
INT128_MIN = -(1 << 127)
UINT128_MAX = (1 << 128) - 1
TYPED_EDGE_VALUES = [
    ("sum-uint8-to-uint128", "UINT8", [200, 255, 255]),
    ("sum-uint64-max-thrice", "UINT64", [UINT64_MAX] * 3),
    ("avg-uint64-near-max", "UINT64", [UINT64_MAX, UINT64_MAX - 2]),
    ("avg-int128-limits", "INT128", [INT128_MAX, INT128_MIN, -1]),
    ("avg-int128-mixed", "INT128", [-1, 1 << 64, INT128_MIN]),
    ("avg-uint128-near-max", "UINT128", [UINT128_MAX, 0]),
    ("avg-uint128-mixed", "UINT128", [1, 1 << 127, 1 << 64]),
]
# (name, type, inputs, whether native's result differs from Ladybug4j's failure)
TYPED_EDGE_OVERFLOWS = [
    ("sum-int128-overflow-in-order", "INT128", [INT128_MAX, INT128_MAX - 4, -3], False),
    ("sum-uint128-overflow", "UINT128", [UINT128_MAX, 1], False),
    ("sum-uint128-max-twice", "UINT128", [UINT128_MAX, UINT128_MAX], True),
]


def typed_list(type_name: str, values: list[int]) -> str:
    # Each element is cast on its own: a literal list mixing a value above the INT128 range with
    # small values loses the large value in native's list type, so a cast of the list is no test.
    return "[" + ", ".join(f"CAST({v} AS {type_name})" for v in values) + "]"


def typed_edge_query(type_name: str, values: list[int]) -> str:
    return (f"UNWIND {typed_list(type_name, values)} AS y"
            " RETURN SUM(y), AVG(y), COUNT(y), MIN(y), MAX(y);")


def typed_overflow_query(type_name: str, values: list[int]) -> str:
    return f"UNWIND {typed_list(type_name, values)} AS y RETURN SUM(y);"


def edge_query(values: list[int]) -> str:
    return "UNWIND [" + ", ".join(str(v) for v in values) + "] AS x RETURN SUM(x), AVG(x), COUNT(x);"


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


def edge_worker(library_path: str) -> None:
    """Run each edge query of the JSON request on an in-memory database; print values as JSON."""
    import ctypes

    from lbug_capi import FlatTuple, QueryResult, Value, close, load, open_in_memory, string_result, version

    queries = json.loads(sys.stdin.read())
    lib = load(library_path)
    lib.lbug_value_get_double.argtypes = [ctypes.c_void_p, ctypes.POINTER(ctypes.c_double)]
    database, connection = open_in_memory(lib)
    answers = []
    for query in queries:
        result = QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), query.encode(), ctypes.byref(result))
        if not lib.lbug_query_result_is_success(ctypes.byref(result)):
            answers.append({"error": string_result(
                lib, lib.lbug_query_result_get_error_message(ctypes.byref(result)))})
            lib.lbug_query_result_destroy(ctypes.byref(result))
            continue
        columns = lib.lbug_query_result_get_num_columns(ctypes.byref(result))
        row = FlatTuple()
        if not lib.lbug_query_result_has_next(ctypes.byref(result)):
            raise SystemExit(f"edge query returned no row: {query}")
        lib.lbug_query_result_get_next(ctypes.byref(result), ctypes.byref(row))
        values = []
        for index in range(columns):
            value = Value()
            lib.lbug_flat_tuple_get_value(ctypes.byref(row), ctypes.c_uint64(index),
                                          ctypes.byref(value))
            text = string_result(lib, lib.lbug_value_to_string(ctypes.byref(value)))
            number = ctypes.c_double()
            bits = None
            if lib.lbug_value_get_double(ctypes.byref(value), ctypes.byref(number)) == 0:
                bits = struct.unpack("<Q", struct.pack("<d", number.value))[0]
            values.append({"text": text, "doubleBits": None if bits is None else f"{bits:016x}"})
            lib.lbug_value_destroy(ctypes.byref(value))
        lib.lbug_flat_tuple_destroy(ctypes.byref(row))
        lib.lbug_query_result_destroy(ctypes.byref(result))
        answers.append({"values": values})
    close(lib, database, connection)
    print(json.dumps({"version": version(lib), "answers": answers}))


def run_edges(library: Path) -> dict:
    """The aggregate edge values: every list's SUM, AVG bits, and COUNT, and the overflow text."""
    queries = ([edge_query(values) for _, values in EDGE_VALUES] + [EDGE_OVERFLOW[1]]
               + [typed_edge_query(t, values) for _, t, values in TYPED_EDGE_VALUES]
               + [typed_overflow_query(t, values) for _, t, values, _ in TYPED_EDGE_OVERFLOWS])
    with tempfile.TemporaryDirectory(prefix="pipeline-edges-") as scratch:
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--edge-worker", str(library)],
            input=json.dumps(queries), text=True, capture_output=True, cwd=scratch, timeout=120)
    if result.returncode:
        raise SystemExit(f"edge worker failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        raise SystemExit(f"wrong oracle version {answer['version']!r}")
    answers = answer["answers"]
    plain = len(EDGE_VALUES)
    values, overflow = answers[:plain], answers[plain]
    typed_answers = answers[plain + 1:plain + 1 + len(TYPED_EDGE_VALUES)]
    overflow_answers = answers[plain + 1 + len(TYPED_EDGE_VALUES):]
    entries = []
    for (name, inputs), row in zip(EDGE_VALUES, values):
        if "values" not in row:
            raise SystemExit(f"edge query {name} failed: {row['error']}")
        total, average, count = row["values"]
        entries.append({"name": name, "inputs": [str(v) for v in inputs], "sum": total["text"],
                        "avgText": average["text"], "avgBits": average["doubleBits"],
                        "count": count["text"]})
    if "error" not in overflow:
        raise SystemExit(f"{EDGE_OVERFLOW[0]} did not fail: {overflow}")
    typed = []
    for (name, type_name, inputs), row in zip(TYPED_EDGE_VALUES, typed_answers):
        if "values" not in row:
            raise SystemExit(f"typed edge query {name} failed: {row['error']}")
        total, average, count, minimum, maximum = row["values"]
        typed.append({"name": name, "type": type_name, "inputs": [str(v) for v in inputs],
                      "sum": total["text"], "avgText": average["text"],
                      "avgBits": average["doubleBits"], "count": count["text"],
                      "min": minimum["text"], "max": maximum["text"]})
    typed_overflows = []
    for (name, type_name, inputs, beyond), row in zip(TYPED_EDGE_OVERFLOWS, overflow_answers):
        entry = {"name": name, "type": type_name, "inputs": [str(v) for v in inputs]}
        if beyond:
            if "values" not in row:
                raise SystemExit(f"{name} was expected to return native's wrapped sum: {row}")
            entry["nativeSum"] = row["values"][0]["text"]
            entry["ladybug4j"] = "fail"
        else:
            if "error" not in row:
                raise SystemExit(f"{name} did not fail: {row}")
            entry["error"] = row["error"]
        typed_overflows.append(entry)
    return {"values": entries,
            "overflow": {"name": EDGE_OVERFLOW[0], "query": EDGE_OVERFLOW[1],
                         "error": overflow["error"]},
            "typedValues": typed,
            "typedOverflows": typed_overflows}


def canonical(rows: list[list]) -> list[list]:
    """Rows sorted with NULL (None) before any value, so the order is total and stable."""
    return sorted(rows, key=lambda row: [(value is not None, value or "") for value in row])


def key_value(rows: list[list], column: int):
    """A sort key for the rendered values of `column`: integers numerically when every non-null
    value is one, Booleans false first, otherwise the text (code-point order is UTF-8 byte order,
    and ISO dates order as text)."""
    values = [row[column] for row in rows if row[column] is not None]
    if values and all(value in ("True", "False") for value in values):
        return lambda value: value == "True"
    try:
        for value in values:
            int(value)
        return int
    except ValueError:
        return str


def ordered_problems(name: str, rows: list[list], keys: list[tuple[int, bool]]) -> list[str]:
    """Whether `rows` are ordered by `keys`: nulls last ascending and first descending."""
    converters = [key_value(rows, column) for column, _ in keys]
    for previous, row in zip(rows, rows[1:]):
        for (column, descending), convert in zip(keys, converters):
            a, b = previous[column], row[column]
            if a == b:
                continue
            if a is None or b is None:
                # A null is greater than every value: last ascending, first descending.
                in_order = (b is None) != descending
            else:
                in_order = (convert(a) < convert(b)) != descending
            if not in_order:
                return [f"{name}: rows {previous} and {row} are out of order"]
            break
    return []


def run_oracle(library: Path) -> list[dict]:
    """Runs the queries on a scratch copy of the database, so the committed file is never opened."""
    with tempfile.TemporaryDirectory(prefix="pipeline-oracle-") as scratch:
        copy = Path(scratch) / DATABASE_NAME
        shutil.copyfile(DATABASE, copy)
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--worker", str(library),
             str(copy)],
            input=json.dumps([query for _, query in QUERIES]), text=True, capture_output=True,
            cwd=scratch, timeout=300)
    if result.returncode:
        raise SystemExit(f"oracle worker failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        raise SystemExit(f"wrong oracle version {answer['version']!r}")
    results = []
    for (name, query), rows in zip(QUERIES, answer["answers"]):
        if name in ORDERED:
            entry = {"name": name, "query": query, "rows": rows,
                     "ordered": [{"column": column, "descending": descending}
                                 for column, descending in ORDERED[name]]}
            if name in FULL:
                entry["full"] = FULL[name]
        else:
            entry = {"name": name, "query": query, "rows": canonical(rows)}
        if name in CAPPED:
            entry["uncapped"] = CAPPED[name]
        if name in COUNT_ONLY:
            entry["countOnly"] = True
        results.append(entry)
    return results


def database_identity() -> dict:
    return {
        "path": str(DATABASE.relative_to(REPO)),
        "size": DATABASE.stat().st_size,
        "sha256": hashlib.sha256(DATABASE.read_bytes()).hexdigest(),
    }


def manifest(facts: list[dict], results: list[dict], edges: dict) -> dict:
    return {
        "schema": SCHEMA,
        "generator": "python3 tools/generate-pipeline-fixtures.py",
        "checker": "python3 tools/generate-pipeline-fixtures.py --check",
        "offlineChecker": "python3 tools/generate-pipeline-fixtures.py --check-offline",
        "nativeTarget": NATIVE_TARGET,
        "database": database_identity(),
        "oracle": {
            **ORACLE_ASSET,
            "entryPoint": "lbug_connection_query on a read-only scratch copy of the database",
            "source": "released binary used as-is; no compilation performed",
            "rowOrder": "canonical: rows sorted lexicographically by rendered value, NULL first; "
                        "an entry with `ordered` keeps native row order",
            "results": results,
        },
        "aggregateEdgeValues": {
            **ORACLE_ASSET,
            "entryPoint": "lbug_connection_query on an in-memory database",
            "source": "released binary used as-is; no compilation performed",
            "rendering": "sum and count as native prints them; avgBits is the IEEE-754 binary64 "
                         "bit pattern of the native AVG, as 16 hex digits",
            **edges,
        },
        "nativeFacts": facts,
    }


def coverage(document: dict) -> list[str]:
    problems = []
    if [(entry["name"], entry["query"]) for entry in document["oracle"]["results"]] != QUERIES:
        problems.append("oracle results differ from the generator's query list")
    names = {entry["name"] for entry in document["oracle"]["results"]}
    for entry in document["oracle"]["results"]:
        keys = ORDERED.get(entry["name"])
        if keys is None:
            if "ordered" in entry or "full" in entry:
                problems.append(f"{entry['name']}: unexpected ordered fields")
            if entry["rows"] != canonical(entry["rows"]):
                problems.append(f"{entry['name']}: rows are not in canonical order")
        else:
            if entry.get("ordered") != [{"column": c, "descending": d} for c, d in keys]:
                problems.append(f"{entry['name']}: ordered keys differ from the generator's")
            problems.extend(ordered_problems(entry["name"], entry["rows"], keys))
            if entry.get("full") != FULL.get(entry["name"]):
                problems.append(f"{entry['name']}: full entry differs from the generator's")
            if "full" in entry and entry["full"] not in names:
                problems.append(f"{entry['name']}: full entry {entry['full']} is missing")
        if entry.get("uncapped") != CAPPED.get(entry["name"]):
            problems.append(f"{entry['name']}: uncapped entry differs from the generator's")
        if bool(entry.get("countOnly", False)) != (entry["name"] in COUNT_ONLY):
            problems.append(f"{entry['name']}: countOnly entry differs from the generator's")
        if "uncapped" in entry and entry["uncapped"] not in names:
            problems.append(f"{entry['name']}: uncapped entry {entry['uncapped']} is missing")
    edges = document["aggregateEdgeValues"]
    if [(entry["name"], entry["inputs"]) for entry in edges["values"]] != [
            (name, [str(v) for v in values]) for name, values in EDGE_VALUES]:
        problems.append("aggregate edge values differ from the generator's edge list")
    if (edges["overflow"]["name"], edges["overflow"]["query"]) != EDGE_OVERFLOW:
        problems.append("aggregate overflow entry differs from the generator's")
    if [(e["name"], e["type"], e["inputs"]) for e in edges.get("typedValues", [])] != [
            (name, t, [str(v) for v in values]) for name, t, values in TYPED_EDGE_VALUES]:
        problems.append("typed aggregate edge values differ from the generator's list")
    if [(e["name"], e["type"], e["inputs"]) for e in edges.get("typedOverflows", [])] != [
            (name, t, [str(v) for v in values]) for name, t, values, _ in TYPED_EDGE_OVERFLOWS]:
        problems.append("typed aggregate overflows differ from the generator's list")
    if [fact["fact"] for fact in document["nativeFacts"]] != [fact[0] for fact in NATIVE_FACTS]:
        problems.append("nativeFacts do not match the generator's cited facts")
    return problems


def generate() -> None:
    facts = native_facts()
    library = oracle_library()
    results = run_oracle(library)
    edges = run_edges(library)
    document = manifest(facts, results, edges)
    problems = coverage(document)
    if problems:
        raise SystemExit("; ".join(problems))
    ROOT.mkdir(parents=True, exist_ok=True)
    MANIFEST.write_text(json.dumps(document, indent=2, ensure_ascii=False) + "\n")
    print(f"wrote {MANIFEST.relative_to(REPO)} ({len(facts)} facts, {len(results)} queries)")


def check(offline: bool) -> None:
    recorded = json.loads(MANIFEST.read_text())
    problems = coverage(recorded)
    cited = [(fact["fact"], fact["path"], fact["text"]) for fact in recorded["nativeFacts"]]
    if cited != [tuple(fact[:3]) for fact in NATIVE_FACTS]:
        problems.append("manifest nativeFacts do not match the generator's cited facts")
    recorded_edges = {key: recorded["aggregateEdgeValues"][key]
                      for key in ("values", "overflow", "typedValues", "typedOverflows")}
    if recorded != manifest(recorded["nativeFacts"], recorded["oracle"]["results"], recorded_edges):
        problems.append("manifest is stale or was hand-edited, or the database file changed")
    if not offline and not problems:
        if native_facts() != recorded["nativeFacts"]:
            problems.append("cited native lines moved or changed at the tag")
        if run_oracle(oracle_library()) != recorded["oracle"]["results"]:
            problems.append("the oracle no longer reproduces the recorded results")
        if run_edges(oracle_library()) != recorded_edges:
            problems.append("the oracle no longer reproduces the aggregate edge values")
    for problem in problems:
        print(f"FAIL {problem}")
    if problems:
        raise SystemExit(1)
    mode = "offline" if offline else "cited lines and oracle results reproduced"
    print(f"pipeline fixtures OK ({len(cited)} facts, {len(recorded['oracle']['results'])} queries, "
          f"{len(recorded_edges['values'])} aggregate edge values, {mode})")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--worker"]:
        worker(sys.argv[2], sys.argv[3])
    elif sys.argv[1:2] == ["--edge-worker"]:
        edge_worker(sys.argv[2])
    elif sys.argv[1:] == ["--check"]:
        check(offline=False)
    elif sys.argv[1:] == ["--check-offline"]:
        check(offline=True)
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
