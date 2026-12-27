package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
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
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.SpillRunEvent;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.sort.PartitionStrings;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The chunks one worker sealed in one partition of a hash table, with the string store and the list
 * stores they reference: a spillable run. Spilling writes one Arrow IPC stream with one record
 * batch per chunk ({@link HashTable#spillSchema}), when the string store holds bytes a second
 * stream of its buffers, and one stream per non-empty list store with one record batch of its rows,
 * then releases the chunks and the stores and closes the spill unit they were allocated in. A
 * reader that finds the run spilled restores its chunks and stores in place from the files ({@link
 * #restore}) and releases them again with {@link #releaseRestored}.
 *
 * <p>Threading: the chunks are touched by the thread that claimed the run (to spill it) or pinned
 * it (to read it); the run's state transitions order those accesses.
 */
public final class HashTableRun extends SpillableRun {

  /**
   * Where a run belongs: its operator's spill state, a file label, the resident byte count of its
   * consumer, and the consumer's owner thread while it has one.
   */
  public static final class Home {
    final OperatorSpill spill;
    final String label;
    final AtomicLong residentBytes = new AtomicLong();
    volatile Thread owner;

    public Home(OperatorSpill spill, String label) {
      this.spill = spill;
      this.label = label;
    }
  }

  private final HashTable table;
  private final int partition;
  private final HashTable.Chunk[] chunks;
  private final PartitionStrings strings;
  // The list stores the chunks share; elements are null while spilled and not restored.
  private final RowBuffer[] lists;
  private final Home home;
  // The spill unit the run's chunks and stores were allocated in, closed when the run spills or
  // is released so its bytes return at once; null without one.
  private final MemoryScope unitScope;
  private final long bytes;
  private final long rows;
  private volatile SpillFile stringsFile;
  // Per list group, its spilled rows, or null for an empty store.
  private volatile SpillFile[] listFiles;
  // The reader's state after restore; touched by the pinning thread only.
  private PartitionStrings restoredStrings;
  private boolean restored;

  HashTableRun(
      HashTable table,
      int partition,
      HashTable.Chunk[] chunks,
      PartitionStrings strings,
      RowBuffer[] lists,
      Home home,
      MemoryScope unitScope) {
    this.table = table;
    this.unitScope = unitScope;
    this.partition = partition;
    this.chunks = chunks;
    this.strings = strings;
    this.lists = lists;
    this.home = home;
    long total = strings == null ? 0 : strings.allocatedBytes();
    for (RowBuffer list : lists) {
      total += list.allocatedBytes();
    }
    long count = 0;
    for (HashTable.Chunk chunk : chunks) {
      total += chunk.bytes();
      count += chunk.rows;
    }
    this.bytes = total;
    this.rows = count;
    home.residentBytes.addAndGet(total);
  }

  public HashTable table() {
    return table;
  }

  public int partition() {
    return partition;
  }

  long rows() {
    return rows;
  }

  /** The run's chunks; their buffers are readable while the run is pinned or restored. */
  public HashTable.Chunk[] chunks() {
    return chunks;
  }

  /** The bytes the run held in memory when it was sealed, constant after. */
  @Override
  public long bytes() {
    return bytes;
  }

  @Override
  protected SpillFile writeAndRelease() {
    SpillRunEvent event = PlatformSupport.JFR ? new SpillRunEvent() : null;
    if (event != null) {
      event.begin();
    }
    OperatorSpill spill = home.spill;
    SpillDirectory directory = spill.plan().directory();
    String label = home.label + "-p" + partition;
    SpillFile file;
    try (SpillWriter writer = directory.newFile(label, table.spillSchema(), spill.metrics())) {
      for (HashTable.Chunk chunk : chunks) {
        writer.write(table.describeChunk(chunk));
      }
      file = writer.finish();
    }
    SpillFile written = null;
    if (strings != null && strings.bufferCount() > 0) {
      try (SpillWriter writer =
          directory.newFile(label + "-s", PartitionStrings.SPILL_SCHEMA, spill.metrics())) {
        for (int b = 0; b < strings.bufferCount(); b++) {
          writer.write(strings.spillBatch(b));
        }
        written = writer.finish();
      } catch (RuntimeException | Error failure) {
        file.delete();
        throw failure;
      }
    }
    stringsFile = written;
    try {
      listFiles = writeLists(directory, label, spill);
    } catch (RuntimeException | Error failure) {
      file.delete();
      if (written != null) {
        written.delete();
      }
      throw failure;
    }
    RuntimeException failure = null;
    for (HashTable.Chunk chunk : chunks) {
      failure = chunk.release(failure);
    }
    failure = Cleanup.close(strings, failure);
    failure = closeLists(failure);
    failure = Cleanup.close(unitScope, failure);
    home.residentBytes.addAndGet(-bytes);
    spill.recordSpill(event, bytes, rows, Thread.currentThread() != home.owner);
    if (failure != null) {
      throw failure;
    }
    return file;
  }

  /** One file per non-empty list store, null for an empty one; deletes what it wrote on failure. */
  private SpillFile[] writeLists(SpillDirectory directory, String label, OperatorSpill spill) {
    SpillFile[] files = new SpillFile[lists.length];
    try {
      for (int g = 0; g < lists.length; g++) {
        RowBuffer list = lists[g];
        if (list.rows() == 0) {
          continue;
        }
        List<VectorLayout> layouts = table.listLayouts().get(g);
        SpillSchema.Builder schema = SpillSchema.builder();
        RowBuffer.addSpillFields(schema, "l", layouts, null);
        List<SpillBatch.FieldNode> nodes = new ArrayList<>();
        List<MemorySegment> buffers = new ArrayList<>();
        list.describe(nodes, buffers);
        try (SpillWriter writer =
            directory.newFile(label + "-l" + g, schema.build(), spill.metrics())) {
          writer.write(new SpillBatch(list.rows(), nodes, buffers));
          files[g] = writer.finish();
        }
      }
    } catch (RuntimeException | Error failure) {
      for (SpillFile written : files) {
        if (written != null) {
          written.delete();
        }
      }
      throw failure;
    }
    return files;
  }

  /** Closes the list stores and clears their slots. */
  private RuntimeException closeLists(RuntimeException failure) {
    for (int g = 0; g < lists.length; g++) {
      failure = Cleanup.close(lists[g], failure);
      lists[g] = null;
    }
    return failure;
  }

  @Override
  protected void release() {
    RuntimeException failure = null;
    for (HashTable.Chunk chunk : chunks) {
      failure = chunk.release(failure);
    }
    failure = Cleanup.close(strings, failure);
    failure = closeLists(failure);
    failure = Cleanup.close(unitScope, failure);
    home.residentBytes.addAndGet(-bytes);
    if (failure != null) {
      throw failure;
    }
  }

  @Override
  protected void deleteOtherFiles() {
    SpillFile written = stringsFile;
    if (written != null) {
      written.delete();
    }
    SpillFile[] files = listFiles;
    if (files != null) {
      for (SpillFile list : files) {
        if (list != null) {
          list.delete();
        }
      }
    }
  }

  /**
   * Restores the spilled run's chunks in place from its files, into spillable owners leased from
   * {@code governor} in {@code scope}, after {@link #pin()} reported it spilled; returns the bytes
   * restored. On failure nothing stays restored.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.spill.SpillException if a file fails its
   *     checks or cannot be read
   */
  public long restore(MemoryGovernor governor, MemoryScope scope) {
    if (restored) {
      throw new IllegalStateException("run of partition " + partition + " restored twice");
    }
    SpillFile written = stringsFile;
    PartitionStrings store = null;
    try {
      if (written != null) {
        store = PartitionStrings.restore(written, governor, scope);
      } else if (table.stringState()) {
        store = new PartitionStrings(governor, scope);
      }
      restoreLists(governor, scope);
      try (SpillReader reader = SpillReader.open(file())) {
        for (int c = 0; c < chunks.length; c++) {
          try (SpillReader.Batch batch = reader.read(c, governor, scope)) {
            table.restoreChunk(chunks[c], batch, governor, scope, store);
          }
        }
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = null;
      for (HashTable.Chunk chunk : chunks) {
        cleanup = chunk.release(cleanup);
      }
      cleanup = Cleanup.close(store, cleanup);
      cleanup = closeLists(cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    restoredStrings = store;
    restored = true;
    long total = store == null ? 0 : store.allocatedBytes();
    for (RowBuffer list : lists) {
      if (list != null) {
        total += list.allocatedBytes();
      }
    }
    for (HashTable.Chunk chunk : chunks) {
      total += chunk.bytes();
    }
    return total;
  }

  /** Releases what {@link #restore} read back; idempotent, and nothing without a restore. */
  public void releaseRestored() {
    if (!restored) {
      return;
    }
    restored = false;
    RuntimeException failure = null;
    for (HashTable.Chunk chunk : chunks) {
      failure = chunk.release(failure);
    }
    failure = Cleanup.close(restoredStrings, failure);
    restoredStrings = null;
    failure = closeLists(failure);
    if (failure != null) {
      throw failure;
    }
  }

  /**
   * Reads each spilled list store back into its slot, where the run's chunks find it; an empty one
   * gets a new empty store, since an aggregate's merge may append COLLECT elements to it.
   */
  private void restoreLists(MemoryGovernor governor, MemoryScope scope) {
    SpillFile[] files = listFiles;
    for (int g = 0; g < lists.length; g++) {
      if (files == null || files[g] == null) {
        lists[g] =
            RowBuffer.forHashTable(
                table.listLayouts().get(g), governor, scope, HashTable.FIRST_CHUNK_ROWS);
        continue;
      }
      try (SpillReader reader = SpillReader.open(files[g]);
          SpillReader.Batch batch = reader.read(0, governor, scope)) {
        SpillVectors.BatchCursor cursor =
            new SpillVectors.BatchCursor("list store of hash table " + table.operatorId(), batch);
        lists[g] =
            RowBuffer.restore(table.listLayouts().get(g), batch.rows(), cursor, governor, scope);
      }
    }
  }
}
