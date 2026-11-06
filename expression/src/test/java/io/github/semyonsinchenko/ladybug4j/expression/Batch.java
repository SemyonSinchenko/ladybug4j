package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.util.ArrayList;
import java.util.List;

/**
 * Test input chunks under one governor and scope. Closing closes every evaluator, installed
 * selection, and chunk, then the scope, which reports any leaked lease.
 */
final class Batch implements AutoCloseable {

  final MemoryGovernor governor;
  final MemoryScope scope = MemoryScope.create("expression-test", ScopeRole.WORKER);
  final List<DataChunk> chunks = new ArrayList<>();
  private final List<AutoCloseable> owned = new ArrayList<>();

  Batch() {
    this(Long.MAX_VALUE);
  }

  /** Chunks under a governor that denies growth beyond {@code limitBytes}. */
  Batch(long limitBytes) {
    governor = new MemoryGovernor(limitBytes, new MemoryMetrics());
  }

  /** Adds an unflat chunk of {@code capacity} rows and returns its position. */
  int addChunk(int capacity) {
    chunks.add(DataChunk.create(capacity, governor, scope));
    return chunks.size() - 1;
  }

  DataChunk chunk(int position) {
    return chunks.get(position);
  }

  /** Inserts {@code vector}, which was built over the chunk's state, at the next slot. */
  int add(int chunkPosition, ValueVector vector) {
    DataChunk chunk = chunk(chunkPosition);
    int slot = chunk.vectorSlots();
    chunk.setVector(slot, vector);
    return slot;
  }

  /** Selects {@code positions} of the chunk's first {@code rows} rows in {@code form}. */
  void select(int chunkPosition, SelectionForm form, int[] positions, int rows) {
    DataChunk chunk = chunk(chunkPosition);
    if (form == SelectionForm.ALL) {
      chunk.selectAll(rows);
      return;
    }
    SelectionVector selection = TestVectors.selection(form, positions, rows, governor, scope);
    owned.add(selection);
    chunk.setSelection(selection);
    chunk.setCount(positions.length);
  }

  ExpressionEvaluator evaluator(ExpressionDescription description) {
    ExpressionEvaluator evaluator =
        ExpressionEvaluators.create(description, chunks, governor, scope);
    owned.add(evaluator);
    return evaluator;
  }

  long ownersAllocated() {
    return governor.metrics().snapshot().ownersAllocated();
  }

  long arenasCreated() {
    return governor.metrics().snapshot().arenasCreated();
  }

  /** Owners and leases registered with this batch's scope. */
  long scopeRegistrations() {
    return (long) scope.registeredOwners() + scope.registeredLeases();
  }

  @Override
  public void close() {
    for (int i = owned.size() - 1; i >= 0; i--) {
      try {
        owned.get(i).close();
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    }
    for (DataChunk chunk : chunks) {
      chunk.close();
    }
    scope.close();
  }
}
