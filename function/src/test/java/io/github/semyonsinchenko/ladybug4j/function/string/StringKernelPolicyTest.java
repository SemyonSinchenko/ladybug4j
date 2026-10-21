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
        "test-vector-row");
  }
}
