package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.ResultSet;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The single runtime hierarchy crosses a generated-stage-shaped boundary: one {@link ValueVector},
 * one {@link DataChunk}, and one {@link ResultSet} are borrowed by a {@link CompiledStage}
 * implementation as the exact same objects, the borrow-only invocation changes no owner or lease
 * counts, the grouping exposes the common chunk hierarchy without adapter types, and codegen
 * support stays a placeholder instead of implementing stage-17 behavior.
 */
class HierarchyBorrowTest {

  @Test
  void vectorChunkAndResultSetCrossACompiledStageBoundaryAsTheSameObjects() {
    try (MemoryScope scope = MemoryScope.create("query", ScopeRole.QUERY)) {
      MemoryMetrics metrics = new MemoryMetrics();
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, metrics);
      DataChunk chunk = DataChunk.create(8, governor, scope);
      ValueVector values =
          ValueVector.allocate(VectorLayout.fixedWidth(8, true), 8, chunk.state(), governor, scope);
      for (int i = 0; i < 8; i++) {
        values.setLong(i, 100L + i);
      }
      chunk.setVector(0, values);
      // Declare the full unfiltered domain: the fresh state starts empty (pinned native
      // semantics), and publication requires a declared row domain. The reset restores an
      // all-valid window, so the null is declared afterwards.
      chunk.reset(8);
      values.setNull(3);
      chunk.validateForPublication();
      ResultSet resultSet = ResultSet.create();
      resultSet.addChunk(chunk);

      List<ValueVector> seenVectors = new ArrayList<>();
      List<DataChunk> seenChunks = new ArrayList<>();
      List<ResultSet> seenResults = new ArrayList<>();
      List<Long> readValues = new ArrayList<>();
      CompiledStage stage =
          (valueVector, dataChunk, borrowedResultSet) -> {
            seenVectors.add(valueVector);
            seenChunks.add(dataChunk);
            seenResults.add(borrowedResultSet);
            for (int i = 0; i < dataChunk.rowCount(); i++) {
              if (!valueVector.isNull(i)) {
                readValues.add(valueVector.getLong(i));
              }
            }
          };

      MemoryMetrics.Snapshot before = metrics.snapshot();
      stage.execute(values, chunk, resultSet);
      MemoryMetrics.Snapshot after = metrics.snapshot();

      // The exact hierarchy instances cross the boundary; nothing is adapted or copied.
      assertSame(values, seenVectors.get(0));
      assertSame(chunk, seenChunks.get(0));
      assertSame(resultSet, seenResults.get(0));
      assertEquals(List.of(100L, 101L, 102L, 104L, 105L, 106L, 107L), readValues);
      // The borrow-only invocation retained nothing and closed nothing.
      assertEquals(before, after);
      // The grouping exposes the common.vector chunk hierarchy only: no second owning model.
      assertEquals(DataChunk.class, resultSet.chunks().get(0).getClass());
      assertSame(chunk, resultSet.chunks().get(0));
      // Codegen support stays a placeholder until the stage-17 backend exists.
      assertEquals(SupportStatus.PLACEHOLDER, CodegenContracts.COMPILED_STAGE.status());
      assertEquals(SupportStatus.PLACEHOLDER, CodegenContracts.STAGE_IR.status());

      // Cleanup closes every level exactly once; native bytes return to the baseline.
      resultSet.close();
      assertThrows(IllegalStateException.class, () -> values.getLong(0));
      assertTrue(metrics.snapshot().currentBytes() > 0);
      scope.close();
      assertEquals(0L, metrics.snapshot().currentBytes());
    }
  }
}
