package io.github.semyonsinchenko.ladybug4j.common.memory.accounting;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import java.util.List;

/**
 * The deterministic diagnostic raised when a database closes while holders still hold bytes in its
 * {@link MemoryManager} budget. Cleanup has already completed; the holders may still release their
 * bytes later.
 */
public class MemoryBudgetLeakException extends RuntimeException {

  private final List<MemoryStatus.HolderStatus> holders;

  public MemoryBudgetLeakException(List<MemoryStatus.HolderStatus> holders) {
    super(message(holders));
    this.holders = List.copyOf(holders);
  }

  /** The holders that still held bytes when the budget closed. */
  public List<MemoryStatus.HolderStatus> holders() {
    return holders;
  }

  private static String message(List<MemoryStatus.HolderStatus> holders) {
    StringBuilder message =
        new StringBuilder("memory budget closed with ")
            .append(holders.size())
            .append(" holder(s) still holding bytes:");
    for (MemoryStatus.HolderStatus holder : holders) {
      message
          .append(" '")
          .append(holder.name())
          .append("' ")
          .append(holder.pool())
          .append(' ')
          .append(holder.bytes())
          .append(" bytes;");
    }
    return message.toString();
  }
}
