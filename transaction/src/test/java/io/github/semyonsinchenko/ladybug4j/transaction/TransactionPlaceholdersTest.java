package io.github.semyonsinchenko.ladybug4j.transaction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import org.junit.jupiter.api.Test;

class TransactionPlaceholdersTest {

  @Test
  void commitFailsWithTheStableWriteBehaviorDiagnosticBeforeAnyDurableState() {
    Transaction transaction =
        new Transaction() {
          @Override
          public void close() {}
        };
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, transaction::commit);
    assertEquals("LBJ-transaction-write-behavior", failure.diagnosticId());
    assertEquals("Transaction", failure.contract());
  }
}
