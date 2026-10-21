package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.lang.foreign.MemorySegment;
import java.util.IdentityHashMap;

/** One-morsel selection/validity adapter around the byte string kernels. */
public final class StringMorselKernels {
  public record Result(boolean[] values, boolean[] validity) {
    public Result {
      values = values.clone();
      validity = validity.clone();
      if (values.length != validity.length)
        throw new IllegalArgumentException("result lengths differ");
    }

    @Override
    public boolean[] values() {
      return values.clone();
    }

    @Override
    public boolean[] validity() {
      return validity.clone();
    }
  }

  /** Evaluation-local memoization; callers reuse it for repeated predicates over a chunk. */
  public static final class EncodingFacts {
    private final IdentityHashMap<ValueVector, StringEncodingFact> facts = new IdentityHashMap<>();

    public StringEncodingFact fact(ValueVector vector) {
      return facts.computeIfAbsent(vector, StringMorselKernels::confirmWholeVector);
    }

    public int size() {
      return facts.size();
    }
  }

  private StringMorselKernels() {}

  public static Result evaluate(
      ValueVector input,
      SelectionVector selection,
      Utf8Constant constant,
      StringKernelPolicy.Operation operation,
      StringKernelPolicy policy,
      EncodingFacts facts,
      StringKernelMetrics metrics) {
    requireArguments(input, selection, constant, operation, policy, facts, metrics);
    int selectedCount = Math.toIntExact(selection.selectedCount());
    int maximumLength = 0;
    int nulls = 0;
    for (int row = selection.nextPosition(0); row >= 0; row = selection.nextPosition(row + 1)) {
      if (input.isNull(row)) nulls++;
      else maximumLength = Math.max(maximumLength, input.utf8Length(row));
    }
    int selectedPercent =
        selection.domainCount() == 0 ? 100 : (int) (selectedCount * 100L / selection.domainCount());
    int nullPercent = selectedCount == 0 ? 0 : (int) (nulls * 100L / selectedCount);
    StringKernelPolicy.Shape shape =
        new StringKernelPolicy.Shape(
            operation,
            maximumLength,
            constant.length(),
            selection.form(),
            selectedPercent,
            nullPercent);
    StringKernelPolicy.Decision decision =
        policy.decide(shape, facts.fact(input), constant.encodingFact());
    metrics.recordDecision(decision.reason() + " [" + decision.matrixRow() + "]");

    boolean[] values = new boolean[selectedCount];
    boolean[] validity = new boolean[selectedCount];
    MemorySegment constantBytes = constant.bytes();
    int output = 0;
    for (int row = selection.nextPosition(0); row >= 0; row = selection.nextPosition(row + 1)) {
      if (!input.isNull(row)) {
        MemorySegment bytes = input.utf8Bytes(row);
        boolean vector = decision.path() == StringKernelPolicy.Path.VECTOR;
        values[output] =
            switch (operation) {
              case EQUALS ->
                  vector
                      ? AsciiVectorKernels.equals(
                          bytes,
                          0,
                          (int) bytes.byteSize(),
                          constantBytes,
                          0,
                          constant.length(),
                          metrics)
                      : StringKernels.equals(
                          bytes,
                          0,
                          (int) bytes.byteSize(),
                          constantBytes,
                          0,
                          constant.length(),
                          metrics);
              case CONTAINS ->
                  vector
                      ? AsciiVectorKernels.contains(
                          bytes,
                          0,
                          (int) bytes.byteSize(),
                          constantBytes,
                          0,
                          constant.length(),
                          metrics)
                      : StringKernels.contains(
                          bytes,
                          0,
                          (int) bytes.byteSize(),
                          constantBytes,
                          0,
                          constant.length(),
                          metrics);
            };
        validity[output] = true;
        if (vector) metrics.recordVectorRow();
        else metrics.recordScalarRow();
      }
      output++;
    }
    return new Result(values, validity);
  }

  private static StringEncodingFact confirmWholeVector(ValueVector vector) {
    requireUtf8(vector);
    boolean nonAscii = false;
    for (int row = 0; row < vector.count(); row++) {
      if (vector.isNull(row)) continue;
      MemorySegment bytes = vector.utf8Bytes(row);
      if (AsciiVectorKernels.confirmEncoding(bytes, 0, (int) bytes.byteSize())
          != StringEncodingFact.ASCII) nonAscii = true;
    }
    return nonAscii ? StringEncodingFact.VALID_UTF8_NON_ASCII : StringEncodingFact.ASCII;
  }

  private static void requireArguments(
      ValueVector input,
      SelectionVector selection,
      Utf8Constant constant,
      StringKernelPolicy.Operation operation,
      StringKernelPolicy policy,
      EncodingFacts facts,
      StringKernelMetrics metrics) {
    if (input == null
        || selection == null
        || constant == null
        || operation == null
        || policy == null
        || facts == null
        || metrics == null) {
      throw new IllegalArgumentException("morsel kernel arguments must be non-null");
    }
    requireUtf8(input);
    if (selection.domainCount() > input.capacity()) {
      throw new IllegalArgumentException("selection domain exceeds input capacity");
    }
  }

  private static void requireUtf8(ValueVector vector) {
    if (vector.layout().form() != VectorLayout.Form.UTF8) {
      throw new IllegalArgumentException("string morsel kernel requires a UTF8 vector");
    }
  }
}
