package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Descriptor and overload records and their metadata enums. */
class FunctionMetadataTest {

  private static final List<Class<? extends Enum<?>>> ENUMS =
      List.of(
          NullRule.class,
          Determinism.class,
          SideEffect.class,
          ErrorBehavior.class,
          ScalarImplementation.class,
          VectorCapability.class,
          FunctionKind.class);

  @Test
  void stableCodesAreUniqueExplicitAndNamed() {
    for (Class<? extends Enum<?>> type : ENUMS) {
      Set<Integer> codes = new HashSet<>();
      boolean differsFromOrdinal = false;
      for (Enum<?> constant : type.getEnumConstants()) {
        StableCode code = (StableCode) constant;
        assertEquals(constant.name(), code.stableName(), type.getSimpleName());
        assertEquals(true, codes.add(code.stableCode()), type.getSimpleName() + " duplicate code");
        differsFromOrdinal |= code.stableCode() != constant.ordinal();
      }
      assertEquals(true, differsFromOrdinal, type.getSimpleName() + " codes must not be ordinals");
    }
  }

  @Test
  void overloadsAndDescriptorsAreImmutable() {
    List<LogicalTypeId> parameters = new ArrayList<>(List.of(LogicalTypeId.STRING));
    FunctionOverload overload =
        new FunctionOverload(
            "TO_DATE",
            parameters,
            LogicalTypeId.DATE,
            false,
            NullRule.PROPAGATE,
            Determinism.DETERMINISTIC,
            SideEffect.NONE,
            ErrorBehavior.CONVERSION,
            ScalarImplementation.TO_DATE,
            VectorCapability.SCALAR_ONLY,
            FunctionOverload.CODEGEN_ABI_VERSION);
    parameters.add(LogicalTypeId.INT64);
    assertEquals(List.of(LogicalTypeId.STRING), overload.parameterTypes());
    assertThrows(
        UnsupportedOperationException.class,
        () -> overload.parameterTypes().add(LogicalTypeId.BOOL));
    List<FunctionOverload> overloads = new ArrayList<>(List.of(overload));
    FunctionDescriptor descriptor =
        new FunctionDescriptor("TO_DATE", FunctionKind.SCALAR, overloads);
    overloads.clear();
    assertEquals(1, descriptor.overloads().size());
    assertThrows(UnsupportedOperationException.class, () -> descriptor.overloads().clear());
    assertThrows(
        IllegalArgumentException.class,
        () -> new FunctionDescriptor("to_date", FunctionKind.SCALAR, List.of(overload)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new FunctionDescriptor("TO_DATE", FunctionKind.SCALAR, List.of()));
    assertEquals("(STRING) -> DATE", overload.signature());
  }

  @Test
  void registriesBuildEqualIndependentInstances() {
    FunctionRegistry first = FunctionRegistry.builtIn();
    FunctionRegistry second = FunctionRegistry.builtIn();
    assertNotEquals(System.identityHashCode(first), System.identityHashCode(second));
    assertEquals(first.descriptors(), second.descriptors());
    assertEquals(first.version(), second.version());
  }
}
