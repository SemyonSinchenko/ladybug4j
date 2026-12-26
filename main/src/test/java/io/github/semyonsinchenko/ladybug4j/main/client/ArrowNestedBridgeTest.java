package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.TestDatabases;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.arrow.c.ArrowArray;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.ArrowSchema;
import org.apache.arrow.c.CDataDictionaryProvider;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.DenseUnionVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Bridge lifetime of nested arrays from the test-only {@link NestedTestStreams}, each case with a
 * fixed seed: stream-first and reverse array release, release from foreign threads, release driven
 * by garbage collection, cancellation by releasing a stream with untaken batches, and a database
 * closed while nested arrays stay live. {@code CLIENT_RESULTS} holds the bytes until the final
 * release, and the live-export count and the export allocator return to their baselines.
 */
class ArrowNestedBridgeTest {

  private static final int ROWS = 2_048;
  private static final int BATCHES = 6;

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

  private ArrowArrayStream export(ClientSession session, int batches) {
    ArrowArrayStream stream = ArrowArrayStream.allocateNew(consumer);
    NestedTestStreams.export(session, stream.memoryAddress(), batches, ROWS);
    return stream;
  }

  /** At most {@code limit} arrays of {@code stream}, unimported. */
  private List<ArrowArray> arrays(ArrowArrayStream stream, int limit) throws IOException {
    List<ArrowArray> arrays = new ArrayList<>();
    while (arrays.size() < limit) {
      ArrowArray array = ArrowArray.allocateNew(consumer);
      stream.getNext(array);
      if (array.snapshot().release == 0) {
        array.close();
        break;
      }
      arrays.add(array);
    }
    return arrays;
  }

  private static void release(ArrowArray array) {
    array.release();
    array.close();
  }

  private static void release(ArrowArrayStream stream) {
    stream.release();
    stream.close();
  }

  @Test
  @Timeout(60)
  void importedNestedArraysHoldTheGeneratedValues() throws IOException {
    try (Database database = open();
        ClientSession session = ClientSession.over(database)) {
      ArrowArrayStream stream = export(session, 2);
      try (ArrowReader reader = Data.importArrayStream(consumer, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        long row = 0;
        while (reader.loadNextBatch()) {
          ListVector ints = (ListVector) root.getVector("ints");
          DenseUnionVector choice = (DenseUnionVector) root.getVector("choice");
          for (int i = 0; i < root.getRowCount(); i++, row++) {
            assertEquals(row % 5 == 4, ints.isNull(i));
            if (!ints.isNull(i)) {
              assertEquals(row % 4, ints.getElementEndIndex(i) - ints.getElementStartIndex(i));
            }
            assertEquals(row % 2, choice.getTypeId(i));
            assertEquals(row % 2 == 0 && row % 11 == 10, choice.getObject(i) == null);
          }
        }
        assertEquals(2L * ROWS, row);
      }
      assertEquals(0, clientResultBytes(database));
      stream.close();
    }
  }

  @Test
  @Timeout(60)
  void streamFirstAndReverseArrayReleasesReturnEveryByteOnce() throws IOException {
    try (Database database = open();
        ClientSession session = ClientSession.over(database)) {
      for (boolean streamFirst : new boolean[] {true, false}) {
        ArrowArrayStream stream = export(session, BATCHES);
        List<ArrowArray> arrays = arrays(stream, BATCHES);
        assertEquals(BATCHES, arrays.size());
        assertTrue(clientResultBytes(database) > 0, "the live arrays hold their bytes");
        assertEquals(liveBaseline + 1 + BATCHES, ClientSession.liveExportCount());
        if (streamFirst) {
          release(stream);
        }
        Collections.reverse(arrays);
        for (int i = 0; i < arrays.size(); i++) {
          assertTrue(clientResultBytes(database) > 0, "held until the final release");
          release(arrays.get(i));
        }
        if (!streamFirst) {
          assertTrue(clientResultBytes(database) > 0, "the stream holds its export");
          release(stream);
        }
        assertEquals(0, clientResultBytes(database), "streamFirst " + streamFirst);
      }
      assertEquals(0, database.memory().releaseFailures());
    }
  }

  @Test
  @Timeout(60)
  void foreignThreadsReleaseNestedArraysInRandomOrder() throws Exception {
    SplittableRandom random = new SplittableRandom(0x108_0604L);
    try (Database database = open();
        ClientSession session = ClientSession.over(database)) {
      for (int iteration = 0; iteration < 8; iteration++) {
        ArrowArrayStream stream = export(session, BATCHES);
        List<AutoCloseable> owners = new ArrayList<>(arrays(stream, 1 + random.nextInt(BATCHES)));
        owners.add(stream);
        for (int i = owners.size() - 1; i > 0; i--) {
          Collections.swap(owners, i, random.nextInt(i + 1));
        }
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (AutoCloseable owner : owners) {
          Thread thread =
              new Thread(
                  () -> {
                    try {
                      assertTrue(go.await(10, TimeUnit.SECONDS));
                      switch (owner) {
                        case ArrowArray array -> release(array);
                        case ArrowArrayStream released -> release(released);
                        default -> throw new IllegalStateException(String.valueOf(owner));
                      }
                    } catch (Throwable thrown) {
                      failure.compareAndSet(null, thrown);
                    }
                  });
          thread.start();
          threads.add(thread);
        }
        go.countDown();
        for (Thread thread : threads) {
          thread.join(TimeUnit.SECONDS.toMillis(10));
          assertTrue(!thread.isAlive(), "a release thread did not end");
        }
        assertEquals(null, failure.get());
        assertEquals(0, clientResultBytes(database), "iteration " + iteration);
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
      int count;
      {
        ArrowArrayStream stream = export(session, BATCHES);
        List<ArrowArray> arrays = arrays(stream, BATCHES);
        count = arrays.size() + 1;
        for (ArrowArray array : arrays) {
          register(cleaner, new Object(), array, released);
        }
        register(cleaner, new Object(), stream, released);
      }
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (released.get() < count) {
        assertTrue(System.nanoTime() < deadline, "the collector never released every structure");
        System.gc();
        Thread.sleep(10);
      }
      assertEquals(0, clientResultBytes(database));
      assertEquals(0, database.memory().releaseFailures());
    }
  }

  private static void register(
      Cleaner cleaner, Object owner, AutoCloseable structure, AtomicInteger released) {
    cleaner.register(
        owner,
        () -> {
          switch (structure) {
            case ArrowArray array -> release(array);
            case ArrowArrayStream stream -> release(stream);
            default -> throw new IllegalStateException(String.valueOf(structure));
          }
          released.incrementAndGet();
        });
  }

  @Test
  @Timeout(60)
  void releasingAStreamWithUntakenBatchesCancelsItAndKeepsTakenArraysReadable() throws IOException {
    try (Database database = open();
        ClientSession session = ClientSession.over(database)) {
      ArrowArrayStream stream = export(session, BATCHES);
      List<ArrowArray> arrays = arrays(stream, 2);
      long held = clientResultBytes(database);
      release(stream);
      assertEquals(held, clientResultBytes(database), "taken arrays keep their bytes");
      assertEquals(liveBaseline + 2, ClientSession.liveExportCount());
      for (ArrowArray array : arrays) {
        release(array);
      }
      assertEquals(0, clientResultBytes(database));
    }
  }

  @Test
  @Timeout(60)
  void aClosedDatabaseLeavesLiveNestedArraysReadableUntilTheirRelease() throws IOException {
    Database database = open();
    ClientSession session = ClientSession.over(database);
    ArrowArrayStream stream = export(session, BATCHES);
    try (ArrowSchema schema = ArrowSchema.allocateNew(consumer);
        CDataDictionaryProvider provider = new CDataDictionaryProvider()) {
      stream.getSchema(schema);
      Schema imported = Data.importSchema(consumer, schema, provider);
      List<ArrowArray> arrays = arrays(stream, 3);
      release(stream);
      long held = clientResultBytes(database);
      assertTrue(held > 0);
      session.close();
      database.close();
      assertEquals(held, clientResultBytes(database), "CLIENT_RESULTS still accounts the arrays");
      long row = 0;
      try (VectorSchemaRoot root = VectorSchemaRoot.create(imported, consumer)) {
        for (ArrowArray array : arrays) {
          assertTrue(clientResultBytes(database) > 0, "held until the final release");
          Data.importIntoVectorSchemaRoot(consumer, array, root, provider);
          ListVector ints = (ListVector) root.getVector("ints");
          for (int i = 0; i < root.getRowCount(); i++, row++) {
            assertEquals(row % 5 == 4, ints.isNull(i));
          }
          array.close();
        }
      }
      assertEquals(3L * ROWS, row);
    }
    assertEquals(0, clientResultBytes(database), "the final release returns the bytes once");
    assertEquals(0, database.memory().releaseFailures());
  }
}
