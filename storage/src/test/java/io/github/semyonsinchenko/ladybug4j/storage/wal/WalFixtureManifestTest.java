package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Drives {@link WalInspector} over the entire committed fixture corpus and requires every manifest
 * claim to reproduce: header identity and checksum mode, record offsets and types, the last-commit
 * boundary, checkpoint status, suffix classification, first-affected offset and available extent,
 * and the stable diagnostics.
 */
class WalFixtureManifestTest {

  @Test
  void everyFixtureReproducesItsManifestExpectations() {
    Map<String, Object> manifest = WalFixtures.json("wal-manifest.json");
    Map<String, Object> fixtures = cast(manifest.get("fixtures"));
    assertTrue(fixtures.size() >= 30, "the corpus lost fixtures: " + fixtures.size());
    for (Map.Entry<String, Object> entry : fixtures.entrySet()) {
      String rel = entry.getKey();
      Map<String, Object> recorded = cast(entry.getValue());
      Map<String, Object> expected = cast(recorded.get("expected"));
      WalInspector.Report report = WalInspector.inspect(WalFixtures.path(rel));

      assertHeader(rel, recorded, report);
      assertRecords(rel, recorded, expected, report);
      assertEquals(
          num(expected.get("lastCommitEndOffset")),
          report.lastCommitEndOffset(),
          rel + " lastCommitEndOffset");
      assertEquals(
          WalInspector.SuffixClass.valueOf(text(expected.get("suffixClass"))),
          report.suffix(),
          rel + " suffixClass");
      Object firstAffected = expected.get("firstAffectedOffset");
      assertEquals(
          firstAffected == null ? -1 : num(firstAffected),
          report.firstAffectedOffset(),
          rel + " firstAffectedOffset");
      assertEquals(
          num(expected.get("availableExtent")), report.availableExtent(), rel + " availableExtent");
      assertEquals(
          WalInspector.CheckpointStatus.valueOf(text(expected.get("checkpoint"))),
          report.checkpoint(),
          rel + " checkpoint");
      assertDiagnostics(rel, expected, report);
    }
  }

  @Test
  void coverageClaimsMatchTheCorpus() {
    Map<String, Object> manifest = WalFixtures.json("wal-manifest.json");
    Map<String, Object> coverage = cast(manifest.get("coverage"));
    Map<String, Object> fixtures = cast(manifest.get("fixtures"));
    Map<String, Object> recordTypes = cast(coverage.get("recordTypes"));
    assertEquals(16, recordTypes.size(), "the corpus must cover every v0.21.1 record type");
    for (Map.Entry<String, Object> entry : recordTypes.entrySet()) {
      Set<String> modes = new HashSet<>();
      for (String rel : castStringList(entry.getValue())) {
        Map<String, Object> fixture = cast(fixtures.get(rel));
        modes.add(text(fixture.get("checksumMode")));
      }
      assertEquals(Set.of("enabled", "disabled"), modes, entry.getKey() + " checksum modes");
    }
    Map<String, Object> valueSupport = cast(coverage.get("valueSupportClasses"));
    assertEquals(Set.of("decoded-primitive", "typed-opaque"), valueSupport.keySet());
    assertValueSupportFixtures(castStringList(valueSupport.get("decoded-primitive")), true);
    assertValueSupportFixtures(castStringList(valueSupport.get("typed-opaque")), false);
    Map<String, Object> remainders = cast(coverage.get("checksumRemainders"));
    for (int r = 0; r < 8; r++) {
      assertTrue(
          ((List<?>) remainders.get(String.valueOf(r))).size() >= 1,
          "remainder " + r + " lost coverage");
    }
    Map<String, Object> tailClasses = cast(coverage.get("tailClasses"));
    for (String suffix : new String[] {"CLEAN", "UNCOMMITTED", "TORN", "CORRUPT"}) {
      assertTrue(((List<?>) tailClasses.get(suffix)).size() >= 1, suffix + " lost coverage");
    }
    Map<String, Object> negativeClasses = cast(coverage.get("negativeClasses"));
    for (String diagnostic :
        new String[] {
          "TRUNCATED_HEADER",
          "TRUNCATED_FRAME",
          "TRUNCATED_CHECKSUM",
          "CHECKSUM_MISMATCH",
          "UNKNOWN_RECORD_TYPE",
          "IMPOSSIBLE_RECORD_LENGTH",
          "MALFORMED_PAYLOAD",
          "CHECKPOINT_NOT_FINAL"
        }) {
      assertTrue(
          ((List<?>) negativeClasses.get(diagnostic)).size() >= 1, diagnostic + " lost coverage");
    }
  }

  private static void assertValueSupportFixtures(List<String> fixtures, boolean decoded) {
    assertTrue(!fixtures.isEmpty(), "value-support class lost fixture coverage");
    boolean found = false;
    for (String rel : fixtures) {
      WalInspector.Report report = WalInspector.inspect(WalFixtures.path(rel));
      for (WalInspector.Entry entry : report.records()) {
        for (SerializedValueVector vector : vectors(entry.record())) {
          if (vector.decoded() == decoded) {
            found = true;
          }
        }
      }
    }
    assertTrue(found, "no fixture contains a vector with decoded=" + decoded);
  }

  private static List<SerializedValueVector> vectors(WalRecord record) {
    if (record instanceof WalRecord.TableInsertion insertion) {
      return insertion.vectors();
    }
    if (record instanceof WalRecord.NodeDeletion deletion) {
      return List.of(deletion.pkVector());
    }
    if (record instanceof WalRecord.NodeUpdate update) {
      return List.of(update.propertyVector());
    }
    if (record instanceof WalRecord.RelDeletion deletion) {
      return List.of(deletion.srcNodeVector(), deletion.dstNodeVector(), deletion.relIdVector());
    }
    if (record instanceof WalRecord.RelDetachDelete deletion) {
      return List.of(deletion.srcNodeVector());
    }
    if (record instanceof WalRecord.RelUpdate update) {
      return List.of(
          update.srcNodeVector(),
          update.dstNodeVector(),
          update.relIdVector(),
          update.propertyVector());
    }
    return List.of();
  }

  @SuppressWarnings("unchecked")
  private static void assertHeader(
      String rel, Map<String, Object> recorded, WalInspector.Report report) {
    Map<String, Object> header = cast(recorded.get("header"));
    if (header == null) {
      assertTrue(!report.hasHeader(), rel + " decoded a header from an empty artifact");
      return;
    }
    assertTrue(report.hasHeader(), rel + " lost the header");
    assertEquals(
        Boolean.parseBoolean(String.valueOf(header.get("checksumsEnabled"))),
        report.header().checksumsEnabled(),
        rel + " checksum flag");
    // The manifest records the raw stored identity bytes; compare them directly.
    byte[] data = WalFixtures.bytes(rel);
    byte[] idBytes = new byte[16];
    System.arraycopy(data, 0, idBytes, 0, 16);
    assertEquals(text(header.get("databaseId")), hex(idBytes), rel + " database id bytes");
  }

  @SuppressWarnings("unchecked")
  private static void assertRecords(
      String rel,
      Map<String, Object> recorded,
      Map<String, Object> expected,
      WalInspector.Report report) {
    List<Map<String, Object>> records = cast(expected.get("records"));
    assertEquals(records.size(), report.records().size(), rel + " record count");
    for (int i = 0; i < records.size(); i++) {
      Map<String, Object> want = records.get(i);
      WalInspector.Entry entry = report.records().get(i);
      assertEquals(
          num(want.get("startOffset")),
          entry.frame().startOffset(),
          rel + " record " + i + " start");
      assertEquals(
          num(want.get("endOffset")), entry.frame().endOffset(), rel + " record " + i + " end");
      assertEquals(
          num(want.get("framedLength")),
          entry.frame().framedLength(),
          rel + " record " + i + " framedLength");
      assertEquals(
          num(want.get("payloadStart")),
          entry.frame().payloadStart(),
          rel + " record " + i + " payloadStart");
      assertEquals(
          num(want.get("payloadEnd")),
          entry.frame().payloadEnd(),
          rel + " record " + i + " payloadEnd");
      assertEquals(
          num(want.get("typeCode")), entry.frame().typeCode(), rel + " record " + i + " typeCode");
      String wantType = text(want.get("type"));
      if (wantType.startsWith("UNKNOWN(")) {
        assertEquals(
            0,
            entry.frame().type().isPresent() ? 1 : 0,
            rel + " record " + i + " must have no known type");
      } else {
        assertEquals(
            wantType, shortName(entry.frame().type()), rel + " record " + i + " type name");
      }
      if ("enabled".equals(recorded.get("checksumMode"))) {
        assertEquals(
            Boolean.TRUE.equals(want.get("checksumValid")),
            entry.frame().checksumValid(),
            rel + " record " + i + " checksumValid");
      }
    }
  }

  private static void assertDiagnostics(
      String rel, Map<String, Object> expected, WalInspector.Report report) {
    List<String> diagnostics = castStringList(expected.get("diagnostics"));
    String rendered = String.join("; ", report.diagnostics());
    for (String diagnostic : diagnostics) {
      assertTrue(
          rendered.contains(diagnostic),
          rel + " missing diagnostic " + diagnostic + " in: " + rendered);
    }
  }

  private static String shortName(java.util.Optional<WalRecordType> type) {
    if (type.isEmpty()) {
      return "UNKNOWN_RECORD";
    }
    String name = type.get().name();
    return name.endsWith("_RECORD") ? name.substring(0, name.length() - "_RECORD".length()) : name;
  }

  private static String hex(byte[] data) {
    StringBuilder out = new StringBuilder();
    for (byte b : data) {
      out.append(String.format("%02x", b));
    }
    return out.toString();
  }

  private static long num(Object value) {
    return ((Number) value).longValue();
  }

  private static String text(Object value) {
    return String.valueOf(value);
  }

  @SuppressWarnings("unchecked")
  private static <T> T cast(Object value) {
    return (T) value;
  }

  @SuppressWarnings("unchecked")
  private static List<String> castStringList(Object value) {
    return (List<String>) value;
  }
}
