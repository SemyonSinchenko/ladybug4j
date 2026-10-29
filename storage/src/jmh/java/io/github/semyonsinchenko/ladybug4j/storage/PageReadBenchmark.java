package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Single-page positioned reads of an OS-cached 1 MiB page file: the previous {@code FileChannel}
 * read path against the {@link NativeFile} {@code pread} path behind {@link PageFile}, into a
 * reused direct buffer (page-cache misses) and a reused heap array (scan windows, index pages). The
 * channel cases reproduce the old {@code PageFile} calls, including its per-read {@code
 * ByteBuffer.wrap} for heap destinations. One page per operation, cycling over every page.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class PageReadBenchmark {

  private static final int PAGES = 256;

  private Path dir;
  private FileChannel channel;
  private PageFile file;
  private PageFile.Lease lease;
  private ByteBuffer direct;
  private byte[] heap;
  private int page;

  @Setup(Level.Trial)
  public void open() throws IOException {
    dir = Files.createTempDirectory("page-read-benchmark");
    Path path = dir.resolve("pages.bin");
    byte[] bytes = new byte[PAGES * NativeFormat.PAGE_SIZE];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) i;
    }
    Files.write(path, bytes);
    channel = FileChannel.open(path, StandardOpenOption.READ);
    file = PageFile.open(path);
    lease = file.leaseWholeFile();
    direct = ByteBuffer.allocateDirect(NativeFormat.PAGE_SIZE);
    heap = new byte[NativeFormat.PAGE_SIZE];
  }

  @TearDown(Level.Trial)
  public void close() throws IOException {
    lease.close();
    file.close();
    channel.close();
    try (var files = Files.list(dir)) {
      for (Path child : files.toList()) {
        Files.delete(child);
      }
    }
    Files.delete(dir);
  }

  private long nextOffset() {
    page = page + 1 == PAGES ? 0 : page + 1;
    return (long) page * NativeFormat.PAGE_SIZE;
  }

  private int nextPage() {
    page = page + 1 == PAGES ? 0 : page + 1;
    return page;
  }

  @Benchmark
  public int fileChannelDirect() throws IOException {
    direct.clear();
    return channel.read(direct, nextOffset());
  }

  @Benchmark
  public int fileChannelHeap() throws IOException {
    return channel.read(ByteBuffer.wrap(heap, 0, NativeFormat.PAGE_SIZE), nextOffset());
  }

  @Benchmark
  public ByteBuffer preadDirect() {
    direct.clear();
    lease.readPage(nextPage(), direct);
    return direct;
  }

  @Benchmark
  public byte[] preadHeap() {
    lease.readPage(nextPage(), heap, 0);
    return heap;
  }
}
