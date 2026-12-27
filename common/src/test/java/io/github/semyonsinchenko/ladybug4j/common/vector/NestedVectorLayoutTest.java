package io.github.semyonsinchenko.ladybug4j.common.vector;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Nested layout metadata: the four structural forms, complete-shape validation before allocation,
 * the contract depth limit, value identity, checked sizing, and the structural mapping from native
 * logical types that leaves MAP and UNION declarations untouched.
 */
class NestedVectorLayoutTest {

  private static final VectorLayout INT64 = VectorLayout.fixedWidth(8, true);
  private static final VectorLayout STRING = VectorLayout.utf8(true);

  @Test
  void everyStructuralFormCarriesItsChildMetadata() {
    VectorLayout list = VectorLayout.list(INT64, true);
    assertEquals(VectorLayout.Form.LIST, list.form());
    assertEquals(List.of(INT64), list.children());
    assertEquals(1, list.depth());
    assertTrue(list.isNested());

    VectorLayout array = VectorLayout.fixedList(STRING, 3, false);
    assertEquals(3, array.listSize());
    assertEquals(STRING, array.child(0));

    VectorLayout struct = VectorLayout.struct(List.of("a", "b"), List.of(INT64, list), true);
    assertEquals(List.of("a", "b"), struct.names());
    assertEquals(2, struct.depth());
    assertEquals(4, struct.nodeCount());

    VectorLayout union = VectorLayout.denseUnion(List.of("i", "s"), List.of(INT64, STRING));
    assertEquals(2, union.childCount());
    assertTrue(union.nullable(), "dense unions carry an execution-only parent validity bitmap");
    assertThrows(IllegalStateException.class, struct::listSize);
    assertTrue(!INT64.isNested());
    assertEquals(0, INT64.depth());
  }

  @Test
  void depthThirtyTwoIsAcceptedAndThirtyThreeFails() {
    VectorLayout layout = INT64;
    for (int level = 0; level < Limits.MAX_NESTING_DEPTH; level++) {
      layout = VectorLayout.list(layout, true);
    }
    assertEquals(32, layout.depth());
    VectorLayout deepest = layout;
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.list(deepest, true));
    assertThrows(
        IllegalArgumentException.class,
        () -> VectorLayout.struct(List.of("x"), List.of(deepest), false));
  }

  @Test
  void invalidShapesFailBeforeAnyGovernorAllocation() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    assertThrows(
        IllegalArgumentException.class,
        () -> VectorLayout.struct(List.of("a", "a"), List.of(INT64, STRING), true));
    assertThrows(
        IllegalArgumentException.class,
        () -> VectorLayout.struct(List.of("a"), List.of(INT64, STRING), true));
    // An empty name is a name: native names union_value(5)'s only member "".
    assertDoesNotThrow(() -> VectorLayout.denseUnion(List.of(""), List.of(INT64)));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.list(null, true));
    List<VectorLayout> withNull = new ArrayList<>();
    withNull.add(null);
    assertThrows(
        IllegalArgumentException.class, () -> VectorLayout.struct(List.of("a"), withNull, true));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.fixedList(INT64, 0, true));
    assertThrows(IllegalArgumentException.class, () -> VectorLayout.fixedList(INT64, -3, true));
    assertThrows(
        IllegalArgumentException.class, () -> VectorLayout.denseUnion(List.of(), List.of()));
    assertThrows(
        IllegalArgumentException.class,
        () -> VectorLayout.denseUnion(List.of("i", "i"), List.of(INT64, STRING)));
    assertThrows(
        IllegalArgumentException.class,
        () -> VectorLayout.denseUnion(List.of("i", "s"), List.of(INT64, STRING), new int[] {1, 0}));
    assertThrows(
        IllegalArgumentException.class,
        () -> VectorLayout.denseUnion(List.of("i", "s"), List.of(INT64, STRING), new int[] {0, 2}));
    assertThrows(
        UnsupportedFeatureException.class,
        () -> VectorLayout.list(VectorLayout.unsupported("JSON"), true));
    assertEquals(0, metrics.snapshot().ownersAllocated());
    assertEquals(0, metrics.snapshot().reservedBytes());
    assertEquals(0, governor.metrics().snapshot().currentBytes());
  }

  @Test
  void unionMemberCountsOneThroughOneHundredTwentyEight() {
    assertEquals(1, union(1).childCount());
    assertEquals(128, union(128).childCount());
    assertThrows(IllegalArgumentException.class, () -> union(129));
    int[] ids = new int[128];
    for (int i = 0; i < ids.length; i++) {
      ids[i] = i;
    }
    assertEquals(
        union(128), VectorLayout.denseUnion(names(128), Collections.nCopies(128, INT64), ids));
  }

  @Test
  void nestedLayoutsHaveSchemaIdentity() {
    VectorLayout a = VectorLayout.struct(List.of("a", "b"), List.of(INT64, STRING), true);
    VectorLayout same = VectorLayout.struct(List.of("a", "b"), List.of(INT64, STRING), true);
    assertEquals(a, same);
    assertEquals(a.hashCode(), same.hashCode());
    assertNotEquals(a, VectorLayout.struct(List.of("a", "c"), List.of(INT64, STRING), true));
    assertNotEquals(a, VectorLayout.struct(List.of("b", "a"), List.of(STRING, INT64), true));
    assertNotEquals(a, VectorLayout.struct(List.of("a", "b"), List.of(INT64, STRING), false));
    assertNotEquals(VectorLayout.fixedList(INT64, 2, true), VectorLayout.fixedList(INT64, 3, true));
    assertNotEquals(VectorLayout.list(INT64, true), VectorLayout.fixedList(INT64, 1, true));
    assertNotEquals(
        VectorLayout.denseUnion(List.of("i", "s"), List.of(INT64, STRING)),
        VectorLayout.denseUnion(List.of("s", "i"), List.of(STRING, INT64)));
  }

  @Test
  void nestedSizingIsCheckedAndExact() {
    VectorLayout list = VectorLayout.list(INT64, true);
    assertEquals(44, list.offsetBytes(10));
    assertEquals(2, list.validityBytes(10));
    assertThrows(IllegalStateException.class, () -> list.dataBytes(10));
    VectorLayout union = VectorLayout.denseUnion(List.of("i"), List.of(INT64));
    assertEquals(10, union.dataBytes(10));
    assertEquals(40, union.offsetBytes(10));
    assertEquals(2, union.validityBytes(10), "execution-only parent validity bitmap");
    VectorLayout array = VectorLayout.fixedList(INT64, 1000, true);
    assertEquals(10_000, array.childCapacity(0, 10, 0));
    assertThrows(IllegalArgumentException.class, () -> array.childCapacity(0, 2_000_000, 0));
    assertEquals(0, list.childCapacity(0, 10, 0));
    assertThrows(IllegalArgumentException.class, () -> list.childCapacity(0, 10, -1));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            ValueVector.treeAllocationBytes(
                VectorLayout.fixedList(VectorLayout.fixedList(INT64, 100_000, true), 100_000, true),
                1,
                0));
  }

  @Test
  void overflowingShapeFailsBeforeAllocation() {
    MemoryMetrics metrics = new MemoryMetrics();
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
    try (MemoryScope scope = MemoryScope.create("t", ScopeRole.WORKER);
        DataChunk chunk = DataChunk.create(4, governor, scope)) {
      long ownersBefore = metrics.snapshot().ownersAllocated();
      VectorLayout huge = VectorLayout.fixedList(INT64, 400_000_000, true);
      assertThrows(
          IllegalArgumentException.class,
          () -> ValueVector.allocate(huge, 4, chunk.state(), governor, scope));
      assertEquals(ownersBefore, metrics.snapshot().ownersAllocated());
    }
  }

  @Test
  void nativeMapAndUnionDeclarationsArePreserved() {
    LogicalType map = LogicalType.map(LogicalType.STRING, LogicalType.INT64);
    LogicalType union =
        LogicalType.union(
            List.of(
                new StructField("i", LogicalType.INT64), new StructField("s", LogicalType.STRING)));
    LogicalType mapBefore = LogicalType.map(LogicalType.STRING, LogicalType.INT64);

    VectorLayout mapLayout = NestedVectors.layoutOf(map);
    VectorLayout unionLayout = NestedVectors.layoutOf(union);

    // MAP is structurally a list of STRUCT(KEY, VALUE).
    assertEquals(
        VectorLayout.list(
            VectorLayout.struct(
                List.of(LogicalType.MAP_KEY_FIELD, LogicalType.MAP_VALUE_FIELD),
                List.of(STRING, INT64),
                true),
            true),
        mapLayout);
    // UNION executes as a dense union of its members; the native tag becomes the type IDs.
    assertEquals(VectorLayout.denseUnion(List.of("i", "s"), List.of(INT64, STRING)), unionLayout);

    // The native declarations are untouched: MAP is still a LIST-of-STRUCT(KEY, VALUE) child and
    // UNION is still STRUCT(tag UINT16, members).
    assertEquals(mapBefore, map);
    assertEquals(LogicalTypeId.MAP, map.id());
    assertEquals(PhysicalTypeId.LIST, map.physicalType());
    LogicalType entry = ((LogicalType.ListTypeInfo) map.extraTypeInfo()).child();
    assertEquals(LogicalTypeId.STRUCT, entry.id());
    assertEquals(PhysicalTypeId.STRUCT, union.physicalType());
    List<StructField> fields = ((LogicalType.StructTypeInfo) union.extraTypeInfo()).fields();
    assertEquals(LogicalType.UNION_TAG_FIELD, fields.get(0).name());
    assertEquals(LogicalTypeId.UINT16, fields.get(0).type().id());
    assertEquals(3, fields.size());
    // A nested physical type ID alone still has no execution layout.
    assertSame(
        VectorLayout.Form.UNSUPPORTED, VectorLayout.forPhysicalType(PhysicalTypeId.LIST).form());
  }

  @Test
  void graphTypesAndUnsupportedLeavesFailWithTheStableDiagnostic() {
    assertThrows(UnsupportedFeatureException.class, () -> NestedVectors.layoutOf(LogicalType.NODE));
    assertThrows(
        UnsupportedFeatureException.class,
        () -> NestedVectors.layoutOf(LogicalType.list(LogicalType.REL)));
    assertThrows(
        UnsupportedFeatureException.class,
        () -> NestedVectors.layoutOf(LogicalType.list(LogicalType.of(LogicalTypeId.POINTER))));
    assertEquals(
        VectorLayout.fixedList(INT64, 2, true),
        NestedVectors.layoutOf(LogicalType.array(LogicalType.INT64, 2)));
  }

  private static VectorLayout union(int members) {
    return VectorLayout.denseUnion(names(members), Collections.nCopies(members, INT64));
  }

  private static List<String> names(int count) {
    List<String> names = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      names.add("m" + i);
    }
    return names;
  }
}
