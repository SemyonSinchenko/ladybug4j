package io.github.semyonsinchenko.ladybug4j.storage.transaction;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * The transaction contract: a session-scoped unit of work over the database.
 *
 * <p>Native counterpart: {@code src/include/transaction/transaction.h}. The only implementation is
 * {@link ReadOnlyTransaction}. Write behavior stays a placeholder: {@link #commit()}, {@link
 * #rollback()}, and {@link #beginWrite()} raise the stable write-behavior diagnostic before any
 * durable state is allocated or published.
 *
 * <p>Lifetime: a transaction is execution-global state shared across the session's workers;
 * committed versions are durable, file-backed state.
 */
public interface Transaction extends AutoCloseable {

  /**
   * The read view every scan of the transaction uses.
   *
   * @throws IllegalStateException if the transaction has closed
   */
  Snapshot snapshot();

  /** Releases the snapshot; idempotent. */
  @Override
  void close();

  /** Rejects commit with the stable write-behavior diagnostic before any side effect. */
  default void commit() {
    throw Placeholder.fail(TransactionContracts.TRANSACTION, "commit");
  }

  /** Rejects rollback with the stable write-behavior diagnostic before any side effect. */
  default void rollback() {
    throw Placeholder.fail(TransactionContracts.TRANSACTION, "rollback");
  }

  /**
   * Rejects a write transaction with the stable write-behavior diagnostic before any side effect.
   */
  static Transaction beginWrite() {
    throw Placeholder.fail(TransactionContracts.TRANSACTION, "write transaction");
  }
}
