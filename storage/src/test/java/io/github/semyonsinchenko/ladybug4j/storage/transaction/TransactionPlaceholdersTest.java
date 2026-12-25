package io.github.semyonsinchenko.ladybug4j.storage.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

class TransactionPlaceholdersTest {

  private static final Transaction NO_SNAPSHOT =
      new Transaction() {
        @Override
        public Snapshot snapshot() {
          throw new AssertionError("not reached");
        }

        @Override
        public void close() {}
      };

  @Test
  void writeBehaviorFailsWithTheStableDiagnosticBeforeAnyDurableState() {
    assertWriteBehavior(NO_SNAPSHOT::commit);
    assertWriteBehavior(NO_SNAPSHOT::rollback);
    assertWriteBehavior(Transaction::beginWrite);
  }

  private static void assertWriteBehavior(Executable call) {
    UnsupportedFeatureException failure = assertThrows(UnsupportedFeatureException.class, call);
    assertEquals("LBJ-transaction-write-behavior", failure.diagnosticId());
    assertEquals("Transaction", failure.contract());
  }
}
