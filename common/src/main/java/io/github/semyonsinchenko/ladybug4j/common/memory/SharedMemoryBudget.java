package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A process-level memory budget that the {@link MemoryManager} budgets of several databases draw
 * from. Each member keeps its own budget, pools and holders; every byte it reserves is also counted
 * here, so the members together never hold more than {@link #budgetBytes()}.
 *
 * <p>Admission holds no lock: {@link #tryAdd} advances the total by compare-and-set within the
 * budget, and {@link #subtract} only decrements it, so release stays safe on foreign threads such
 * as Arrow release callbacks. A member whose reservation does not fit the shared budget asks the
 * evictable pools of the other members for the shortfall through {@link #evictOthers}.
 *
 * <p>Lifetime: the budget has no close. A member joins when its manager is created and leaves when
 * the manager closes; bytes a closed member still holds, such as live exports, stay counted until
 * they are released.
 */
public final class SharedMemoryBudget {

  private final long budgetBytes;
  private final AtomicLong total = new AtomicLong();
  private final List<MemoryManager> members = new CopyOnWriteArrayList<>();

  /**
   * Creates a shared budget of {@code budgetBytes}.
   *
   * @throws IllegalArgumentException for a non-positive budget
   */
  public SharedMemoryBudget(long budgetBytes) {
    if (budgetBytes <= 0) {
      throw new IllegalArgumentException("shared memory budget must be positive: " + budgetBytes);
    }
    this.budgetBytes = budgetBytes;
  }

  /** The shared budget in bytes. */
  public long budgetBytes() {
    return budgetBytes;
  }

  /** The bytes all members reserve now. */
  public long totalBytes() {
    return total.get();
  }

  /** The number of open member budgets. */
  public int memberCount() {
    return members.size();
  }

  /** Adds {@code bytes} when the total stays within the budget; returns whether it did. */
  boolean tryAdd(long bytes) {
    while (true) {
      long current = total.get();
      long next = MemorySizes.checkedAdd(current, bytes);
      if (next > budgetBytes) {
        return false;
      }
      if (total.compareAndSet(current, next)) {
        return true;
      }
    }
  }

  /** Returns {@code bytes} earlier added; lock-free and non-blocking. */
  void subtract(long bytes) {
    total.addAndGet(-bytes);
  }

  /** The bytes a request of {@code bytes} lacks in the shared budget now; may be negative. */
  long shortfall(long bytes) {
    return bytes - (budgetBytes - total.get());
  }

  void join(MemoryManager member) {
    members.add(member);
  }

  void leave(MemoryManager member) {
    members.remove(member);
  }

  /**
   * Asks the evictable pools of every member other than {@code requester} to release {@code
   * shortfall} bytes, member by member in join order; each member's evictors run as for its own
   * reservations and return without waiting.
   */
  void evictOthers(MemoryManager requester, long shortfall) {
    long remaining = shortfall;
    for (MemoryManager member : members) {
      if (remaining <= 0) {
        return;
      }
      if (member != requester) {
        remaining -= member.evictLocal(remaining);
      }
    }
  }

  /** A snapshot for a member's memory status. */
  MemoryStatus.SharedBudgetStatus status() {
    return new MemoryStatus.SharedBudgetStatus(budgetBytes, total.get(), members.size());
  }
}
