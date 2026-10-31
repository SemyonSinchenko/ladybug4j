package io.github.semyonsinchenko.ladybug4j.function.aggregate;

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
 * <p>Lifetime: one per worker and table, reused for every batch; it references the caller's buffers
 * and never owns them.
 */
public final class AggregateEntries {

  final MemorySegment[] regions;
  final long[] bases;
  final long[] capacities;
  final long[] rows;
  final ByteStore[] stores;

  public AggregateEntries(int capacity) {
    this.regions = new MemorySegment[capacity];
    this.bases = new long[capacity];
    this.capacities = new long[capacity];
    this.rows = new long[capacity];
    this.stores = new ByteStore[capacity];
  }

  /** The most entries one batch can address. */
  public int capacity() {
    return rows.length;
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
