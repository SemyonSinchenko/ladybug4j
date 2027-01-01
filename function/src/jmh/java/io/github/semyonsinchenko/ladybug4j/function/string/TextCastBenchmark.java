package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigDecimal;
import java.math.RoundingMode;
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
 * The casts between {@code STRING} and numbers: the allocation-free parsers ({@link TextToNumber})
 * and writers ({@link ValueText}) against the JDK paths a plain implementation would take, which
 * build a {@code String} or a {@code BigDecimal} per value. One operation is a batch of 2048 values
 * with fixed seeds: {@code short} values are integers below 10^5 and doubles with three fraction
 * digits, {@code long} values are 18-digit integers and doubles printed with 17 significant digits.
 * A smoke measurement unless run with the full preset on the gate host.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class TextCastBenchmark {

  private static final int ROWS = 2048;

  @Param({"short", "long"})
  public String shape;

  private Arena arena;
  private MemorySegment integerText;
  private MemorySegment doubleText;
  private final long[] integerOffsets = new long[ROWS + 1];
  private final long[] doubleOffsets = new long[ROWS + 1];
  private final double[] doubles = new double[ROWS];
  private final long[] decimals = new long[ROWS];
  private MemoryScope scope;
  private DataChunk chunk;
  private ValueVector target;
  private ValueWriter writer;
  private final ErrorSink errors = new ErrorSink();

  @Setup(Level.Trial)
  public void open() {
    SplittableRandom random = new SplittableRandom(396);
    boolean isLong = shape.equals("long");
    StringBuilder integers = new StringBuilder();
    StringBuilder floating = new StringBuilder();
    for (int row = 0; row < ROWS; row++) {
      long integer =
          isLong
              ? random.nextLong(100_000_000_000_000_000L, 1_000_000_000_000_000_000L)
              : random.nextLong(100_000);
      integers.append(random.nextBoolean() ? "-" : "").append(integer);
      integerOffsets[row + 1] = integers.length();
      double value =
          isLong
              ? random.nextDouble() * Math.pow(10, random.nextInt(-5, 15))
              : random.nextInt(1_000_000) / 1000.0;
      doubles[row] = random.nextBoolean() ? -value : value;
      floating.append(
          isLong ? String.format("%.16e", doubles[row]) : Double.toString(doubles[row]));
      doubleOffsets[row + 1] = floating.length();
      decimals[row] =
          isLong
              ? random.nextLong(-999_999_999_999_999_999L, 999_999_999_999_999_999L)
              : random.nextLong(-100_000, 100_000);
    }
    arena = Arena.ofConfined();
    integerText = copy(integers.toString());
    doubleText = copy(floating.toString());
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("text-cast-benchmark", ScopeRole.WORKER);
    chunk = DataChunk.create(ROWS, governor, scope);
    target = ValueVector.allocate(VectorLayout.utf8(true), ROWS, chunk.state(), governor, scope);
    chunk.setVector(0, target);
    writer = new ValueWriter(VectorLayout.utf8(true), ROWS, governor);
  }

  private MemorySegment copy(String text) {
    byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
    MemorySegment segment = arena.allocate(Math.max(1, bytes.length));
    MemorySegment.copy(bytes, 0, segment, ValueLayout.JAVA_BYTE, 0, bytes.length);
    return segment;
  }

  @TearDown(Level.Trial)
  public void close() {
    writer.close();
    chunk.close();
    scope.close();
    arena.close();
  }

  @Benchmark
  public long parseInt64() {
    long sum = 0;
    for (int row = 0; row < ROWS; row++) {
      long offset = integerOffsets[row];
      sum +=
          TextToNumber.toSigned(
              integerText,
              offset,
              (int) (integerOffsets[row + 1] - offset),
              Long.MIN_VALUE,
              Long.MAX_VALUE,
              errors);
    }
    return sum;
  }

  @Benchmark
  public long parseInt64ThroughString() {
    long sum = 0;
    for (int row = 0; row < ROWS; row++) {
      sum += Long.parseLong(string(integerText, integerOffsets, row).strip());
    }
    return sum;
  }

  @Benchmark
  public double parseDouble() {
    double sum = 0;
    for (int row = 0; row < ROWS; row++) {
      long offset = doubleOffsets[row];
      sum +=
          TextToNumber.toDouble(
              doubleText, offset, (int) (doubleOffsets[row + 1] - offset), errors);
    }
    return sum;
  }

  @Benchmark
  public double parseDoubleThroughString() {
    double sum = 0;
    for (int row = 0; row < ROWS; row++) {
      sum += Double.parseDouble(string(doubleText, doubleOffsets, row));
    }
    return sum;
  }

  @Benchmark
  public int doubleToText() {
    chunk.reset(ROWS);
    writer.bind(target);
    for (int row = 0; row < ROWS; row++) {
      ValueText.fixed(doubles[row], writer, row);
    }
    writer.finish();
    return target.count();
  }

  @Benchmark
  public int doubleToTextThroughBigDecimal() {
    chunk.reset(ROWS);
    writer.bind(target);
    for (int row = 0; row < ROWS; row++) {
      byte[] text =
          new BigDecimal(doubles[row])
              .setScale(6, RoundingMode.HALF_EVEN)
              .toPlainString()
              .getBytes(StandardCharsets.US_ASCII);
      writer.writeText(text, text.length, row);
    }
    writer.finish();
    return target.count();
  }

  @Benchmark
  public int decimalToText() {
    chunk.reset(ROWS);
    writer.bind(target);
    for (int row = 0; row < ROWS; row++) {
      long value = decimals[row];
      ValueText.decimal(value, value >> 63, 2, writer, row);
    }
    writer.finish();
    return target.count();
  }

  @Benchmark
  public int decimalToTextThroughBigDecimal() {
    chunk.reset(ROWS);
    writer.bind(target);
    for (int row = 0; row < ROWS; row++) {
      byte[] text =
          BigDecimal.valueOf(decimals[row], 2).toPlainString().getBytes(StandardCharsets.US_ASCII);
      writer.writeText(text, text.length, row);
    }
    writer.finish();
    return target.count();
  }

  private static String string(MemorySegment data, long[] offsets, int row) {
    long offset = offsets[row];
    byte[] bytes = data.asSlice(offset, offsets[row + 1] - offset).toArray(ValueLayout.JAVA_BYTE);
    return new String(bytes, StandardCharsets.US_ASCII);
  }
}
