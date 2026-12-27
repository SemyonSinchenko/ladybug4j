package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.OperatorInstruction;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** The aggregate state steps against exact 128-bit arithmetic. */
class AggregateDefinitionsTest {

  private static final BigInteger TWO_64 = BigInteger.ONE.shiftLeft(64);
  private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);
  private static final BigInteger INT128_MIN = BigInteger.ONE.shiftLeft(127).negate();
  private static final BigInteger INT128_MAX =
      BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);

  private static final long[] EDGES = {
    0, 1, -1, 2, Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE - 1, 0xFFFF_FFFFL, 1L << 32
  };
  private static final long[] MULTIPLICITIES = {0, 1, 2, 3, 1L << 32, Long.MAX_VALUE};

  @Test
  void signedAndUnsignedStepsEqualExactArithmetic() {
    Random random = new Random(136);
    for (int round = 0; round < 20_000; round++) {
      long sumLow = pick(random);
      long sumHigh = pick(random);
      long value = pick(random);
      long multiplicity = MULTIPLICITIES[random.nextInt(MULTIPLICITIES.length)];

      BigInteger signed =
          signed(sumLow, sumHigh).add(BigInteger.valueOf(value).multiply(unsigned(multiplicity)));
      long low = AggregateDefinitions.sumSignedLow(sumLow, sumHigh, value, multiplicity);
      long high = AggregateDefinitions.sumSignedHigh(sumLow, sumHigh, value, multiplicity);
      boolean signedFails = signed.compareTo(INT128_MIN) < 0 || signed.compareTo(INT128_MAX) > 0;
      assertEquals(
          signedFails,
          AggregateDefinitions.sumSignedOverflows(sumLow, sumHigh, value, multiplicity),
          "signed overflow");
      if (!signedFails) {
        assertEquals(signed, signed(low, high));
      }

      BigInteger uns =
          unsigned(sumLow, sumHigh).add(unsigned(value).multiply(unsigned(multiplicity)));
      low = AggregateDefinitions.sumUnsignedLow(sumLow, sumHigh, value, multiplicity);
      high = AggregateDefinitions.sumUnsignedHigh(sumLow, sumHigh, value, multiplicity);
      boolean unsignedFails = uns.compareTo(TWO_128) >= 0;
      assertEquals(
          unsignedFails,
          AggregateDefinitions.sumUnsignedOverflows(sumLow, sumHigh, value, multiplicity),
          "unsigned overflow");
      if (!unsignedFails) {
        assertEquals(uns, unsigned(low, high));
      }
    }
  }

  @Test
  void wideStepsEqualExactArithmetic() {
    Random random = new Random(1361);
    for (int round = 0; round < 20_000; round++) {
      long sumLow = pick(random);
      long sumHigh = pick(random);
      long valueLow = pick(random);
      long valueHigh = pick(random);
      long multiplicity = MULTIPLICITIES[random.nextInt(MULTIPLICITIES.length)];

      BigInteger product = signed(valueLow, valueHigh).multiply(unsigned(multiplicity));
      BigInteger signed = signed(sumLow, sumHigh).add(product);
      boolean signedFails =
          outsideInt128(product)
              || signed.compareTo(INT128_MIN) < 0
              || signed.compareTo(INT128_MAX) > 0;
      assertEquals(
          signedFails,
          AggregateDefinitions.sumInt128Overflows(
              sumLow, sumHigh, valueLow, valueHigh, multiplicity),
          "INT128 overflow");
      if (!signedFails) {
        assertEquals(
            signed,
            signed(
                AggregateDefinitions.sumInt128Low(
                    sumLow, sumHigh, valueLow, valueHigh, multiplicity),
                AggregateDefinitions.sumInt128High(
                    sumLow, sumHigh, valueLow, valueHigh, multiplicity)));
      }

      BigInteger unsignedProduct = unsigned(valueLow, valueHigh).multiply(unsigned(multiplicity));
      BigInteger uns = unsigned(sumLow, sumHigh).add(unsignedProduct);
      boolean unsignedFails =
          unsignedProduct.compareTo(TWO_128) >= 0 || uns.compareTo(TWO_128) >= 0;
      assertEquals(
          unsignedFails,
          AggregateDefinitions.sumUInt128Overflows(
              sumLow, sumHigh, valueLow, valueHigh, multiplicity),
          "UINT128 overflow");
      if (!unsignedFails) {
        assertEquals(
            uns,
            unsigned(
                AggregateDefinitions.sumUInt128Low(
                    sumLow, sumHigh, valueLow, valueHigh, multiplicity),
                AggregateDefinitions.sumUInt128High(
                    sumLow, sumHigh, valueLow, valueHigh, multiplicity)));
      }
    }
  }

  @Test
  void countStepsOverflowOutsideTheSigned64BitRange() {
    assertEquals(5, AggregateDefinitions.addCount(2, 3));
    assertFalse(AggregateDefinitions.addCountOverflows(2, 3));
    assertTrue(AggregateDefinitions.addCountOverflows(Long.MAX_VALUE, 1));
    assertEquals(12, AggregateDefinitions.multiplyCount(4, 3));
    assertFalse(AggregateDefinitions.multiplyCountOverflows(4, 3));
    assertTrue(AggregateDefinitions.multiplyCountOverflows(1L << 62, 2));
    assertTrue(AggregateDefinitions.multiplyCountOverflows(1L << 32, 1L << 32));
  }

  /** Spec scenario "Overflow test": the step past the largest INT128 is an overflow. */
  @Test
  void anInt64StepPastTheLargestInt128Overflows() {
    assertTrue(AggregateDefinitions.sumSignedOverflows(-1L, Long.MAX_VALUE, 1, 1));
    assertFalse(AggregateDefinitions.sumSignedOverflows(-2L, Long.MAX_VALUE, 1, 1));
    assertTrue(AggregateDefinitions.sumUnsignedOverflows(-1L, -1L, 1, 1));
  }

  @Test
  void compensatedStepKeepsWhatAPlainSumLoses() {
    double sum = 0;
    double compensation = 0;
    for (double term : new double[] {1e16, 1, -1e16, 1}) {
      double next = AggregateDefinitions.compensatedSum(sum, compensation, term);
      compensation = AggregateDefinitions.compensatedCompensation(sum, compensation, term);
      sum = next;
    }
    assertEquals(2.0, AggregateDefinitions.compensatedValue(sum, compensation));
    assertEquals(
        Double.doubleToRawLongBits(0.1 + 0.2),
        Double.doubleToRawLongBits(AggregateDefinitions.compensatedSum(0.1, 0, 0.2)));
  }

  @Test
  void compensationStopsAtAnInfiniteOrNaNSum() {
    double huge = Double.MAX_VALUE;
    double sum = AggregateDefinitions.compensatedSum(huge, 0, huge);
    double compensation = AggregateDefinitions.compensatedCompensation(huge, 0, huge);
    assertEquals(
        Double.POSITIVE_INFINITY, AggregateDefinitions.compensatedValue(sum, compensation));
    assertEquals(0.0, compensation);
    assertTrue(
        Double.isNaN(
            AggregateDefinitions.compensatedValue(
                AggregateDefinitions.compensatedSum(Double.NaN, 0, 1),
                AggregateDefinitions.compensatedCompensation(Double.NaN, 0, 1))));
  }

  /** Spec scenario "Step bodies are extracted". */
  @Test
  void everyStepBodyIsExtracted() {
    for (String method :
        List.of(
            "addCount",
            "addCountOverflows",
            "multiplyCount",
            "multiplyCountOverflows",
            "sumSignedLow",
            "sumSignedHigh",
            "sumSignedOverflows",
            "sumUnsignedLow",
            "sumUnsignedHigh",
            "sumUnsignedOverflows",
            "sumInt128Low",
            "sumInt128High",
            "sumInt128Overflows",
            "sumUInt128Low",
            "sumUInt128High",
            "sumUInt128Overflows",
            "compensatedSum",
            "compensatedCompensation",
            "compensatedValue")) {
      assertNotNull(KernelBodies.body("AggregateDefinitions", method), method);
    }
  }

  /**
   * Spec scenario "Both paths call the step": the aggregate package adds into no count or sum state
   * by itself - no 128-bit add of its own and no floating add - and its update code calls every
   * step.
   */
  @Test
  void theAggregatePackageAddsOnlyThroughTheSteps() throws IOException {
    List<String> violations = new ArrayList<>();
    List<String> called = new ArrayList<>();
    for (String name :
        List.of("AggregateFunction", "AggregateEntries", "CountInputs", "AggregateKind")) {
      ClassModel model = model("io/github/semyonsinchenko/ladybug4j/function/aggregate/" + name);
      for (MethodModel method : model.methods()) {
        method
            .code()
            .ifPresent(
                code -> {
                  for (CodeElement element : code) {
                    if (element instanceof InvokeInstruction invoke) {
                      String owner = invoke.owner().asInternalName();
                      String target = invoke.name().stringValue();
                      if (owner.endsWith("/Int128Math")
                          && (target.startsWith("add") || target.contains("AddOverflows"))) {
                        violations.add(name + "." + method.methodName() + " calls " + target);
                      }
                      if (owner.endsWith("/AggregateDefinitions")) {
                        called.add(target);
                      }
                    }
                    if (element instanceof OperatorInstruction operator
                        && (operator.opcode() == Opcode.DADD || operator.opcode() == Opcode.FADD)) {
                      violations.add(name + "." + method.methodName() + " adds floating values");
                    }
                  }
                });
      }
    }
    assertEquals(List.of(), violations);
    for (String step :
        List.of(
            "addCount",
            "addCountOverflows",
            "multiplyCountOverflows",
            "sumSignedHigh",
            "sumSignedOverflows",
            "sumUnsignedOverflows",
            "sumInt128Overflows",
            "sumUInt128Overflows",
            "compensatedSum",
            "compensatedCompensation")) {
      assertTrue(called.contains(step), step + " is not called");
    }
  }

  private static ClassModel model(String internalName) throws IOException {
    try (InputStream in =
        AggregateDefinitionsTest.class
            .getClassLoader()
            .getResourceAsStream(internalName + ".class")) {
      assertNotNull(in, internalName);
      return ClassFile.of().parse(in.readAllBytes());
    }
  }

  private static long pick(Random random) {
    return random.nextInt(3) == 0 ? EDGES[random.nextInt(EDGES.length)] : random.nextLong();
  }

  private static boolean outsideInt128(BigInteger value) {
    return value.compareTo(INT128_MIN) < 0 || value.compareTo(INT128_MAX) > 0;
  }

  private static BigInteger unsigned(long value) {
    BigInteger result = BigInteger.valueOf(value);
    return value < 0 ? result.add(TWO_64) : result;
  }

  private static BigInteger unsigned(long low, long high) {
    return unsigned(high).shiftLeft(64).add(unsigned(low));
  }

  private static BigInteger signed(long low, long high) {
    return BigInteger.valueOf(high).shiftLeft(64).add(unsigned(low));
  }
}
