package io.github.semyonsinchenko.ladybug4j.storage.transaction;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code transaction} contract catalog: exactly one support entry for every public contract
 * type of this module.
 */
public final class TransactionContracts {

  /** Transaction contract; write transactions, commit, and rollback are the write placeholder. */
  public static final SupportEntry TRANSACTION =
      partial(
          "transaction",
          "Transaction",
          "LBJ-transaction-write-behavior",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.DURABLE),
          "read-only transactions over one clean snapshot; write transactions, commit, and "
              + "rollback fail with the write-behavior diagnostic");

  /** Read-only transaction over one storage read snapshot. */
  public static final SupportEntry READ_ONLY_TRANSACTION =
      implemented(
          "transaction",
          "ReadOnlyTransaction",
          "LBJ-transaction-read-only",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "one storage read snapshot acquired through the pending-artifact gate; idempotent "
              + "close; commit and rollback keep the write-behavior placeholder");

  /** Read snapshot contract. */
  public static final SupportEntry SNAPSHOT =
      implemented(
          "transaction",
          "Snapshot",
          "LBJ-transaction-snapshot",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "committed-only read view wrapping the storage read snapshot; invalid after its "
              + "transaction closes");

  /** MVCC versioning contract. */
  public static final SupportEntry MVCC =
      placeholder(
          "transaction",
          "Mvcc",
          "LBJ-transaction-mvcc",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.DURABLE));

  private TransactionContracts() {}

  /** Every {@code transaction} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(TRANSACTION, READ_ONLY_TRANSACTION, SNAPSHOT, MVCC);
  }
}
