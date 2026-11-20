package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.nio.charset.StandardCharsets;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * One 2,048-row projection morsel of an ASCII batch on the scalar and the vector path, for the
 * policy's haystack and needle length buckets (lengths at each bucket's edges and inside it), each
 * selection form, and with or without nulls. Each row's value has exactly {@code haystackLength}
 * bytes. {@code EQUALS} uses a needle of the same length that about half of the rows equal; {@code
 * CONTAINS} ends about half of the rows with the needle. {@code BITMASK} and {@code INDEXED} select
 * a seeded random half of the rows; {@code nullPercent} of the rows, seeded, are null.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class StringKernelBenchmark {

  private static final int ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  /** {@code EQUALS:<length>} or {@code CONTAINS:<haystack>:<needle>}. */
  @Param({
    "EQUALS:8",
    "EQUALS:15",
    "EQUALS:16",
    "EQUALS:20",
    "EQUALS:32",
    "EQUALS:40",
    "EQUALS:63",
    "EQUALS:64",
    "EQUALS:100",
    "EQUALS:128",
    "CONTAINS:8:3",
    "CONTAINS:15:3",
    "CONTAINS:15:8",
    "CONTAINS:16:3",
    "CONTAINS:32:3",
    "CONTAINS:32:12",
    "CONTAINS:63:3",
    "CONTAINS:32:20",
    "CONTAINS:63:20",
    "CONTAINS:64:3",
    "CONTAINS:128:3",
    "CONTAINS:128:12",
    "CONTAINS:64:20",
    "CONTAINS:128:20",
    "CONTAINS:128:40"
  })
  public String shape;

  @Param({"ALL", "BITMASK", "INDEXED"})
  public SelectionForm form;

  @Param({"0", "10"})
  public int nullPercent;

  private StringKernelPolicy.Operation operation;
  private int haystackLength;
  private int needleLength;

  private MemoryScope scope;
  private DataChunk chunk;
  private ValueVector input;
  private ValueVector output;
  private SelectionVector selection;
  private StringMorselKernels.Context scalar;
  private StringMorselKernels.Context vector;

  @Setup(Level.Trial)
  public void setUp() {
    String[] parts = shape.split(":");
    operation = StringKernelPolicy.Operation.valueOf(parts[0]);
    haystackLength = Integer.parseInt(parts[1]);
    needleLength = parts.length > 2 ? Integer.parseInt(parts[2]) : haystackLength;
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("bench", ScopeRole.WORKER);
    chunk = DataChunk.create(ROWS, governor, scope);
    input = ValueVector.allocate(VectorLayout.utf8(true), ROWS, chunk.state(), governor, scope);
    output =
        ValueVector.allocate(
            VectorLayout.booleanLayout(true), ROWS, chunk.state(), governor, scope);
    chunk.setVector(0, input);
    chunk.setVector(1, output);
    SplittableRandom random = new SplittableRandom(8);
    String needle = letters(random, needleLength);
    for (int row = 0; row < ROWS; row++) {
      String value;
      if (operation == StringKernelPolicy.Operation.EQUALS) {
        value =
            random.nextBoolean() && haystackLength == needleLength
                ? needle
                : letters(random, haystackLength);
      } else {
        String filler = letters(random, Math.max(0, haystackLength - needleLength));
        value =
            random.nextBoolean() && haystackLength >= needleLength
                ? filler + needle
                : letters(random, haystackLength);
      }
      input.appendUtf8(row, value.getBytes(StandardCharsets.US_ASCII));
      if (random.nextInt(100) < nullPercent) {
        input.setNull(row);
      }
    }
    input.setBaseAndCount(0, ROWS);
    chunk.selectAll(ROWS);
    if (form != SelectionForm.ALL) {
      long[] words = new long[(ROWS + 63) / 64];
      int[] positions = new int[ROWS];
      int selected = 0;
      for (int row = 0; row < ROWS; row++) {
        if (random.nextBoolean()) {
          words[row >>> 6] |= 1L << (row & 63);
          positions[selected++] = row;
        }
      }
      selection =
          form == SelectionForm.BITMASK
              ? SelectionVector.bitmask(words, selected, ROWS, governor, scope)
              : SelectionVector.indexed(
                  java.util.Arrays.copyOf(positions, selected), ROWS, governor, scope);
      chunk.setSelection(selection);
      chunk.setCount(selected);
    }
    Utf8Constant constant = new Utf8Constant(needle);
    StringKernelPolicy.MachineFacts machine = StringKernelPolicy.currentMachineFacts();
    scalar =
        new StringMorselKernels.Context(
            constant,
            operation,
            StringKernelPolicy.scalarEverywhere(),
            machine,
            new StringKernelMetrics());
    StringKernelPolicy.MatrixRow everyShape =
        new StringKernelPolicy.MatrixRow(
            operation,
            0,
            Integer.MAX_VALUE,
            0,
            Integer.MAX_VALUE,
            form,
            0,
            100,
            0,
            100,
            100.0,
            StringKernelPolicy.MINIMUM_MARGIN_PERCENT,
            StringKernelPolicy.Path.VECTOR,
            "benchmark-vector",
            "benchmark forces the vector path");
    vector =
        new StringMorselKernels.Context(
            constant,
            operation,
            StringKernelPolicy.measuredForTests(machine, everyShape),
            machine,
            new StringKernelMetrics());
    scalarPath();
    vectorPath();
    if (scalar.metrics().snapshot().vectorRows() != 0
        || vector.metrics().snapshot().scalarRows() != 0) {
      throw new IllegalStateException("a benchmark context did not run its own path");
    }
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    chunk.close();
    if (selection != null) {
      selection.close();
    }
    scope.close();
  }

  @Benchmark
  public ValueVector scalarPath() {
    StringMorselKernels.project(
        scalar, input, chunk.state().selection(), StringEncodingFact.ASCII, output);
    return output;
  }

  @Benchmark
  public ValueVector vectorPath() {
    StringMorselKernels.project(
        vector, input, chunk.state().selection(), StringEncodingFact.ASCII, output);
    return output;
  }

  private static String letters(SplittableRandom random, int length) {
    StringBuilder builder = new StringBuilder(length);
    for (int i = 0; i < length; i++) {
      builder.append((char) ('a' + random.nextInt(26)));
    }
    return builder.toString();
  }
}
