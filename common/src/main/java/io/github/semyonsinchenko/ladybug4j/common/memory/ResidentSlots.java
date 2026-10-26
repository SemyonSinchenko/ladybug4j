package io.github.semyonsinchenko.ladybug4j.common.memory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The resident table of one {@link MemoryScope}: a slot array whose occupied slots are linked in
 * registration order through primitive {@code prev}/{@code next} arrays, plus a free-slot chain.
 * Adding and removing a resident is constant time and allocates only when the table grows; close
 * paths still see residents in registration order. Each resident stores its own slot index, so a
 * removal never searches.
 *
 * <p>Not thread-safe: the owning scope calls every method under its monitor.
 */
final class ResidentSlots<T> {

  private static final int NONE = -1;

  private Object[] residents = new Object[8];
  private int[] previous = new int[8];
  private int[] next = new int[8];
  private int head = NONE;
  private int tail = NONE;
  private int freeHead = NONE;
  private int used;
  private int size;

  /** Adds {@code resident} at the end of registration order and returns its slot. */
  int add(T resident) {
    int slot;
    if (freeHead != NONE) {
      slot = freeHead;
      freeHead = next[slot];
    } else {
      if (used == residents.length) {
        int grown = Math.multiplyExact(residents.length, 2);
        residents = Arrays.copyOf(residents, grown);
        previous = Arrays.copyOf(previous, grown);
        next = Arrays.copyOf(next, grown);
      }
      slot = used++;
    }
    residents[slot] = resident;
    previous[slot] = tail;
    next[slot] = NONE;
    if (tail == NONE) {
      head = slot;
    } else {
      next[tail] = slot;
    }
    tail = slot;
    size++;
    return slot;
  }

  /**
   * Removes {@code resident} from {@code slot} when it is registered there; returns whether it was.
   * A stale or foreign slot is a no-op, matching an unregister of a non-resident.
   */
  boolean remove(int slot, T resident) {
    if (slot < 0 || slot >= used || residents[slot] != resident) {
      return false;
    }
    int before = previous[slot];
    int after = next[slot];
    if (before == NONE) {
      head = after;
    } else {
      next[before] = after;
    }
    if (after == NONE) {
      tail = before;
    } else {
      previous[after] = before;
    }
    residents[slot] = null;
    next[slot] = freeHead;
    freeHead = slot;
    size--;
    return true;
  }

  /** The number of registered residents. */
  int size() {
    return size;
  }

  /** The residents in registration order; cold paths only (close, transfer, diagnostics). */
  @SuppressWarnings("unchecked")
  List<T> inRegistrationOrder() {
    List<T> ordered = new ArrayList<>(size);
    for (int slot = head; slot != NONE; slot = next[slot]) {
      ordered.add((T) residents[slot]);
    }
    return ordered;
  }

  /** Removes every resident; later removals of former residents are no-ops. */
  void clear() {
    Arrays.fill(residents, 0, used, null);
    head = NONE;
    tail = NONE;
    freeHead = NONE;
    used = 0;
    size = 0;
  }
}
