package io.github.semyonsinchenko.ladybug4j.function.row;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.list;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.struct;
import static io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues.union;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The shared nested value operations: canonical copies of every form with nulls, empty children,
 * null union members, and selected or sliced input, with exact descendant copy bytes; the native
 * hash fold derived by hand from {@code vector_hash_functions.cpp}; native nested equality and
 * lexicographic comparison; agreement of every hash and equality path; and a warmed copy loop that
 * allocates nothing per value.
 */
class NestedValuesTest {

  private static final long NULL = NativeFormat.HASH_NULL;
  private static final LogicalType INT64 = LogicalType.INT64;
  private static final LogicalType STRING = LogicalType.STRING;
  private static final LogicalType DOUBLE = LogicalType.of(LogicalTypeId.DOUBLE);
  private static final LogicalType LIST_INT64 = LogicalType.list(INT64);
  private static final LogicalType UNION_IS =
      LogicalType.union(List.of(new StructField("i", INT64), new StructField("s", STRING)));
  private static final LogicalType STRUCT_AB =
      LogicalType.struct(
          List.of(new StructField("a", INT64), new StructField("b", LogicalType.list(STRING))));

  private MemoryMetrics metrics;
  private MemoryGovernor governor;
  private MemoryScope scope;
  private final List<AutoCloseable> closeables = new ArrayList<>();

  @BeforeEach
  void open() {
    metrics = new MemoryMetrics();
    governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    scope = MemoryScope.create("nested-values", ScopeRole.WORKER);
  }

  @AfterEach
  void close() throws Exception {
    for (int i = closeables.size() - 1; i >= 0; i--) {
      closeables.get(i).close();
    }
    scope.close();
    assertEquals(0, metrics.snapshot().currentBytes());
  }

  @Test
  void everyFormCopiesCanonicallyWithNullsAndEmptyChildren() {
    LogicalType type =
        LogicalType.struct(
            List.of(
                new StructField("l", LogicalType.list(LogicalType.list(INT64))),
                new StructField("a", LogicalType.array(STRING, 2)),
                new StructField("u", UNION_IS),
                new StructField("m", LogicalType.map(STRING, INT64))));
    List<Object> values =
        list(
            struct(list(list(1L, 2L), list(), null), list("x", null), union(0, 7L), list()),
            null,
            struct(list(), list("", "yz"), union(1, "s"), list(struct("k", 1L))),
            // A union whose active value is null reads back as null.
            struct(null, null, null, null),
            struct(list(list((Object) null)), list("p", "q"), null, list(struct("a", null))));
    ValueVector source = batch(type, values);
    ValueVector store = store(type);
    NestedValues ops = track(new NestedValues(KeyShape.of(type).layout(), governor));
    long copied = ops.appendRange(source.view(), 0, values.size(), store, 0);
    assertEquals(values, NestedTestValues.readAll(store.view()));
    assertTrue(copied > 0);
    // Canonical storage: the first list offset is zero and a null list stores no elements.
    VectorView stored = store.view();
    assertEquals(0, stored.child(0).listStart(0));
    assertEquals(stored.child(0).listEnd(0), stored.child(0).listStart(2));
  }

  @Test
  void selectedSlicedAndGatheredRowsKeepTheirValues() {
    List<Object> values = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      values.add(i % 4 == 3 ? null : list((long) i, i % 3 == 0 ? null : (long) -i));
    }
    ValueVector source = batch(LIST_INT64, values);
    ValueVector slice = source.slice(3, 6);
    closeables.add(slice);
    NestedValues ops = track(new NestedValues(KeyShape.of(LIST_INT64), governor));
    ValueVector store = store(LIST_INT64);
    int[] selected = {0, 2, 5};
    ops.append(slice.view(), selected, 0, 3, store, 0);
    assertEquals(
        list(values.get(3), values.get(5), values.get(8)), NestedTestValues.readAll(store.view()));

    ValueVector gathered = store(LIST_INT64);
    MemoryMetrics.Snapshot before = metrics.snapshot();
    long copied = ops.gather(store, new long[] {2, 0, 1}, 0, 3, gathered, 0);
    assertEquals(
        list(values.get(8), values.get(3), values.get(5)),
        NestedTestValues.readAll(gathered.view()));
    // Hand-counted descendant bytes: parent validity 1, offsets 3 * 4, child validity 1 and
    // 4 INT64 values (row 3 is null and stores no elements).
    assertEquals(1 + 12 + 1 + 4 * 8, copied);
    assertEquals(before.compactions(), metrics.snapshot().compactions(), "no hidden compaction");
  }

  @Test
  void copiesIntoBatchVectorsAppendChildrenAtTheirCount() {
    List<Object> values = list(list(1L), list(2L, 3L), null);
    ValueVector source = batch(LIST_INT64, values);
    try (DataChunk chunk = DataChunk.create(6, governor, scope)) {
      ValueVector target =
          ValueVector.allocate(
              NestedVectorsHelper.layout(LIST_INT64), 6, chunk.state(), governor, scope, 0);
      chunk.setVector(0, target);
      NestedValues ops = track(new NestedValues(KeyShape.of(LIST_INT64), governor));
      ops.appendRange(source.view(), 0, 3, target, 0);
      ops.append(source.view(), new int[] {1}, 0, 1, target, 3);
      target.setBaseAndCount(0, 4);
      assertEquals(
          list(list(1L), list(2L, 3L), null, list(2L, 3L)),
          NestedTestValues.readAll(target.view()));
      assertThrows(
          IllegalArgumentException.class, () -> ops.appendRange(source.view(), 0, 3, target, 4));
    }
  }

  @Test
  void listHashesFoldFromTheNullHash() {
    List<Object> values = list(list(), null, list(1L, null), list(1L, 2L), list(2L, 1L));
    ValueVector vector = batch(LIST_INT64, values);
    NestedValues ops = track(new NestedValues(KeyShape.of(LIST_INT64), governor));
    long h1 = HashDefinitions.hashInteger(1);
    long h2 = HashDefinitions.hashInteger(2);
    long[] expected = {
      NULL,
      NULL,
      HashDefinitions.combine(HashDefinitions.combine(NULL, h1), NULL),
      HashDefinitions.combine(HashDefinitions.combine(NULL, h1), h2),
      HashDefinitions.combine(HashDefinitions.combine(NULL, h2), h1)
    };
    long[] hashes = new long[5];
    hash(ops, vector.view(), new int[] {0, 1, 2, 3, 4}, 0, 5, hashes, 0);
    for (int i = 0; i < 5; i++) {
      assertEquals(expected[i], hashes[i], "row " + i);
      assertEquals(expected[i], hashAt(ops, vector.view(), i), "scalar position " + i);
    }
    assertNotEquals(hashes[3], hashes[4], "order-sensitive");
  }

  @Test
  void structAndUnionHashesFollowTheNativeFieldFold() {
    ValueVector structs =
        batch(STRUCT_AB, list(struct(5L, list("x")), struct(5L, list("y")), null));
    NestedValues structOps = track(new NestedValues(KeyShape.of(STRUCT_AB), governor));
    long hx = HashDefinitions.hashString(utf8("x"), 0, 1);
    long listX = HashDefinitions.combine(NULL, hx);
    // Native computeStructVecHash: field 0, then combine(field_i, previous).
    long expected = HashDefinitions.combine(listX, HashDefinitions.hashInteger(5));
    assertEquals(expected, hashAt(structOps, structs.view(), 0));
    assertNotEquals(hashAt(structOps, structs.view(), 0), hashAt(structOps, structs.view(), 1));
    assertEquals(NULL, hashAt(structOps, structs.view(), 2));

    ValueVector unions = batch(UNION_IS, list(union(1, "s"), union(0, 9L), union(0, null), null));
    NestedValues unionOps = track(new NestedValues(KeyShape.of(UNION_IS), governor));
    // STRUCT(tag UINT16, i, s) with the inactive member null.
    long tagged =
        HashDefinitions.combine(
            HashDefinitions.hashString(utf8("s"), 0, 1),
            HashDefinitions.combine(NULL, HashDefinitions.hashInteger(1)));
    assertEquals(tagged, hashAt(unionOps, unions.view(), 0));
    long first =
        HashDefinitions.combine(
            NULL,
            HashDefinitions.combine(
                HashDefinitions.hashInteger(9), HashDefinitions.hashInteger(0)));
    assertEquals(first, hashAt(unionOps, unions.view(), 1));
    // A valid union with a null active value hashes as a struct with one null field; a null union
    // is HASH_NULL.
    long nullMember =
        HashDefinitions.combine(
            NULL, HashDefinitions.combine(NULL, HashDefinitions.hashInteger(0)));
    assertEquals(nullMember, hashAt(unionOps, unions.view(), 2), "valid union, null member");
    assertEquals(NULL, hashAt(unionOps, unions.view(), 3), "null union");
    assertNotEquals(nullMember, hashAt(unionOps, unions.view(), 3));
  }

  @Test
  void nestedEqualityFollowsNativeNullAndLengthRules() {
    List<Object> values =
        list(
            list(1L, 2L),
            list(1L, 2L),
            list(2L, 1L),
            list(1L),
            list((Object) null),
            list((Object) null),
            null,
            null,
            list());
    ValueVector vector = batch(LIST_INT64, values);
    NestedValues ops = track(new NestedValues(KeyShape.of(LIST_INT64), governor));
    VectorView view = vector.view();
    assertTrue(equalAt(ops, view, 0, view, 1));
    assertFalse(equalAt(ops, view, 0, view, 2), "order");
    assertFalse(equalAt(ops, view, 0, view, 3), "length");
    assertTrue(equalAt(ops, view, 4, view, 5), "nested nulls are equal");
    assertTrue(equalAt(ops, view, 6, view, 7), "two null lists are equal");
    assertFalse(equalAt(ops, view, 6, view, 8), "null is not the empty list");
    boolean[] out = new boolean[4];
    equal(ops, view, new int[] {0, 0, 4, 6}, view, new int[] {1, 2, 5, 8}, 4, out);
    assertTrue(out[0]);
    assertFalse(out[1]);
    assertTrue(out[2]);
    assertFalse(out[3]);
  }

  @Test
  void structFieldAndUnionTagDifferencesAreObserved() {
    ValueVector structs =
        batch(STRUCT_AB, list(struct(1L, list("a")), struct(1L, list("b")), struct(1L, list("a"))));
    NestedValues structOps = track(new NestedValues(KeyShape.of(STRUCT_AB), governor));
    assertFalse(equalAt(structOps, structs.view(), 0, structs.view(), 1), "later field differs");
    assertTrue(equalAt(structOps, structs.view(), 0, structs.view(), 2));

    LogicalType twoInts =
        LogicalType.union(List.of(new StructField("a", INT64), new StructField("b", INT64)));
    ValueVector unions = batch(twoInts, list(union(0, 5L), union(1, 5L), union(0, 5L)));
    NestedValues unionOps = track(new NestedValues(KeyShape.of(twoInts), governor));
    assertFalse(equalAt(unionOps, unions.view(), 0, unions.view(), 1), "same bytes, other member");
    assertNotEquals(hashAt(unionOps, unions.view(), 0), hashAt(unionOps, unions.view(), 1));
    assertTrue(equalAt(unionOps, unions.view(), 0, unions.view(), 2));
  }

  @Test
  void floatingLeavesUseIeeeEqualityAndSignedZeroHashesAlike() {
    LogicalType doubles = LogicalType.list(DOUBLE);
    ValueVector vector =
        batch(doubles, list(list(0.0), list(-0.0), list(Double.NaN), list(Double.NaN)));
    NestedValues ops = track(new NestedValues(KeyShape.of(doubles), governor));
    VectorView view = vector.view();
    assertTrue(equalAt(ops, view, 0, view, 1), "0.0 == -0.0");
    assertEquals(hashAt(ops, view, 0), hashAt(ops, view, 1));
    assertFalse(equalAt(ops, view, 2, view, 3), "NaN is never equal, not even to itself");
    // Change 122: leaves order as native composes GreaterThan and Equals; -0.0 and 0.0 tie, and a
    // NaN leaf is less than any value in both operand orders. The scalar IEEE < (change 135.17,
    // D1) does not change nested ordering.
    assertEquals(0, compareAt(ops, view, 0, view, 1));
    assertTrue(compareAt(ops, view, 2, view, 0) < 0);
    assertTrue(compareAt(ops, view, 0, view, 2) < 0);
  }

  @Test
  void everyHashAndEqualityPathAgrees() {
    List<Object> values = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      values.add(i % 7 == 0 ? null : struct((long) (i % 5), list("v" + (i % 3), null)));
    }
    ValueVector probe = batch(STRUCT_AB, values);
    NestedValues ops = track(new NestedValues(KeyShape.of(STRUCT_AB), governor));
    ValueVector stored = store(STRUCT_AB);
    ops.appendRange(probe.view(), 0, 40, stored, 0);
    VectorView probeView = probe.view();
    VectorView storedView = stored.view();
    int[] selected = new int[20];
    for (int i = 0; i < 20; i++) {
      selected[i] = 2 * i + 1;
    }
    long[] selectedHashes = new long[20];
    hash(ops, probeView, selected, 0, 20, selectedHashes, 0);
    for (int i = 0; i < 20; i++) {
      int row = selected[i];
      assertEquals(hashAt(ops, probeView, row), selectedHashes[i], "selected vs scalar position");
      assertEquals(hashAt(ops, storedView, row), selectedHashes[i], "stored vs probe");
      for (int other = 0; other < 40; other++) {
        boolean expected = java.util.Objects.equals(values.get(row), values.get(other));
        assertEquals(expected, equalAt(ops, probeView, row, storedView, other), "probe/stored");
        assertEquals(expected, equalAt(ops, probeView, row, probeView, other), "probe/probe");
        assertEquals(expected, equalAt(ops, storedView, row, storedView, other), "stored/stored");
        if (expected) {
          assertEquals(hashAt(ops, probeView, row), hashAt(ops, storedView, other));
        }
      }
    }
  }

  @Test
  void nestedComparisonIsLexicographicWithNullsLast() {
    ValueVector vector =
        batch(LIST_INT64, list(list(1L), list(1L, 2L), list(1L, null), list(2L), null, list()));
    NestedValues ops = track(new NestedValues(KeyShape.of(LIST_INT64), governor));
    VectorView view = vector.view();
    int[] order = {5, 0, 1, 2, 3, 4};
    for (int i = 0; i < order.length; i++) {
      for (int j = 0; j < order.length; j++) {
        assertEquals(
            Integer.signum(Integer.compare(i, j)),
            compareAt(ops, view, order[i], view, order[j]),
            "rows " + order[i] + " and " + order[j]);
      }
    }
    LogicalType pair =
        LogicalType.struct(List.of(new StructField("a", INT64), new StructField("b", STRING)));
    ValueVector structs = batch(pair, list(struct(1L, "b"), struct(1L, "c"), struct(0L, "z")));
    NestedValues structOps = track(new NestedValues(KeyShape.of(pair), governor));
    assertEquals(-1, compareAt(structOps, structs.view(), 0, structs.view(), 1));
    assertEquals(1, compareAt(structOps, structs.view(), 0, structs.view(), 2), "first field wins");
    int[] out = new int[2];
    compare(structOps, structs.view(), new int[] {1, 2}, structs.view(), new int[] {0, 0}, 2, out);
    assertEquals(1, out[0]);
    assertEquals(-1, out[1]);

    LogicalType map = LogicalType.map(STRING, INT64);
    ValueVector maps =
        batch(
            map,
            list(list(struct("a", 1L), struct("b", 2L)), list(struct("b", 2L), struct("a", 1L))));
    NestedValues mapOps = track(new NestedValues(KeyShape.of(map), governor));
    assertEquals(-1, compareAt(mapOps, maps.view(), 0, maps.view(), 1), "stored entry order");
    assertFalse(equalAt(mapOps, maps.view(), 0, maps.view(), 1));
  }

  @Test
  void unsupportedComparisonLeavesAndMismatchedSchemasAreRejected() {
    // Change 121: integer-width leaves order; change 122: so do DOUBLE leaves.
    LogicalType ints = LogicalType.list(LogicalType.of(LogicalTypeId.INT32));
    ValueVector vector = batch(ints, list(list(1), list(2)));
    NestedValues ops = track(new NestedValues(KeyShape.of(ints), governor));
    assertTrue(compareAt(ops, vector.view(), 0, vector.view(), 1) < 0);
    LogicalType doubles = LogicalType.list(DOUBLE);
    ValueVector doubleVector = batch(doubles, list(list(1.0), list(2.0)));
    NestedValues doubleOps = track(new NestedValues(KeyShape.of(doubles), governor));
    assertTrue(compareAt(doubleOps, doubleVector.view(), 0, doubleVector.view(), 1) < 0);
    ValueVector other = batch(LogicalType.array(INT64, 1), list(list(1L)));
    NestedValues listOps = track(new NestedValues(KeyShape.of(LIST_INT64), governor));
    assertThrows(
        IllegalArgumentException.class, () -> equalAt(listOps, other.view(), 0, other.view(), 0));
    NestedValues copyOnly = track(new NestedValues(KeyShape.of(LIST_INT64).layout(), governor));
    assertThrows(IllegalStateException.class, () -> hashAt(copyOnly, vector.view(), 0));
  }

  /**
   * Change 124, design D8: timestamp leaves order numerically over the stored value, as signed
   * {@code INT64}, and a {@code LIST(TIMESTAMP_NS)} never compares as a {@code LIST(INT64)}.
   */
  @Test
  void timestampLeavesOrderAsSignedInt64() {
    for (LogicalTypeId id :
        List.of(
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_SEC,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_TZ)) {
      LogicalType timestamps = LogicalType.list(LogicalType.of(id));
      KeyShape shape = KeyShape.of(timestamps);
      assertTrue(shape.orderable(), id.name());
      ValueVector vector =
          batch(
              timestamps,
              list(
                  list(Long.MIN_VALUE),
                  list(-1L),
                  list(0L),
                  list(1500L),
                  list(Long.MAX_VALUE),
                  list(1500L, 1000L),
                  list(1500L, 1500L)));
      NestedValues ops = track(new NestedValues(shape, governor));
      for (int row = 0; row < 4; row++) {
        assertEquals(
            -1, compareAt(ops, vector.view(), row, vector.view(), row + 1), id + " " + row);
        assertEquals(1, compareAt(ops, vector.view(), row + 1, vector.view(), row), id + " " + row);
      }
      assertEquals(-1, compareAt(ops, vector.view(), 5, vector.view(), 6), id.name());
      assertEquals(0, compareAt(ops, vector.view(), 3, vector.view(), 3), id.name());
      assertFalse(equalAt(ops, vector.view(), 5, vector.view(), 6), id.name());
      KeyShape longShape = KeyShape.of(LIST_INT64);
      assertThrows(
          IllegalArgumentException.class,
          () -> ops.compareAt(longShape, vector.view(), 0, longShape, vector.view(), 1));
    }
  }

  @Test
  void sameLayoutDifferentLogicalSchemasNeverCompare() {
    LogicalType dates = LogicalType.list(LogicalType.DATE);
    LogicalType ints = LogicalType.list(LogicalType.of(LogicalTypeId.INT32));
    LogicalType doubles = LogicalType.struct(List.of(new StructField("x", DOUBLE)));
    LogicalType longs = LogicalType.struct(List.of(new StructField("x", INT64)));
    ValueVector dateValues = batch(dates, list(list(7)));
    ValueVector intValues = batch(ints, list(list(7)));
    ValueVector doubleValues = batch(doubles, list(struct(1.0)));
    ValueVector longValues = batch(longs, list(struct(Double.doubleToRawLongBits(1.0))));
    NestedValues dateOps = track(new NestedValues(KeyShape.of(dates), governor));
    NestedValues doubleOps = track(new NestedValues(KeyShape.of(doubles), governor));
    KeyShape intShape = KeyShape.of(ints);
    KeyShape longShape = KeyShape.of(longs);
    assertEquals(dateValues.layout(), intValues.layout(), "the physical layouts coincide");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            dateOps.equalAt(dateOps.shape(), dateValues.view(), 0, intShape, intValues.view(), 0));
    assertThrows(
        IllegalArgumentException.class, () -> dateOps.hashAt(intShape, intValues.view(), 0));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            doubleOps.equalAt(
                doubleOps.shape(), doubleValues.view(), 0, longShape, longValues.view(), 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> dateOps.compareAt(intShape, intValues.view(), 0, intShape, intValues.view(), 0));
    assertTrue(equalAt(dateOps, dateValues.view(), 0, dateValues.view(), 0));
  }

  @Test
  void scratchForManyChildrenIsReservedUnderTheBudget() {
    MemoryMetrics tightMetrics = new MemoryMetrics();
    List<Object> elements = new ArrayList<>();
    for (int i = 0; i < 200_000; i++) {
      elements.add((long) i);
    }
    ValueVector big = batch(LIST_INT64, list(elements));
    long before = metrics.snapshot().currentBytes();
    NestedValues ops = track(new NestedValues(KeyShape.of(LIST_INT64), governor));
    long[] hash = new long[1];
    hash(ops, big.view(), new int[] {0}, 0, 1, hash, 0);
    assertTrue(ops.accountedScratchBytes() >= 200_000L * 4, "child scratch is accounted");
    assertEquals(
        before + ops.accountedScratchBytes(),
        metrics.snapshot().currentBytes(),
        "the governor holds the scratch");
    ops.close();
    assertEquals(0, ops.accountedScratchBytes());
    assertEquals(before, metrics.snapshot().currentBytes(), "close returns every scratch byte");

    MemoryGovernor tight = new MemoryGovernor(64 << 10, tightMetrics);
    try (NestedValues bounded = new NestedValues(KeyShape.of(LIST_INT64), tight)) {
      assertThrows(
          io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException.class,
          () -> hash(bounded, big.view(), new int[] {0}, 0, 1, hash, 0));
      assertEquals(0, tightMetrics.snapshot().currentBytes(), "the denied growth reserved nothing");
    }
  }

  @Test
  void unionsOfUnionsAtTheDepthLimitResolveWithoutRecursion() {
    LogicalType type = LogicalType.of(LogicalTypeId.INT64);
    Object value = 7L;
    Object nullValue = null;
    for (int depth = 0; depth < 32; depth++) {
      type = LogicalType.union(List.of(new StructField("m", type)));
      value = union(0, value);
      nullValue = depth == 0 ? null : union(0, nullValue);
    }
    ValueVector vector = batch(type, list(value, value, union(0, nullValue), null));
    assertEquals(32, vector.layout().depth());
    VectorView view = vector.view();
    assertTrue(view.isValid(0));
    // Union nullness is the parent validity bit at every level; a null member at the innermost
    // level does not null any union above it.
    assertTrue(view.isValid(2), "a valid union whose active chain ends in a null member");
    assertFalse(view.isValid(3), "a null outer union");
    assertTrue(vector.isNull(3));
    assertFalse(vector.isNull(2));
    NestedValues ops = track(new NestedValues(KeyShape.of(type), governor));
    assertTrue(equalAt(ops, view, 0, view, 1));
    assertFalse(equalAt(ops, view, 0, view, 2));
    assertEquals(hashAt(ops, view, 0), hashAt(ops, view, 1));
    assertEquals(NULL, hashAt(ops, view, 3));
  }

  @Tag("allocation")
  @Test
  @Timeout(120)
  void warmedCopyAndHashAllocateNothingPerValue() {
    List<Object> few = new ArrayList<>();
    List<Object> many = new ArrayList<>();
    for (int i = 0; i < 2048; i++) {
      Object value = struct((long) i, list("a", "bb", null));
      if (i < 8) {
        few.add(value);
      }
      many.add(value);
    }
    ValueVector small = batch(STRUCT_AB, few);
    ValueVector large = batch(STRUCT_AB, many);
    NestedValues ops = track(new NestedValues(KeyShape.of(STRUCT_AB), governor));
    ValueVector store = store(STRUCT_AB);
    long[] hashes = new long[2048];
    int[] positions = new int[2048];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = i;
    }
    Runnable smallLoop =
        () -> {
          store.resetForReuse();
          ops.appendRange(small.view(), 0, 8, store, 0);
          hash(ops, small.view(), positions, 0, 8, hashes, 0);
        };
    Runnable largeLoop =
        () -> {
          store.resetForReuse();
          ops.appendRange(large.view(), 0, 2048, store, 0);
          hash(ops, large.view(), positions, 0, 2048, hashes, 0);
        };
    for (int i = 0; i < 2_000; i++) {
      smallLoop.run();
      largeLoop.run();
    }
    MemoryMetrics.Snapshot before = metrics.snapshot();
    long smallBytes = AllocationBudget.bytesPerIteration(2_000, 500, smallLoop);
    long largeBytes = AllocationBudget.bytesPerIteration(2_000, 500, largeLoop);
    assertEquals(
        before.ownersAllocated(), metrics.snapshot().ownersAllocated(), "no native growth");
    AllocationBudget.assertRowCountIndependent("nested copy and hash", smallBytes, largeBytes, 256);
  }

  private NestedValues track(NestedValues values) {
    closeables.add(values);
    return values;
  }

  private static boolean equalAt(
      NestedValues ops, VectorView left, int leftRow, VectorView right, int rightRow) {
    return ops.equalAt(ops.shape(), left, leftRow, ops.shape(), right, rightRow);
  }

  private static int compareAt(
      NestedValues ops, VectorView left, int leftRow, VectorView right, int rightRow) {
    return ops.compareAt(ops.shape(), left, leftRow, ops.shape(), right, rightRow);
  }

  private static long hashAt(NestedValues ops, VectorView view, int row) {
    return ops.hashAt(ops.shape(), view, row);
  }

  private static void hash(
      NestedValues ops, VectorView view, int[] positions, int from, int count, long[] out, int at) {
    ops.hash(ops.shape(), view, positions, from, count, out, at);
  }

  private static void equal(
      NestedValues ops, VectorView left, int[] lp, VectorView right, int[] rp, int n, boolean[] o) {
    ops.equal(ops.shape(), left, lp, ops.shape(), right, rp, n, o);
  }

  private static void compare(
      NestedValues ops, VectorView left, int[] lp, VectorView right, int[] rp, int n, int[] o) {
    ops.compare(ops.shape(), left, lp, ops.shape(), right, rp, n, o);
  }

  private ValueVector batch(LogicalType type, List<Object> values) {
    DataChunk chunk = DataChunk.create(values.size(), governor, scope);
    closeables.add(chunk);
    ValueVector vector = NestedTestValues.vector(type, values, chunk.state(), governor, scope);
    chunk.setVector(0, vector);
    return vector;
  }

  private ValueVector store(LogicalType type) {
    ValueVector store =
        NestedValues.newStore(NestedVectorsHelper.layout(type), 4, 4, governor, scope);
    closeables.add(store);
    return store;
  }

  private static MemorySegment utf8(String text) {
    return MemorySegment.ofArray(text.getBytes(StandardCharsets.UTF_8));
  }

  /** The execution layout of a complete logical type. */
  private static final class NestedVectorsHelper {
    static io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout layout(LogicalType type) {
      return io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors.layoutOf(type);
    }
  }
}
