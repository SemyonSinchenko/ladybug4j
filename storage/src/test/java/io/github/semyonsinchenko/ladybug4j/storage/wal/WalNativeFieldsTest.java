package io.github.semyonsinchenko.ladybug4j.storage.wal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Golden field-level decoding against native fixtures: one oracle-produced fixture per record
 * family, with the exact field values the oracle wrote.
 */
class WalNativeFieldsTest {

  @Test
  void theNativeNodeUpdateFixtureDecodesItsTableColumnOffsetAndValue() {
    WalInspector.Report report = WalInspector.inspect(WalFixtures.path("enabled/node-update.wal"));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    WalRecord.NodeUpdate update = (WalRecord.NodeUpdate) report.records().get(1).record();
    assertEquals(0, update.tableId());
    assertEquals(1, update.columnId()); // Person.age is column 1 after the primary key
    assertEquals(0, update.nodeOffset()); // P00 is the first node
    SerializedValueVector property = update.propertyVector();
    assertTrue(property.decoded());
    assertEquals(1, property.numValues());
    assertEquals(99L, property.values().get(0).value()); // SET p.age = 99
    assertEquals("INT64(INT64)", property.logicalType().toString());
  }

  @Test
  void theNativeNamedSequenceUpdateDecodesItsSequenceCountAndName() {
    WalInspector.Report report =
        WalInspector.inspect(WalFixtures.path("enabled/update-sequence-named.wal"));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    WalInspector.Entry entry = report.records().get(4);
    assertEquals(WalRecordType.UPDATE_SEQUENCE_NAMED_RECORD, entry.record().type());
    assertEquals(19, entry.frame().typeCode());
    WalRecord.UpdateSequenceNamed sequence = (WalRecord.UpdateSequenceNamed) entry.record();
    assertEquals(0, sequence.sequenceId());
    assertEquals(1, sequence.kCount()); // the first nextval advances by one
    assertEquals("seq1", sequence.sequenceName()); // CREATE SEQUENCE seq1
    assertTrue(entry.trailer().present());
    assertTrue(entry.trailer().isMainCatalog());
    assertEquals(entry.frame().payloadEnd() - 8, entry.trailer().bodyEnd());
  }

  @Test
  void theLegacyUnnamedSequenceUpdateStillDecodes() {
    WalInspector.Report report =
        WalInspector.inspect(WalFixtures.path("enabled/update-sequence-legacy.wal"));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    WalRecord.UpdateSequence sequence = (WalRecord.UpdateSequence) report.records().get(4).record();
    assertEquals(0, sequence.sequenceId());
    assertEquals(1, sequence.kCount());
  }

  @Test
  void theNativeAlterRecordStaysOpaqueUpToItsTrailer() {
    WalInspector.Report report = WalInspector.inspect(WalFixtures.path("enabled/alter-table.wal"));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    for (int index : new int[] {4, 7}) {
      WalInspector.Entry entry = report.records().get(index);
      WalRecord.AlterTableEntry alter = (WalRecord.AlterTableEntry) entry.record();
      assertEquals(WalInspector.PayloadSupport.OPAQUE, entry.support());
      assertEquals(entry.frame().payloadStart() + 1, alter.bodyStart());
      // The opaque body (ending in the v0.22.1 u64 addedRelTableOID) stops at the trailer.
      assertEquals(entry.frame().payloadEnd() - 8, alter.bodyEnd());
      assertEquals(alter.bodyEnd(), entry.trailer().bodyEnd());
      assertTrue(entry.trailer().isMainCatalog());
    }
  }

  @Test
  void theNativeCheckpointMarkersCarryBundleVersionTwo() {
    for (String rel :
        new String[] {
          "enabled/pinned-checkpoint.wal",
          "enabled/pinned-checkpoint-multi.wal",
          "enabled/pinned-checkpoint-final.wal",
          "enabled/frozen/checkpoint-final.wal.checkpoint",
          "disabled/checkpoint-final-nosum.wal.checkpoint",
          "disabled/pinned-checkpoint-multi-nosum.wal"
        }) {
      WalInspector.Report report = WalInspector.inspect(WalFixtures.path(rel));
      int markers = 0;
      for (WalInspector.Entry entry : report.records()) {
        if (entry.record() instanceof WalRecord.Checkpoint checkpoint) {
          assertEquals(2, checkpoint.bundleFormatVersion(), rel);
          assertEquals(WalInspector.PayloadSupport.DECODED, entry.support(), rel);
          markers++;
        }
      }
      assertEquals(report.checkpointOffsets().size(), markers, rel);
      assertTrue(markers >= 1, rel);
    }
  }

  @Test
  void aPinnedCheckpointLeavesSeveralMidFileMarkers() {
    WalInspector.Report report =
        WalInspector.inspect(WalFixtures.path("enabled/pinned-checkpoint-multi.wal"));
    assertEquals(WalInspector.CheckpointStatus.MID_FILE, report.checkpoint());
    assertEquals(java.util.List.of(180L, 368L, 401L), report.checkpointOffsets());
    assertEquals(434, report.lastCheckpointEndOffset());
    assertEquals(589, report.replayBoundaryOffset());
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
  }

  @Test
  void aBundleVersionNewerThanTheTagIsUnsupported() {
    WalInspector.Report report =
        WalInspector.inspect(WalFixtures.path("enabled/checkpoint-version-3.wal"));
    assertEquals(WalInspector.SuffixClass.UNSUPPORTED, report.suffix());
    assertEquals(180, report.firstAffectedOffset());
    assertTrue(report.diagnostics().get(0).startsWith("UNSUPPORTED_CHECKPOINT_FORMAT: "));
    assertTrue(report.diagnostics().get(0).contains("version 3;"));
  }

  @Test
  void anAttachedCatalogInsertionReportsItsOwner() {
    WalInspector.Report report =
        WalInspector.inspect(WalFixtures.path("enabled/attached-catalog-insert.wal"));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    WalInspector.Entry insertion = report.records().get(1);
    assertEquals(WalInspector.PayloadSupport.DECODED, insertion.support());
    assertEquals("g1", insertion.trailer().ownerCatalogName());
    assertEquals(108, insertion.trailer().bodyEnd());
  }

  @Test
  void theNativeInsertFixtureDecodesItsRowAndVectorCounts() {
    WalInspector.Report report =
        WalInspector.inspect(WalFixtures.path("enabled/insert-single-tx.wal"));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    WalRecord.TableInsertion insertion =
        (WalRecord.TableInsertion) report.records().get(1).record();
    assertEquals(0, insertion.tableId());
    assertEquals(WalPayloadDecoder.TABLE_TYPE_NODE, insertion.tableTypeCode());
    assertEquals(1, insertion.numRows());
    assertEquals(2, insertion.vectors().size());
    assertEquals("Eve", insertion.vectors().get(0).values().get(0).value());
    assertEquals(29L, insertion.vectors().get(1).values().get(0).value());
    // All value bytes of both vectors are consumed exactly; nothing stays uninterpreted.
    assertTrue(insertion.vectors().get(0).decoded());
    assertTrue(insertion.vectors().get(1).decoded());
  }
}
