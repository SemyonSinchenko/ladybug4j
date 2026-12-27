package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.function.IntFunction;
import org.junit.jupiter.api.Test;

/**
 * "One allocation per chunk" for nested key columns: the fixed-size nested metadata (list offsets,
 * union type IDs and offsets, validity) and every struct-field and fixed-list descendant of a
 * hash-chunk column are members of the chunk's single allocation; only list children and union
 * members, which grow with the stored data, own buffers of their own.
 */
class HashTableNestedChunkAllocationTest {

  private static final LogicalType STRUCT_WITH_ARRAY =
      LogicalType.struct(
          List.of(
              new StructField("a", LogicalType.INT64),
              new StructField("b", LogicalType.array(LogicalType.INT64, 2))));

  private final MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());

  private long ownersOutstanding() {
    return governor.metrics().snapshot().ownersOutstanding();
  }

  /** The owners a growable child domain of {@code layout} allocates on its own. */
  private long childDomainOwners(VectorLayout layout, HashTableFixture fixture) {
    long before = ownersOutstanding();
    ValueVector child = ValueVector.allocateChild(layout, 256, governor, fixture.scope, 256);
    long owners = ownersOutstanding() - before;
    child.closeAndReleaseStorage();
    return owners;
  }

  /** Appends rows that fill two chunks and open a third, and returns the owners per chunk. */
  private long ownersPerChunk(
      HashTableFixture fixture, IntFunction<Object> value, long expectedPerChunk) {
    long before = ownersOutstanding();
    Object[][] rows = new Object[fixture.rowsOpeningChunk(3)][];
    for (int i = 0; i < rows.length; i++) {
      rows[i] = new Object[] {value.apply(i)};
    }
    HashTable.WorkerPartitions worker = fixture.append(0, rows, 0);
    assertEquals(3, worker.chunkCount(0));
    long owners = ownersOutstanding() - before;
    assertEquals(3 * expectedPerChunk, owners, "owners of three chunks");
    // The stored values read back through the chunk-tree stores.
    long row = 0;
    for (int c = 0; c < 3; c++) {
      ValueVector store = worker.keys(handle(c)).nestedStore(0);
      VectorView view = store.storeView();
      MemorySegment region = worker.stateRegion(handle(c));
      assertInside(region, fixedSegment(view), "chunk " + c + " fixed-size nested buffer");
      for (int local = 0; local < worker.chunkRows(0, c); local++, row++) {
        assertEquals(
            NestedKeyTypes.normalized(value.apply((int) row)),
            NestedKeyTypes.normalized(NestedTestValues.read(view, local)),
            "chunk " + c + " row " + local);
      }
    }
    worker.close();
    assertEquals(before, ownersOutstanding(), "closing the partitions returns every owner");
    return owners / 3;
  }

  /** A worker handle of row 0 of chunk {@code c} of partition 0. */
  private static long handle(int c) {
    return (long) c << 20;
  }

  /** The first fixed-size buffer of a store node: offsets of a list, union or string, or a leaf. */
  private static MemorySegment fixedSegment(VectorView view) {
    return switch (view.layout().form()) {
      case LIST, DENSE_UNION, UTF8 -> view.offsets();
      case STRUCT, FIXED_LIST -> fixedSegment(view.child(0));
      case BOOLEAN, FIXED_WIDTH -> view.data();
      case INTERNAL_ID, UNSUPPORTED -> throw new AssertionError(view.layout());
    };
  }

  private static void assertInside(MemorySegment region, MemorySegment segment, String what) {
    long start = region.address();
    assertTrue(
        segment.address() >= start
            && segment.address() + segment.byteSize() <= start + region.byteSize(),
        what + " lies in the chunk's allocation");
  }

  private HashTableFixture fixture(LogicalType type) {
    return HashTableFixture.nested(
        governor,
        ExecutionOptions.withThreads(1).withHashPartitionBits(0).withJoinChunkShift(20),
        List.of(type),
        KeyEquality.GROUPING,
        false);
  }

  @Test
  void aStructWithAnArrayFieldHoldsOneOwnerPerChunk() {
    try (HashTableFixture fixture = fixture(STRUCT_WITH_ARRAY)) {
      ownersPerChunk(
          fixture,
          i -> i % 9 == 0 ? null : struct((long) i, list((long) -i, i % 4 == 0 ? null : 7L)),
          1);
    }
  }

  @Test
  void anArrayKeyHoldsOneOwnerPerChunk() {
    try (HashTableFixture fixture = fixture(NestedKeyTypes.ARRAY_STRING)) {
      // Its string leaf keeps a growable data region of its own: one more owner.
      ownersPerChunk(fixture, i -> list("s" + i, i % 3 == 0 ? null : ""), 2);
    }
  }

  @Test
  void aListKeyAddsOnlyItsChildStoreOwners() {
    try (HashTableFixture fixture = fixture(NestedKeyTypes.LIST_INT64)) {
      VectorLayout child = NestedVectors.layoutOf(NestedKeyTypes.LIST_INT64).child(0);
      long childOwners = childDomainOwners(child, fixture);
      ownersPerChunk(
          fixture, i -> i % 5 == 0 ? list() : list((long) i, (long) i + 1), 1 + childOwners);
    }
  }

  @Test
  void aUnionKeyAddsOnlyItsMemberStoreOwners() {
    try (HashTableFixture fixture = fixture(NestedKeyTypes.UNION_INT64_INT64)) {
      VectorLayout layout = NestedVectors.layoutOf(NestedKeyTypes.UNION_INT64_INT64);
      long memberOwners =
          childDomainOwners(layout.child(0), fixture) + childDomainOwners(layout.child(1), fixture);
      ownersPerChunk(fixture, i -> union(i % 2, (long) i), 1 + memberOwners);
    }
  }
}
