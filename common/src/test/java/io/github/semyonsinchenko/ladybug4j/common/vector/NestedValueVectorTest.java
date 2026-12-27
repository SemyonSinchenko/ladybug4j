package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Nested vectors: Arrow buffer forms with independent child domains, empty and null distinctions,
 * transactional allocation and adoption, batch validation of offsets and union rows, zero-copy
 * slices that outlive their parent, selections that never compact children, child-domain growth,
 * and recursive publication tails. Every test closes back to the governor's baseline.
 */
class NestedValueVectorTest {

  private static final VectorLayout INT64 = VectorLayout.fixedWidth(8, true);
  private static final VectorLayout INT32 = VectorLayout.fixedWidth(4, true);
  private static final VectorLayout STRING = VectorLayout.utf8(true);
  private static final VectorLayout BOOL = VectorLayout.booleanLayout(true);
  private static final VectorLayout LIST_INT64 = VectorLayout.list(INT64, true);
  private static final VectorLayout UNION =
      VectorLayout.denseUnion(List.of("i", "s"), List.of(INT64, STRING));

  private MemoryMetrics metrics;
  private MemoryGovernor governor;
  private MemoryScope scope;

  @BeforeEach
  void open() {
    metrics = new MemoryMetrics();
    governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    scope = MemoryScope.create("nested", ScopeRole.WORKER);
  }

  @AfterEach
  void closeScope() {
    scope.close();
    assertEquals(0, metrics.snapshot().currentBytes(), "every byte returns to the governor");
  }

  @Test
  void everyFormAllocatesItsArrowBuffersAndChildren() {
    VectorLayout struct = VectorLayout.struct(List.of("a", "b"), List.of(BOOL, LIST_INT64), true);
    VectorLayout array = VectorLayout.fixedList(VectorLayout.list(STRING, true), 2, false);
    try (DataChunk chunk = DataChunk.create(8, governor, scope)) {
      ValueVector list = ValueVector.allocate(LIST_INT64, 8, chunk.state(), governor, scope, 3);
      ValueVector fixed = ValueVector.allocate(array, 8, chunk.state(), governor, scope, 0);
      ValueVector record = ValueVector.allocate(struct, 8, chunk.state(), governor, scope);
      ValueVector union = ValueVector.allocate(UNION, 8, chunk.state(), governor, scope, 0);
      chunk.setVector(0, list);
      chunk.setVector(1, fixed);
      chunk.setVector(2, record);
      chunk.setVector(3, union);

      assertTrue(list.offsetData().byteSize() >= 36, "(8 + 1) int32 offsets");
      assertEquals(3, list.child(0).capacity(), "independent list child domain");
      assertNull(list.child(0).state(), "children have no batch state");
      assertThrows(IllegalStateException.class, list::dataSnapshot);
      assertEquals(16, fixed.child(0).capacity(), "a fixed-list child covers capacity * size");
      assertEquals(0, fixed.child(0).child(0).capacity(), "empty grandchild domain");
      assertEquals(8, record.child(0).capacity(), "struct fields cover the parent rows");
      assertEquals(8, record.child(1).capacity());
      assertEquals(8, record.child(1).child(0).capacity());
      assertTrue(union.dataSnapshot().byteSize() >= 8, "int8 type IDs");
      assertTrue(union.offsetData().byteSize() >= 32, "int32 offsets");
      assertTrue(union.validitySegment().byteSize() >= 1, "execution-only parent validity");
      assertEquals(0, union.child(0).capacity());
      assertEquals(2, union.childCount());
      assertThrows(IndexOutOfBoundsException.class, () -> union.child(2));
    }
  }

  @Test
  void topLevelCapacityStaysPositive() {
    try (DataChunk chunk = DataChunk.create(1, governor, scope)) {
      assertThrows(
          IllegalArgumentException.class,
          () -> ValueVector.allocate(LIST_INT64, 0, chunk.state(), governor, scope));
      assertThrows(IllegalArgumentException.class, () -> DataChunk.create(0, governor, scope));
    }
  }

  @Test
  void emptyNullAndNestedNullListsStayDistinct() {
    try (DataChunk chunk = DataChunk.create(4, governor, scope)) {
      ValueVector list = ValueVector.allocate(LIST_INT64, 4, chunk.state(), governor, scope, 0);
      chunk.setVector(0, list);
      // [] , null, [1, null], [] over a child domain that starts empty.
      list.ensureChildCapacity(0, 2);
      ValueVector child = list.child(0);
      child.setLong(0, 1);
      child.setNull(1);
      child.setBaseAndCount(0, 2);
      int[] offsets = {0, 0, 0, 2, 2};
      for (int i = 0; i < offsets.length; i++) {
        list.setListOffset(i, offsets[i]);
      }
      list.setNull(1);
      list.setBaseAndCount(0, 4);

      VectorView view = list.view();
      assertTrue(view.isValid(0));
      assertEquals(0, view.listEnd(0) - view.listStart(0), "empty list");
      assertFalse(view.isValid(1), "null list");
      assertEquals(2, view.listEnd(2) - view.listStart(2));
      VectorView elements = view.child(0);
      assertTrue(elements.isValid(view.listStart(2)));
      assertEquals(1, elements.getLong(view.listStart(2)));
      assertFalse(elements.isValid(view.listStart(2) + 1), "null element");
      assertTrue(view.isValid(3));
      assertEquals(0, view.listEnd(3) - view.listStart(3));
    }
  }

  @Test
  void zeroLengthChildDomainsPublishEmptyLists() {
    try (DataChunk chunk = DataChunk.create(3, governor, scope)) {
      ValueVector list = ValueVector.allocate(LIST_INT64, 3, chunk.state(), governor, scope, 0);
      chunk.setVector(0, list);
      list.setNull(2);
      list.setBaseAndCount(0, 3);
      VectorView view = list.view();
      assertEquals(0, view.child(0).count());
      assertEquals(0, view.listEnd(0) - view.listStart(0));
      assertTrue(view.isValid(0));
      assertFalse(view.isValid(2));
    }
  }

  @Test
  void nullStructAndValidStructWithNullFieldsStayDistinct() {
    VectorLayout layout = VectorLayout.struct(List.of("a", "b"), List.of(INT64, STRING), true);
    try (DataChunk chunk = DataChunk.create(3, governor, scope)) {
      ValueVector struct = ValueVector.allocate(layout, 3, chunk.state(), governor, scope);
      chunk.setVector(0, struct);
      struct.child(0).setLong(0, 7);
      struct.child(1).appendUtf8(0, "x".getBytes(StandardCharsets.UTF_8));
      struct.setNull(1);
      struct.child(0).setNull(2);
      struct.child(1).setNull(2);
      struct.setBaseAndCount(0, 3);
      assertEquals(3, struct.child(0).count(), "struct fields follow the parent window");

      VectorView view = struct.view();
      assertTrue(view.isValid(0));
      assertEquals(7, view.child(0).getLong(0));
      assertFalse(view.isValid(1), "null struct");
      assertTrue(view.isValid(2), "valid struct ...");
      assertFalse(view.child(0).isValid(2), "... with null fields");
      assertFalse(view.child(1).isValid(2));
      // Parent nulls mask but never rewrite children.
      assertTrue(view.child(0).isValid(1));
    }
  }

  @Test
  void unionNullComesFromParentValidityNotTheActiveMember() {
    try (DataChunk chunk = DataChunk.create(3, governor, scope)) {
      ValueVector union = ValueVector.allocate(UNION, 3, chunk.state(), governor, scope, 3);
      chunk.setVector(0, union);
      ValueVector ints = union.child(0);
      ValueVector strings = union.child(1);
      // Row 0 is a null union, row 1 a valid union with a null active INT64 member, row 2 a valid
      // union with a value.
      ints.setNull(0);
      ints.setNull(1);
      ints.setLong(2, 42);
      ints.setBaseAndCount(0, 3);
      strings.setBaseAndCount(0, 0);
      union.setNullUnionRow(0, 0);
      union.setUnionRow(1, (byte) 0, 1);
      union.setUnionRow(2, (byte) 0, 2);
      union.setBaseAndCount(0, 3);

      assertTrue(union.isNull(0), "a null union row");
      assertFalse(union.isNull(1), "a valid union with a null active member value");
      assertFalse(union.isNull(2));
      assertTrue(union.layout().nullable(), "execution-only union validity bitmap");
      VectorView view = union.view();
      assertFalse(view.isValid(0));
      assertTrue(view.isValid(1));
      assertTrue(view.isValid(2));
      assertTrue(view.mayHaveNulls());
      assertEquals(0, view.typeId(0), "a null union references member zero");
      assertFalse(view.child(0).isValid(view.unionOffset(1)), "null active member stays null");
      assertEquals(42, view.child(0).getLong(view.unionOffset(2)));
    }
  }

  @Test
  void alternatingUnionOffsetsAreAcceptedAndRepeatedOrDecreasingOnesRejected() {
    try (DataChunk chunk = DataChunk.create(4, governor, scope)) {
      ValueVector union = ValueVector.allocate(UNION, 4, chunk.state(), governor, scope, 4);
      chunk.setVector(0, union);
      union.child(0).setBaseAndCount(0, 2);
      union.child(1).setBaseAndCount(0, 2);
      // Members 0, 1, 0, 1 at offsets 0, 0, 1, 1: not globally monotonic, increasing per member.
      union.setUnionRow(0, (byte) 0, 0);
      union.setUnionRow(1, (byte) 1, 0);
      union.setUnionRow(2, (byte) 0, 1);
      union.setUnionRow(3, (byte) 1, 1);
      union.setBaseAndCount(0, 4);
      assertEquals(4, union.view().count());

      union.setUnionRow(2, (byte) 0, 0);
      assertThrows(IllegalStateException.class, union::view, "repeated member offset");
      union.setUnionRow(0, (byte) 0, 1);
      assertThrows(IllegalStateException.class, union::view, "decreasing member offset");
      union.setUnionRow(0, (byte) 0, 0);
      union.setUnionRow(2, (byte) 0, 2);
      assertThrows(IllegalStateException.class, union::view, "offset beyond the member count");
      union.setUnionRow(2, (byte) 2, 1);
      assertThrows(IllegalStateException.class, union::view, "undeclared type ID");
      union.setUnionRow(2, (byte) -1, 1);
      assertThrows(IllegalStateException.class, union::view, "negative type ID");
      union.setUnionRow(2, (byte) 0, -1);
      assertThrows(IllegalStateException.class, union::view, "negative offset");
    }
  }

  @Test
  void malformedListOffsetsFailBeforeAViewEscapes() {
    try (DataChunk chunk = DataChunk.create(3, governor, scope)) {
      ValueVector list = ValueVector.allocate(LIST_INT64, 3, chunk.state(), governor, scope, 4);
      chunk.setVector(0, list);
      list.child(0).setBaseAndCount(0, 4);
      setOffsets(list, 0, 1, 3, 4);
      list.setBaseAndCount(0, 3);
      assertEquals(3, list.view().count());

      setOffsets(list, 0, 3, 1, 4);
      assertThrows(IllegalStateException.class, list::view, "nonmonotonic");
      setOffsets(list, -1, 1, 3, 4);
      assertThrows(IllegalStateException.class, list::view, "negative");
      setOffsets(list, 0, 1, 3, 5);
      assertThrows(IllegalStateException.class, list::view, "terminal beyond the child count");
      // A null parent row does not exempt its offsets.
      list.setNull(1);
      setOffsets(list, 0, 9, 3, 4);
      assertThrows(IllegalStateException.class, list::view, "null rows are still checked");
    }
  }

  @Test
  void adoptionValidatesCompleteNestedContent() {
    try (DataChunk chunk = DataChunk.create(2, governor, scope)) {
      // A list of two rows over three adopted INT64 child values.
      MemoryOwner childValues = owner(24);
      MemoryOwner childValidity = owner(1);
      setByte(childValidity, 0, 0b111);
      ValueVector child =
          ValueVector.adoptChild(
              INT64, 3, List.of(childValues, childValidity), List.of(), governor, scope);
      child.setBaseAndCount(0, 3);
      MemoryOwner offsets = owner(12);
      MemoryOwner validity = owner(1);
      setByte(validity, 0, 0b11);
      writeInts(offsets, 0, 2, 3);
      ValueVector list =
          ValueVector.adoptBuffers(
              LIST_INT64,
              2,
              chunk.state(),
              List.of(offsets, validity),
              List.of(child),
              governor,
              scope);
      chunk.setVector(0, list);
      list.setBaseAndCount(0, 2);
      assertEquals(1, list.view().listEnd(1) - list.view().listStart(1));
      assertSame(child, list.child(0));
      // An adopted child cannot be adopted twice.
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  LIST_INT64,
                  2,
                  chunk.state(),
                  List.of(offsets, validity),
                  List.of(child),
                  governor,
                  scope));

      // Missing terminal entry: the offsets buffer cannot cover capacity + 1 entries.
      ValueVector other = allocatedChild(INT64, 3);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  LIST_INT64,
                  2,
                  chunk.state(),
                  List.of(owner(8), owner(1)),
                  List.of(other),
                  governor,
                  scope));
      // Terminal offset beyond the child count.
      MemoryOwner beyond = owner(12);
      writeInts(beyond, 0, 2, 4);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  LIST_INT64,
                  2,
                  chunk.state(),
                  List.of(beyond, owner(1)),
                  List.of(other),
                  governor,
                  scope));
      // A struct child too short for its parent rows.
      VectorLayout struct = VectorLayout.struct(List.of("a"), List.of(INT64), false);
      ValueVector shortField = allocatedChild(INT64, 1);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  struct, 2, chunk.state(), List.of(), List.of(shortField), governor, scope));
      // Missing children and a mismatched child layout.
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  struct, 2, chunk.state(), List.of(), List.of(), governor, scope));
      ValueVector wrongLayout = allocatedChild(INT32, 2);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  struct, 2, chunk.state(), List.of(), List.of(wrongLayout), governor, scope));
      // Union row naming an undeclared member.
      MemoryOwner typeIds = owner(2);
      setByte(typeIds, 1, 5);
      ValueVector ints = allocatedChild(INT64, 2);
      ints.setBaseAndCount(0, 2);
      ValueVector strings = allocatedChild(STRING, 0);
      assertThrows(
          IllegalArgumentException.class,
          () ->
              ValueVector.adoptBuffers(
                  UNION,
                  2,
                  chunk.state(),
                  List.of(typeIds, owner(8)),
                  List.of(ints, strings),
                  governor,
                  scope));
      for (ValueVector unadopted : List.of(other, shortField, wrongLayout, ints, strings)) {
        unadopted.close();
      }
    }
  }

  @Test
  void deniedDescendantAllocationRollsBackEveryOwner() {
    VectorLayout deep =
        VectorLayout.struct(
            List.of("a", "b"),
            List.of(INT64, VectorLayout.list(VectorLayout.fixedList(INT64, 64, true), true)),
            true);
    MemoryMetrics limitedMetrics = new MemoryMetrics();
    long treeBytes = ValueVector.treeAllocationBytes(deep, 64, 64);
    // Enough for the state and the first buffers, not for the fixed-list grandchild.
    MemoryGovernor limited = new MemoryGovernor(treeBytes / 2 + 4096, limitedMetrics);
    try (MemoryScope limitedScope = MemoryScope.create("limited", ScopeRole.WORKER);
        DataChunk chunk = DataChunk.create(64, limited, limitedScope)) {
      MemoryMetrics.Snapshot before = limitedMetrics.snapshot();
      assertThrows(
          MemoryLimitExceededException.class,
          () -> ValueVector.allocate(deep, 64, chunk.state(), limited, limitedScope, 64));
      MemoryMetrics.Snapshot after = limitedMetrics.snapshot();
      assertEquals(before.currentBytes(), after.currentBytes(), "bytes back to baseline");
      assertEquals(
          after.ownersAllocated() - before.ownersAllocated(),
          after.ownersReleased() - before.ownersReleased(),
          "every owner created for the failed tree was released");
      assertEquals(
          after.leasesRetained() - before.leasesRetained(),
          after.leasesReleased() - before.leasesReleased(),
          "every lease taken for the failed tree was closed");
    }
  }

  @Test
  void unsupportedDescendantFailsBeforeAnyChildAllocation() {
    long owners = metrics.snapshot().ownersAllocated();
    assertThrows(
        UnsupportedFeatureException.class,
        () ->
            VectorLayout.struct(
                List.of("a", "j"), List.of(INT64, VectorLayout.unsupported("JSON")), true));
    assertEquals(owners, metrics.snapshot().ownersAllocated());
  }

  @Test
  void slicesRetainChildrenAndOutliveTheirParent() {
    VectorLayout layout =
        VectorLayout.struct(
            List.of("i", "l", "a"),
            List.of(INT32, LIST_INT64, VectorLayout.fixedList(INT64, 2, true)),
            true);
    ValueVector slice;
    try (DataChunk chunk = DataChunk.create(10, governor, scope)) {
      ValueVector struct = ValueVector.allocate(layout, 10, chunk.state(), governor, scope, 10);
      chunk.setVector(0, struct);
      ValueVector ints = struct.child(0);
      ValueVector list = struct.child(1);
      ValueVector array = struct.child(2);
      for (int row = 0; row < 10; row++) {
        ints.setInt(row, row * 10);
        list.child(0).setLong(row, 100 + row);
        list.setListOffset(row + 1, row + 1);
        array.child(0).setLong(2 * row, row);
        array.child(0).setLong(2 * row + 1, -row);
      }
      list.child(0).setBaseAndCount(0, 10);
      ints.setNull(4);
      struct.setBaseAndCount(0, 10);
      long childAddress = list.child(0).dataSnapshot().address();
      // A nonzero, unaligned parent base: INT32 rows start mid-word and validity mid-byte.
      slice = struct.slice(3, 5);
      struct.close();
      assertTrue(struct.isClosed());
      assertTrue(ints.isClosed(), "parent close closes its children");

      VectorView view = slice.view();
      assertEquals(5, view.count());
      assertEquals(3, view.base());
      for (int row = 0; row < 5; row++) {
        int original = row + 3;
        assertEquals(original != 4, view.child(0).isValid(row));
        if (original != 4) {
          assertEquals(original * 10, view.child(0).getInt(row));
        }
        VectorView lists = view.child(1);
        assertEquals(original, lists.listStart(row), "list offsets are preserved, not rebased");
        assertEquals(100 + original, lists.child(0).getLong(lists.listStart(row)));
        VectorView arrays = view.child(2).child(0);
        assertEquals(original, arrays.getLong(2 * row));
        assertEquals(-original, arrays.getLong(2 * row + 1));
      }
      assertEquals(10, view.child(1).child(0).count(), "list child domain retained whole");
      assertEquals(childAddress, slice.child(1).child(0).dataSnapshot().address(), "no copy");
    }
    // The slice still reads after the chunk and the original vector closed.
    assertEquals(70, slice.view().child(0).getInt(4));
    slice.close();
    assertEquals(0, metrics.snapshot().compactions());
  }

  @Test
  void parentSelectionsNeverCompactOrMoveChildren() {
    try (DataChunk chunk = DataChunk.create(6, governor, scope)) {
      ValueVector list = ValueVector.allocate(LIST_INT64, 6, chunk.state(), governor, scope, 12);
      chunk.setVector(0, list);
      for (int row = 0; row < 6; row++) {
        list.child(0).setLong(2 * row, row);
        list.child(0).setLong(2 * row + 1, row * row);
        list.setListOffset(row + 1, 2 * row + 2);
      }
      list.child(0).setBaseAndCount(0, 12);
      list.setBaseAndCount(0, 6);
      long address = list.child(0).dataSnapshot().address();
      int[] expected = {1, 3, 4};
      List<SelectionVector> selections = new ArrayList<>();
      selections.add(SelectionVector.indexed(expected, 6, governor, scope));
      selections.add(SelectionVector.bitmask(new long[] {0b11010}, 3, 6, governor, scope));
      long[] sums = new long[3];
      for (int s = 0; s < 2; s++) {
        SelectionVector selection = selections.get(s);
        chunk.setSelection(selection);
        VectorView view = list.view();
        for (int position = selection.nextPosition(0);
            position >= 0;
            position = position + 1 < 6 ? selection.nextPosition(position + 1) : -1) {
          for (int e = view.listStart(position); e < view.listEnd(position); e++) {
            sums[s] += view.child(0).getLong(e);
          }
        }
        assertEquals(12, view.child(0).count(), "child count unchanged under selection");
        assertEquals(address, list.child(0).dataSnapshot().address(), "child not moved");
      }
      SelectionVector all = SelectionVector.all(1, 4);
      chunk.setSelection(all);
      VectorView view = list.view();
      for (int position = 1; position < 5; position++) {
        if (position != 2) {
          for (int e = view.listStart(position); e < view.listEnd(position); e++) {
            sums[2] += view.child(0).getLong(e);
          }
        }
      }
      assertEquals(1 + 1 + 3 + 9 + 4 + 16, sums[0]);
      assertEquals(sums[0], sums[1]);
      assertEquals(sums[0], sums[2]);
      assertEquals(0, metrics.snapshot().compactions(), "no compaction recorded");
      for (SelectionVector selection : selections) {
        selection.close();
      }
    }
  }

  @Test
  void childDomainsGrowGeometricallyAndKeepTheirValues() {
    VectorLayout layout =
        VectorLayout.list(
            VectorLayout.struct(List.of("k", "v"), List.of(STRING, INT64), true), true);
    try (DataChunk chunk = DataChunk.create(2, governor, scope)) {
      ValueVector map = ValueVector.allocate(layout, 2, chunk.state(), governor, scope, 1);
      chunk.setVector(0, map);
      ValueVector entries = map.child(0);
      entries.child(0).appendUtf8(0, "a".getBytes(StandardCharsets.UTF_8));
      entries.child(1).setLong(0, 1);
      long resizesBefore = metrics.snapshot().resizes();
      map.ensureChildCapacity(0, 3);
      assertEquals(3, entries.capacity());
      assertEquals(3, entries.child(0).capacity(), "struct fields grow with their parent");
      map.ensureChildCapacity(0, 4);
      assertEquals(6, entries.capacity(), "geometric growth");
      assertTrue(metrics.snapshot().resizes() > resizesBefore);
      entries.child(0).appendUtf8(1, "bb".getBytes(StandardCharsets.UTF_8));
      entries.child(1).setLong(1, 2);
      entries.child(1).setNull(2);
      entries.child(0).appendUtf8(2, new byte[0]);
      entries.setBaseAndCount(0, 3);
      setOffsets(map, 0, 1, 3);
      map.setBaseAndCount(0, 2);
      VectorView view = map.view();
      VectorView keys = view.child(0).child(0);
      VectorView values = view.child(0).child(1);
      assertEquals(1, keys.utf8End(0) - keys.utf8Start(0));
      assertEquals(2, keys.utf8End(1) - keys.utf8Start(1));
      assertEquals(1, values.getLong(0));
      assertEquals(2, values.getLong(1));
      assertFalse(values.isValid(2));
      assertTrue(view.child(0).isValid(2), "new child rows start valid");
      assertThrows(IllegalStateException.class, () -> entries.ensureChildCapacity(0, 1));
      ValueVector slice = map.slice(0, 1);
      assertThrows(IllegalStateException.class, () -> slice.ensureChildCapacity(0, 100));
      slice.close();
    }
  }

  @Test
  void deniedChildGrowthLeavesThePreviousStorageUsable() {
    MemoryMetrics limitedMetrics = new MemoryMetrics();
    MemoryGovernor limited = new MemoryGovernor(64 << 10, limitedMetrics);
    try (MemoryScope limitedScope = MemoryScope.create("limited", ScopeRole.WORKER);
        DataChunk chunk = DataChunk.create(4, limited, limitedScope)) {
      ValueVector list =
          ValueVector.allocate(LIST_INT64, 4, chunk.state(), limited, limitedScope, 2);
      chunk.setVector(0, list);
      list.child(0).setLong(1, 42);
      long bytes = limitedMetrics.snapshot().currentBytes();
      assertThrows(
          MemoryLimitExceededException.class, () -> list.ensureChildCapacity(0, 1_000_000));
      assertEquals(bytes, limitedMetrics.snapshot().currentBytes());
      assertEquals(2, list.child(0).capacity());
      assertEquals(42, list.child(0).getLong(1));
    }
  }

  @Test
  void publicationTailsAreClearedAtEveryNullableNode() {
    VectorLayout layout = VectorLayout.struct(List.of("a", "l"), List.of(INT64, LIST_INT64), true);
    try (DataChunk chunk = DataChunk.create(16, governor, scope)) {
      ValueVector struct = ValueVector.allocate(layout, 16, chunk.state(), governor, scope, 16);
      chunk.setVector(0, struct);
      ValueVector elements = struct.child(1).child(0);
      elements.setBaseAndCount(0, 3);
      struct.setBaseAndCount(0, 5);
      struct.clearPublicationTails();
      for (MemorySegment validity :
          List.of(
              struct.validitySegment(),
              struct.child(0).validitySegment(),
              struct.child(1).validitySegment())) {
        assertEquals(0b0001_1111, validity.get(ValueLayout.JAVA_BYTE, 0) & 0xFF);
      }
      assertEquals(0b0000_0111, elements.validitySegment().get(ValueLayout.JAVA_BYTE, 0) & 0xFF);
    }
  }

  @Test
  void unionPublicationTailIsClearedLikeAnyNullableNode() {
    try (DataChunk chunk = DataChunk.create(16, governor, scope)) {
      ValueVector union = ValueVector.allocate(UNION, 16, chunk.state(), governor, scope, 16);
      chunk.setVector(0, union);
      union.child(0).setBaseAndCount(0, 3);
      for (int row = 0; row < 3; row++) {
        union.child(0).setLong(row, row);
      }
      union.setUnionRow(0, (byte) 0, 0);
      union.setUnionRow(1, (byte) 1, 0);
      union.setUnionRow(2, (byte) 0, 1);
      union.setNullUnionRow(3, 2);
      union.setBaseAndCount(0, 5);
      union.clearPublicationTails();
      assertEquals(
          0b0001_0111,
          union.validitySegment().get(ValueLayout.JAVA_BYTE, 0) & 0xFF,
          "the null union bit at row 3 and the valid rows stay, every tail bit is cleared");
    }
  }

  @Test
  void unionSlicesAtANonzeroBaseReadTheSameRows() {
    try (DataChunk chunk = DataChunk.create(6, governor, scope)) {
      ValueVector union = ValueVector.allocate(UNION, 6, chunk.state(), governor, scope, 6);
      chunk.setVector(0, union);
      ValueVector ints = union.child(0);
      ints.setLong(0, 10);
      ints.setNull(1);
      ints.setLong(2, 30);
      ints.setLong(3, 40);
      ints.setLong(4, 50);
      ints.setBaseAndCount(0, 5);
      union.setUnionRow(0, (byte) 0, 0);
      union.setUnionRow(1, (byte) 0, 1);
      union.setUnionRow(2, (byte) 0, 2);
      union.setNullUnionRow(3, 1);
      union.setUnionRow(4, (byte) 0, 3);
      union.setUnionRow(5, (byte) 0, 4);
      union.setBaseAndCount(0, 6);
      ValueVector slice = union.slice(2, 2);
      try {
        VectorView view = slice.view();
        assertEquals(2, view.count());
        assertTrue(view.isValid(0));
        assertFalse(view.isValid(1), "the sliced null union row stays null");
        assertEquals(30, view.child(0).getLong(view.unionOffset(0)));
        assertEquals(0, view.typeId(1), "a null union names member zero");
        assertEquals(1, view.unionOffset(1), "and its appended null");
      } finally {
        slice.close();
      }
    }
  }

  @Test
  void resetExposesOnlyTheNewBatchAtEveryLevel() {
    try (DataChunk chunk = DataChunk.create(4, governor, scope)) {
      ValueVector union = ValueVector.allocate(UNION, 4, chunk.state(), governor, scope, 4);
      ValueVector list = ValueVector.allocate(LIST_INT64, 4, chunk.state(), governor, scope, 4);
      chunk.setVector(0, union);
      chunk.setVector(1, list);
      union.child(0).setBaseAndCount(0, 1);
      union.setUnionRow(0, (byte) 0, 0);
      union.setBaseAndCount(0, 1);
      list.child(0).setBaseAndCount(0, 4);
      setOffsets(list, 0, 4);
      list.setBaseAndCount(0, 1);
      chunk.reset(0);
      assertEquals(0, union.child(0).count());
      assertEquals(0, list.child(0).count());
      assertEquals(0, list.listOffset(1), "list offsets cleared");
      assertEquals(0, union.offsetData().get(NativeLayouts.LE_INT, 0));
      assertEquals(0, union.view().count());
    }
  }

  @Test
  void storeViewsCheckBoundsWithoutRescanningContent() {
    ValueVector store = ValueVector.allocateChild(LIST_INT64, 2, governor, scope, 2);
    store.child(0).setBaseAndCount(0, 2);
    setOffsets(store, 0, 2, 1);
    store.setBaseAndCount(0, 2);
    assertThrows(IllegalStateException.class, store::view, "the batch read view rescans");
    assertEquals(2, store.storeView().count(), "the store view trusts canonical content");
    try (DataChunk chunk = DataChunk.create(2, governor, scope)) {
      ValueVector batch = ValueVector.allocate(LIST_INT64, 2, chunk.state(), governor, scope);
      chunk.setVector(0, batch);
      assertThrows(IllegalStateException.class, batch::storeView);
    }
    store.closeAndReleaseStorage();
  }

  @Test
  void chunkTreesBorrowEveryFixedSizeBufferFromOneAllocation() {
    VectorLayout layout =
        VectorLayout.struct(
            List.of("a", "s", "f", "l", "u"),
            List.of(INT64, STRING, VectorLayout.fixedList(INT32, 2, true), LIST_INT64, UNION),
            true);
    long[] sizes = ValueVector.chunkTreeBytes(layout, 4);
    long[] offsets =
        io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes.groupOffsets(
            sizes);
    MemoryOwner region = owner(offsets[sizes.length]);
    MemoryOwner.Member[] members = new MemoryOwner.Member[sizes.length];
    for (int i = 0; i < sizes.length; i++) {
      members[i] = new MemoryOwner.Member(region, offsets[i], sizes[i]);
    }
    long ownersBefore = metrics.snapshot().ownersAllocated();
    ValueVector store = ValueVector.allocateChunkTree(layout, 4, members, 0, governor, scope, 2);
    // Own owners only for the growable parts: the string data region, the list child, and the
    // two union members (the second with its own string data region).
    assertEquals(5, metrics.snapshot().ownersAllocated() - ownersBefore);
    NestedTestValuesWriter.write(store);
    VectorView view = store.storeView();
    assertEquals(7, view.child(0).getLong(1));
    assertEquals(3, view.child(2).child(0).getInt(3));
    assertThrows(IllegalStateException.class, () -> store.ensureDomainCapacity(8));
    store.closeAndReleaseStorage();
    assertFalse(region.isClosed(), "the lender's allocation stays the lender's");
    assertEquals(0, region.activeLeases(), "every borrowed lease closed");
    assertThrows(
        IllegalArgumentException.class,
        () -> ValueVector.allocateChunkTree(layout, 8, members, 0, governor, scope, 2));
  }

  /** Writes a few values through the plain vector API. */
  private static final class NestedTestValuesWriter {
    static void write(ValueVector store) {
      store.child(0).setLong(1, 7);
      store.child(2).child(0).setInt(3, 3);
      store.setBaseAndCount(0, 4);
    }
  }

  private void setOffsets(ValueVector list, int... offsets) {
    for (int i = 0; i < offsets.length; i++) {
      list.setListOffset(i, offsets[i]);
    }
  }

  private MemoryOwner owner(long bytes) {
    MemoryOwner owner =
        MemoryOwner.allocate(
            VectorAllocators.allocator(), bytes, MemoryPurpose.DATA, governor, scope);
    try (BufferLease lease = owner.lease()) {
      VectorAllocators.zero(lease.segment());
    }
    return owner;
  }

  private static void setByte(MemoryOwner owner, long index, int value) {
    try (BufferLease lease = owner.lease()) {
      lease.segment().set(ValueLayout.JAVA_BYTE, index, (byte) value);
    }
  }

  private static void writeInts(MemoryOwner owner, int... values) {
    try (BufferLease lease = owner.lease()) {
      for (int i = 0; i < values.length; i++) {
        lease.segment().set(NativeLayouts.LE_INT, (long) i << 2, values[i]);
      }
    }
  }

  private ValueVector allocatedChild(VectorLayout layout, int capacity) {
    return ValueVector.allocateChild(layout, capacity, governor, scope, 0);
  }
}
