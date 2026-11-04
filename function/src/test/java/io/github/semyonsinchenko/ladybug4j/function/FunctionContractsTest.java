package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCodes;
import io.github.semyonsinchenko.ladybug4j.common.support.ContractCoverage;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import org.junit.jupiter.api.Test;

class FunctionContractsTest {

  @Test
  void everyPublicContractTypeHasExactlyOneSupportEntry() {
    ContractCoverage.checkPackages(
        "function",
        getClass().getClassLoader(),
        FunctionContracts.all(),
        // The string-policy test fixture shares the package only to reach its test seam.
        java.util.Set.of(
            FunctionContracts.class,
            io.github.semyonsinchenko.ladybug4j.function.string.TestStringPolicies.class),
        // The key hash and key equality contracts are kernel definitions, inlined by generated
        // stages; the kernel package holds definitions, not public support-contract types.
        java.util.Set.of("HashDefinitions", "ComparisonDefinitions"),
        "io.github.semyonsinchenko.ladybug4j.function",
        "io.github.semyonsinchenko.ladybug4j.function.string",
        "io.github.semyonsinchenko.ladybug4j.function.scalar",
        "io.github.semyonsinchenko.ladybug4j.function.hash",
        "io.github.semyonsinchenko.ladybug4j.function.aggregate");
  }

  @Test
  void catalogAssemblesIntoAValidRegistry() {
    SupportRegistry registry = SupportRegistry.of(FunctionContracts.all());
    assertEquals(FunctionContracts.all().size(), registry.size());
  }

  @Test
  void functionKindsUseExplicitStableCodesDistinctFromOrdinals() {
    assertEquals(10, FunctionKind.SCALAR.stableCode());
    assertEquals(0, FunctionKind.SCALAR.ordinal());
    assertEquals(20, FunctionKind.AGGREGATE.stableCode());
    assertEquals(30, FunctionKind.TABLE.stableCode());
    assertEquals(2, FunctionKind.TABLE.ordinal());
    assertEquals(40, FunctionKind.REWRITE.stableCode());
    assertEquals(3, FunctionKind.REWRITE.ordinal());
    assertEquals(FunctionKind.AGGREGATE, StableCodes.byCode(FunctionKind.class, 20));
    assertEquals(FunctionKind.REWRITE, StableCodes.byCode(FunctionKind.class, 40));
  }
}
