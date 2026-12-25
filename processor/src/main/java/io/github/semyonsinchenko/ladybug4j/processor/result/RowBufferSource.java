package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.AccumulatedTables;
import java.util.List;

/**
 * What a {@link FactorizedTableScan} reads from the pipeline that produced its rows: the plan-time
 * metadata of the producing physical operator and, at execution time, the finalized row buffers its
 * shared state published.
 *
 * <p>A producing physical operator ({@link ResultCollector}, {@link RecursiveExtend}) implements
 * the metadata part of this contract; its per-execution shared state implements {@link
 * #finalized()}. The scan therefore keeps the plan-time producer for IDs, layouts, names, and the
 * pipeline dependency, and casts the producer's shared state to read the rows.
 *
 * <p>Lifetime: the metadata is fixed with the plan ({@code IMMUTABLE_PLAN}); {@link #finalized()}
 * is valid after the producer's pipeline was finalized and until its shared state closes ({@code
 * EXECUTION_GLOBAL}).
 */
public interface RowBufferSource {

  /** The physical operator whose shared state holds the finalized rows. */
  PhysicalOperator producer();

  /** The output column layouts, in scan output order. */
  List<VectorLayout> layouts();

  /** The output column names, in scan output order. */
  List<String> names();

  /**
   * The layouts of the finalized row buffers' columns: the output layouts, unless the producer
   * stores factorized tuples (an accumulate's tuple buffer).
   */
  default List<VectorLayout> tableLayouts() {
    return layouts();
  }

  /** The names of the finalized row buffers' columns, in the order of {@link #tableLayouts()}. */
  default List<String> tableNames() {
    return names();
  }

  /**
   * The finalized row buffers, one per producing worker, published before the dependent pipeline
   * starts. Only a shared state implements this; a plan-time producer reports that it has no rows
   * yet.
   */
  default List<RowBuffer> finalized() {
    throw new IllegalStateException(
        "operator " + producer().id() + " has no finalized rows outside an execution");
  }

  /**
   * The finalized tables in scan order: by default the resident row buffers of {@link
   * #finalized()}; an accumulate's shared state also gives its factorized tables, or its spillable
   * runs when it spills.
   */
  default AccumulatedTables accumulated() {
    return AccumulatedTables.resident(finalized(), null);
  }
}
