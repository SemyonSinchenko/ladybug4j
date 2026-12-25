package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * A band pre-filter below a chain of filters, beyond native: the chain's error-free conjuncts that
 * bound one integer or timestamp value {@code u} of an unflat group by flat values of other groups
 * ({@code u > f}, {@code u - f < w} and their mirrors) become, per flat tuple, one inclusive window
 * {@code [low, high]} of {@code u}, and one primitive pass keeps the positions of the unflat group
 * whose value lies in it. Each term is exact for its conjunct, so the band owns those conjuncts and
 * their filters are not mapped; the chain's other filters run above it, and every conjunct of the
 * chain is error-free, so no error moves. A window bound that leaves the {@code long} range opens
 * that side, or empties the window when no value can pass.
 *
 * <p>The unflat group is one a flatten may re-emit under several flat tuples, so the band saves its
 * input selection after each pull and restores it before the next, as {@link Filter} does. A null
 * {@code u} or {@code f} fails the conjunct it came from, so it is dropped here too.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the cursor and saved selection are
 * worker-local.
 */
final class BandFilter implements PhysicalOperator {

  /**
   * One side of the band: {@code u >= f + offset} ({@code lower}) or {@code u <= f + offset}, with
   * {@code f} the flat value at {@code bound} read as a {@code long} ({@code intBound} for 32-bit
   * values).
   */
  record Term(DataPos bound, boolean intBound, boolean lower, long offset, String source) {}

  private final int id;
  private final PhysicalOperator child;
  private final DataPos value;
  private final boolean intValue;
  private final List<Term> terms;
  private final int[] outputScope;
  private final int hash;

  BandFilter(
      int id,
      PhysicalOperator child,
      DataPos value,
      boolean intValue,
      List<Term> terms,
      int[] outputScope) {
    this.id = id;
    this.child = child;
    this.value = value;
    this.intValue = intValue;
    this.terms = List.copyOf(terms);
    this.outputScope = outputScope.clone();
    this.hash = 31 * id + PhysicalOperatorType.FILTER.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.FILTER;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of(child);
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
    DataChunk chunk = worker.chunk(value.chunkPosition());
    VectorView values = chunk.vector(value.vectorPosition()).view();
    int termCount = terms.size();
    DataChunk[] boundChunks = new DataChunk[termCount];
    VectorView[] bounds = new VectorView[termCount];
    boolean[] intBounds = new boolean[termCount];
    boolean[] lower = new boolean[termCount];
    long[] offsets = new long[termCount];
    for (int i = 0; i < termCount; i++) {
      Term term = terms.get(i);
      boundChunks[i] = worker.chunk(term.bound().chunkPosition());
      bounds[i] = boundChunks[i].vector(term.bound().vectorPosition()).view();
      intBounds[i] = term.intBound();
      lower[i] = term.lower();
      offsets[i] = term.offset();
    }
    DataChunk[] chunks = worker.chunks().toArray(DataChunk[]::new);
    SelectionCursor cursor = new SelectionCursor();
    SavedSelection saved = new SavedSelection(chunk.capacity());
    return new StreamingState(id, worker) {
      private boolean edited;
      private long low;
      private long high;

      @Override
      public boolean next() {
        while (true) {
          if (edited) {
            saved.restore(chunk);
            edited = false;
          }
          if (!input.getNextTuple()) {
            return false;
          }
          if (chunk.state().domainState() != DataChunkState.DomainState.FLAT) {
            saved.save(chunk);
            edited = true;
          }
          long before = chunk.state().selection().selectedCount();
          profile.add(QueryProfile.Metric.SCALAR_ROWS, operatorId, before);
          if (window() && refine()) {
            profile.add(
                QueryProfile.Metric.SELECTED_ROWS,
                operatorId,
                chunk.state().selection().selectedCount());
            profile.add(
                QueryProfile.Metric.OUTPUT_ROWS,
                operatorId,
                SelectionEdits.tupleCount(chunks, outputScope, worker.resultSet().multiplicity()));
            return true;
          }
        }
      }

      /** Sets {@link #low} and {@link #high} from the flat values; false for an empty window. */
      private boolean window() {
        long windowLow = Long.MIN_VALUE;
        long windowHigh = Long.MAX_VALUE;
        for (int i = 0; i < termCount; i++) {
          VectorView bound = bounds[i];
          int position = boundChunks[i].state().selection().lastPosition();
          if (!bound.isValid(position)) {
            return false;
          }
          long flat = intBounds[i] ? bound.getInt(position) : bound.getLong(position);
          long sum = flat + offsets[i];
          boolean overflow = ((flat ^ sum) & (offsets[i] ^ sum)) < 0;
          if (lower[i]) {
            if (overflow) {
              if (offsets[i] > 0) {
                return false;
              }
            } else {
              windowLow = Math.max(windowLow, sum);
            }
          } else if (overflow) {
            if (offsets[i] < 0) {
              return false;
            }
          } else {
            windowHigh = Math.min(windowHigh, sum);
          }
        }
        low = windowLow;
        high = windowHigh;
        return low <= high;
      }

      private boolean refine() {
        SelectionVector selection = chunk.state().selection();
        if (chunk.state().domainState() == DataChunkState.DomainState.FLAT) {
          return inWindow(selection.lastPosition());
        }
        int domain = selection.domainCount();
        SelectionWriter writer = chunk.selectionWriter();
        cursor.reset(selection);
        if (selection.form() == SelectionForm.BITMASK) {
          refineBitmask(writer.beginBitmask(domain));
          writer.publishBitmask();
        } else {
          MemorySegment positions = writer.beginIndexed(domain, (int) selection.selectedCount());
          writer.publishIndexed(
              intValue ? refineIndexedInt(positions) : refineIndexedLong(positions));
        }
        return chunk.state().selection().selectedCount() > 0;
      }

      private boolean inWindow(int position) {
        if (!values.isValid(position)) {
          return false;
        }
        long v = intValue ? values.getInt(position) : values.getLong(position);
        return v >= low && v <= high;
      }

      private int refineIndexedLong(MemorySegment positions) {
        long windowLow = low;
        long windowHigh = high;
        boolean nulls = values.mayHaveNulls();
        int kept = 0;
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          long v = values.getLong(position);
          if (v >= windowLow && v <= windowHigh && (!nulls || values.isValid(position))) {
            positions.set(NativeLayouts.LE_INT, (long) kept++ << 2, position);
          }
        }
        return kept;
      }

      private int refineIndexedInt(MemorySegment positions) {
        long windowLow = low;
        long windowHigh = high;
        boolean nulls = values.mayHaveNulls();
        int kept = 0;
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          long v = values.getInt(position);
          if (v >= windowLow && v <= windowHigh && (!nulls || values.isValid(position))) {
            positions.set(NativeLayouts.LE_INT, (long) kept++ << 2, position);
          }
        }
        return kept;
      }

      private void refineBitmask(MemorySegment words) {
        for (int position = cursor.next(); position >= 0; position = cursor.next()) {
          if (inWindow(position)) {
            long offset = (long) (position >>> 6) << 3;
            words.set(
                NativeLayouts.LE_LONG,
                offset,
                words.get(NativeLayouts.LE_LONG, offset) | (1L << (position & 63)));
          }
        }
      }
    };
  }

  @Override
  public String describe() {
    StringBuilder out =
        new StringBuilder("band value=")
            .append(value.chunkPosition())
            .append(':')
            .append(value.vectorPosition())
            .append(" terms=[");
    for (int i = 0; i < terms.size(); i++) {
      out.append(i == 0 ? "" : ", ").append(terms.get(i).source());
    }
    return out.append(']').toString();
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
