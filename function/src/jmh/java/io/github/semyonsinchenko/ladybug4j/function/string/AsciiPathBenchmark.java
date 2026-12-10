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
import java.nio.charset.StandardCharsets;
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
 * Change 156.4: the word-wise ASCII path of {@code LOWER} ({@link TextFunctions#changeCase}) and of
 * the grapheme functions' ASCII scan ({@code SIZE}, {@link TextFunctions#size}) against the
 * per-byte loops they replaced, copied here as the baseline. One operation is a batch of 2048
 * values of {@code length} bytes: ASCII only, or with one two-byte {@code é} every 32 bytes. A
 * smoke measurement unless run with the full preset on the gate host.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class AsciiPathBenchmark {

  private static final int ROWS = 2048;

  @Param({"8", "32", "256"})
  public int length;

  @Param({"ascii", "mixed"})
  public String content;

  /** The byte length of one value; a mixed value is longer than {@link #length} characters. */
  private int bytesPerValue;

  private Arena arena;
  private MemorySegment data;
  private MemoryScope scope;
  private DataChunk chunk;
  private ValueVector target;
  private ValueWriter writer;
  private final ErrorSink errors = new ErrorSink();

  @Setup(Level.Trial)
  public void open() {
    StringBuilder value = new StringBuilder();
    while (value.length() < length) {
      value.append(
          content.equals("mixed") && value.length() % 32 == 31
              ? 'é'
              : "AbCdEfGh".charAt(value.length() % 8));
    }
    byte[] bytes = value.toString().getBytes(StandardCharsets.UTF_8);
    arena = Arena.ofConfined();
    data = arena.allocate((long) bytes.length * ROWS);
    for (int row = 0; row < ROWS; row++) {
      MemorySegment.copy(
          bytes, 0, data, ValueLayout.JAVA_BYTE, (long) row * bytes.length, bytes.length);
    }
    bytesPerValue = bytes.length;
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("ascii-path-benchmark", ScopeRole.WORKER);
    chunk = DataChunk.create(ROWS, governor, scope);
    target = ValueVector.allocate(VectorLayout.utf8(true), ROWS, chunk.state(), governor, scope);
    chunk.setVector(0, target);
    writer = new ValueWriter(VectorLayout.utf8(true), ROWS, governor);
  }

  @TearDown(Level.Trial)
  public void close() {
    writer.close();
    chunk.close();
    scope.close();
    arena.close();
  }

  @Benchmark
  public int lowerWordWise() {
    chunk.reset(ROWS);
    writer.bind(target);
    for (int row = 0; row < ROWS; row++) {
      TextFunctions.changeCase(
          data, (long) row * bytesPerValue, bytesPerValue, false, writer, row, errors);
    }
    writer.finish();
    return target.count();
  }

  @Benchmark
  public int lowerPerByte() {
    chunk.reset(ROWS);
    writer.bind(target);
    for (int row = 0; row < ROWS; row++) {
      perByteLower(data, (long) row * bytesPerValue, bytesPerValue, writer, row);
    }
    writer.finish();
    return target.count();
  }

  @Benchmark
  public long sizeWordWise() {
    long total = 0;
    for (int row = 0; row < ROWS; row++) {
      total += TextFunctions.size(data, (long) row * bytesPerValue, bytesPerValue);
    }
    return total;
  }

  @Benchmark
  public long asciiScanPerByte() {
    long total = 0;
    for (int row = 0; row < ROWS; row++) {
      total += perByteAscii(data, (long) row * bytesPerValue, bytesPerValue) ? 1 : 0;
    }
    return total;
  }

  @Benchmark
  public long asciiScanWordWise() {
    long total = 0;
    for (int row = 0; row < ROWS; row++) {
      long start = (long) row * bytesPerValue;
      total += TextFunctions.asciiRun(data, start, start + bytesPerValue) == bytesPerValue ? 1 : 0;
    }
    return total;
  }

  /** The change 156 loop of {@code changeCase}, lower-casing, without the failure path. */
  private static void perByteLower(
      MemorySegment data, long start, int length, ValueWriter out, int position) {
    out.beginText();
    long end = start + length;
    for (long i = start; i < end; ) {
      int lead = data.get(ValueLayout.JAVA_BYTE, i) & 0xFF;
      if (lead < 0x80) {
        out.appendByte((byte) AsciiCase.map(lead, false));
        i++;
        continue;
      }
      int codePoint = TextFunctions.codePoint(data, i, end);
      out.appendCodePoint(Utf8procTables.lower(codePoint));
      i += TextFunctions.sequenceLength(lead);
    }
    out.endText(position);
  }

  /** The change 156 ASCII scan. */
  private static boolean perByteAscii(MemorySegment data, long start, long length) {
    for (long i = start; i < start + length; i++) {
      if (data.get(ValueLayout.JAVA_BYTE, i) < 0) {
        return false;
      }
    }
    return true;
  }
}
