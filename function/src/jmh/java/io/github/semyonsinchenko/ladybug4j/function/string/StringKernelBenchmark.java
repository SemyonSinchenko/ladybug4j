package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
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
 * One 2,048-row projection morsel of an ASCII batch under an {@code ALL} selection without nulls,
 * on the scalar and the vector path, for the policy's haystack and needle length buckets. Each
 * row's value has exactly {@code haystackLength} bytes. {@code EQUALS} uses a needle of the same
 * length that about half of the rows equal; {@code CONTAINS} ends about half of the rows with the
 * needle.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class StringKernelBenchmark {

  private static final int ROWS = Limits.DEFAULT_VECTOR_CAPACITY;

  /** {@code EQUALS:<length>} or {@code CONTAINS:<haystack>:<needle>}. */
  @Param({
    "EQUALS:8",
    "EQUALS:20",
    "EQUALS:32",
    "EQUALS:40",
    "EQUALS:100",
    "EQUALS:128",
    "CONTAINS:8:3",
    "CONTAINS:32:3",
    "CONTAINS:32:20",
    "CONTAINS:128:3",
    "CONTAINS:128:20"
  })
  public String shape;

  private StringKernelPolicy.Operation operation;
  private int haystackLength;
  private int needleLength;

  private MemoryScope scope;
  private DataChunk chunk;
  private ValueVector input;
  private ValueVector output;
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
    }
    input.setBaseAndCount(0, ROWS);
    chunk.selectAll(ROWS);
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
            SelectionForm.ALL,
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
  }

  @TearDown(Level.Trial)
  public void tearDown() {
    chunk.close();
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
