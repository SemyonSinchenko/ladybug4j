package io.github.semyonsinchenko.ladybug4j.function.string;

import static org.junit.jupiter.api.Assertions.*;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import org.junit.jupiter.api.Test;

class StringKernelPolicyTest {
  @Test
  void checkedInMatrixIsBucketedConservativeAndDeterministic() {
    StringKernelPolicy policy = new StringKernelPolicy();
    assertTrue(policy.matrix().size() > 2);
    StringKernelPolicy.Shape shape =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.EQUALS, 80, 3, SelectionForm.ALL, 100, 0);
    var one =
        policy.decide(
            StringKernelPolicy.BASELINE, shape, StringEncodingFact.ASCII, StringEncodingFact.ASCII);
    assertEquals(
        one,
        policy.decide(
            StringKernelPolicy.BASELINE,
            shape,
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII));
    assertEquals(StringKernelPolicy.Path.SCALAR, one.path());
    assertTrue(one.reason().contains("margin"));
    assertNotEquals("none", one.matrixRow());
  }

  @Test
  void machineMismatchAndUnknownReportScalarReasonsAndIndexedFollowsTheMatrix() {
    StringKernelPolicy policy = new StringKernelPolicy();
    var all =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.CONTAINS, 80, 3, SelectionForm.ALL, 100, 0);
    var mismatch = new StringKernelPolicy.MachineFacts("other", 25, 256);
    assertTrue(
        policy
            .decide(mismatch, all, StringEncodingFact.ASCII, StringEncodingFact.ASCII)
            .reason()
            .contains("machine"));
    assertTrue(
        policy
            .decide(
                StringKernelPolicy.BASELINE,
                all,
                StringEncodingFact.UNKNOWN,
                StringEncodingFact.ASCII)
            .reason()
            .contains("confirmed ASCII"));
    var indexed =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.CONTAINS, 80, 3, SelectionForm.INDEXED, 100, 0);
    var indexedDecision =
        policy.decide(
            StringKernelPolicy.BASELINE,
            indexed,
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII);
    assertEquals(StringKernelPolicy.Path.VECTOR, indexedDecision.path());
    assertEquals("contains-h2-n1-indexed-null0-grid-20261119", indexedDecision.matrixRow());
  }

  @Test
  void measuredTestRowSelectsVectorOnlyWhenMarginAndShapeMatch() {
    var row = vectorRow(StringKernelPolicy.Operation.EQUALS);
    var policy = StringKernelPolicy.measuredForTests(StringKernelPolicy.BASELINE, row);
    var shape =
        new StringKernelPolicy.Shape(
            StringKernelPolicy.Operation.EQUALS, 80, 3, SelectionForm.ALL, 100, 0);
    assertEquals(
        StringKernelPolicy.Path.VECTOR,
        policy
            .decide(
                StringKernelPolicy.BASELINE,
                shape,
                StringEncodingFact.ASCII,
                StringEncodingFact.ASCII)
            .path());
  }

  @Test
  void everyRowTracesToTheGridMeasurementOrNamesWhyItIsUnmeasured() {
    StringKernelPolicy policy = new StringKernelPolicy();
    int measured = 0;
    int vector = 0;
    for (StringKernelPolicy.MatrixRow row : policy.matrix()) {
      if (row.id().endsWith("-unmeasured")) {
        assertEquals(StringKernelPolicy.Path.SCALAR, row.path(), row.id());
        assertTrue(row.note().startsWith("not measured: "), row.note());
        continue;
      }
      assertTrue(row.id().endsWith("-grid-20261119"), row.id());
      assertTrue(row.note().startsWith("jmh grid: lengths "), row.note());
      measured++;
      // Design "Results": the vector path loses only on CONTAINS over values shorter than 16 bytes.
      boolean shortContains =
          row.operation() == StringKernelPolicy.Operation.CONTAINS
              && row.maximumHaystackLength() == 15;
      StringKernelPolicy.Path expected =
          shortContains ? StringKernelPolicy.Path.SCALAR : StringKernelPolicy.Path.VECTOR;
      assertEquals(expected, row.path(), row.id());
      if (row.path() == StringKernelPolicy.Path.VECTOR) {
        assertTrue(row.medianImprovementPercent() >= row.requiredMarginPercent(), row.id());
        vector++;
      }
    }
    // EQUALS h0-n1, h1-n2, h2-n2 and CONTAINS h0-n1, h1-n1, h1-n2, h2-n1, h2-n2, each over three
    // selection forms and two null buckets.
    assertEquals(48, measured);
    assertEquals(42, vector);
    assertEquals(2 * 3 * 3 * 3 * 2, policy.matrix().size());
  }

  @Test
  void measuredRowsReportTheirMeasurementInTheDecision() {
    StringKernelPolicy policy = new StringKernelPolicy();
    var enabled =
        policy.decide(
            StringKernelPolicy.BASELINE,
            new StringKernelPolicy.Shape(
                StringKernelPolicy.Operation.EQUALS, 100, 100, SelectionForm.BITMASK, 50, 10),
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII);
    assertEquals(StringKernelPolicy.Path.VECTOR, enabled.path());
    assertEquals("equals-h2-n2-bitmask-null1-grid-20261119", enabled.matrixRow());
    assertTrue(enabled.reason().contains("met the required margin"), enabled.reason());
    var slower =
        policy.decide(
            StringKernelPolicy.BASELINE,
            new StringKernelPolicy.Shape(
                StringKernelPolicy.Operation.CONTAINS, 8, 3, SelectionForm.ALL, 100, 0),
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII);
    assertEquals(StringKernelPolicy.Path.SCALAR, slower.path());
    assertEquals("contains-h0-n1-all-null0-grid-20261119", slower.matrixRow());
    assertTrue(slower.reason().contains("did not meet the required margin"), slower.reason());
    assertTrue(slower.reason().contains("jmh grid: lengths 8:3, 15:3, 15:8"), slower.reason());
    var laptop = new StringKernelPolicy.MachineFacts("x86_64-linux", 25, 256);
    assertTrue(
        policy
            .decide(
                laptop,
                new StringKernelPolicy.Shape(
                    StringKernelPolicy.Operation.EQUALS, 100, 100, SelectionForm.ALL, 100, 0),
                StringEncodingFact.ASCII,
                StringEncodingFact.ASCII)
            .reason()
            .contains("machine"));
  }

  static StringKernelPolicy.MatrixRow vectorRow(StringKernelPolicy.Operation operation) {
    return new StringKernelPolicy.MatrixRow(
        operation,
        0,
        Integer.MAX_VALUE,
        0,
        16,
        SelectionForm.ALL,
        100,
        100,
        0,
        100,
        20.0,
        10.0,
        StringKernelPolicy.Path.VECTOR,
        "test-vector-row",
        "test row");
  }
}
