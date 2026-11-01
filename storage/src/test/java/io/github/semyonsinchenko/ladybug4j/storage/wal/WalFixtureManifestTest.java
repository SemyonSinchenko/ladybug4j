package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * Drives {@link WalInspector} over the entire committed fixture corpus and requires every manifest
 * claim to reproduce: header identity and checksum mode, record offsets and types, each record's
 * body end, owner-catalog trailer, decoded fields, and opaque body range, the last-commit and
 * replay boundaries, checkpoint status and marker offsets, suffix classification, first-affected
 * offset and available extent, and the stable diagnostic codes.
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
          num(expected.get("replayBoundaryOffset")),
          report.replayBoundaryOffset(),
          rel + " replayBoundaryOffset");
      List<Long> checkpointOffsets = new ArrayList<>();
      for (Object offset : (List<?>) expected.get("checkpointOffsets")) {
        checkpointOffsets.add(num(offset));
      }
      assertEquals(checkpointOffsets, report.checkpointOffsets(), rel + " checkpointOffsets");
      Object lastCheckpointEnd = expected.get("lastCheckpointEndOffset");
      assertEquals(
          lastCheckpointEnd == null ? -1 : num(lastCheckpointEnd),
          report.lastCheckpointEndOffset(),
          rel + " lastCheckpointEndOffset");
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
    assertEquals(
        WalRecordType.values().length,
        recordTypes.size(),
        "the corpus must cover every v0.22.1 record type");
    for (WalRecordType type : WalRecordType.values()) {
      assertTrue(recordTypes.containsKey(shortName(Optional.of(type))), type + " lost coverage");
    }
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
    for (WalInspector.SuffixClass suffix : WalInspector.SuffixClass.values()) {
      assertTrue(((List<?>) tailClasses.get(suffix.name())).size() >= 1, suffix + " lost coverage");
    }
    Map<String, Object> checkpointClasses = cast(coverage.get("checkpointClasses"));
    for (WalInspector.CheckpointStatus status : WalInspector.CheckpointStatus.values()) {
      assertTrue(
          ((List<?>) checkpointClasses.get(status.name())).size() >= 1, status + " lost coverage");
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
          "OWNER_TRAILER_OVERFLOW",
          "OWNER_TRAILER_NUL_BYTE",
          "OWNER_TRAILER_TRAILING_BYTES",
          "UNSUPPORTED_ATTACHED_CATALOG",
          "UNSUPPORTED_CHECKPOINT_FORMAT"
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
      assertTrailer(rel + " record " + i, want, entry);
      Map<String, Object> fields = cast(want.get("fields"));
      if (fields != null) {
        assertEquals(
            normalized(fields), fieldsOf(entry.record()), rel + " record " + i + " fields");
      }
      Map<String, Object> opaqueBody = cast(want.get("opaqueBody"));
      if (opaqueBody != null) {
        assertEquals(WalInspector.PayloadSupport.OPAQUE, entry.support(), rel + " record " + i);
        assertEquals(
            List.of(num(opaqueBody.get("start")), num(opaqueBody.get("end"))),
            opaqueRange(entry.record()),
            rel + " record " + i + " opaque body");
      }
    }
  }

  private static void assertTrailer(
      String what, Map<String, Object> want, WalInspector.Entry entry) {
    if (want.get("bodyEnd") == null) {
      // The manifest records no body end for a record whose payload was not decoded.
      assertEquals(null, entry.trailer(), what + " trailer");
      return;
    }
    WalInspector.OwnerCatalogTrailer trailer = entry.trailer();
    assertTrue(trailer != null, what + " lost its trailer");
    assertEquals(num(want.get("bodyEnd")), trailer.bodyEnd(), what + " bodyEnd");
    assertEquals(
        Boolean.TRUE.equals(want.get("trailerPresent")), trailer.present(), what + " trailer");
    assertEquals(
        text(want.get("ownerCatalogName")), trailer.ownerCatalogName(), what + " owner catalog");
    assertTrue(trailer.bodyEnd() <= entry.frame().payloadEnd(), what + " trailer inside frame");
  }

  private static Map<String, Object> normalized(Map<String, Object> fields) {
    Map<String, Object> out = new TreeMap<>();
    for (Map.Entry<String, Object> field : fields.entrySet()) {
      Object value = field.getValue();
      out.put(field.getKey(), value instanceof Number number ? number.longValue() : value);
    }
    return out;
  }

  /** The record fields under the manifest's native names. */
  private static Map<String, Object> fieldsOf(WalRecord record) {
    Map<String, Object> fields = new TreeMap<>();
    switch (record) {
      case WalRecord.Checkpoint checkpoint ->
          fields.put("bundleFormatVersion", checkpoint.bundleFormatVersion());
      case WalRecord.CopyTable copy -> fields.put("tableID", copy.tableId());
      case WalRecord.DropCatalogEntry drop -> {
        fields.put("entryID", drop.entryId());
        fields.put("entryType", (long) drop.entryTypeCode());
      }
      case WalRecord.UpdateSequence sequence -> {
        fields.put("sequenceID", sequence.sequenceId());
        fields.put("kCount", sequence.kCount());
      }
      case WalRecord.UpdateSequenceNamed sequence -> {
        fields.put("sequenceID", sequence.sequenceId());
        fields.put("kCount", sequence.kCount());
        fields.put("sequenceName", sequence.sequenceName());
      }
      case WalRecord.LoadExtension extension -> fields.put("path", extension.path());
      case WalRecord.TableInsertion insertion -> {
        fields.put("tableID", insertion.tableId());
        fields.put("tableType", (long) insertion.tableTypeCode());
        fields.put("numRows", insertion.numRows());
        fields.put("numVectors", (long) insertion.vectors().size());
      }
      case WalRecord.NodeDeletion deletion -> {
        fields.put("tableID", deletion.tableId());
        fields.put("nodeOffset", deletion.nodeOffset());
      }
      case WalRecord.NodeUpdate update -> {
        fields.put("tableID", update.tableId());
        fields.put("columnID", (long) update.columnId());
        fields.put("nodeOffset", update.nodeOffset());
      }
      case WalRecord.RelDeletion deletion -> fields.put("tableID", deletion.tableId());
      case WalRecord.RelDetachDelete deletion -> {
        fields.put("tableID", deletion.tableId());
        fields.put("direction", (long) deletion.directionCode());
      }
      case WalRecord.RelUpdate update -> {
        fields.put("tableID", update.tableId());
        fields.put("columnID", (long) update.columnId());
      }
      case WalRecord.BeginTransaction _,
          WalRecord.Commit _,
          WalRecord.CreateCatalogEntry _,
          WalRecord.CreateIndex _,
          WalRecord.AlterTableEntry _ -> {}
    }
    return fields;
  }

  private static List<Long> opaqueRange(WalRecord record) {
    if (record instanceof WalRecord.CreateCatalogEntry entry) {
      return List.of(entry.bodyStart(), entry.bodyEnd());
    }
    if (record instanceof WalRecord.CreateIndex index) {
      return List.of(index.bodyStart(), index.bodyEnd());
    }
    if (record instanceof WalRecord.AlterTableEntry alter) {
      return List.of(alter.bodyStart(), alter.bodyEnd());
    }
    throw new AssertionError("not an opaque-bodied record: " + record);
  }

  private static void assertDiagnostics(
      String rel, Map<String, Object> expected, WalInspector.Report report) {
    List<String> diagnostics = castStringList(expected.get("diagnostics"));
    String rendered = String.join("; ", report.diagnostics());
    assertEquals(
        diagnostics.size(), report.diagnostics().size(), rel + " diagnostics: " + rendered);
    for (int i = 0; i < diagnostics.size(); i++) {
      assertTrue(
          report.diagnostics().get(i).startsWith(diagnostics.get(i) + ": "),
          rel + " missing diagnostic " + diagnostics.get(i) + " in: " + rendered);
    }
  }

  private static String shortName(Optional<WalRecordType> type) {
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
