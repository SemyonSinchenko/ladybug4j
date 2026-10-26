package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership.BATCH_LOCAL;
import static io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership.DURABLE;
import static io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership.EXECUTION_GLOBAL;
import static io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership.IMMUTABLE_PLAN;
import static io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership.WORKER_LOCAL;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.main.LadybugSupportRegistry;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Pins the ownership classification of every stateful stage-02 contract. */
class OwnershipMetadataTest {

  private static final Map<String, Set<StateOwnership>> STATEFUL =
      Map.ofEntries(
          owns("LBJ-binder-binding-dependencies", IMMUTABLE_PLAN),
          owns("LBJ-binder-bound-expression", IMMUTABLE_PLAN),
          owns("LBJ-binder-bound-match-clause", IMMUTABLE_PLAN),
          owns("LBJ-binder-bound-projection-body", IMMUTABLE_PLAN),
          owns("LBJ-binder-bound-regular-query", IMMUTABLE_PLAN),
          owns("LBJ-binder-bound-statement", IMMUTABLE_PLAN),
          owns("LBJ-binder-bound-statement-result", IMMUTABLE_PLAN),
          owns("LBJ-binder-bound-value", IMMUTABLE_PLAN),
          owns("LBJ-binder-normalized-query-part", IMMUTABLE_PLAN),
          owns("LBJ-binder-normalized-single-query", IMMUTABLE_PLAN),
          owns("LBJ-binder-query-graph", IMMUTABLE_PLAN),
          owns("LBJ-binder-query-graph-collection", IMMUTABLE_PLAN),
          owns("LBJ-catalog-catalog", IMMUTABLE_PLAN, DURABLE),
          owns("LBJ-catalog-entry", IMMUTABLE_PLAN, DURABLE),
          owns("LBJ-catalog-entry-id", IMMUTABLE_PLAN, DURABLE),
          owns("LBJ-catalog-logical-type-frame", IMMUTABLE_PLAN),
          owns("LBJ-catalog-parsed-expression", IMMUTABLE_PLAN),
          owns("LBJ-catalog-schema", IMMUTABLE_PLAN, DURABLE),
          owns("LBJ-catalog-set", IMMUTABLE_PLAN, DURABLE),
          owns("LBJ-catalog-snapshot", IMMUTABLE_PLAN),
          owns("LBJ-catalog-version", IMMUTABLE_PLAN),
          owns("LBJ-codegen-compiled-stage", IMMUTABLE_PLAN),
          owns("LBJ-codegen-stage-ir", IMMUTABLE_PLAN),
          owns("LBJ-common-data-chunk", BATCH_LOCAL),
          owns("LBJ-common-format-reader", BATCH_LOCAL),
          owns("LBJ-common-arrow-vector-view", BATCH_LOCAL),
          owns("LBJ-common-auxiliary-buffer", BATCH_LOCAL),
          owns("LBJ-common-buffer-lease", EXECUTION_GLOBAL, WORKER_LOCAL, BATCH_LOCAL),
          owns("LBJ-common-data-chunk-pool", EXECUTION_GLOBAL),
          owns("LBJ-common-data-chunk-state", BATCH_LOCAL),
          owns("LBJ-common-pooled-batch", WORKER_LOCAL, BATCH_LOCAL),
          owns("LBJ-common-int128", IMMUTABLE_PLAN),
          owns("LBJ-common-memory-governor", EXECUTION_GLOBAL),
          owns("LBJ-common-memory-metrics", EXECUTION_GLOBAL),
          owns("LBJ-common-memory-owner", EXECUTION_GLOBAL, WORKER_LOCAL, BATCH_LOCAL),
          owns("LBJ-common-memory-scope", EXECUTION_GLOBAL, WORKER_LOCAL),
          owns("LBJ-common-packed-child-slices", BATCH_LOCAL),
          owns("LBJ-common-packed-slice-writer", BATCH_LOCAL),
          owns("LBJ-common-publication-retain", BATCH_LOCAL),
          owns("LBJ-common-internal-id", IMMUTABLE_PLAN),
          owns("LBJ-common-native-uuid", IMMUTABLE_PLAN),
          owns("LBJ-common-selection-cursor", BATCH_LOCAL),
          owns("LBJ-common-selection-vector", BATCH_LOCAL),
          owns("LBJ-common-selection-writer", BATCH_LOCAL),
          owns("LBJ-common-support-entry", IMMUTABLE_PLAN),
          owns("LBJ-common-support-registry", IMMUTABLE_PLAN),
          owns("LBJ-common-type-descriptor", IMMUTABLE_PLAN),
          owns("LBJ-common-logical-type", IMMUTABLE_PLAN),
          owns("LBJ-common-value-vector", BATCH_LOCAL),
          owns("LBJ-common-vector-view", BATCH_LOCAL),
          owns("LBJ-common-worker-memory-credit", WORKER_LOCAL),
          owns("LBJ-common-writable-region", WORKER_LOCAL),
          owns("LBJ-expression-evaluator", WORKER_LOCAL),
          owns("LBJ-function-descriptor", IMMUTABLE_PLAN),
          owns("LBJ-function-overload", IMMUTABLE_PLAN),
          owns("LBJ-function-registry", IMMUTABLE_PLAN),
          owns("LBJ-function-byte-string-view", BATCH_LOCAL),
          owns("LBJ-function-utf8-constant", IMMUTABLE_PLAN),
          owns("LBJ-function-utf8-constant-pool", IMMUTABLE_PLAN),
          owns("LBJ-function-string-kernel-metrics", WORKER_LOCAL),
          owns("LBJ-function-string-kernel-policy", IMMUTABLE_PLAN),
          owns("LBJ-graph-graph-entry", IMMUTABLE_PLAN),
          owns("LBJ-graph-path", BATCH_LOCAL),
          owns("LBJ-main-connection", EXECUTION_GLOBAL),
          owns("LBJ-main-database", EXECUTION_GLOBAL, DURABLE),
          owns("LBJ-main-ddl-execution", DURABLE),
          owns("LBJ-main-prepared-statement", IMMUTABLE_PLAN),
          owns("LBJ-main-query-result", EXECUTION_GLOBAL),
          owns("LBJ-main-write-path", DURABLE),
          owns("LBJ-main-planner-statistics-collector", EXECUTION_GLOBAL),
          owns("LBJ-optimizer-pass", IMMUTABLE_PLAN),
          owns("LBJ-optimizer-pass-sequence", IMMUTABLE_PLAN),
          owns("LBJ-optimizer-pass-context", WORKER_LOCAL),
          owns("LBJ-optimizer-trace", IMMUTABLE_PLAN),
          owns("LBJ-optimizer-optimized-plan", IMMUTABLE_PLAN),
          owns("LBJ-optimizer-planner-statistics", IMMUTABLE_PLAN),
          owns("LBJ-optimizer-cardinality-estimator", WORKER_LOCAL),
          owns("LBJ-optimizer-native-cost-model", WORKER_LOCAL),
          owns("LBJ-parser-parsed-expression", IMMUTABLE_PLAN),
          owns("LBJ-parser-statement", IMMUTABLE_PLAN),
          owns("LBJ-planner-logical-operator", IMMUTABLE_PLAN),
          owns("LBJ-planner-logical-plan", IMMUTABLE_PLAN),
          owns("LBJ-planner-enumerated-plans", IMMUTABLE_PLAN),
          owns("LBJ-planner-factorization-group", IMMUTABLE_PLAN),
          owns("LBJ-planner-physical-alternative", IMMUTABLE_PLAN),
          owns("LBJ-planner-schema", IMMUTABLE_PLAN),
          owns("LBJ-planner-plan-estimates", IMMUTABLE_PLAN),
          owns("LBJ-planner-sip-info", IMMUTABLE_PLAN),
          owns("LBJ-planner-primary-key-scan", IMMUTABLE_PLAN),
          owns("LBJ-planner-pushed-predicate", IMMUTABLE_PLAN),
          owns("LBJ-processor-operator-local-state", WORKER_LOCAL),
          owns("LBJ-processor-operator-shared-state", EXECUTION_GLOBAL),
          owns("LBJ-processor-physical-mapper", IMMUTABLE_PLAN),
          owns("LBJ-processor-physical-operator", IMMUTABLE_PLAN, EXECUTION_GLOBAL, WORKER_LOCAL),
          owns("LBJ-processor-physical-plan", IMMUTABLE_PLAN),
          owns("LBJ-processor-pipeline", IMMUTABLE_PLAN, EXECUTION_GLOBAL),
          owns("LBJ-processor-pooled-result", WORKER_LOCAL, BATCH_LOCAL),
          owns("LBJ-processor-result-set", WORKER_LOCAL, BATCH_LOCAL),
          owns("LBJ-processor-result-set-pool", EXECUTION_GLOBAL),
          owns("LBJ-processor-task", WORKER_LOCAL),
          owns("LBJ-storage-checkpoint-application", DURABLE),
          owns("LBJ-storage-codec", IMMUTABLE_PLAN),
          owns("LBJ-storage-csr-group", DURABLE),
          owns("LBJ-storage-rel-direction", IMMUTABLE_PLAN),
          owns("LBJ-storage-rel-group", EXECUTION_GLOBAL, WORKER_LOCAL),
          owns("LBJ-storage-rel-table", EXECUTION_GLOBAL, WORKER_LOCAL),
          owns("LBJ-storage-rel-table-scan-state", WORKER_LOCAL),
          owns("LBJ-storage-rel-direction-statistics", IMMUTABLE_PLAN),
          owns("LBJ-storage-planner-table-statistics", IMMUTABLE_PLAN),
          owns("LBJ-storage-csr-placeholders", DURABLE, EXECUTION_GLOBAL),
          owns("LBJ-storage-codecs", IMMUTABLE_PLAN),
          owns("LBJ-storage-column-predicate", IMMUTABLE_PLAN),
          owns("LBJ-storage-column-predicate-set", IMMUTABLE_PLAN),
          owns("LBJ-storage-committed-visibility", IMMUTABLE_PLAN),
          owns("LBJ-storage-chunked-node-group", EXECUTION_GLOBAL, WORKER_LOCAL),
          owns("LBJ-storage-node-group-collection", EXECUTION_GLOBAL),
          owns("LBJ-storage-node-table", EXECUTION_GLOBAL, WORKER_LOCAL),
          owns("LBJ-storage-node-table-scan-state", WORKER_LOCAL),
          owns("LBJ-storage-node-group-scan-state", WORKER_LOCAL),
          owns("LBJ-storage-scan-metrics", WORKER_LOCAL),
          owns("LBJ-storage-semi-mask", EXECUTION_GLOBAL),
          owns("LBJ-storage-database-header", IMMUTABLE_PLAN),
          owns("LBJ-storage-format-inspector", EXECUTION_GLOBAL),
          owns("LBJ-storage-index", DURABLE, EXECUTION_GLOBAL),
          owns("LBJ-storage-index-info", IMMUTABLE_PLAN),
          owns("LBJ-storage-index-storage-info", IMMUTABLE_PLAN),
          owns("LBJ-storage-index-storage-entry", IMMUTABLE_PLAN),
          owns("LBJ-storage-index-descriptor", IMMUTABLE_PLAN),
          owns("LBJ-storage-index-store", EXECUTION_GLOBAL),
          owns("LBJ-storage-index-read-context", WORKER_LOCAL),
          owns("LBJ-storage-index-metrics", WORKER_LOCAL),
          owns("LBJ-storage-index-metadata-reader", IMMUTABLE_PLAN),
          owns("LBJ-storage-page-file", EXECUTION_GLOBAL, BATCH_LOCAL, WORKER_LOCAL),
          owns("LBJ-storage-page-range-reader", BATCH_LOCAL),
          owns("LBJ-storage-catalog-reader", EXECUTION_GLOBAL),
          owns("LBJ-storage-metadata-reader", EXECUTION_GLOBAL),
          owns("LBJ-storage-metadata", IMMUTABLE_PLAN, DURABLE),
          owns("LBJ-storage-page-range", IMMUTABLE_PLAN),
          owns("LBJ-storage-node-group", EXECUTION_GLOBAL),
          owns("LBJ-storage-spilling", WORKER_LOCAL),
          owns("LBJ-storage-table", DURABLE),
          owns("LBJ-storage-read-snapshot", EXECUTION_GLOBAL),
          owns("LBJ-storage-wal", DURABLE),
          owns("LBJ-storage-wal-input", EXECUTION_GLOBAL),
          owns("LBJ-storage-wal-checksum", IMMUTABLE_PLAN),
          owns("LBJ-storage-wal-header", IMMUTABLE_PLAN),
          owns("LBJ-storage-wal-frame", IMMUTABLE_PLAN),
          owns("LBJ-storage-wal-record-type", IMMUTABLE_PLAN),
          owns("LBJ-storage-wal-record", IMMUTABLE_PLAN),
          owns("LBJ-common-serialized-logical-type", IMMUTABLE_PLAN),
          owns("LBJ-storage-serialized-value-vector", IMMUTABLE_PLAN),
          owns("LBJ-storage-wal-replay-plan", IMMUTABLE_PLAN),
          owns("LBJ-storage-wal-inspector", EXECUTION_GLOBAL),
          owns("LBJ-storage-wal-replay", DURABLE),
          owns("LBJ-storage-write-path", DURABLE),
          owns("LBJ-tools-inspector", EXECUTION_GLOBAL),
          owns("LBJ-tools-wal-inspect", EXECUTION_GLOBAL),
          owns("LBJ-tools-shell", EXECUTION_GLOBAL),
          owns("LBJ-transaction-mvcc", EXECUTION_GLOBAL, DURABLE),
          owns("LBJ-transaction-snapshot", EXECUTION_GLOBAL),
          owns("LBJ-transaction-write-behavior", EXECUTION_GLOBAL, DURABLE));

  @Test
  void everyContractHasItsExactOwnershipClassification() {
    var registry = LadybugSupportRegistry.build();
    for (var entry : registry.entries()) {
      assertEquals(
          STATEFUL.getOrDefault(entry.diagnosticId(), Set.of()),
          entry.ownership(),
          entry.diagnosticId());
    }
    assertEquals(
        STATEFUL.keySet(),
        registry.entries().stream()
            .filter(entry -> !entry.ownership().isEmpty())
            .map(entry -> entry.diagnosticId())
            .collect(java.util.stream.Collectors.toSet()));
  }

  private static Map.Entry<String, Set<StateOwnership>> owns(
      String diagnosticId, StateOwnership... ownership) {
    return Map.entry(diagnosticId, Set.of(ownership));
  }
}
