package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/**
 * Where the state of each entry of one batch lives, filled by the caller once per batch and read by
 * the {@link AggregateFunction} kernels. Entry {@code i} is row {@code rows[i]} of the state area
 * of slot {@code s = slots[i]}. That area starts at byte {@code bases[s]} of {@code regions[s]} and
 * holds the state of {@code capacities[s]} rows as one little-endian array per state column: a
 * column whose entries start {@code prefix} state bytes into an entry starts at {@code bases[s] +
 * capacities[s] * prefix}. {@code stores[s]} holds the area's out-of-line string state, and {@code
 * elements[s][g]} the nested elements of the {@code COLLECT} using element group {@code g} ({@link
 * #defineElements}). {@link #set} gives entry {@code i} slot {@code i}; {@link #defineSlot} and
 * {@link #point} let the entries of one batch share the slots of the few state areas they live in,
 * so pointing an entry stores no reference.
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
  ByteStore[] stores;
  ElementStore[][] elements;
  int[] slots;
  long[] rows;

  /** Scratch of {@link #groupByArea}: entry indices grouped by slot, and each slot's end. */
  int[] byArea = new int[0];

  int[] areaEnds = new int[0];

  /**
   * The entry count {@link #byArea} was grouped for, or -1 once an entry or slot changed since: the
   * aggregates of one batch share one grouping.
   */
  private int groupedCount = -1;

  private int groupedAreas;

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
    this.stores = new ByteStore[initial];
    this.elements = new ElementStore[initial][];
    this.slots = new int[initial];
    this.rows = new long[initial];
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
    stores = Arrays.copyOf(stores, length);
    elements = Arrays.copyOf(elements, length);
    slots = Arrays.copyOf(slots, length);
    rows = Arrays.copyOf(rows, length);
  }

  /** The most entries one batch can address. */
  public int capacity() {
    return maxCapacity;
  }

  /** Points entry {@code index} at row {@code row} of a state area of {@code capacity} rows. */
  public void set(
      int index, MemorySegment region, long base, long capacity, long row, ByteStore store) {
    defineSlot(index, region, base, capacity, store);
    point(index, index, row);
  }

  /**
   * Makes slot {@code slot}, below the batch's entry count, a state area of {@code capacity} rows
   * at byte {@code base} of {@code region}.
   */
  public void defineSlot(
      int slot, MemorySegment region, long base, long capacity, ByteStore store) {
    groupedCount = -1;
    regions[slot] = region;
    bases[slot] = base;
    capacities[slot] = capacity;
    stores[slot] = store;
    elements[slot] = null;
  }

  /**
   * Gives slot {@code slot}, after {@link #defineSlot}, the element stores of its state area, one
   * per element group; the caller's array, borrowed.
   */
  public void defineElements(int slot, ElementStore[] stores) {
    elements[slot] = stores;
  }

  /** Points entry {@code index} at row {@code row} of slot {@code slot}'s state area. */
  public void point(int index, int slot, long row) {
    groupedCount = -1;
    slots[index] = slot;
    rows[index] = row;
  }

  /**
   * Groups entries {@code [0, count)} by slot, stably: afterwards {@link #byArea}{@code [areaEnds[s
   * - 1], areaEnds[s])} (from 0 for slot 0) lists the entries of slot {@code s} in ascending order,
   * and the result is the number of slots. One counting pass into reused scratch; allocates only
   * when the scratch first grows.
   */
  int groupByArea(int count) {
    if (groupedCount == count) {
      return groupedAreas;
    }
    int areas = 0;
    for (int i = 0; i < count; i++) {
      areas = Math.max(areas, slots[i] + 1);
    }
    if (areaEnds.length < areas + 1) {
      areaEnds = new int[Math.max(areas + 1, 2 * areaEnds.length)];
    }
    if (byArea.length < count) {
      byArea = new int[HeapScratch.lengthFor(count, maxCapacity)];
    }
    int[] ends = areaEnds;
    if (areas == 1) {
      // One state area, the common case of a batch whose groups live in one chunk: the grouping is
      // the identity, filled without the counting passes, whose increments of one counter form a
      // store-to-load chain per entry.
      for (int i = 0; i < count; i++) {
        byArea[i] = i;
      }
      ends[0] = count;
      groupedCount = count;
      groupedAreas = 1;
      return 1;
    }
    Arrays.fill(ends, 0, areas + 1, 0);
    for (int i = 0; i < count; i++) {
      ends[slots[i] + 1]++;
    }
    for (int a = 1; a <= areas; a++) {
      ends[a] += ends[a - 1];
    }
    // ends[a] is now the start of slot a; placing each entry advances it to the slot's end.
    for (int i = 0; i < count; i++) {
      byArea[ends[slots[i]]++] = i;
    }
    groupedCount = count;
    groupedAreas = areas;
    return areas;
  }

  /**
   * Groups entries {@code [0, count)} by state area for a generated update, exactly as the
   * interpreted updates group them, and returns the number of areas; then {@link #byArea()}, {@link
   * #areaEnds()}, {@link #rows()}, {@link #regions()}, {@link #bases()} and {@link #capacities()}
   * describe the batch. The arrays are borrowed for the batch, never copied.
   */
  public int groupForStage(int count) {
    return groupByArea(count);
  }

  /** The entry indices grouped by area, after {@link #groupForStage}. */
  public int[] byArea() {
    return byArea;
  }

  /** Each area's end in {@link #byArea()}, after {@link #groupForStage}. */
  public int[] areaEnds() {
    return areaEnds;
  }

  /** Each entry's slot: the state area it lives in. */
  public int[] slots() {
    return slots;
  }

  /** Each entry's row in its state area. */
  public long[] rows() {
    return rows;
  }

  /** Each slot's state region. */
  public MemorySegment[] regions() {
    return regions;
  }

  /** Each slot's state area start in its region. */
  public long[] bases() {
    return bases;
  }

  /** Each slot's state area capacity in rows. */
  public long[] capacities() {
    return capacities;
  }

  MemorySegment region(int index) {
    return regions[slots[index]];
  }

  ByteStore store(int index) {
    return stores[slots[index]];
  }

  ElementStore elements(int index, int group) {
    return elements[slots[index]][group];
  }

  /** The start of entry {@code index}'s state column {@code prefix} state bytes into an entry. */
  long column(int index, long prefix) {
    int slot = slots[index];
    return bases[slot] + capacities[slot] * prefix;
  }

  /** Drops every reference, so the entries no longer keep released buffers reachable. */
  public void clear() {
    Arrays.fill(regions, null);
    Arrays.fill(stores, null);
    Arrays.fill(elements, null);
  }
}
