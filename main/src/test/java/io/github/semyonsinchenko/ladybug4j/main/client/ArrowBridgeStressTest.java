package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.storage.PageLoadHooks;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.ref.Cleaner;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Bridge stress over a streamed export, each case with a fixed seed and a bounded time: releases in
 * random orders, releases from native threads the JVM never attached, releases driven by garbage
 * collection, a JVM exit with live arrays, cancellation during a waiting {@code get_next}, and a
 * {@code get_next} whose batch the memory budget denies. After each case the result's bytes, the
 * live-export count, and the export allocator return to their baselines.
 */
class ArrowBridgeStressTest {

  private static final String BULK_QUERY = "MATCH (b:bulk) RETURN b.id";
  private static final int BULK_ROWS = 131_080;

  private BufferAllocator consumer;
  private long exportAllocatorBaseline;
  private long liveBaseline;

  @BeforeEach
  void openConsumer() {
    consumer = new RootAllocator();
    exportAllocatorBaseline = ArrowCData.liveBlockBytes();
    liveBaseline = ClientSession.liveExportCount();
  }

  @AfterEach
  void everythingReleased() {
    consumer.close();
    assertEquals(exportAllocatorBaseline, ArrowCData.liveBlockBytes());
    assertEquals(liveBaseline, ClientSession.liveExportCount(), "no export stays live");
  }

  private static Database open() {
    return Database.open(
        NativeFixtures.bulkDatabase(), TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
  }

  private static long clientResultBytes(Database database) {
    return database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
  }

  private static long run(ClientSession session) {
    long handle = session.prepare(BULK_QUERY, 0);
    session.run(handle);
    return handle;
  }

  /** Every array of {@code stream}, unimported, and their total rows. */
  private List<ArrowArray> arrays(ArrowArrayStream stream) throws IOException {
    List<ArrowArray> arrays = new ArrayList<>();
    while (true) {
      ArrowArray array = ArrowArray.allocateNew(consumer);
      stream.getNext(array);
      if (array.snapshot().release == 0) {
        array.close();
        return arrays;
      }
      arrays.add(array);
    }
  }

  private static long rows(List<ArrowArray> arrays) {
    long rows = 0;
    for (ArrowArray array : arrays) {
      rows += array.snapshot().length;
    }
    return rows;
  }

  private static void shuffle(List<?> list, SplittableRandom random) {
    for (int i = list.size() - 1; i > 0; i--) {
      int j = random.nextInt(i + 1);
      java.util.Collections.swap(list, i, j);
    }
  }

  @Test
  @Timeout(120)
  void releasesInRandomOrdersReturnEveryByteOnce() throws IOException {
    SplittableRandom random = new SplittableRandom(0xB21D6EL);
    try (Database database = open();
        ClientSession session = ClientSession.over(database)) {
      for (int iteration = 0; iteration < 16; iteration++) {
        long handle = run(session);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        session.exportStream(handle, stream.memoryAddress());
        // Take a random prefix of the arrays, so some releases race a running production.
        List<ArrowArray> arrays = new ArrayList<>();
        int take = 1 + random.nextInt(9);
        for (int i = 0; i < take; i++) {
          ArrowArray array = ArrowArray.allocateNew(consumer);
          stream.getNext(array);
          if (array.snapshot().release == 0) {
            array.close();
            break;
          }
          arrays.add(array);
        }
        List<Runnable> releases = new ArrayList<>();
        for (ArrowArray array : arrays) {
          releases.add(
              () -> {
                array.release();
                array.close();
              });
        }
        releases.add(
            () -> {
              stream.release();
              stream.close();
            });
        shuffle(releases, random);
        if (random.nextBoolean()) {
          session.closeResult(handle);
        }
        for (Runnable release : releases) {
          release.run();
        }
        awaitZero(database, "iteration " + iteration);
        if (session.openHandleCount() > 0) {
          session.closeResult(handle);
        }
      }
      assertEquals(0, database.memory().releaseFailures());
    }
  }

  /** Waits until {@code CLIENT_RESULTS} is empty; production of a released stream ends shortly. */
  private static void awaitZero(Database database, String what) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    while (clientResultBytes(database) != 0) {
      assertTrue(System.nanoTime() < deadline, what + ": bytes stayed held");
      Thread.onSpinWait();
    }
  }

  @Test
  @Timeout(120)
  void nativeThreadsTheJvmNeverAttachedReleaseEveryArray() throws Throwable {
    Linker linker = Linker.nativeLinker();
    SymbolLookup libc = linker.defaultLookup();
    MethodHandle create =
        linker.downcallHandle(
            libc.find("pthread_create").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
    MethodHandle timedJoin =
        linker.downcallHandle(
            libc.find("pthread_timedjoin_np").orElseThrow(),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                ValueLayout.JAVA_LONG,
                ValueLayout.ADDRESS,
                ValueLayout.ADDRESS));
    SplittableRandom random = new SplittableRandom(0x7A1EAD5L);
    java.lang.management.ThreadMXBean mx = java.lang.management.ManagementFactory.getThreadMXBean();
    try (Database database = open();
        ClientSession session = ClientSession.over(database);
        Arena arena = Arena.ofConfined()) {
      for (int iteration = 0; iteration < 3; iteration++) {
        long handle = run(session);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        session.exportStream(handle, stream.memoryAddress());
        List<ArrowArray> arrays = arrays(stream);
        assertEquals(BULK_ROWS, rows(arrays));
        stream.release();
        stream.close();
        shuffle(arrays, random);
        int threadsBefore = mx.getThreadCount();
        for (ArrowArray array : arrays) {
          // struct ArrowArray: five int64 fields, buffers, children, dictionary, then release.
          MemorySegment struct = MemorySegment.ofAddress(array.memoryAddress()).reinterpret(80);
          MemorySegment releaseFunction = struct.get(ValueLayout.ADDRESS, 64);
          MemorySegment thread = arena.allocate(ValueLayout.JAVA_LONG);
          // void (*)(struct ArrowArray*) is called like void* (*)(void*) on x86-64 System V.
          int created =
              (int) create.invokeExact(thread, MemorySegment.NULL, releaseFunction, struct);
          assertEquals(0, created, "pthread_create");
          MemorySegment deadline = arena.allocate(16);
          long now = System.currentTimeMillis();
          deadline.set(ValueLayout.JAVA_LONG, 0, now / 1000 + 20);
          deadline.set(ValueLayout.JAVA_LONG, 8, (now % 1000) * 1_000_000);
          int joined =
              (int)
                  timedJoin.invokeExact(
                      thread.get(ValueLayout.JAVA_LONG, 0), MemorySegment.NULL, deadline);
          assertEquals(0, joined, "pthread_timedjoin_np");
          assertEquals(0, array.snapshot().release, "the native thread released the array");
          array.close();
        }
        assertEquals(threadsBefore, mx.getThreadCount(), "no native thread stayed attached");
        assertEquals(0, clientResultBytes(database));
        session.closeResult(handle);
      }
      assertEquals(0, database.memory().releaseFailures());
    }
  }

  @Test
  @Timeout(120)
  void garbageCollectionDrivenReleasesReturnEveryByte() throws Exception {
    Cleaner cleaner = Cleaner.create();
    AtomicInteger released = new AtomicInteger();
    try (Database database = open();
        ClientSession session = ClientSession.over(database)) {
      long handle = run(session);
      int count;
      {
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        session.exportStream(handle, stream.memoryAddress());
        List<ArrowArray> arrays = arrays(stream);
        count = arrays.size() + 1;
        // A consumer such as Python releases each structure when its owner object is collected.
        for (ArrowArray array : arrays) {
          registerRelease(cleaner, new Object(), array, released);
        }
        registerRelease(cleaner, new Object(), stream, released);
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (released.get() < count) {
        assertTrue(System.nanoTime() < deadline, "the collector never released every structure");
        System.gc();
        Thread.sleep(10);
      }
      awaitZero(database, "after collection");
      session.closeResult(handle);
      assertEquals(0, database.memory().releaseFailures());
    }
  }

  /** Releases {@code structure} once {@code owner}, which nothing else references, is collected. */
  private static void registerRelease(
      Cleaner cleaner, Object owner, AutoCloseable structure, AtomicInteger released) {
    cleaner.register(
        owner,
        () -> {
          try {
            switch (structure) {
              case ArrowArray array -> array.release();
              case ArrowArrayStream stream -> stream.release();
              default -> throw new IllegalStateException(String.valueOf(structure));
            }
            structure.close();
          } catch (Exception failure) {
            throw new IllegalStateException(failure);
          }
          released.incrementAndGet();
        });
  }

  @Test
  @Timeout(120)
  void aDeniedResultReservationFailsGetNextWithTheManagedMemoryError() throws Exception {
    Duration memoryWait = Duration.ofMillis(300);
    try (Database database =
            Database.open(
                NativeFixtures.bulkDatabase(), TestDatabases.options(2, 1L << 30, memoryWait));
        ClientSession session = ClientSession.over(database)) {
      // About two million rows: far more than the hand-off holds, so production must reserve
      // again after the budget is full.
      long handle =
          session.prepare("MATCH (a:bulk), (b:bulk) WHERE b.id < 16 RETURN a.id, b.id", 0);
      session.run(handle);
      ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
      session.exportStream(handle, stream.memoryAddress());
      List<ArrowArray> taken = new ArrayList<>();
      MemoryManager.Holder hog = null;
      try {
        ArrowArray first = ArrowArray.allocateNew(consumer);
        stream.getNext(first);
        taken.add(first);
        // The consumer keeps every array, and the budget has no room left for the next batch.
        hog = TestDatabases.fillBudget(database, 0);
        long start = System.nanoTime();
        IOException failure = null;
        while (failure == null) {
          ArrowArray array = ArrowArray.allocateNew(consumer);
          try {
            stream.getNext(array);
          } catch (IOException denied) {
            array.close();
            failure = denied;
            break;
          }
          if (array.snapshot().release == 0) {
            array.close();
            break;
          }
          taken.add(array);
        }
        long elapsed = System.nanoTime() - start;
        assertNotNull(failure, "the stream ended although the budget was full");
        // The query's next reservation (a page frame or a result chunk) is denied.
        assertTrue(
            failure.getMessage().contains("message=LBJ-processor-memory-limit:"),
            failure.getMessage());
        assertTrue(
            elapsed < memoryWait.toNanos() + database.options().execution().joinTimeout().toNanos(),
            "get_next took " + TimeUnit.NANOSECONDS.toMillis(elapsed) + " ms");
      } finally {
        if (hog != null) {
          TestDatabases.release(database, hog);
        }
        for (ArrowArray array : taken) {
          array.release();
          array.close();
        }
        stream.release();
        stream.close();
      }
      awaitZero(database, "after the denied batch");
      session.closeResult(handle);
    }
  }

  @Test
  @Timeout(120)
  void cancellationDuringAWaitingBatchRequestEndsItWithTheDiagnostic() throws Exception {
    SplittableRandom random = new SplittableRandom(0xCA9CE1L);
    for (int iteration = 0; iteration < 4; iteration++) {
      try (Database database = open();
          ClientSession session = ClientSession.over(database)) {
        long handle = run(session);
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
        session.exportStream(handle, stream.memoryAddress());
        CountDownLatch unblock = new CountDownLatch(1);
        TestDatabases.pageCache(database).evict(MemoryPool.PAGE_CACHE, Long.MAX_VALUE);
        PageLoadHooks.install(
            TestDatabases.pageCache(database),
            page -> {
              if (Thread.currentThread().getName().startsWith("ladybug4j-worker-")) {
                try {
                  unblock.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                }
              }
            });
        List<ArrowArray> taken = new ArrayList<>();
        try {
          CompletableFuture<IOException> waiting =
              CompletableFuture.supplyAsync(
                  () -> {
                    while (true) {
                      ArrowArray array = ArrowArray.allocateNew(consumer);
                      try {
                        stream.getNext(array);
                      } catch (IOException failure) {
                        array.close();
                        return failure;
                      }
                      if (array.snapshot().release == 0) {
                        array.close();
                        return null;
                      }
                      taken.add(array);
                    }
                  });
          Thread.sleep(50 + random.nextInt(200));
          long cancelledAt = System.nanoTime();
          session.cancel(handle);
          IOException failure = waiting.get(20, TimeUnit.SECONDS);
          assertTrue(
              System.nanoTime() - cancelledAt
                  < database.options().execution().joinTimeout().toNanos());
          assertNotNull(failure, "the request ended with an error, not the end of the stream");
          assertTrue(
              failure.getMessage().contains("message=" + QueryExecutionException.CANCELLED),
              failure.getMessage());
        } finally {
          unblock.countDown();
          PageLoadHooks.clear(TestDatabases.pageCache(database));
          for (ArrowArray array : taken) {
            array.release();
            array.close();
          }
          stream.release();
          stream.close();
        }
        awaitZero(database, "iteration " + iteration);
        session.closeResult(handle);
      }
    }
  }

  /** The forked JVM: exports, imports arrays, and exits while they are live. */
  public static final class ExitWithLiveArrays {

    public static void main(String[] args) throws Exception {
      BufferAllocator allocator = new RootAllocator();
      ClientSession session =
          ClientSession.open(
              args[0],
              DatabaseOptions.defaultMemoryBudgetBytes(),
              0,
              "ADAPTIVE",
              new String[0],
              new String[0],
              "",
              0L,
              false);
      long handle = session.prepare(BULK_QUERY, 0);
      session.run(handle);
      ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator);
      session.exportStream(handle, stream.memoryAddress());
      for (int i = 0; i < 2; i++) {
        stream.getNext(ArrowArray.allocateNew(allocator));
      }
      System.out.println("LIVE " + ClientSession.liveExportCount());
      System.out.flush();
      // Neither the arrays, the stream, nor the session is released: the JVM just exits.
      System.exit(0);
    }
  }

  @Test
  @Timeout(120)
  void aJvmExitsWithLiveArrays() throws Exception {
    ForkedJvm.Outcome child =
        ForkedJvm.run(
            ExitWithLiveArrays.class,
            List.of(),
            List.of(NativeFixtures.bulkDatabase().toString()),
            90);
    String output = child.output();
    assertEquals(0, child.exitValue(), output);
    assertTrue(output.contains("LIVE 3"), "a stream and two arrays were live: " + output);
  }
}
