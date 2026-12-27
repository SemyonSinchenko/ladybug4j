package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Random;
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
 * Decoding one bit-packed page per bit width into 8-byte slots, with and without a frame of
 * reference, through the memory-segment block routines or staged through heap words. Run the same
 * class on two trees to compare other changes. A smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class BitUnpackBenchmark {

  @Param({"3", "8", "10", "13", "17", "20", "21", "27", "32", "45", "64"})
  public int width;

  /** Whether whole chunks stage through heap words ({@link UnpackScratch}). */
  @Param({"false", "true"})
  public boolean staged;

  @Param({"false", "true"})
  public boolean frameOfReference;

  /**
   * Values decoded per call from the page start: whole 32-value chunks as a span window hands them
   * over; 0 decodes the whole page.
   */
  @Param({"0"})
  public int runValues;

  private Arena arena;
  private MemorySegment page;
  private MemorySegment dst;
  private Codec codec;
  private int values;
  private UnpackScratch scratch;

  @Setup(Level.Trial)
  public void open() {
    arena = Arena.ofConfined();
    page = arena.allocate(NativeFormat.PAGE_SIZE);
    byte[] bytes = new byte[NativeFormat.PAGE_SIZE];
    new Random(1249).nextBytes(bytes);
    MemorySegment.copy(MemorySegment.ofArray(bytes), 0, page, 0, bytes.length);
    long min = frameOfReference && width < 63 ? 1L << 40 : 0L;
    long max = width == 64 ? -1L : min + (1L << width) - 1;
    StorageMetadata.ColumnChunkMetadata metadata =
        new StorageMetadata.ColumnChunkMetadata(
            new PageRange(0, 1),
            1,
            new StorageMetadata.CompressionMetadata(
                new Int128(min, 0),
                new Int128(max, max < 0 ? -1 : 0),
                CompressionType.INTEGER_BITPACKING.nativeCode(),
                null,
                List.of(),
                "bench"),
            "bench");
    codec =
        Codec.open(CompressionType.INTEGER_BITPACKING.nativeCode(), 8, false, metadata, "bench");
    int perPage = (int) codec.numValuesPerPage(NativeFormat.PAGE_SIZE);
    values = runValues == 0 ? perPage : Math.min(runValues, perPage);
    dst = arena.allocate((long) perPage * 8);
    scratch = staged ? new UnpackScratch() : null;
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public long decodePage() {
    codec.decode(page, 0, values, dst, 0, 8, scratch);
    return dst.get(NativeLayouts.LE_LONG, 0);
  }
}
