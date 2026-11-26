package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** The fixed-point text of {@link NativeValueText}, without a database. */
class NativeValueTextFixedTest {

  /** Native {@code std::to_string(double)} text, which {@code String.format("%f")} misses. */
  @Test
  void floatingPointTextIsTheExactPrintfForm() {
    double[] values = {
      5e-7, 1e23, -4e-7, -0.0, 0.0, 2.5e-6, 0.0000015, Double.MAX_VALUE, Double.MIN_VALUE, 1.5
    };
    String[] expected = {
      "0.000000",
      "99999999999999991611392.000000",
      "-0.000000",
      "-0.000000",
      "0.000000",
      "0.000003",
      "0.000002",
      new java.math.BigDecimal(Double.MAX_VALUE).toPlainString() + ".000000",
      "0.000000",
      "1.500000"
    };
    for (int i = 0; i < values.length; i++) {
      StringBuilder out = new StringBuilder();
      NativeValueText.appendFixed(out, values[i]);
      assertEquals(expected[i], out.toString(), Double.toString(values[i]));
    }
    double negativeNan = Double.longBitsToDouble(0xfff8000000000000L);
    StringBuilder out = new StringBuilder();
    NativeValueText.appendFixed(out, Double.NaN);
    out.append(' ');
    NativeValueText.appendFixed(out, negativeNan);
    out.append(' ');
    NativeValueText.appendFixed(out, Double.POSITIVE_INFINITY);
    out.append(' ');
    NativeValueText.appendFixed(out, Double.NEGATIVE_INFINITY);
    out.append(' ');
    NativeValueText.appendFixed(out, 16777217f);
    assertEquals("nan -nan inf -inf 16777216.000000", out.toString());
  }
}
