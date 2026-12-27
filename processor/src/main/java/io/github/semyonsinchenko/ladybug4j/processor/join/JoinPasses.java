package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableConsumer;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillableRun;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.PassFilter;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.accumulate.OperatorSpill;
import io.github.semyonsinchenko.ladybug4j.processor.aggregate.HashAggregateScan;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The probe passes of a spilled hash join: which partitions, or which sub-partition of one
 * partition, each pass loads, and the runs the loaded pass holds pinned or read back. Pass 0 also
 * decides null keys. With one pass the whole table is loaded and the probe has no filter.
 *
 * <p>Threading: planned, loaded and released by the probe pipeline's coordinating thread between
 * passes; the probe's workers only read the loaded table and the filter.
 */
final class JoinPasses {

  /** The rows a sub-partition pass copies from one chunk at a time. */
  private static final int COPY_SLICE = 4096;

  /**
   * One pass: whole partitions, or the sub-partition {@code subValue} of {@code subBits} bits of
   * one partition.
   */
  private record Pass(int[] partitions, int subBits, long subValue, boolean lastSubPass) {
    boolean sub() {
      return subBits > 0;
    }
  }

  /**
   * A run with its consumer; once pinned for a pass, the bytes it was read back with, or 0 when it
   * was pinned in memory.
   */
  private record Held(HashTableRun run, SpillableConsumer consumer, long restored) {}

  private final HashTable table;
  private final int pipelineId;
  private final OperatorSpill spill;
  private final List<Pass> passes;
  // Per partition, its runs with their consumers.
  private final List<List<Held>> runs;
  private final List<Held> held = new ArrayList<>();
  private long restoredBytes;
  private HashTable passTable;
  private long passTableBytes;
  private PassFilter filter;
  private int current = -1;
  private long[] copyRows = HeapScratch.emptyLongs();

  private JoinPasses(HashTable table, int pipelineId, List<Pass> passes, List<List<Held>> runs) {
    this.table = table;
    this.pipelineId = pipelineId;
    this.spill = table.joinSpill();
    this.passes = passes;
    this.runs = runs;
  }

  /**
   * Plans the passes of {@code table}: one whole pass unless {@code drive} and the runs and
   * directories do not fit the room.
   */
  static JoinPasses plan(HashTable table, int pipelineId, boolean drive, int sinkWorkers) {
    OperatorSpill spill = table.joinSpill();
    int partitionCount = table.partitionCount();
    List<List<Held>> runs = new ArrayList<>();
    for (int p = 0; p < partitionCount; p++) {
      runs.add(new ArrayList<>());
    }
    for (SpillableConsumer consumer : spill.consumers()) {
      for (SpillableRun run : consumer.runs()) {
        if (run instanceof HashTableRun tableRun) {
          runs.get(tableRun.partition()).add(new Held(tableRun, consumer, 0));
        }
      }
    }
    long[] need = new long[partitionCount];
    long[] resident = new long[partitionCount];
    long total = 0;
    long residentTotal = 0;
    for (int p = 0; p < partitionCount; p++) {
      need[p] = HashTable.directoryBytes(table.mergedRows(p));
      for (Held entry : runs.get(p)) {
        need[p] += entry.run().bytes();
        if (!entry.run().isSpilled()) {
          resident[p] += entry.run().bytes();
        }
      }
      total += need[p];
      residentTotal += resident[p];
    }
    long room = drive ? room(table, residentTotal, sinkWorkers) : Long.MAX_VALUE;
    List<Pass> passes = new ArrayList<>();
    if (total <= room) {
      passes.add(new Pass(null, 0, 0, false));
    } else {
      planPasses(need, resident, room, passes);
    }
    table
        .context()
        .profile()
        .add(QueryProfile.Metric.SPILL_PROBE_PASSES, table.operatorId(), passes.size());
    if (passes.size() > 1) {
      spillOutsideFirstPass(passes.getFirst(), runs);
    }
    // The table's reader holds the runs now; the probe pipeline's consumers get the planner's room.
    spill.retire();
    return new JoinPasses(table, pipelineId, passes, runs);
  }

  /**
   * Spills the resident runs of the partitions the first pass does not load: they are read in a
   * later pass, and the probe pipeline gets their memory now.
   */
  private static void spillOutsideFirstPass(Pass first, List<List<Held>> runs) {
    boolean[] loaded = new boolean[runs.size()];
    if (!first.sub()) {
      for (int p : first.partitions()) {
        loaded[p] = true;
      }
    }
    for (int p = 0; p < runs.size(); p++) {
      if (loaded[p]) {
        continue;
      }
      for (Held entry : runs.get(p)) {
        if (!entry.run().isSpilled()) {
          entry.consumer().spill(entry.run());
        }
      }
    }
  }

  /**
   * The room of one pass: half of what the query could admit if every run of the table were in
   * memory and the probe pipeline's spillable sink held its minimum per worker.
   */
  private static long room(HashTable table, long residentRuns, int sinkWorkers) {
    MemoryGovernor governor = table.context().governor();
    long limit = governor.limitBytes();
    if (limit == Long.MAX_VALUE) {
      return Long.MAX_VALUE;
    }
    long sinkMinimum = (long) sinkWorkers * table.joinSpill().plan().minRunBytes();
    long free = limit - governor.outstandingBytes() + residentRuns - sinkMinimum;
    return Math.max(0, free) / 2;
  }

  /**
   * Pass 0 takes the partitions with the most resident bytes first while they fit; the rest go,
   * largest first, to the first pass with room; a partition larger than the room gets sub-partition
   * passes of their own.
   */
  private static void planPasses(long[] need, long[] resident, long room, List<Pass> passes) {
    int count = need.length;
    Integer[] byResident = new Integer[count];
    for (int p = 0; p < count; p++) {
      byResident[p] = p;
    }
    Arrays.sort(byResident, (a, b) -> Long.compare(resident[b], resident[a]));
    boolean[] placed = new boolean[count];
    List<List<Integer>> groups = new ArrayList<>();
    List<Long> used = new ArrayList<>();
    groups.add(new ArrayList<>());
    used.add(0L);
    for (int p : byResident) {
      if (need[p] == 0) {
        placed[p] = true;
      } else if (resident[p] > 0 && used.getFirst() + need[p] <= room) {
        groups.getFirst().add(p);
        used.set(0, used.getFirst() + need[p]);
        placed[p] = true;
      }
    }
    Integer[] bySize = byResident.clone();
    Arrays.sort(bySize, (a, b) -> Long.compare(need[b], need[a]));
    List<Integer> oversized = new ArrayList<>();
    for (int p : bySize) {
      if (placed[p]) {
        continue;
      }
      if (need[p] > room) {
        oversized.add(p);
        continue;
      }
      int target = -1;
      for (int g = 0; g < groups.size() && target < 0; g++) {
        if (used.get(g) + need[p] <= room) {
          target = g;
        }
      }
      if (target < 0) {
        groups.add(new ArrayList<>());
        used.add(0L);
        target = groups.size() - 1;
      }
      groups.get(target).add(p);
      used.set(target, used.get(target) + need[p]);
    }
    for (List<Integer> group : groups) {
      int[] partitions = new int[group.size()];
      for (int i = 0; i < partitions.length; i++) {
        partitions[i] = group.get(i);
      }
      // An empty first group still decides the null keys.
      if (partitions.length > 0 || passes.isEmpty()) {
        passes.add(new Pass(partitions, 0, 0, false));
      }
    }
    for (int p : oversized) {
      int bits = 1;
      while (bits < HashAggregateScan.MAX_PASS_BITS && need[p] / (1L << bits) > room / 2) {
        bits++;
      }
      long fanOut = 1L << bits;
      for (long value = 0; value < fanOut; value++) {
        passes.add(new Pass(new int[] {p}, bits, value, value == fanOut - 1));
      }
    }
  }

  /** The number of passes. */
  int count() {
    return passes.size();
  }

  /** The table the loaded pass probes. */
  HashTable probeTable() {
    return passTable != null ? passTable : table;
  }

  /** The loaded pass's filter; {@code null} with one pass. */
  PassFilter filter() {
    return filter;
  }

  /** Loads pass {@code pass}, releasing the loaded one first. */
  void load(int pass) {
    if (current >= 0) {
      RuntimeException failure = unload(null);
      if (failure != null) {
        throw failure;
      }
    }
    current = pass;
    Pass next = passes.get(pass);
    if (next.partitions() == null) {
      for (int p = 0; p < runs.size(); p++) {
        hold(p);
      }
      table.loadWhole();
      filter = null;
      return;
    }
    long[] bits = new long[(table.partitionCount() + 63) >>> 6];
    for (int p : next.partitions()) {
      bits[p >>> 6] |= 1L << p;
    }
    filter =
        new PassFilter(pass == 0, bits, table.partitionMask(), next.subBits(), next.subValue());
    if (!next.sub()) {
      for (int p : next.partitions()) {
        hold(p);
      }
      table.loadGroup(next.partitions());
      return;
    }
    loadSubPass(next);
  }

  /** Pins or reads back every run of partition {@code p} for the loaded pass. */
  private void hold(int p) {
    for (Held entry : runs.get(p)) {
      held.add(pin(entry));
    }
  }

  private Held pin(Held entry) {
    HashTableRun run = entry.run();
    if (run.pin() == SpillableRun.Pin.IN_MEMORY) {
      return entry;
    }
    long bytes = run.restore(table.context().governor(), table.tableScope());
    restoredBytes += bytes;
    spill.addReadBack(bytes);
    spill.plan().pinned(bytes);
    return new Held(run, entry.consumer(), bytes);
  }

  private RuntimeException unpin(Held entry, RuntimeException failure) {
    try {
      if (entry.restored() > 0) {
        entry.run().releaseRestored();
      } else {
        entry.run().unpin();
      }
    } catch (RuntimeException e) {
      failure = Cleanup.attach(failure, e);
    }
    return failure;
  }

  /**
   * Builds the pass table of a sub-partition pass: each run of the partition in turn is pinned or
   * read back, its entries of the sub-partition copied, and released again.
   */
  private void loadSubPass(Pass pass) {
    int p = pass.partitions()[0];
    int shift = HashTable.PARTITION_SHIFT - pass.subBits();
    long mask = (1L << pass.subBits()) - 1;
    HashTable built = table.joinPassTable();
    HashTable.WorkerPartitions partitions = null;
    try {
      partitions = built.openPartitions(table.context().governor(), 0, 0, 1);
      for (Held entry : runs.get(p)) {
        if (table.context().isCancelled()) {
          throw QueryExecutionException.cancelled(table.operatorId(), pipelineId);
        }
        Held pinned = pin(entry);
        RuntimeException failure = null;
        try {
          for (HashTable.Chunk chunk : pinned.run().chunks()) {
            copy(chunk, shift, mask, pass.subValue(), partitions);
          }
        } finally {
          failure = unpin(pinned, failure);
          if (pinned.restored() > 0) {
            restoredBytes -= pinned.restored();
            spill.plan().pinned(-pinned.restored());
          }
        }
        if (failure != null) {
          throw failure;
        }
      }
      built.publish(0, partitions);
      partitions = null;
      built.finalizeState();
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(partitions, null);
      cleanup = Cleanup.close(built, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    passTable = built;
    passTableBytes = built.bytes();
    spill.plan().pinned(passTableBytes);
  }

  /** Copies the entries of {@code chunk} whose sub-partition bits equal {@code value}. */
  private void copy(
      HashTable.Chunk chunk,
      int shift,
      long mask,
      long value,
      HashTable.WorkerPartitions partitions) {
    copyRows = HeapScratch.ensure(copyRows, COPY_SLICE, COPY_SLICE);
    int count = 0;
    for (int row = 0; row < chunk.rows; row++) {
      long hash = chunk.hashes.getAtIndex(NativeLayouts.LE_LONG, row);
      if (((hash >>> shift) & mask) != value) {
        continue;
      }
      copyRows[count++] = row;
      if (count == COPY_SLICE) {
        partitions.appendFromChunk(chunk, copyRows, count);
        count = 0;
      }
    }
    if (count > 0) {
      partitions.appendFromChunk(chunk, copyRows, count);
    }
  }

  /**
   * Releases the loaded pass: a group's directories and runs, which are dropped since no later pass
   * reads them; a sub-pass's table, and the partition's runs after its last sub-pass.
   */
  private RuntimeException unload(RuntimeException failure) {
    Pass loaded = passes.get(current);
    if (loaded.sub()) {
      failure = Cleanup.close(passTable, failure);
      spill.plan().pinned(-passTableBytes);
      passTable = null;
      passTableBytes = 0;
      if (loaded.lastSubPass()) {
        failure = drop(loaded.partitions()[0], failure);
      }
      return failure;
    }
    if (loaded.partitions() != null) {
      try {
        table.unloadGroup(loaded.partitions());
      } catch (RuntimeException e) {
        failure = Cleanup.attach(failure, e);
      }
    }
    for (Held entry : held) {
      failure = unpin(entry, failure);
    }
    held.clear();
    if (restoredBytes > 0) {
      spill.plan().pinned(-restoredBytes);
      restoredBytes = 0;
    }
    if (loaded.partitions() != null) {
      for (int p : loaded.partitions()) {
        failure = drop(p, failure);
      }
    }
    return failure;
  }

  private RuntimeException drop(int p, RuntimeException failure) {
    for (Held entry : runs.get(p)) {
      try {
        entry.run().drop();
        entry.consumer().removeRun(entry.run());
      } catch (RuntimeException e) {
        failure = Cleanup.attach(failure, e);
      }
    }
    runs.get(p).clear();
    return failure;
  }

  /** Releases the loaded pass, if any; the table's close drops the remaining runs after this. */
  RuntimeException close(RuntimeException failure) {
    if (current < 0) {
      return failure;
    }
    Pass loaded = passes.get(current);
    current = -1;
    if (loaded.sub()) {
      failure = Cleanup.close(passTable, failure);
      spill.plan().pinned(-passTableBytes);
      passTable = null;
      passTableBytes = 0;
      return failure;
    }
    for (Held entry : held) {
      failure = unpin(entry, failure);
    }
    held.clear();
    if (restoredBytes > 0) {
      spill.plan().pinned(-restoredBytes);
      restoredBytes = 0;
    }
    return failure;
  }
}
