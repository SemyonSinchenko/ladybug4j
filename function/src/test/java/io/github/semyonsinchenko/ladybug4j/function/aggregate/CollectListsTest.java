package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The {@code COLLECT} state: elements in arrival order, each value once per unit of multiplicity,
 * nulls skipped, an empty state as an empty list, and combines that copy the source's elements
 * after the target's from another store, over fixed-width, Boolean, 128-bit and string elements.
 */
class CollectListsTest {

  private static final int CAPACITY = 64;

  private MemoryGovernor governor;
  private MemoryScope scope;
  private DataChunkState state;
  private final List<AutoCloseable> closeables = new ArrayList<>();

  @BeforeEach
  void setUp() {
    governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    scope = MemoryScope.create("collect", ScopeRole.WORKER);
    state = DataChunkState.create(CAPACITY, governor, scope);
  }

  @AfterEach
  void tearDown() throws Exception {
    for (AutoCloseable closeable : closeables.reversed()) {
      closeable.close();
    }
    state.close();
    scope.close();
  }

  private <T extends AutoCloseable> T keep(T closeable) {
    closeables.add(closeable);
    return closeable;
  }

  /** A store of off-heap buffers of {@code bufferBytes}, so appends allocate no heap. */
  private static final class OffHeapStore implements ByteStore, AutoCloseable {
    private final Arena arena = Arena.ofConfined();
    private final long bufferBytes;
    private final List<MemorySegment> buffers = new ArrayList<>();
    private long used;

    OffHeapStore(long bufferBytes) {
      this.bufferBytes = bufferBytes;
      buffers.add(arena.allocate(bufferBytes));
    }

    @Override
    public MemorySegment buffer(int index) {
      return buffers.get(index);
    }

    @Override
    public long append(MemorySegment source, long offset, int length) {
      long location = allocate(length);
      MemorySegment.copy(source, offset, buffers.getLast(), location & 0xFFFFFFFFL, length);
      return location;
    }

    @Override
    public long allocate(int length) {
      if (used + length > buffers.getLast().byteSize()) {
        buffers.add(arena.allocate(Math.max(bufferBytes, length)));
        used = 0;
      }
      long location = ((long) (buffers.size() - 1) << 32) | used;
      used += length;
      return location;
    }

    @Override
    public void addGarbage(long bytes) {}

    @Override
    public void close() {
      arena.close();
    }
  }

  private final class Area {
    final AggregateFunction function;
    final MemorySegment region;
    final OffHeapStore store;
    final AggregateEntries entries = new AggregateEntries(CAPACITY);
    final int rows;

    Area(PhysicalTypeId argument, int rows, long bufferBytes) {
      this.function = new AggregateFunction(AggregateKind.COLLECT, argument, 0);
      this.rows = rows;
      this.region = MemorySegment.ofArray(new byte[8 + rows * function.stateBytes()]);
      this.store = keep(new OffHeapStore(bufferBytes));
    }

    Area at(int index, long row) {
      entries.set(index, region, 8, rows, row, store);
      return this;
    }
  }

  /** Entry 0's list written through a list writer of {@code element} values, as objects. */
  private List<Object> list(Area area, VectorLayout element) {
    VectorLayout layout = VectorLayout.list(element, true);
    ValueVector out = keep(ValueVector.allocate(layout, CAPACITY, state, governor, scope));
    out.setBaseAndCount(0, 1);
    ListWriter writer = keep(new ListWriter(layout, governor));
    writer.bind(out);
    area.function.writeList(area.entries, 0, writer, 0);
    writer.finish();
    ValueVector child = out.child(0);
    List<Object> values = new ArrayList<>();
    VectorView view = child.view();
    for (int i = out.listOffset(0); i < out.listOffset(1); i++) {
      values.add(
          switch (element.form()) {
            case UTF8 -> {
              MemorySegment bytes = child.utf8Bytes(i);
              yield new String(
                  bytes.toArray(java.lang.foreign.ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
            }
            case BOOLEAN -> view.getBoolean(i);
            case FIXED_WIDTH ->
                element.byteWidth() == 16
                    ? view.int128High(i) + ":" + view.int128Low(i)
                    : view.getLong(i);
            default -> throw new AssertionError(element);
          });
    }
    return values;
  }

  @Test
  void elementsInArrivalOrderWithMultiplicityAndNullsSkipped() {
    ValueVector values = keep(TestVectors.int64(state, governor, scope, 5L, null, 7L, 5L));
    Area area = new Area(PhysicalTypeId.INT64, 1, 16).at(0, 0).at(1, 0).at(2, 0).at(3, 0);
    assertEquals(List.of(), list(area, VectorLayout.fixedWidth(8, true)));
    assertFalse(area.function.isNull(area.entries, 0));
    area.function.updateEach(area.entries, 4, values.view(), new int[] {0, 1, 2, 3}, 1);
    area.function.updateAll(
        area.entries, 0, values, SelectionVector.all(0, 4), new int[] {2, 1}, 2, 3);
    area.function.addValue(area.entries, 0, 9);
    assertEquals(List.of(5L, 7L, 5L, 7L, 7L, 7L, 9L), list(area, VectorLayout.fixedWidth(8, true)));
  }

  @Test
  void combineAppendsTheSourceAfterTheTargetFromAnotherStore() {
    String longText = "a string far longer than twelve bytes";
    ValueVector text =
        keep(TestVectors.strings(state, governor, scope, new String[] {"x", null, longText, ""}));
    Area target = new Area(PhysicalTypeId.STRING, 2, 24).at(0, 1);
    Area source = new Area(PhysicalTypeId.STRING, 3, 40).at(0, 2);
    target.function.updateAll(
        target.entries, 0, text, SelectionVector.all(0, 4), new int[] {0, 1}, 2, 1);
    source.function.updateAll(
        source.entries, 0, text, SelectionVector.all(0, 4), new int[] {2, 3, 0}, 3, 1);
    target.function.combine(target.entries, 0, source.entries, 0);
    assertEquals(List.of("x", longText, "", "x"), list(target, VectorLayout.utf8(true)));
    // The source keeps its own list.
    assertEquals(List.of(longText, "", "x"), list(source, VectorLayout.utf8(true)));
    Area empty = new Area(PhysicalTypeId.STRING, 1, 24).at(0, 0);
    target.function.combine(target.entries, 0, empty.entries, 0);
    empty.function.combine(empty.entries, 0, target.entries, 0);
    assertEquals(List.of("x", longText, "", "x"), list(empty, VectorLayout.utf8(true)));
  }

  @Test
  void booleanAnd128BitElements() {
    Area booleans = new Area(PhysicalTypeId.BOOL, 1, 16).at(0, 0);
    booleans.function.addValue(booleans.entries, 0, 1);
    booleans.function.addValue(booleans.entries, 0, 0);
    booleans.function.addValue(booleans.entries, 0, 1);
    assertEquals(List.of(true, false, true), list(booleans, VectorLayout.booleanLayout(true)));
    Area wide = new Area(PhysicalTypeId.INT128, 1, 32).at(0, 0);
    wide.function.addInt128(wide.entries, 0, -1, Long.MAX_VALUE);
    wide.function.addInt128(wide.entries, 0, 3, -1);
    Area other = new Area(PhysicalTypeId.INT128, 1, 32).at(0, 0);
    other.function.addInt128(other.entries, 0, 7, 0);
    wide.function.combine(wide.entries, 0, other.entries, 0);
    assertEquals(
        List.of(Long.MAX_VALUE + ":-1", "-1:3", "0:7"),
        list(wide, VectorLayout.fixedWidth(16, true)));
  }

  @Tag("allocation")
  @Test
  void updatesAllocateNothingPerRow() {
    Long[] many = new Long[CAPACITY];
    String[] strings = new String[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      many[i] = i % 7 == 0 ? null : (long) i;
      strings[i] = i % 5 == 0 ? null : "value-" + i + "-padding";
    }
    ValueVector values = keep(TestVectors.int64(state, governor, scope, many));
    ValueVector text = keep(TestVectors.strings(state, governor, scope, strings));
    int[] positions = new int[CAPACITY];
    for (int i = 0; i < CAPACITY; i++) {
      positions[i] = i;
    }
    // Large off-heap buffers: a growth is rare and allocates no heap array.
    Area fixed = new Area(PhysicalTypeId.INT64, 4, 1L << 26);
    Area texts = new Area(PhysicalTypeId.STRING, 4, 1L << 26);
    for (int i = 0; i < CAPACITY; i++) {
      fixed.at(i, i % 4);
      texts.at(i, i % 4);
    }
    long[] measured = new long[2];
    int[] counts = {4, CAPACITY};
    for (int c = 0; c < 2; c++) {
      int count = counts[c];
      SelectionVector selection = SelectionVector.all(0, count);
      measured[c] =
          AllocationBudget.bytesPerIteration(
              20,
              200,
              () -> {
                fixed.function.updateEach(fixed.entries, count, values.view(), positions, 2);
                fixed.function.updateAll(fixed.entries, 0, values, selection, positions, count, 1);
                texts.function.updateEach(texts.entries, count, text.view(), positions, 1);
                texts.function.updateAll(texts.entries, 0, text, selection, positions, count, 1);
              });
    }
    assertTrue(
        measured[1] - measured[0] <= 64,
        "COLLECT updates allocate per row: "
            + measured[0]
            + " bytes for 4 rows, "
            + measured[1]
            + " for "
            + CAPACITY);
  }
}
