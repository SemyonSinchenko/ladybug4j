package io.github.semyonsinchenko.ladybug4j.transaction;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * The transaction contract: a session-scoped unit of work over the database.
 *
 * <p>Native counterpart: {@code src/include/transaction/transaction.h}. {@link #commit()} is the
 * registered write-behavior placeholder: it raises the stable unsupported-feature diagnostic before
 * any durable state is allocated or published. Stage 06 delivered the read-only catalog and
 * storage-metadata decode ({@code catalog.CatalogTransactions} carries the matching catalog-scope
 * placeholder), so inspection needs no transaction; transactional usage arrives with later stages.
 * {@code close()} releases the session resources the transaction participates in.
 *
 * <p>Lifetime: a transaction is execution-global state shared across the session's workers, and
 * committed versions are durable, file-backed state.
 */
public interface Transaction extends AutoCloseable {

  /** Rejects commit with the stable write-behavior diagnostic before any side effect. */
  default void commit() {
    Placeholder.fail(TransactionContracts.TRANSACTION);
  }
}
