package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCodes;
import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class ProcessorContractsTest {

  /**
   * Types outside the support catalog: the test fixtures that share the package, and the internal
   * types the split into sub-packages made public so sibling packages can reach them. Under the
   * module system none of them is exported outside the engine.
   */
  private static java.util.Set<Class<?>> excluded() {
    java.util.Set<Class<?>> types = new java.util.HashSet<>();
    types.add(ProcessorContracts.class);
    types.add(RegionHarness.class);
    types.add(ResultBatches.class);
    types.add(TextResultFormat.class);
    types.add(ProcessorPackages.class);
    for (String name : INTERNAL) {
      try {
        types.add(ProcessorPackages.contractClass(name));
      } catch (ClassNotFoundException missing) {
        throw new AssertionError(missing);
      }
    }
    return types;
  }

  private static final java.util.List<String> INTERNAL =
      java.util.List.of(
          "AccumulateConsumer",
          "AccumulateRun",
          "AccumulatedTables",
          "AggregateMerge",
          "AggregateSpec",
          "BoundedJobJoin",
          "Cleanup",
          "CountChainRuntime",
          "FactorizedTable",
          "HashAggregate",
          "HashAggregateScan",
          "HashJoinBuild",
          "HashJoinProbe",
          "HashTableConsumer",
          "HashTableRun",
          "IdListSort",
          "IterativeSink",
          "KeyDomainHandles",
          "LevelRunner",
          "MaskBindings",
          "MorselTracker",
          "NodeScanMorsels",
          "OperatorSpill",
          "OperatorStageTap",
          "OrderByScan",
          "OrderBySink",
          "OrderKeys",
          "PartitionStrings",
          "PassFilter",
          "PredicateEdgeStep",
          "ProbePasses",
          "ResultHandOff",
          "RowBuffer",
          "RowBufferSource",
          "ScanPredicateFilter",
          "ScanPredicates",
          "SelectionEdits",
          "SimpleAggregate",
          "SimpleAggregateScan",
          "SortRun",
          "SpillRunEvent",
          "StreamingState",
          "StreamingTask",
          "TableColumnGather",
          "TopKBoundary",
          "VectorLayouts");

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "processor",
        getClass().getClassLoader(),
        ProcessorContracts.all(),
        // The region harness test fixture shares the package only to build operators and workers.
        excluded(),
        ProcessorPackages.ALL.toArray(String[]::new));
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(ProcessorContracts.all());
    assertEquals(ProcessorContracts.all().size(), registry.size());
  }

  @Test
  void physicalOperatorKindsDeclareExactlyTheNamedVocabulary() {
    String[] declared =
        Arrays.stream(PhysicalOperatorKind.values()).map(Enum::name).toArray(String[]::new);
    assertArrayEquals(
        new String[] {
          "CSR_EXPANSION", "INDEX_LOOKUP", "HASH", "AGGREGATE", "SORT", "STORAGE_ACCESS"
        },
        declared);
    for (String name : declared) {
      assertFalse(name.contains("GENERATED"), name);
      assertFalse(name.contains("COMPILED"), name);
    }
  }

  @Test
  void physicalOperatorKindsUseExplicitStableCodes() {
    assertEquals(
        PhysicalOperatorKind.CSR_EXPANSION, StableCodes.byCode(PhysicalOperatorKind.class, 10));
    assertEquals(
        PhysicalOperatorKind.INDEX_LOOKUP, StableCodes.byCode(PhysicalOperatorKind.class, 20));
    assertEquals(PhysicalOperatorKind.HASH, StableCodes.byCode(PhysicalOperatorKind.class, 30));
    assertEquals(
        PhysicalOperatorKind.AGGREGATE, StableCodes.byCode(PhysicalOperatorKind.class, 40));
    assertEquals(PhysicalOperatorKind.SORT, StableCodes.byCode(PhysicalOperatorKind.class, 50));
    assertEquals(
        PhysicalOperatorKind.STORAGE_ACCESS, StableCodes.byCode(PhysicalOperatorKind.class, 60));
  }
}
