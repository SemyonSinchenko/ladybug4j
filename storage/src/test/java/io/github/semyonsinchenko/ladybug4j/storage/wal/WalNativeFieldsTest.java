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
  void theNativeUpdateSequenceFixtureDecodesItsSequenceAndCount() {
    WalInspector.Report report =
        WalInspector.inspect(WalFixtures.path("enabled/update-sequence.wal"));
    assertEquals(WalInspector.SuffixClass.CLEAN, report.suffix());
    WalRecord.UpdateSequence sequence = (WalRecord.UpdateSequence) report.records().get(4).record();
    assertEquals(0, sequence.sequenceId());
    assertEquals(1, sequence.kCount()); // the first nextval advances by one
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
