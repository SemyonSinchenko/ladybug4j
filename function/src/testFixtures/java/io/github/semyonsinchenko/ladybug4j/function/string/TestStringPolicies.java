package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;

/** String-kernel policies for tests that need the vector path chosen. */
public final class TestStringPolicies {

  private TestStringPolicies() {}

  /**
   * A policy measured on {@code machine} whose one row sends every {@code operation} over an {@code
   * ALL} selection to the vector path, as a margin-qualified measurement would.
   */
  public static StringKernelPolicy vectorFor(
      StringKernelPolicy.MachineFacts machine, StringKernelPolicy.Operation operation) {
    return StringKernelPolicy.measuredForTests(
        machine,
        new StringKernelPolicy.MatrixRow(
            operation,
            0,
            Integer.MAX_VALUE,
            0,
            Integer.MAX_VALUE,
            SelectionForm.ALL,
            0,
            100,
            0,
            100,
            50.0,
            StringKernelPolicy.MINIMUM_MARGIN_PERCENT,
            StringKernelPolicy.Path.VECTOR,
            "test-vector",
            "test row"));
  }
}
