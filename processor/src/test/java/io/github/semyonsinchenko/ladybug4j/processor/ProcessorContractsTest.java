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

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "processor",
        getClass().getClassLoader(),
        ProcessorContracts.all(),
        // The region harness test fixture shares the package only to build operators and workers.
        java.util.Set.of(ProcessorContracts.class, RegionHarness.class, CollectedTables.class),
        "io.github.semyonsinchenko.ladybug4j.processor");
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
