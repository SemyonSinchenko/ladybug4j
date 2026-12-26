package io.github.semyonsinchenko.ladybug4j.processor.accumulate;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillBatch;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillDirectory;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillFile;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillReader;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillSchema;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillVectors;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillWriter;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableRun;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One sealed piece of an accumulate worker's table: a {@link FactorizedTable} of bit-packed buffers
 * in a scope of its own, a spillable run. Spilling writes the tuple buffer as one Arrow IPC stream
 * of one record batch ({@link #file()}) and each non-empty list buffer as one more, then closes the
 * table and its scope.
 *
 * <p>Readers share the run: the first {@link #acquire} pins it when it is in memory, or reads it
 * back into one copy in a spillable scope of its own, counted as pinned bytes of the query's memory
 * plan; later readers use the same table; the last {@link #releaseReader} unpins the run or closes
 * the copy. A reader that comes after the last one left reads the run back again.
 *
 * <p>Threading: the table is touched by the thread that claimed the run (to spill it) and by
 * readers while it is pinned; the run's state transitions order those accesses. The readers' count
 * and copy are guarded by a lock whose waits are bounded.
 */
public final class AccumulateRun extends SpillableRun {

  /** How long a reader waits at most for another reader to read the run back. */
  private static final long READ_WAIT_MINUTES = 5;

  /**
   * Where a run belongs: its operator's spill state, a file label, the table's shape and payload
   * layouts, the resident byte count of its consumer, and the consumer's owner while it has one.
   */
  public static final class Home {
    final OperatorSpill spill;
    final String label;
    final FactorizedTable.Shape shape;
    final List<VectorLayout> payloadLayouts;
    final AtomicLong residentBytes = new AtomicLong();
    volatile Thread owner;

    public Home(
        OperatorSpill spill,
        String label,
        FactorizedTable.Shape shape,
        List<VectorLayout> payloadLayouts) {
      this.spill = spill;
      this.label = label;
      this.shape = shape;
      this.payloadLayouts = List.copyOf(payloadLayouts);
    }
  }

  private final Home home;
  private final int sequence;
  private final long bytes;
  private final long tupleRows;
  private final long[] listRows;
  // The table and its scope while the run is in memory; null once spilled or released.
  private volatile FactorizedTable table;
  private volatile MemoryScope scope;
  // Per list group, its spilled rows, or null for an empty buffer.
  private volatile SpillFile[] listFiles;
  private final ReentrantLock readLock = new ReentrantLock();
  // Guarded by readLock: the readers, whether they pinned the run, and their read-back copy.
  private int readers;
  private boolean pinned;
  private FactorizedTable copy;
  private MemoryScope copyScope;
  private long copyBytes;

  /** A run of {@code table}, sealed in {@code scope}, which it takes over with the table. */
  AccumulateRun(Home home, int sequence, FactorizedTable table, MemoryScope scope) {
    this.home = home;
    this.sequence = sequence;
    this.table = table;
    this.scope = scope;
    this.bytes = table.allocatedBytes();
    this.tupleRows = table.tuples().rows();
    this.listRows = new long[table.shape().listGroups()];
    for (int g = 0; g < listRows.length; g++) {
      listRows[g] = table.list(g).rows();
    }
    home.residentBytes.addAndGet(bytes);
  }

  @Override
  public long bytes() {
    return bytes;
  }

  /** The stored tuples. */
  long tupleRows() {
    return tupleRows;
  }

  /** The rows of list group {@code group}'s buffer. */
  long listRows(int group) {
    return listRows[group];
  }

  /**
   * The run's table for one more reader: pinned in memory, or read back from its files into a copy
   * leased from {@code governor} in a child of {@code parent}, shared with every reader until the
   * last one releases it.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.spill.SpillException if a file fails its
   *     checks or cannot be read
   * @throws IllegalStateException if another reader's read-back did not end within its bound
   */
  FactorizedTable acquire(MemoryGovernor governor, MemoryScope parent) {
    lockReads();
    try {
      if (readers == 0) {
        if (pin() == Pin.IN_MEMORY) {
          pinned = true;
        } else {
          readBack(governor, parent);
        }
      }
      readers++;
      return pinned ? table : copy;
    } finally {
      readLock.unlock();
    }
  }

  /** Releases one reader taken by {@link #acquire}; the last one unpins or closes the copy. */
  void releaseReader() {
    lockReads();
    try {
      if (readers <= 0) {
        throw new IllegalStateException("accumulate run released more often than acquired");
      }
      if (--readers > 0) {
        return;
      }
      if (pinned) {
        pinned = false;
        unpin();
      } else {
        RuntimeException failure = closeCopy(null);
        if (failure != null) {
          throw failure;
        }
      }
    } finally {
      readLock.unlock();
    }
  }

  /** Closes a read-back copy that readers left behind, before the run is dropped; idempotent. */
  RuntimeException releaseCopy(RuntimeException failure) {
    lockReads();
    try {
      readers = 0;
      if (pinned) {
        pinned = false;
        unpin();
      }
      return closeCopy(failure);
    } finally {
      readLock.unlock();
    }
  }

  private void lockReads() {
    try {
      if (!readLock.tryLock(READ_WAIT_MINUTES, TimeUnit.MINUTES)) {
        throw new IllegalStateException(
            "a read-back of accumulate run " + home.label + "-r" + sequence + " did not end");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for an accumulate run", interrupted);
    }
  }

  private RuntimeException closeCopy(RuntimeException failure) {
    if (copyBytes > 0) {
      home.spill.plan().pinned(-copyBytes);
      copyBytes = 0;
    }
    if (copy != null) {
      failure = Cleanup.close(copy, failure);
      copy = null;
    }
    if (copyScope != null) {
      failure = Cleanup.close(copyScope, failure);
      copyScope = null;
    }
    return failure;
  }

  private void readBack(MemoryGovernor governor, MemoryScope parent) {
    MemoryScope readScope =
        parent.createChild(home.label + "-r" + sequence + "-read", ScopeRole.SINK);
    readScope.markSpillable();
    FactorizedTable.Shape shape = home.shape;
    RowBuffer tuples = null;
    RowBuffer[] lists = new RowBuffer[shape.listGroups()];
    try {
      tuples =
          restore(file(), shape.tupleLayouts(home.payloadLayouts), tupleRows, governor, readScope);
      SpillFile[] files = listFiles;
      for (int g = 0; g < lists.length; g++) {
        List<VectorLayout> layouts = shape.listLayouts(home.payloadLayouts, g);
        lists[g] =
            files[g] == null
                ? RowBuffer.forSpillableAccumulate(layouts, governor, readScope, 1)
                : restore(files[g], layouts, listRows[g], governor, readScope);
      }
      copy = FactorizedTable.restored(shape, tuples, lists);
      copyScope = readScope;
      // A read-back copy is state its readers need in memory, as a join's restored partitions.
      copyBytes = copy.allocatedBytes();
      home.spill.addReadBack(copyBytes);
      home.spill.plan().pinned(copyBytes);
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = tuples == null ? null : Cleanup.close(tuples, null);
      for (RowBuffer list : lists) {
        if (list != null) {
          cleanup = Cleanup.close(list, cleanup);
        }
      }
      cleanup = Cleanup.close(readScope, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  private RowBuffer restore(
      SpillFile file,
      List<VectorLayout> layouts,
      long rows,
      MemoryGovernor governor,
      MemoryScope readScope) {
    try (SpillReader reader = SpillReader.open(file);
        SpillReader.Batch batch = reader.read(0, governor, readScope)) {
      if (batch.rows() != rows) {
        throw new IllegalStateException(
            "accumulate run " + home.label + "-r" + sequence + " read back a wrong row count");
      }
      SpillVectors.BatchCursor cursor =
          new SpillVectors.BatchCursor("accumulate run " + home.label, batch);
      return RowBuffer.restore(layouts, rows, cursor, governor, readScope);
    }
  }

  @Override
  protected SpillFile writeAndRelease() {
    SpillRunEvent event = PlatformSupport.JFR ? new SpillRunEvent() : null;
    if (event != null) {
      event.begin();
    }
    OperatorSpill spill = home.spill;
    SpillDirectory directory = spill.plan().directory();
    String label = home.label + "-r" + sequence;
    FactorizedTable resident = table;
    SpillFile file =
        write(
            directory,
            label,
            resident.tuples(),
            resident.shape().tupleLayouts(home.payloadLayouts));
    SpillFile[] files = new SpillFile[listRows.length];
    try {
      for (int g = 0; g < files.length; g++) {
        if (listRows[g] > 0) {
          files[g] =
              write(
                  directory,
                  label + "-l" + g,
                  resident.list(g),
                  resident.shape().listLayouts(home.payloadLayouts, g));
        }
      }
    } catch (RuntimeException | Error failure) {
      file.delete();
      for (SpillFile written : files) {
        if (written != null) {
          written.delete();
        }
      }
      throw failure;
    }
    listFiles = files;
    RuntimeException failure = closeTable(null);
    spill.recordSpill(event, bytes, tupleRows, Thread.currentThread() != home.owner);
    if (failure != null) {
      throw failure;
    }
    return file;
  }

  private SpillFile write(
      SpillDirectory directory, String label, RowBuffer buffer, List<VectorLayout> layouts) {
    SpillSchema.Builder schema = SpillSchema.builder();
    RowBuffer.addSpillFields(schema, "c", layouts, null);
    List<SpillBatch.FieldNode> nodes = new ArrayList<>();
    List<MemorySegment> buffers = new ArrayList<>();
    buffer.describe(nodes, buffers);
    try (SpillWriter writer = directory.newFile(label, schema.build(), home.spill.metrics())) {
      writer.write(new SpillBatch(buffer.rows(), nodes, buffers));
      return writer.finish();
    }
  }

  @Override
  protected void release() {
    RuntimeException failure = closeTable(null);
    if (failure != null) {
      throw failure;
    }
  }

  private RuntimeException closeTable(RuntimeException failure) {
    FactorizedTable resident = table;
    MemoryScope residentScope = scope;
    table = null;
    scope = null;
    if (resident != null) {
      failure = Cleanup.close(resident, failure);
      home.residentBytes.addAndGet(-bytes);
    }
    if (residentScope != null) {
      failure = Cleanup.close(residentScope, failure);
    }
    return failure;
  }

  @Override
  protected void deleteOtherFiles() {
    SpillFile[] files = listFiles;
    if (files != null) {
      for (SpillFile list : files) {
        if (list != null) {
          list.delete();
        }
      }
    }
  }
}
