package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** {@code FLOAT} and {@code DOUBLE} in generated stages (change 122, design D5). */
class FloatingStageTest {

  private static ExpressionStageRegion lessThan(LogicalTypeId type, Object constant) {
    ExpressionDescription.Function comparison =
        call("LESS_THAN", ref(type, 0, 0), literal(type, constant));
    return region(filter(1, comparison, 0));
  }

  /** The column type is part of the key: a FLOAT and a DOUBLE filter are different stages. */
  @Test
  void theFloatingTypeSeparatesCacheKeys() {
    CodegenOptions options = CodegenOptions.defaults();
    StageCacheKey floatKey =
        StageCacheKey.of(StageIRBuilder.build(lessThan(LogicalTypeId.FLOAT, 0.5f)), options);
    StageCacheKey doubleKey =
        StageCacheKey.of(StageIRBuilder.build(lessThan(LogicalTypeId.DOUBLE, 0.5)), options);
    assertNotEquals(floatKey, doubleKey);
    assertNotEquals(floatKey.className(), doubleKey.className());
  }

  /** Constant slots keep a constant's exact bits: -0.0 and a NaN payload survive. */
  @Test
  void floatingConstantsKeepTheirBits() {
    double payload = Double.longBitsToDouble(0xfff8000000000123L);
    float floatPayload = Float.intBitsToFloat(0x7fc00042);
    StageConstants constants = new StageConstants(Arrays.asList(-0.0, payload, floatPayload, null));
    assertEquals(0x8000000000000000L, Double.doubleToRawLongBits(constants.doubleAt(0)));
    assertEquals(0xfff8000000000123L, Double.doubleToRawLongBits(constants.doubleAt(1)));
    assertEquals(0x7fc00042, Float.floatToRawIntBits(constants.floatAt(2)));
    assertEquals(false, constants.isValid(3));
    assertEquals(StageIR.SlotType.DOUBLE, StageIR.valueSlotType(PhysicalTypeId.DOUBLE));
    assertEquals(StageIR.SlotType.FLOAT, StageIR.valueSlotType(PhysicalTypeId.FLOAT));
  }

  /** A fused floating filter over NaN, signed zeros and infinities equals the scalar filter. */
  @Test
  void aFloatingFilterEqualsScalarOverSpecialValues() {
    for (LogicalTypeId type : List.of(LogicalTypeId.DOUBLE, LogicalTypeId.FLOAT)) {
      Object zero = type == LogicalTypeId.DOUBLE ? (Object) 0.0 : (Object) 0.0f;
      ExpressionStageRegion region = lessThan(type, zero);
      RegionCompilation compiled = TestStages.compile(region);
      List<RegionHarness.ChunkSpec> chunks =
          List.of(new RegionHarness.ChunkSpec(false, List.of(type), List.of(), false));
      RegionHarness.Spec spec =
          new RegionHarness.Spec(
              region,
              chunks,
              List.of(
                  TestStages.batch(new Random(122), chunks, 512, 3, SelectionForm.ALL, 100, 10)),
              List.of());
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
      RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
      assertNull(scalar.failure(), type.name());
      assertNull(generated.failure(), type.name());
      assertEquals(scalar.snapshots(), generated.snapshots(), type.name());
    }
  }
}
