package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The format ledger must stay complete and evidence-backed: every entry cites its pinned source,
 * its establishing fixtures and tests, and every observed-byte claim matches the native fixture
 * bytes. This test fails when a source or fixture reference disappears.
 */
class FormatLedgerTest {

  @Test
  void ledgerEntriesCarryCompleteEvidence() {
    FormatLedger ledger = FormatLedger.load(Fixtures.path("format-ledger.json"));
    assertTrue(ledger.entries().size() >= 15, "the ledger covers the format surface");
    for (FormatLedger.Entry entry : ledger.entries()) {
      assertTrue(
          entry.sourcePath().startsWith("src/") || entry.sourcePath().equals("CMakeLists.txt"),
          entry.id());
      assertEquals("v0.21.1", entry.sourceTag(), entry.id());
      assertTrue(
          entry.isCodecOrField()
              || entry.kind().equals("geometry")
              || entry.kind().equals("policy"),
          entry.id());
    }
  }

  @Test
  void observedByteClaimsMatchTheNativeFixtures() {
    FormatLedger ledger = FormatLedger.load(Fixtures.path("format-ledger.json"));
    ledger.verifyAgainst(Fixtures::bytes, Fixtures.ROOT);
  }

  @Test
  void aMissingSourceReferenceFailsValidation() {
    String json = fixtureLedgerJson();
    String broken =
        json.replace("\"path\": \"src/storage/database_header.cpp\",", "\"path\": \"\",");
    AssertionError failure = assertThrows(AssertionError.class, () -> FormatLedger.parse(broken));
    assertTrue(failure.getMessage().contains("source"));
  }

  @Test
  void aMissingFixtureReferenceFailsValidation() {
    String json =
        fixtureLedgerJson()
            .replace("\"header/corrupt-magic.bin\"", "\"header/no-such-fixture.bin\"");
    FormatLedger ledger = FormatLedger.parse(json);
    AssertionError failure =
        assertThrows(
            AssertionError.class, () -> ledger.verifyAgainst(Fixtures::bytes, Fixtures.ROOT));
    assertTrue(failure.getMessage().contains("fixture missing"));
  }

  @Test
  void aDivergingObservedByteClaimFailsValidation() {
    String json = fixtureLedgerJson().replace("\"2f00000000000000\"", "\"0000000000000000\"");
    FormatLedger ledger = FormatLedger.parse(json);
    AssertionError failure =
        assertThrows(
            AssertionError.class, () -> ledger.verifyAgainst(Fixtures::bytes, Fixtures.ROOT));
    assertTrue(failure.getMessage().contains("observed bytes diverge"));
  }

  private static String fixtureLedgerJson() {
    try {
      return java.nio.file.Files.readString(Fixtures.path("format-ledger.json"));
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }
}
