package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.internal.StableCodes;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import org.junit.jupiter.api.Test;

class FunctionContractsTest {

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
