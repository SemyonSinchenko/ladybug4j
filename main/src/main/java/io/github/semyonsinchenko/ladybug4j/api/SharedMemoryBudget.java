package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;

/**
 * Memory that several databases of one process share. Give it to each with {@link
 * DatabaseOptions#withSharedMemoryBudget}: together the databases never use more than {@link
 * #budgetBytes()}, and a query that needs memory one of them holds for its cache can take it.
 *
 * <p>Safe to share between threads. It needs no closing: a database stops using it when it closes.
 */
public final class SharedMemoryBudget {

  private final io.github.semyonsinchenko.ladybug4j.common.memory.SharedMemoryBudget budget;

  private SharedMemoryBudget(
      io.github.semyonsinchenko.ladybug4j.common.memory.SharedMemoryBudget budget) {
    this.budget = budget;
  }

  /**
   * A shared budget of {@code bytes}.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} when {@code bytes} is below
   *     the smallest database budget
   */
  public static SharedMemoryBudget of(long bytes) {
    if (bytes < Limits.MIN_MEMORY_BUDGET_BYTES) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT,
          "shared memory budget "
              + bytes
              + " bytes is below the minimum of "
              + Limits.MIN_MEMORY_BUDGET_BYTES
              + " bytes");
    }
    return new SharedMemoryBudget(
        new io.github.semyonsinchenko.ladybug4j.common.memory.SharedMemoryBudget(bytes));
  }

  /** The shared budget in bytes. */
  public long budgetBytes() {
    return budget.budgetBytes();
  }

  /** The bytes the databases using this budget hold now. */
  public long usedBytes() {
    return budget.totalBytes();
  }

  /** How many open databases use this budget. */
  public int databaseCount() {
    return budget.memberCount();
  }

  io.github.semyonsinchenko.ladybug4j.common.memory.SharedMemoryBudget engineBudget() {
    return budget;
  }
}
