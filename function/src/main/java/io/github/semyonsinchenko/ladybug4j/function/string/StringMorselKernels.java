package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.WritableRegion;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.function.BooleanSupplier;

/** One-morsel selection/validity adapter around the byte string kernels. */
public final class StringMorselKernels {
  /** Evaluation-local facts keyed by vector and explicit batch generation. */
  public static final class EncodingFacts {
    private record Cached(long generation, StringEncodingFact fact) {}

    private ValueVector vector;
    private Cached cached;

    public StringEncodingFact fact(ValueVector vector, long batchGeneration) {
      if (this.vector != vector || cached == null || cached.generation() != batchGeneration) {
        StringEncodingFact fact = confirmWholeVector(vector);
        this.vector = vector;
        cached = new Cached(batchGeneration, fact);
      }
      return cached.fact();
    }

    public int size() {
      return cached == null ? 0 : 1;
    }
  }

  /**
   * All borrowed inputs and caller-owned output for one publishable morsel. {@code output} must be
   * an unsliced nullable Boolean vector whose logical window starts at base 0.
   */
  public record Morsel(
      ValueVector input,
      SelectionVector selection,
      Utf8Constant constant,
      StringKernelPolicy.Operation operation,
      StringKernelPolicy policy,
      StringKernelPolicy.MachineFacts machine,
      EncodingFacts facts,
      long batchGeneration,
      ValueVector output,
      StringKernelMetrics metrics) {}

  private StringMorselKernels() {}

  /**
   * Evaluates complete morsels and invokes {@code publish} only after each complete output. A
   * cancellation observed between morsels stops before the next invocation.
   */
  public static int evaluateMorsels(
      List<Morsel> morsels,
      BooleanSupplier cancelled,
      java.util.function.Consumer<Morsel> publish) {
    if (morsels == null || cancelled == null || publish == null) {
      throw new IllegalArgumentException("morsel driver arguments must be non-null");
    }
    int published = 0;
    for (Morsel morsel : morsels) {
      if (cancelled.getAsBoolean()) break;
      evaluate(morsel);
      publish.accept(morsel);
      published++;
    }
    return published;
  }

  /**
   * Writes ordered selected results into caller-owned nullable Boolean output.
   *
   * @throws IllegalArgumentException if the output window does not start at base 0
   */
  public static void evaluate(Morsel morsel) {
    rejectNonZeroBase(morsel);
    try {
      if (morsel == null) throw new IllegalArgumentException("morsel");
      ValueVector input = morsel.input();
      SelectionVector selection = morsel.selection();
      Utf8Constant constant = morsel.constant();
      StringKernelPolicy.Operation operation = morsel.operation();
      StringKernelPolicy policy = morsel.policy();
      EncodingFacts facts = morsel.facts();
      StringKernelMetrics metrics = morsel.metrics();
      ValueVector output = morsel.output();
      requireArguments(
          input, selection, constant, operation, policy, morsel.machine(), facts, output, metrics);

      int selectedCount = Math.toIntExact(selection.selectedCount());
      int maximumLength = 0;
      int nulls = 0;
      for (int row = selection.nextPosition(0); row >= 0; row = selection.nextPosition(row + 1)) {
        if (input.isNull(row)) nulls++;
        else maximumLength = Math.max(maximumLength, input.utf8Length(row));
      }
      int selectedPercent = input.count() == 0 ? 100 : (int) (selectedCount * 100L / input.count());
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
          policy.decide(
              morsel.machine(),
              shape,
              facts.fact(input, morsel.batchGeneration()),
              constant.encodingFact());
      metrics.recordDecision(decision.reason() + " [" + decision.matrixRow() + "]");

      MemorySegment constantBytes = constant.bytes();
      // Pass the column data segment plus row offsets; no per-row MemorySegment slice.
      MemorySegment inputData = input.dataSnapshot();
      int outputRow = 0;
      try (WritableRegion writes = output.openWrite(0, selectedCount)) {
        output.setBaseAndCount(0, selectedCount);
        for (int row = selection.nextPosition(0); row >= 0; row = selection.nextPosition(row + 1)) {
          writes.checkWrite(outputRow);
          if (input.isNull(row)) {
            output.setNull(outputRow++);
            continue;
          }
          long byteOffset = input.utf8Offset(row);
          int byteLength = input.utf8Length(row);
          boolean vector = decision.path() == StringKernelPolicy.Path.VECTOR;
          boolean value =
              switch (operation) {
                case EQUALS ->
                    vector
                        ? AsciiVectorKernels.equals(
                            inputData,
                            byteOffset,
                            byteLength,
                            constantBytes,
                            0,
                            constant.length(),
                            metrics)
                        : StringKernels.equals(
                            inputData,
                            byteOffset,
                            byteLength,
                            constantBytes,
                            0,
                            constant.length(),
                            metrics);
                case CONTAINS ->
                    vector
                        ? AsciiVectorKernels.contains(
                            inputData,
                            byteOffset,
                            byteLength,
                            constantBytes,
                            0,
                            constant.length(),
                            metrics)
                        : StringKernels.contains(
                            inputData,
                            byteOffset,
                            byteLength,
                            constantBytes,
                            0,
                            constant.length(),
                            metrics);
              };
          output.setBoolean(outputRow, value);
          output.setNonNull(outputRow);
          if (vector) metrics.recordVectorRow();
          else metrics.recordScalarRow();
          outputRow++;
        }
        output.clearPublicationTail();
      }
    } catch (RuntimeException | Error failure) {
      if (morsel != null && morsel.output() != null && !morsel.output().isClosed()) {
        morsel.output().setBaseAndCount(0, 0);
      }
      throw failure;
    }
  }

  private static void rejectNonZeroBase(Morsel morsel) {
    if (morsel == null || morsel.output() == null) {
      return;
    }
    if (morsel.output().base() != 0) {
      throw new IllegalArgumentException("morsel output must be an unsliced vector at base 0");
    }
  }

  private static StringEncodingFact confirmWholeVector(ValueVector vector) {
    requireUtf8(vector);
    MemorySegment data = vector.dataSnapshot();
    for (int row = 0; row < vector.count(); row++) {
      if (vector.isNull(row)) continue;
      if (AsciiVectorKernels.confirmEncoding(data, vector.utf8Offset(row), vector.utf8Length(row))
          != StringEncodingFact.ASCII) return StringEncodingFact.VALID_UTF8_NON_ASCII;
    }
    return StringEncodingFact.ASCII;
  }

  private static void requireArguments(
      ValueVector input,
      SelectionVector selection,
      Utf8Constant constant,
      StringKernelPolicy.Operation operation,
      StringKernelPolicy policy,
      StringKernelPolicy.MachineFacts machine,
      EncodingFacts facts,
      ValueVector output,
      StringKernelMetrics metrics) {
    if (input == null
        || selection == null
        || constant == null
        || operation == null
        || policy == null
        || machine == null
        || facts == null
        || output == null
        || metrics == null) {
      throw new IllegalArgumentException("morsel kernel arguments must be non-null");
    }
    requireUtf8(input);
    if (output.layout().form() != VectorLayout.Form.BOOLEAN || !output.layout().nullable()) {
      throw new IllegalArgumentException("morsel output must be a nullable Boolean vector");
    }
    if (selection.domainCount() != input.count()) {
      throw new IllegalArgumentException(
          "selection domain "
              + selection.domainCount()
              + " must equal input count "
              + input.count());
    }
    if (selection.selectedCount() > output.capacity()) {
      throw new IllegalArgumentException("selected rows exceed output capacity");
    }
  }

  private static void requireUtf8(ValueVector vector) {
    if (vector.layout().form() != VectorLayout.Form.UTF8) {
      throw new IllegalArgumentException("string morsel kernel requires a UTF8 vector");
    }
  }
}
