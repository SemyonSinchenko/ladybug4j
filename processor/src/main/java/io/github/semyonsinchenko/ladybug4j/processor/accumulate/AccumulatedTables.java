package io.github.semyonsinchenko.ladybug4j.processor.accumulate;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * The finalized tables a {@link FactorizedTableScan} reads, in scan order: resident row buffers
 * (with their factorized tables when the producer stores tuples), or the spillable runs of an
 * accumulate that spills. Readers reach a table through a worker-local {@link Reader}, which holds
 * a run while the worker reads it and releases it when the worker moves on.
 *
 * <p>Lifetime: the tables belong to the producer's shared state ({@code EXECUTION_GLOBAL}); a
 * reader belongs to one worker and is closed with its state.
 */
public final class AccumulatedTables {

  private final List<RowBuffer> buffers;
  private final List<FactorizedTable> factorized;
  private final List<AccumulateRun> runs;

  private AccumulatedTables(
      List<RowBuffer> buffers, List<FactorizedTable> factorized, List<AccumulateRun> runs) {
    this.buffers = buffers;
    this.factorized = factorized;
    this.runs = runs;
  }

  /** Resident row buffers, the tuple buffers of {@code factorized} unless it is {@code null}. */
  public static AccumulatedTables resident(
      List<RowBuffer> buffers, List<FactorizedTable> factorized) {
    return new AccumulatedTables(
        List.copyOf(buffers), factorized == null ? null : List.copyOf(factorized), null);
  }

  /** The runs of an accumulate that spills, in scan order. */
  public static AccumulatedTables spillable(List<AccumulateRun> runs) {
    return new AccumulatedTables(null, null, List.copyOf(runs));
  }

  /** The resident tables of every part in order; a union reads the tables of its arms. */
  static AccumulatedTables concat(List<AccumulatedTables> parts) {
    List<RowBuffer> all = new ArrayList<>();
    for (AccumulatedTables part : parts) {
      if (part.runs != null) {
        throw new IllegalStateException("a union reads resident tables only");
      }
      all.addAll(part.buffers);
    }
    return resident(all, null);
  }

  int size() {
    return runs == null ? buffers.size() : runs.size();
  }

  /** The rows of table {@code table}'s row or tuple buffer. */
  long rows(int table) {
    return runs == null ? buffers.get(table).rows() : runs.get(table).tupleRows();
  }

  /** The rows of list group {@code group}'s buffer of table {@code table}. */
  long listRows(int table, int group) {
    return runs == null
        ? factorized.get(table).list(group).rows()
        : runs.get(table).listRows(group);
  }

  /**
   * Factorized table {@code table} when the tables are resident factorized tables, else {@code
   * null}: list lengths can be read before workers start only from resident tables.
   */
  FactorizedTable residentTable(int table) {
    return runs == null && factorized != null ? factorized.get(table) : null;
  }

  /**
   * A worker's reader, whose read-back copies lease from {@code governor} in children of {@code
   * parent}, the query scope, since other workers may share them.
   */
  Reader reader(MemoryGovernor governor, MemoryScope parent) {
    return new Reader(governor, parent);
  }

  /**
   * One worker's access to the tables. Over runs it holds one run at a time, the one it read last,
   * or every run once {@link #holdAll()} was called; resident tables need no holding.
   */
  final class Reader implements AutoCloseable {

    private final MemoryGovernor governor;
    private final MemoryScope parent;
    private int current = -1;
    private FactorizedTable held;
    private FactorizedTable[] all;

    private Reader(MemoryGovernor governor, MemoryScope parent) {
      this.governor = governor;
      this.parent = parent;
    }

    /**
     * Acquires every run now and keeps them until close: a cross product reads every build tuple
     * once per probe batch.
     */
    void holdAll() {
      if (runs == null || all != null) {
        return;
      }
      release();
      FactorizedTable[] tables = new FactorizedTable[runs.size()];
      try {
        for (int t = 0; t < tables.length; t++) {
          tables[t] = runs.get(t).acquire(governor, parent);
        }
      } catch (RuntimeException | Error failure) {
        for (int t = 0; t < tables.length && tables[t] != null; t++) {
          try {
            runs.get(t).releaseReader();
          } catch (RuntimeException e) {
            failure.addSuppressed(e);
          }
        }
        throw failure;
      }
      all = tables;
    }

    /** Table {@code table}'s row or tuple buffer. */
    RowBuffer tuples(int table) {
      return runs == null ? buffers.get(table) : table(table).tuples();
    }

    /** Factorized table {@code table}, acquiring its run and releasing the one held before. */
    FactorizedTable table(int table) {
      if (runs == null) {
        return factorized.get(table);
      }
      if (all != null) {
        return all[table];
      }
      if (table != current) {
        release();
        held = runs.get(table).acquire(governor, parent);
        current = table;
      }
      return held;
    }

    private void release() {
      if (current >= 0) {
        int released = current;
        current = -1;
        held = null;
        runs.get(released).releaseReader();
      }
    }

    @Override
    public void close() {
      RuntimeException failure = null;
      try {
        release();
      } catch (RuntimeException e) {
        failure = e;
      }
      if (all != null) {
        FactorizedTable[] tables = all;
        all = null;
        for (int t = 0; t < tables.length; t++) {
          try {
            runs.get(t).releaseReader();
          } catch (RuntimeException e) {
            failure = Cleanup.attach(failure, e);
          }
        }
      }
      if (failure != null) {
        throw failure;
      }
    }
  }
}
