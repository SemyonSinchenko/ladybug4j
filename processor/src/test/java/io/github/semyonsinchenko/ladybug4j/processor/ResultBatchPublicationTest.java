package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.lang.foreign.ValueLayout;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The publication API of a result batch: retains outlive the batch and return its bytes. */
class ResultBatchPublicationTest {

  private static final int ROWS = 5;
  private static final List<String> NAMES = List.of("id", "name");
  private static final List<LogicalTypeId> TYPES =
      List.of(LogicalTypeId.INT64, LogicalTypeId.STRING);

  /** One batch of an {@code INT64} column with a null and a {@code STRING} column. */
  private static ResultBatch batch(ResultHolder holder) {
    Long[] ids = new Long[ROWS];
    String[] names = new String[ROWS];
    for (int i = 0; i < ROWS; i++) {
      ids[i] = 10L * i;
      names[i] = "name" + i;
    }
    ids[3] = null;
    return ResultBatches.of(NAMES, TYPES, List.of(List.of(ids, names)), holder).getFirst();
  }

  @Test
  void retainsKeepTheBytesReadableAfterCloseAndClosingThemReturnsTheBytes() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    ResultBatch batch = batch(holder);
    long retained = batch.retainedBytes();
    ResultBatch.Published published = batch.publish();
    assertEquals(ROWS, published.rows());
    ResultBatch.PublishedColumn ids = published.columns().get(0);
    ResultBatch.PublishedColumn names = published.columns().get(1);
    assertEquals(ResultBatch.ColumnForm.FIXED, ids.form());
    assertEquals(8, ids.width());
    assertNull(ids.offsets());
    assertNull(ids.bytes());
    assertEquals(ResultBatch.ColumnForm.STRING, names.form());
    assertNotNull(names.offsets());
    assertEquals(25, names.stringBytes());
    assertTrue(ids.values().segment().isReadOnly());
    assertEquals(
        5, published.retains().size(), "validity and values, validity, offsets, and bytes");

    long before = holder.governor().outstandingBytes();
    batch.close();
    assertEquals(
        before, holder.governor().outstandingBytes(), "the retains keep the bytes accounted");
    assertEquals(40L, ids.values().segment().get(NativeLayouts.LE_LONG, 32));
    assertEquals(0b10111, ids.validity().segment().get(ValueLayout.JAVA_BYTE, 0), "row 3 is null");
    assertEquals(25L, names.offsets().segment().get(NativeLayouts.LE_LONG, 8L * ROWS));
    assertEquals('n', names.bytes().segment().get(ValueLayout.JAVA_BYTE, 20));
    assertThrows(IllegalStateException.class, batch::publish);

    for (PublicationRetain retain : published.retains()) {
      retain.close();
    }
    // The last retain marks the batch's slices closed; their chunk bytes return
    // when the result's stream region closes with the holder.
    assertEquals(0, holder.governor().resultRegion().openMemberBytes(), "every slice released");
    // The batch's buffers plus the replaced buffers of its growth.
    assertTrue(
        holder.governor().metrics().regionSnapshot().closedUnreleasedBytes() >= retained,
        "the batch's slices are closed but not returned");
    assertEquals(before, holder.governor().outstandingBytes());
    holder.release();
    assertTrue(holder.isClosed());
    assertEquals(0, holder.governor().outstandingBytes());
  }

  @Test
  void aSecondPublicationIsIndependent() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    ResultBatch batch = batch(holder);
    List<PublicationRetain> first = batch.publish().retains();
    List<PublicationRetain> second = batch.publish().retains();
    for (PublicationRetain retain : first) {
      retain.close();
    }
    batch.close();
    assertTrue(holder.governor().outstandingBytes() > 0);
    for (PublicationRetain retain : second) {
      retain.close();
    }
    holder.release();
    assertEquals(0, holder.governor().outstandingBytes());
  }

  @Test
  void everyBatchOwnsItsStringsWithOffsetsFromZero() {
    ResultHolder holder = ResultBatches.holder(1L << 30);
    List<ResultBatch> batches =
        ResultBatches.of(
            List.of("s"),
            List.of(LogicalTypeId.STRING),
            List.of(
                List.<Object[]>of(new String[] {"alpha", "be"}),
                List.<Object[]>of(new String[] {"gamma", null, "delta!"})),
            holder);
    long total = 0;
    for (ResultBatch batch : batches) {
      ResultBatch.Published published = batch.publish();
      ResultBatch.PublishedColumn strings = published.columns().getFirst();
      assertEquals(0L, strings.offsets().segment().get(NativeLayouts.LE_LONG, 0), "starts at 0");
      long last = strings.offsets().segment().get(NativeLayouts.LE_LONG, 8L * published.rows());
      assertEquals(strings.stringBytes(), last, "the bytes hold only this batch's values");
      total += strings.stringBytes();
      for (PublicationRetain retain : published.retains()) {
        retain.close();
      }
    }
    assertEquals(7 + 11, total);
    assertEquals("gamma", batches.get(1).getString(0, 0));
    assertTrue(batches.get(1).isNull(1, 0));
    assertEquals("delta!", batches.get(1).getString(2, 0));
    for (ResultBatch batch : batches) {
      batch.close();
    }
    holder.release();
    assertEquals(0, holder.governor().outstandingBytes());
  }
}
