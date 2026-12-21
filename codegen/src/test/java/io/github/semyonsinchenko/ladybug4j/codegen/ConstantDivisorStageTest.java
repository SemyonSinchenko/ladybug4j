package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.lang.classfile.ClassFile;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The kernel-emitter scenario "Constant divisors use their reciprocal": a signed division or
 * remainder whose divisor is a stage constant calls the definition's {@code ByMagic} overload with
 * the reciprocal the constants hold; a column divisor and an unsigned division keep the plain
 * overload.
 */
class ConstantDivisorStageTest {

  private static List<String> invoked(ExpressionStageRegion region) {
    return ClassShapes.invoked(ClassShapes.bytes(region));
  }

  private static ExpressionStageRegion remainderBelow(
      LogicalTypeId type, Object divisor, Object bound) {
    return region(
        filter(
            1,
            call(
                "LESS_THAN",
                call("%", ref(type, 0, 0), literal(type, divisor)),
                literal(type, bound)),
            0));
  }

  @Test
  void aConstantSignedDivisorCallsTheReciprocalOverload() {
    List<String> int64 = invoked(remainderBelow(LogicalTypeId.INT64, 97L, 10L));
    assertTrue(int64.contains("ArithmeticDefinitions.moduloByMagic"), int64.toString());
    assertTrue(int64.contains("StageConstants.divisorMagicAt"), int64.toString());
    assertFalse(int64.contains("ArithmeticDefinitions.modulo"), int64.toString());
    List<String> int32 = invoked(remainderBelow(LogicalTypeId.INT32, 7, 3));
    assertTrue(int32.contains("ArithmeticDefinitions.moduloInt32ByMagic"), int32.toString());
    List<String> divide =
        invoked(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        call(
                            "/",
                            ref(LogicalTypeId.INT64, 0, 0),
                            literal(LogicalTypeId.INT64, -1_000_000_007L)),
                        literal(LogicalTypeId.INT64, 0L)),
                    0)));
    assertTrue(divide.contains("ArithmeticDefinitions.divideByMagic"), divide.toString());
  }

  @Test
  void aColumnDivisorAndAnUnsignedDivisorKeepThePlainOverload() {
    List<String> column =
        invoked(
            region(
                filter(
                    1,
                    call(
                        "LESS_THAN",
                        call("%", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 1)),
                        literal(LogicalTypeId.INT64, 10L)),
                    0)));
    assertTrue(column.contains("ArithmeticDefinitions.modulo"), column.toString());
    assertFalse(column.contains("ArithmeticDefinitions.moduloByMagic"), column.toString());
    List<String> unsigned = invoked(remainderBelow(LogicalTypeId.UINT64, 97L, 10L));
    assertFalse(unsigned.stream().anyMatch(name -> name.endsWith("ByMagic")), unsigned.toString());
  }

  @Test
  void eachMethodLoadsTheReciprocalOnceBeforeItsLoops() {
    byte[] bytes = ClassShapes.bytes(remainderBelow(LogicalTypeId.INT64, 97L, 10L));
    int methodsCallingTheOverload = 0;
    for (MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty()) {
        continue;
      }
      int magicLoads = 0;
      int overloadCalls = 0;
      for (var element : method.code().get()) {
        if (element instanceof InvokeInstruction invoke) {
          String name = invoke.name().stringValue();
          magicLoads += name.equals("divisorMagicAt") ? 1 : 0;
          overloadCalls += name.equals("moduloByMagic") ? 1 : 0;
        }
      }
      if (overloadCalls > 0) {
        methodsCallingTheOverload++;
        assertEquals(1, magicLoads, method.methodName().stringValue());
      }
    }
    assertTrue(methodsCallingTheOverload > 0);
  }
}
