package io.github.semyonsinchenko.ladybug4j.transaction;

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

  /** Transaction contract; commit is the registered write-behavior placeholder. */
  public static final SupportEntry TRANSACTION =
      placeholder(
          "transaction",
          "Transaction",
          "LBJ-transaction-write-behavior",
          Set.of(StateOwnership.EXECUTION_GLOBAL, StateOwnership.DURABLE));

  /** Read snapshot contract. */
  public static final SupportEntry SNAPSHOT =
      placeholder(
          "transaction",
          "Snapshot",
          "LBJ-transaction-snapshot",
          Set.of(StateOwnership.EXECUTION_GLOBAL));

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
    return List.of(TRANSACTION, SNAPSHOT, MVCC);
  }
}
