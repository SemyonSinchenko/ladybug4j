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
  void machineMismatchUnknownAndIndexedReportScalarReasons() {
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
    assertTrue(
        policy
            .decide(
                StringKernelPolicy.BASELINE,
                indexed,
                StringEncodingFact.ASCII,
                StringEncodingFact.ASCII)
            .reason()
            .contains("indexed"));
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
  void everyRowTracesToTheSmokeMeasurementOrIsUnmeasured() {
    // The medians of the design's "Policy rows (D14)" table.
    java.util.Map<String, Double> designMedians =
        java.util.Map.of(
            "equals-h0-n1-all-null0", -220.0,
            "equals-h1-n2-all-null0", -27.9,
            "equals-h2-n2-all-null0", 54.3,
            "contains-h0-n1-all-null0", -158.0,
            "contains-h1-n1-all-null0", -14.9,
            "contains-h1-n2-all-null0", -135.0,
            "contains-h2-n1-all-null0", -5.1,
            "contains-h2-n2-all-null0", -88.1);
    StringKernelPolicy policy = new StringKernelPolicy();
    int measured = 0;
    for (StringKernelPolicy.MatrixRow row : policy.matrix()) {
      assertEquals(StringKernelPolicy.Path.SCALAR, row.path(), row.id());
      if (row.id().endsWith("-unmeasured")) {
        assertEquals("not measured", row.note());
      } else {
        assertTrue(row.id().endsWith("-smoke-20261026"), row.id());
        assertTrue(row.note().startsWith("jmh smoke"), row.note());
        assertEquals(SelectionForm.ALL, row.selectionForm());
        assertEquals(0, row.maximumNullPercent());
        String bucket = row.id().substring(0, row.id().length() - "-smoke-20261026".length());
        assertTrue(designMedians.containsKey(bucket), row.id());
        assertEquals(designMedians.get(bucket), row.medianImprovementPercent(), 0.0, row.id());
        measured++;
      }
    }
    assertEquals(8, measured);
  }

  @Test
  void measuredRowsReportTheirMeasurementInTheScalarReason() {
    StringKernelPolicy policy = new StringKernelPolicy();
    var pinned =
        policy.decide(
            StringKernelPolicy.BASELINE,
            new StringKernelPolicy.Shape(
                StringKernelPolicy.Operation.EQUALS, 100, 100, SelectionForm.ALL, 100, 0),
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII);
    assertEquals(StringKernelPolicy.Path.SCALAR, pinned.path());
    assertEquals("equals-h2-n2-all-null0-smoke-20261026", pinned.matrixRow());
    assertTrue(pinned.reason().contains("pinned to scalar"), pinned.reason());
    assertTrue(pinned.reason().contains("allocates per row"), pinned.reason());
    var slower =
        policy.decide(
            StringKernelPolicy.BASELINE,
            new StringKernelPolicy.Shape(
                StringKernelPolicy.Operation.CONTAINS, 128, 3, SelectionForm.ALL, 100, 0),
            StringEncodingFact.ASCII,
            StringEncodingFact.ASCII);
    assertEquals(StringKernelPolicy.Path.SCALAR, slower.path());
    assertEquals("contains-h2-n1-all-null0-smoke-20261026", slower.matrixRow());
    assertTrue(slower.reason().contains("did not meet the required margin"), slower.reason());
    assertTrue(slower.reason().contains("jmh smoke: haystack 128, needle 3"), slower.reason());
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
