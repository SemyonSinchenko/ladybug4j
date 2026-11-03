package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * {@link NodeLabelFilter} over a batch a child re-emits without republishing its selection: the
 * native {@code SelVectorOverWriter} protocol must restore the ID group's selection before every
 * pull, so each pull sees the full input selection again.
 *
 * <p>The binder and planner do not produce a {@code NODE_LABEL_FILTER} above a {@code FLATTEN} for
 * the fixtures available to these tests, so the child here replays one hand-built batch.
 */
class NodeLabelFilterTest {

  private static final int CAPACITY = 64;
  private static final int ROWS = 10;
  private static final int KEPT_TABLE = 10;
  private static final int OTHER_TABLE = 20;
  private static final int PULLS = 3;

  @ParameterizedTest
  @EnumSource(SelectionForm.class)
  void reEmitsEveryInputRowForEachPull(SelectionForm form) {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("node-label", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      ValueVector ids =
          ValueVector.allocate(VectorLayout.internalId(), CAPACITY, chunk.state(), governor, scope);
      chunk.setVector(0, ids);
      chunk.reset(ROWS);
      VectorView view = ids.openWriteView(0, ROWS);
      for (int row = 0; row < ROWS; row++) {
        view.setId(row, row % 2 == 0 ? KEPT_TABLE : OTHER_TABLE, row);
      }
      install(chunk, form);
      String original = snapshot(chunk);
      List<Integer> expected = kept(chunk);

      WorkerContext worker = RegionHarness.workerOver(List.of(chunk), governor, scope, 2);
      NodeLabelFilter filter =
          new NodeLabelFilter(1, null, new DataPos(0, 0), new long[] {KEPT_TABLE}, new int[] {0});
      ReplayingChild child = new ReplayingChild(chunk, original, PULLS);
      OperatorLocalState state = filter.createLocalState(worker, child);
      try {
        for (int pull = 1; pull <= PULLS; pull++) {
          assertTrue(state.getNextTuple(), "pull " + pull);
          assertEquals(
              form == SelectionForm.BITMASK ? SelectionForm.BITMASK : SelectionForm.INDEXED,
              chunk.state().selection().form(),
              "pull " + pull + " form");
          assertEquals(expected, positions(chunk), "pull " + pull + " positions");
        }
        assertFalse(state.getNextTuple());
        assertEquals(PULLS, child.pulls);
      } finally {
        state.close();
        chunk.close();
      }
    }
  }

  @Test
  void aFlatIdChunkIsDroppedOrPassedWithoutASelectionWrite() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("node-label-flat", ScopeRole.WORKER)) {
      DataChunk chunk = DataChunk.create(CAPACITY, governor, scope);
      ValueVector ids =
          ValueVector.allocate(VectorLayout.internalId(), CAPACITY, chunk.state(), governor, scope);
      chunk.setVector(0, ids);
      chunk.reset(ROWS);
      VectorView view = ids.openWriteView(0, ROWS);
      for (int row = 0; row < ROWS; row++) {
        view.setId(row, KEPT_TABLE, row);
      }
      chunk.setFlatSingleValue(0);
      WorkerContext worker = RegionHarness.workerOver(List.of(chunk), governor, scope, 2);
      NodeLabelFilter filter =
          new NodeLabelFilter(1, null, new DataPos(0, 0), new long[] {KEPT_TABLE}, new int[] {0});
      OperatorLocalState state = filter.createLocalState(worker, onePull());
      try {
        assertTrue(state.getNextTuple());
        assertEquals(SelectionForm.INDEXED, chunk.state().selection().form());
        assertEquals(1, chunk.state().selection().selectedCount());
      } finally {
        state.close();
        chunk.close();
      }
    }
  }

  private static void install(DataChunk chunk, SelectionForm form) {
    switch (form) {
      case ALL -> chunk.selectAll(ROWS);
      case INDEXED -> {
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginIndexed(CAPACITY, ROWS);
        for (int row = 0; row < ROWS; row++) {
          out.set(NativeLayouts.LE_INT, (long) row << 2, row);
        }
        writer.publishIndexed(ROWS);
      }
      case BITMASK -> {
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginBitmask(CAPACITY);
        for (int row = 0; row < ROWS; row++) {
          long offset = (long) (row >>> 6) << 3;
          out.set(
              NativeLayouts.LE_LONG, offset, out.get(NativeLayouts.LE_LONG, offset) | 1L << row);
        }
        writer.publishBitmask();
      }
    }
  }

  private static List<Integer> kept(DataChunk chunk) {
    List<Integer> kept = new ArrayList<>();
    SelectionCursor cursor = new SelectionCursor();
    cursor.reset(chunk.state().selection());
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      if (chunk.vector(0).view().tableIdAt(position) == KEPT_TABLE) {
        kept.add(position);
      }
    }
    return kept;
  }

  private static List<Integer> positions(DataChunk chunk) {
    List<Integer> positions = new ArrayList<>();
    SelectionCursor cursor = new SelectionCursor();
    cursor.reset(chunk.state().selection());
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      positions.add(position);
    }
    return positions;
  }

  private static String snapshot(DataChunk chunk) {
    return chunk.state().selection().form() + "/" + positions(chunk);
  }

  private static OperatorLocalState onePull() {
    return new OperatorLocalState() {
      private boolean pulled;

      @Override
      public boolean getNextTuple() {
        if (pulled) {
          return false;
        }
        pulled = true;
        return true;
      }

      @Override
      public void close() {}
    };
  }

  /** Replays one batch without touching the chunk's selection, as a sibling group re-emitted. */
  private static final class ReplayingChild implements OperatorLocalState {
    private final DataChunk chunk;
    private final String original;
    private final int bound;
    private int pulls;

    ReplayingChild(DataChunk chunk, String original, int bound) {
      this.chunk = chunk;
      this.original = original;
      this.bound = bound;
    }

    @Override
    public boolean getNextTuple() {
      if (pulls > 0) {
        assertEquals(original, snapshot(chunk), "selection restored before pull " + (pulls + 1));
      }
      if (pulls == bound) {
        return false;
      }
      pulls++;
      return true;
    }

    @Override
    public void close() {}
  }
}
