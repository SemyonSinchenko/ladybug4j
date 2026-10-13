package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Golden checksum verification over the committed native fixture corpus: every checksummed object
 * of every oracle-produced or derived fixture (header and record frames) must reproduce its stored
 * word through the Java port. The remainder-0..7 fixtures carry the eight payload-length remainder
 * classes, so this test covers every width against native output.
 */
class WalFixtureChecksumTest {

  @SuppressWarnings("unchecked")
  private static Map<String, Object> manifest() {
    return WalFixtures.json("wal-manifest.json");
  }

  @Test
  void everyChecksummedObjectMatchesItsStoredWord() {
    Map<String, Object> fixtures = (Map<String, Object>) manifest().get("fixtures");
    int checkedObjects = 0;
    for (Map.Entry<String, Object> entry : fixtures.entrySet()) {
      String rel = entry.getKey();
      @SuppressWarnings("unchecked")
      Map<String, Object> recorded = (Map<String, Object>) entry.getValue();
      if (!"enabled".equals(recorded.get("checksumMode"))) {
        continue;
      }
      @SuppressWarnings("unchecked")
      List<String> diagnostics =
          (List<String>) ((Map<String, Object>) recorded.get("expected")).get("diagnostics");
      if (diagnostics.contains("CHECKSUM_MISMATCH")) {
        continue; // the corruption fixture is supposed to fail the stored word
      }
      byte[] data = WalFixtures.bytes(rel);
      @SuppressWarnings("unchecked")
      Map<String, Object> header = (Map<String, Object>) recorded.get("header");
      if (header != null
          && Boolean.TRUE.equals(header.get("checksumsEnabled"))
          && data.length >= WalHeader.width(true)) {
        assertEquals(
            storedWord(data, WalHeader.NATIVE_CONTENT_BYTES),
            WalChecksum.compute(data, 0, WalHeader.NATIVE_CONTENT_BYTES),
            rel + " header checksum");
        checkedObjects++;
      }
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> records =
          (List<Map<String, Object>>)
              ((Map<String, Object>) recorded.get("expected")).get("records");
      for (Map<String, Object> record : records) {
        long start = num(record.get("startOffset"));
        long payloadEnd = num(record.get("payloadEnd"));
        long end = num(record.get("endOffset"));
        int length = (int) (payloadEnd - start);
        byte[] covered = new byte[length];
        System.arraycopy(data, (int) start, covered, 0, length);
        assertEquals(
            storedWord(data, payloadEnd), WalChecksum.compute(covered), rel + " frame @" + start);
        checkedObjects++;
      }
    }
    assertTrue(checkedObjects >= 100, "the corpus checksummed only " + checkedObjects + " objects");
  }

  @Test
  void everyRemainderClassIsCoveredByANativeFixture() {
    Map<String, Object> coverage = (Map<String, Object>) manifest().get("coverage");
    Map<String, Object> remainders = (Map<String, Object>) coverage.get("checksumRemainders");
    for (int r = 0; r < 8; r++) {
      @SuppressWarnings("unchecked")
      List<String> files = (List<String>) remainders.get(String.valueOf(r));
      assertTrue(files != null && !files.isEmpty(), "remainder class " + r + " uncovered");
      for (String rel : files) {
        byte[] data = WalFixtures.bytes(rel);
        // The crafted record's framed length is congruent to r modulo eight.
        boolean found = false;
        for (int off = WalHeader.width(true); off + 8 <= data.length; ) {
          long length = storedWord(data, off);
          long end = off + 8 + length + 8;
          if (end > data.length) {
            break;
          }
          if ((8 + length) % 8 == r) {
            found = true;
          }
          off = (int) end;
        }
        assertTrue(found, rel + " does not carry remainder " + r);
      }
    }
  }

  private static long storedWord(byte[] data, long offset) {
    long word = 0;
    for (int i = 7; i >= 0; i--) {
      word = (word << 8) | (data[(int) offset + i] & 0xFFL);
    }
    return word;
  }

  private static long num(Object value) {
    return ((Number) value).longValue();
  }
}
