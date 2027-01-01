package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.function.DoubleBinaryOperator;
import org.junit.jupiter.api.Test;

/**
 * With two NaN operands of different signs, a floating definition returns native's NaN in every JIT
 * tier: {@code + - * /}, {@code ^} and a {@code SUM} step the left operand's, {@code ATAN2} the
 * right one's (glibc's {@code x + y} for {@code atan2(y, x)}), each quieted. The interpreter keeps
 * a commutative operation's right operand and C2 may reorder it, so each definition runs in a loop
 * long enough to be compiled, and every pass must give the same bits.
 */
class NanOperandRuleTest {

  private static final double NEGATIVE_NAN = Double.longBitsToDouble(0xfff8000000000000L);
  private static final double POSITIVE_NAN = Double.longBitsToDouble(0x7ff8000000000000L);
  private static final double SIGNALING_NAN = Double.longBitsToDouble(0x7ff0000000000001L);
  private static final int ROWS = 4096;
  private static final int PASSES = 400;

  @Test
  void leftNanWins() {
    assertRule("+", ArithmeticDefinitions::addDouble, true);
    assertRule("-", ArithmeticDefinitions::subtractDouble, true);
    assertRule("*", ArithmeticDefinitions::multiplyDouble, true);
    assertRule("/", ArithmeticDefinitions::divideDouble, true);
    assertRule("^", ArithmeticDefinitions::powerDouble, true);
    assertRule("sum", (sum, term) -> AggregateDefinitions.compensatedSum(sum, 0, term), true);
    assertRule(
        "float +",
        (left, right) -> ArithmeticDefinitions.addFloat((float) left, (float) right),
        true);
  }

  @Test
  void atan2TakesTheRightNan() {
    assertRule("atan2", MathDefinitions::atan2Double, false);
  }

  private static void assertRule(String name, DoubleBinaryOperator definition, boolean left) {
    double[] lefts = new double[ROWS];
    double[] rights = new double[ROWS];
    double[] values = {NEGATIVE_NAN, POSITIVE_NAN, SIGNALING_NAN, 1.5};
    for (int i = 0; i < ROWS; i++) {
      lefts[i] = values[i & 3];
      rights[i] = values[(i >> 2) & 3];
    }
    long[] out = new long[ROWS];
    for (int pass = 0; pass < PASSES; pass++) {
      for (int i = 0; i < ROWS; i++) {
        out[i] = Double.doubleToRawLongBits(definition.applyAsDouble(lefts[i], rights[i]));
      }
      for (int i = 0; i < 16; i++) {
        double l = lefts[i];
        double r = rights[i];
        if (l != l || r != r) {
          double expected = (left ? l != l : r != r) ? (left ? l : r) : (left ? r : l);
          long bits = Double.doubleToRawLongBits(expected) | 0x0008000000000000L;
          if (name.startsWith("float")) {
            bits = Double.doubleToRawLongBits((float) Double.longBitsToDouble(bits));
          }
          assertEquals(
              Long.toHexString(bits),
              Long.toHexString(out[i]),
              name
                  + "("
                  + Long.toHexString(Double.doubleToRawLongBits(l))
                  + ", "
                  + Long.toHexString(Double.doubleToRawLongBits(r))
                  + ") pass "
                  + pass);
        }
      }
    }
  }
}
