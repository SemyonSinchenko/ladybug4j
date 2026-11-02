package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.vector.HeapScratch;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/**
 * Where the state of each entry of one batch lives, filled by the caller once per batch and read by
 * the {@link AggregateFunction} kernels. Entry {@code i}'s state area starts at byte {@code
 * bases[i]} of {@code regions[i]}, which holds the state of {@code capacities[i]} rows as one
 * little-endian array per state column: a column whose entries start {@code prefix} state bytes
 * into an entry starts at {@code bases[i] + capacities[i] * prefix}, and the entry is row {@code
 * rows[i]} of it. {@code stores[i]} holds the entry's out-of-line string state.
 *
 * <p>{@link #growable(int)} entries start small and grow through {@link #ensure(int)}, which the
 * caller invokes once at each batch boundary; {@link #AggregateEntries(int)} sizes them up front.
 *
 * <p>Lifetime: one per worker and table, reused for every batch; it references the caller's buffers
 * and never owns them.
 */
public final class AggregateEntries {

  private final int maxCapacity;
  MemorySegment[] regions;
  long[] bases;
  long[] capacities;
  long[] rows;
  ByteStore[] stores;

  /** Entries for {@code capacity} rows per batch, allocated up front. */
  public AggregateEntries(int capacity) {
    this(capacity, capacity);
  }

  /**
   * Entries for at most {@code capacity} rows per batch that start at {@link
   * HeapScratch#MIN_LENGTH} (or fewer) and grow through {@link #ensure(int)}.
   */
  public static AggregateEntries growable(int capacity) {
    return new AggregateEntries(HeapScratch.lengthFor(0, capacity), capacity);
  }

  private AggregateEntries(int initial, int capacity) {
    this.maxCapacity = capacity;
    this.regions = new MemorySegment[initial];
    this.bases = new long[initial];
    this.capacities = new long[initial];
    this.rows = new long[initial];
    this.stores = new ByteStore[initial];
  }

  /** Grows the entry arrays to hold {@code count} entries, at most the capacity; once per batch. */
  public void ensure(int count) {
    if (count <= rows.length) {
      return;
    }
    int length = HeapScratch.lengthFor(count, maxCapacity);
    regions = Arrays.copyOf(regions, length);
    bases = Arrays.copyOf(bases, length);
    capacities = Arrays.copyOf(capacities, length);
    rows = Arrays.copyOf(rows, length);
    stores = Arrays.copyOf(stores, length);
  }

  /** The most entries one batch can address. */
  public int capacity() {
    return maxCapacity;
  }

  /** Points entry {@code index} at row {@code row} of a state area of {@code capacity} rows. */
  public void set(
      int index, MemorySegment region, long base, long capacity, long row, ByteStore store) {
    regions[index] = region;
    bases[index] = base;
    capacities[index] = capacity;
    rows[index] = row;
    stores[index] = store;
  }

  /** Copies entry {@code from}'s location to entry {@code index}. */
  public void copy(int index, int from) {
    regions[index] = regions[from];
    bases[index] = bases[from];
    capacities[index] = capacities[from];
    rows[index] = rows[from];
    stores[index] = stores[from];
  }

  /** Drops every reference, so the entries no longer keep released buffers reachable. */
  public void clear() {
    Arrays.fill(regions, null);
    Arrays.fill(stores, null);
  }
}
