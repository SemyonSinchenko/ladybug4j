package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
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
 * Change 124.9 Phase 1 (design D8, D9): decoding one bit-packed page per bit width into 8-byte
 * slots, with and without a frame of reference, and filling 2048 internal IDs for a contiguous run
 * of positions. Run the same class on HEAD and on the change for the per-value and the block paths.
 * A smoke measurement, not a benchmark conclusion.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class BitUnpackBenchmark {

  @Param({"3", "8", "13", "17", "32", "45", "64"})
  public int width;

  @Param({"false", "true"})
  public boolean frameOfReference;

  private Arena arena;
  private MemorySegment page;
  private MemorySegment dst;
  private Codec codec;
  private int values;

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
    values = (int) codec.numValuesPerPage(NativeFormat.PAGE_SIZE);
    dst = arena.allocate((long) values * 8);
  }

  @TearDown(Level.Trial)
  public void close() {
    arena.close();
  }

  @Benchmark
  public long decodePage() {
    codec.decode(page, 0, values, dst, 0, 8);
    return dst.get(NativeLayouts.LE_LONG, 0);
  }
}
