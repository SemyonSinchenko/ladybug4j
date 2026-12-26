package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The C Data producer as a C consumer sees it, through downcalls to the struct's own callbacks: the
 * fields of schema and array structs, the release protocol (children released by their parent, a
 * moved child released from its new place, release from a foreign thread), and the stream's schema,
 * batches, end of stream, and error text.
 */
class ArrowCDataTest {

  private static final Linker LINKER = Linker.nativeLinker();
  private static final MethodHandle RELEASE =
      LINKER.downcallHandle(FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
  private static final MethodHandle FILL =
      LINKER.downcallHandle(
          FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
  private static final MethodHandle LAST_ERROR =
      LINKER.downcallHandle(FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));

  private long blockBaseline;
  private int handleBaseline;
  private long failureBaseline;

  @BeforeEach
  void baseline() {
    blockBaseline = ArrowCData.liveBlockBytes();
    handleBaseline = ArrowCData.liveHandles();
    failureBaseline = ArrowCData.callbackFailures();
  }

  @AfterEach
  void everythingReleased() {
    assertEquals(blockBaseline, ArrowCData.liveBlockBytes(), "export blocks freed");
    assertEquals(handleBaseline, ArrowCData.liveHandles(), "handles removed");
    assertEquals(failureBaseline, ArrowCData.callbackFailures(), "no callback failed");
  }

  private static void release(MemorySegment struct, long releaseOffset) throws Throwable {
    MemorySegment function = struct.get(ValueLayout.ADDRESS, releaseOffset);
    assertNotEquals(MemorySegment.NULL, function);
    RELEASE.invokeExact(function, struct);
    assertEquals(MemorySegment.NULL, struct.get(ValueLayout.ADDRESS, releaseOffset));
  }

  private static String string(MemorySegment pointer) {
    return pointer.reinterpret(Long.MAX_VALUE).getString(0, StandardCharsets.UTF_8);
  }

  private static MemorySegment child(MemorySegment struct, long childrenOffset, int c, long size) {
    MemorySegment pointers = struct.get(ValueLayout.ADDRESS, childrenOffset).reinterpret(64);
    return pointers.getAtIndex(ValueLayout.ADDRESS, c).reinterpret(size);
  }

  @Test
  void aSchemaTreeCarriesFormatsNamesFlagsAndMetadata() throws Throwable {
    ArrowCData.Schema schema =
        new ArrowCData.Schema(
            "+s",
            "",
            Map.of(),
            false,
            List.of(
                new ArrowCData.Schema("l", "a", Map.of("k", "vé", "b", ""), true, List.of()),
                ArrowCData.Schema.of("+l", "list", ArrowCData.Schema.of("u", "l").notNullable())));
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment struct = arena.allocate(ArrowCData.schemaBytes());
      struct.fill((byte) 0x5A);
      ArrowCData.exportSchema(schema, struct.address());
      assertEquals("+s", string(struct.get(ValueLayout.ADDRESS, 0)));
      assertEquals(0, struct.get(ValueLayout.JAVA_LONG, 24), "the root is not nullable");
      assertEquals(2, struct.get(ValueLayout.JAVA_LONG, 32));
      assertEquals(MemorySegment.NULL, struct.get(ValueLayout.ADDRESS, 48), "no dictionary");
      MemorySegment a = child(struct, 40, 0, 72);
      assertEquals("l", string(a.get(ValueLayout.ADDRESS, 0)));
      assertEquals("a", string(a.get(ValueLayout.ADDRESS, 8)));
      assertEquals(2, a.get(ValueLayout.JAVA_LONG, 24), "nullable");
      MemorySegment metadata = a.get(ValueLayout.ADDRESS, 16).reinterpret(64);
      ValueLayout.OfInt count = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.nativeOrder());
      assertEquals(2, metadata.get(count, 0));
      assertEquals(1, metadata.get(count, 4));
      assertEquals('b', metadata.get(ValueLayout.JAVA_BYTE, 8), "keys are written sorted");
      MemorySegment list = child(struct, 40, 1, 72);
      assertEquals("+l", string(list.get(ValueLayout.ADDRESS, 0)));
      assertEquals(0, child(list, 40, 0, 72).get(ValueLayout.JAVA_LONG, 24));
      release(struct, 56);
    }
  }

  private static PublicationRetain[] retains(Fixture fixture) {
    return new PublicationRetain[] {fixture.owner.retainForPublication()};
  }

  private record Fixture(NativeAllocator allocator, MemoryScope scope, MemoryOwner owner) {

    static Fixture create() {
      NativeAllocator allocator = new NativeAllocator();
      MemoryScope scope = MemoryScope.create("c data test", ScopeRole.RESULT);
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner owner = MemoryOwner.allocate(allocator, 64, MemoryPurpose.DATA, governor, scope);
      return new Fixture(allocator, scope, owner);
    }

    void close() {
      owner.close();
      scope.close();
      allocator.close();
    }
  }

  private static ArrowCData.Array twoLevelArray(PublicationRetain retain) {
    ArrowCData.Buffer values = new ArrowCData.Buffer(retain, 8, 32);
    ArrowCData.Array leaf =
        new ArrowCData.Array(4, 0, List.of(ArrowCData.Buffer.NONE, values), List.of());
    ArrowCData.Array middle =
        new ArrowCData.Array(4, 1, List.of(ArrowCData.Buffer.NONE), List.of(leaf));
    return new ArrowCData.Array(4, 0, List.of(ArrowCData.Buffer.NONE), List.of(middle, leaf));
  }

  @Test
  void anArrayPointsAtTheRetainedBytesAndItsParentReleasesItsChildren() throws Throwable {
    Fixture fixture = Fixture.create();
    PublicationRetain retain = retains(fixture)[0];
    AtomicInteger released = new AtomicInteger();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment struct = arena.allocate(80);
      ArrowCData.exportArray(
          new ArrowCData.Batch(twoLevelArray(retain), released::incrementAndGet), struct);
      assertEquals(4, struct.get(ValueLayout.JAVA_LONG, 0));
      assertEquals(2, struct.get(ValueLayout.JAVA_LONG, 32));
      MemorySegment middle = child(struct, 48, 0, 80);
      assertEquals(1, middle.get(ValueLayout.JAVA_LONG, 8), "null count");
      MemorySegment leaf = child(middle, 48, 0, 80);
      MemorySegment buffers = leaf.get(ValueLayout.ADDRESS, 40).reinterpret(16);
      assertEquals(MemorySegment.NULL, buffers.getAtIndex(ValueLayout.ADDRESS, 0));
      try (BufferLease lease = fixture.owner.lease()) {
        assertEquals(
            lease.segment().address() + 8, buffers.getAtIndex(ValueLayout.ADDRESS, 1).address());
      }
      release(struct, 64);
      assertEquals(1, released.get());
    } finally {
      retain.close();
      fixture.close();
    }
  }

  @Test
  void aMovedChildIsReleasedFromItsNewPlaceAndTheTreeEndsWithItsLastStruct() throws Throwable {
    Fixture fixture = Fixture.create();
    PublicationRetain retain = retains(fixture)[0];
    AtomicInteger released = new AtomicInteger();
    try (Arena arena = Arena.ofShared()) {
      MemorySegment struct = arena.allocate(80);
      ArrowCData.exportArray(
          new ArrowCData.Batch(twoLevelArray(retain), released::incrementAndGet), struct);
      // Move the second child out, as a consumer may: copy it and mark the old place released.
      MemorySegment old = child(struct, 48, 1, 80);
      MemorySegment moved = arena.allocate(80);
      moved.copyFrom(old);
      old.set(ValueLayout.ADDRESS, 64, MemorySegment.NULL);
      release(struct, 64);
      assertEquals(0, released.get(), "the moved child keeps the tree alive");
      Thread releaser =
          Thread.ofPlatform()
              .start(
                  () -> {
                    try {
                      release(moved, 64);
                    } catch (Throwable failure) {
                      throw new AssertionError(failure);
                    }
                  });
      releaser.join(10_000);
      assertEquals(1, released.get(), "released once, on the foreign thread");
    } finally {
      retain.close();
      fixture.close();
    }
  }

  @Test
  void aClosedRetainFailsTheWriteAndRunsTheReleaseCallbackOnce() {
    Fixture fixture = Fixture.create();
    PublicationRetain retain = retains(fixture)[0];
    retain.close();
    AtomicInteger released = new AtomicInteger();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment struct = arena.allocate(80);
      assertThrows(
          IllegalStateException.class,
          () ->
              ArrowCData.exportArray(
                  new ArrowCData.Batch(twoLevelArray(retain), released::incrementAndGet), struct));
      assertEquals(MemorySegment.NULL, struct.get(ValueLayout.ADDRESS, 64), "nothing to release");
      assertEquals(1, released.get());
    } finally {
      fixture.close();
    }
  }

  private static final class ScriptedStream implements ArrowCData.Stream {

    final Deque<Object> script = new ArrayDeque<>();
    final AtomicInteger releases = new AtomicInteger();
    final AtomicInteger batchReleases = new AtomicInteger();

    @Override
    public ArrowCData.Schema schema() {
      return new ArrowCData.Schema(
          "+s", "", Map.of(), false, List.of(ArrowCData.Schema.of("l", "x")));
    }

    @Override
    public ArrowCData.Batch next() {
      Object step = script.pollFirst();
      if (step instanceof RuntimeException failure) {
        throw failure;
      }
      if (step == null) {
        return null;
      }
      ArrowCData.Array column =
          new ArrowCData.Array(
              0, 0, List.of(ArrowCData.Buffer.NONE, ArrowCData.Buffer.NONE), List.of());
      return new ArrowCData.Batch(
          new ArrowCData.Array(0, 0, List.of(ArrowCData.Buffer.NONE), List.of(column)),
          batchReleases::incrementAndGet);
    }

    @Override
    public void release() {
      releases.incrementAndGet();
    }
  }

  @Test
  void aStreamYieldsItsSchemaBatchesErrorTextAndEnd() throws Throwable {
    ScriptedStream producer = new ScriptedStream();
    producer.script.add("batch");
    producer.script.add(new IllegalStateException("LBJ-test: injected"));
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment stream = arena.allocate(ArrowCData.STREAM_BYTES);
      ArrowCData.exportStream(producer, stream);
      MemorySegment schema = arena.allocate(72);
      assertEquals(0, (int) FILL.invokeExact(stream.get(ValueLayout.ADDRESS, 0), stream, schema));
      assertEquals(1, schema.get(ValueLayout.JAVA_LONG, 32));
      release(schema, 56);

      MemorySegment array = arena.allocate(80);
      MemorySegment getNext = stream.get(ValueLayout.ADDRESS, 8);
      assertEquals(0, (int) FILL.invokeExact(getNext, stream, array));
      release(array, 64);
      assertEquals(1, producer.batchReleases.get());

      assertEquals(5, (int) FILL.invokeExact(getNext, stream, array), "EIO");
      MemorySegment error =
          (MemorySegment) LAST_ERROR.invokeExact(stream.get(ValueLayout.ADDRESS, 16), stream);
      assertEquals("LBJ-test: injected", string(error));

      assertEquals(0, (int) FILL.invokeExact(getNext, stream, array));
      assertEquals(MemorySegment.NULL, array.get(ValueLayout.ADDRESS, 64), "the end");
      MemorySegment noError =
          (MemorySegment) LAST_ERROR.invokeExact(stream.get(ValueLayout.ADDRESS, 16), stream);
      assertEquals(MemorySegment.NULL, noError, "a successful call clears the error");

      release(stream, 24);
      assertEquals(1, producer.releases.get());
    }
    assertTrue(producer.script.isEmpty());
  }
}
