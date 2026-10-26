package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.WritableRegion;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Selection- and validity-aware byte string predicates over one morsel, in the input row domain.
 *
 * <p>{@link #project} writes each selected row's result at the same row of a Boolean output that
 * shares the input's selection; {@link #filter} refines the chunk's selection in place through its
 * {@link SelectionWriter}. Neither compacts: rows keep their positions, and a consumer that needs a
 * dense domain calls {@link io.github.semyonsinchenko.ladybug4j.common.vector.Compaction}
 * explicitly.
 *
 * <p>Dispatch is decided once per morsel from batch-level facts: the selection form and count, the
 * may-have-nulls flag with a word-at-a-time null count over the selected extent, the mean value
 * length over that extent from two offsets, and the producer-declared encoding fact of the input.
 * No pass over row bytes precedes evaluation; an {@link StringEncodingFact#UNKNOWN} input runs
 * scalar.
 */
public final class StringMorselKernels {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  /**
   * Reusable evaluation-local state for one predicate: the constant, operation, policy, machine
   * facts, metrics, and a selection cursor. One context serves every morsel of an evaluation on one
   * thread.
   */
  public static final class Context {
    private final Utf8Constant constant;
    private final StringKernelPolicy.Operation operation;
    private final StringKernelPolicy policy;
    private final StringKernelPolicy.MachineFacts machine;
    private final StringKernelMetrics metrics;
    private final SelectionCursor cursor = new SelectionCursor();

    public Context(
        Utf8Constant constant,
        StringKernelPolicy.Operation operation,
        StringKernelPolicy policy,
        StringKernelPolicy.MachineFacts machine,
        StringKernelMetrics metrics) {
      if (constant == null
          || operation == null
          || policy == null
          || machine == null
          || metrics == null) {
        throw new IllegalArgumentException("string kernel context arguments must be non-null");
      }
      this.constant = constant;
      this.operation = operation;
      this.policy = policy;
      this.machine = machine;
      this.metrics = metrics;
    }

    public StringKernelMetrics metrics() {
      return metrics;
    }
  }

  /**
   * One projection morsel for {@link #projectMorsels}: {@code selection} selects rows of {@code
   * input}'s window, {@code inputFact} is the producer-declared encoding of those rows, and {@code
   * output} receives the results at the same rows.
   */
  public record Morsel(
      Context context,
      ValueVector input,
      SelectionVector selection,
      StringEncodingFact inputFact,
      ValueVector output) {}

  private StringMorselKernels() {}

  /**
   * Projects complete morsels and invokes {@code publish} only after each complete output. A
   * cancellation observed between morsels stops before the next invocation.
   */
  public static int projectMorsels(
      List<Morsel> morsels, BooleanSupplier cancelled, Consumer<Morsel> publish) {
    if (morsels == null || cancelled == null || publish == null) {
      throw new IllegalArgumentException("morsel driver arguments must be non-null");
    }
    int published = 0;
    for (int i = 0; i < morsels.size(); i++) {
      if (cancelled.getAsBoolean()) {
        break;
      }
      Morsel morsel = morsels.get(i);
      project(
          morsel.context(),
          morsel.input(),
          morsel.selection(),
          morsel.inputFact(),
          morsel.output());
      publish.accept(morsel);
      published++;
    }
    return published;
  }

  /**
   * Evaluates the predicate for every row {@code selection} selects and writes the result at the
   * same row of {@code output}: a null input row yields a null output row. The output's window
   * becomes the input's row domain {@code [0, input.count())}, and {@code selection} must already
   * be the selection of the output's chunk, so the output publishes the input selection unchanged.
   * Unselected output rows are not written and stay logically invisible.
   *
   * @throws IllegalArgumentException if {@code output} is not an unsliced nullable Boolean vector
   *     at base 0 covering the input rows, its chunk does not carry {@code selection}, or the
   *     selection reaches past the input's rows; the output window is then empty
   */
  public static void project(
      Context context,
      ValueVector input,
      SelectionVector selection,
      StringEncodingFact inputFact,
      ValueVector output) {
    if (context == null || input == null || selection == null || inputFact == null) {
      throw new IllegalArgumentException("projection arguments must be non-null");
    }
    requireOutput(output);
    try {
      requireUtf8(input);
      if (output.capacity() < input.count()) {
        throw new IllegalArgumentException(
            "output capacity " + output.capacity() + " cannot hold " + input.count() + " rows");
      }
      if (output.state().selection() != selection) {
        throw new IllegalArgumentException(
            "the output's chunk must carry the projected selection, so the output publishes it");
      }
      VectorView in = input.view();
      requireSelectionInside(selection, in.count());
      StringKernelPolicy.Decision decision = decide(context, in, selection, inputFact);
      try (WritableRegion ignored = output.openWrite(0, in.count())) {
        VectorView out = output.openWriteView(0, in.count());
        boolean vector = decision.path() == StringKernelPolicy.Path.VECTOR;
        boolean nulls = in.mayHaveNulls();
        MemorySegment data = in.data();
        SelectionCursor cursor = context.cursor;
        cursor.reset(selection);
        long evaluated = 0;
        for (int row = cursor.next(); row >= 0; row = cursor.next()) {
          if (nulls && !in.isValid(row)) {
            out.setNull(row);
            continue;
          }
          out.setBoolean(row, evaluate(context, vector, data, in.utf8Start(row), in.utf8End(row)));
          out.setValid(row);
          evaluated++;
        }
        output.setBaseAndCount(0, in.count());
        output.clearPublicationTail();
        recordRows(context.metrics, vector, evaluated);
      }
    } catch (RuntimeException | Error failure) {
      if (!output.isClosed()) {
        output.setBaseAndCount(0, 0);
      }
      throw failure;
    }
  }

  /**
   * Refines {@code chunk}'s selection to the selected rows of {@code input} whose predicate is true
   * and non-null, through the chunk's {@link SelectionWriter}; no column bytes are copied. The
   * published selection is {@code INDEXED} in ascending row order, and an unflat chunk's count
   * becomes the survivor count. A selection with no valid rows examines no bytes.
   *
   * @throws IllegalArgumentException if {@code input} is not a UTF-8 vector of {@code chunk} or the
   *     selection reaches past its rows; the chunk's selection is then unchanged
   */
  public static void filter(
      Context context, ValueVector input, DataChunk chunk, StringEncodingFact inputFact) {
    if (context == null || input == null || chunk == null || inputFact == null) {
      throw new IllegalArgumentException("filter arguments must be non-null");
    }
    requireUtf8(input);
    if (input.state() != chunk.state()) {
      throw new IllegalArgumentException("filter input must belong to the filtered chunk");
    }
    SelectionVector selection = chunk.state().selection();
    VectorView in = input.view();
    requireSelectionInside(selection, in.count());
    StringKernelPolicy.Decision decision = decide(context, in, selection, inputFact);
    boolean vector = decision.path() == StringKernelPolicy.Path.VECTOR;
    boolean nulls = in.mayHaveNulls();
    MemorySegment data = in.data();
    SelectionWriter writer = chunk.selectionWriter();
    MemorySegment survivors =
        writer.beginIndexed(in.count(), (int) Math.min(selection.selectedCount(), in.count()));
    SelectionCursor cursor = context.cursor;
    cursor.reset(selection);
    int written = 0;
    long evaluated = 0;
    for (int row = cursor.next(); row >= 0; row = cursor.next()) {
      if (nulls && !in.isValid(row)) {
        continue;
      }
      evaluated++;
      if (evaluate(context, vector, data, in.utf8Start(row), in.utf8End(row))) {
        survivors.setAtIndex(INT_LE, written++, row);
      }
    }
    writer.publishIndexed(written);
    recordRows(context.metrics, vector, evaluated);
  }

  private static boolean evaluate(
      Context context, boolean vector, MemorySegment data, long start, long end) {
    int length = (int) (end - start);
    Utf8Constant constant = context.constant;
    MemorySegment needle = constant.bytes();
    StringKernelMetrics metrics = context.metrics;
    return switch (context.operation) {
      case EQUALS ->
          vector
              ? AsciiVectorKernels.equals(
                  data, start, length, needle, 0, constant.length(), metrics)
              : StringKernels.equals(data, start, length, needle, 0, constant.length(), metrics);
      case CONTAINS ->
          vector
              ? AsciiVectorKernels.contains(
                  data, start, length, needle, 0, constant.length(), metrics)
              : StringKernels.contains(data, start, length, needle, 0, constant.length(), metrics);
    };
  }

  /**
   * Decides the path once per morsel from batch-level facts, without reading row bytes: the extent
   * is the {@code ALL} window or, for other forms, the whole row domain.
   */
  private static StringKernelPolicy.Decision decide(
      Context context, VectorView in, SelectionVector selection, StringEncodingFact inputFact) {
    int domain = in.count();
    long selected = selection.selectedCount();
    SelectionForm form = selection.form();
    int from = form == SelectionForm.ALL ? selection.start() : 0;
    int to = form == SelectionForm.ALL ? from + selection.count() : domain;
    int extent = to - from;
    int nullPercent = 0;
    int meanLength = 0;
    if (extent > 0) {
      if (in.mayHaveNulls()) {
        long base = in.validityBitOffset();
        long valid = Validity.countSetBits(in.validity(), base + from, base + to);
        nullPercent = (int) ((extent - valid) * 100L / extent);
      }
      meanLength = (int) ((in.utf8End(to - 1) - in.utf8Start(from)) / extent);
    }
    int selectedPercent = domain == 0 ? 100 : (int) (selected * 100L / domain);
    StringKernelPolicy.Decision decision =
        context.policy.decide(
            context.machine,
            context.operation,
            meanLength,
            context.constant.length(),
            form,
            selectedPercent,
            nullPercent,
            inputFact,
            context.constant.encodingFact());
    context.metrics.recordDecision(decision);
    return decision;
  }

  private static void recordRows(StringKernelMetrics metrics, boolean vector, long rows) {
    if (vector) {
      metrics.recordVectorRows(rows);
    } else {
      metrics.recordScalarRows(rows);
    }
  }

  /** Rejects a selection that selects a row at or past {@code rows}; O(1) except bitmask tails. */
  private static void requireSelectionInside(SelectionVector selection, int rows) {
    long selected = selection.selectedCount();
    int last =
        switch (selection.form()) {
          case ALL -> selection.start() + selection.count() - 1;
          case INDEXED ->
              selected == 0
                  ? -1
                  : selection.positionsSegment().getAtIndex(INT_LE, (int) selected - 1);
          case BITMASK -> lastBitmaskPosition(selection);
        };
    if (last >= rows) {
      throw new IllegalArgumentException(
          "selection reaches row " + last + " past the input's " + rows + " rows");
    }
  }

  private static int lastBitmaskPosition(SelectionVector selection) {
    MemorySegment words = selection.bitmaskWords();
    for (int word = (int) ((selection.domainCount() + 63L) >>> 6) - 1; word >= 0; word--) {
      long bits = words.getAtIndex(LONG_LE, word);
      if (bits != 0) {
        return (word << 6) + 63 - Long.numberOfLeadingZeros(bits);
      }
    }
    return -1;
  }

  private static void requireOutput(ValueVector output) {
    if (output == null) {
      throw new IllegalArgumentException("output");
    }
    if (output.layout().form() != VectorLayout.Form.BOOLEAN || !output.layout().nullable()) {
      throw new IllegalArgumentException("projection output must be a nullable Boolean vector");
    }
    if (output.base() != 0) {
      throw new IllegalArgumentException("projection output must be an unsliced vector at base 0");
    }
  }

  private static void requireUtf8(ValueVector vector) {
    if (vector.layout().form() != VectorLayout.Form.UTF8) {
      throw new IllegalArgumentException("string morsel kernel requires a UTF8 vector");
    }
  }
}
