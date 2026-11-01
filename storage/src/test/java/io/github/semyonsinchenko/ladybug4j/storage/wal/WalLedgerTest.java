package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The WAL format ledger must stay complete and evidence-backed: every entry cites its pinned
 * v0.22.1 source, its establishing fixtures and tests, and every observed-byte claim matches the
 * corpus bytes. This test fails when a source or fixture reference disappears.
 */
class WalLedgerTest {

  @Test
  void ledgerEntriesCarryCompleteEvidence() {
    WalLedger ledger = WalLedger.load(WalFixtures.path("wal-ledger.json"));
    assertTrue(ledger.entries().size() >= 25, "the ledger covers the WAL format surface");
    for (WalLedger.Entry entry : ledger.entries()) {
      assertTrue(
          entry.sourcePath().startsWith("src/") || entry.sourcePath().startsWith("tools/"),
          entry.id());
      assertEquals("v0.22.1", entry.sourceTag(), entry.id());
    }
  }

  @Test
  void observedByteClaimsMatchTheCorpus() {
    WalLedger ledger = WalLedger.load(WalFixtures.path("wal-ledger.json"));
    ledger.verifyAgainst(WalFixtures::bytes);
  }

  @Test
  void aMissingSourceReferenceFailsValidation() {
    String broken =
        fixtureLedgerJson()
            .replace(
                "\"path\": \"src/include/storage/wal/record/wal_record_base.h\"", "\"path\": \"\"");
    AssertionError failure = assertThrows(AssertionError.class, () -> WalLedger.parse(broken));
    assertTrue(failure.getMessage().contains("source"), failure.getMessage());
  }

  @Test
  void aMissingFixtureReferenceFailsValidation() {
    String json =
        fixtureLedgerJson()
            .replace("\"enabled/insert-single-tx.wal\"", "\"enabled/no-such-fixture.wal\"");
    WalLedger ledger = WalLedger.parse(json);
    AssertionError failure =
        assertThrows(AssertionError.class, () -> ledger.verifyAgainst(WalFixtures::bytes));
    assertTrue(failure.getMessage().contains("fixture missing"), failure.getMessage());
  }

  @Test
  void aDivergingObservedByteClaimFailsValidation() {
    String json =
        fixtureLedgerJson()
            .replace(
                "\"9f93153ea051f99e56479bb210d9611101\"", "\"0000000000000000000000000000000000\"");
    WalLedger ledger = WalLedger.parse(json);
    AssertionError failure =
        assertThrows(AssertionError.class, () -> ledger.verifyAgainst(WalFixtures::bytes));
    assertTrue(
        failure.getMessage().contains("observed") || failure.getMessage().contains("size"),
        failure.getMessage());
  }

  private static String fixtureLedgerJson() {
    try {
      return java.nio.file.Files.readString(WalFixtures.path("wal-ledger.json"));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
