package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ResultStreamRegion;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A result stream's batches are slices of the stream's region. A closed batch, or the release of
 * its last publication retain, only marks its slices closed; the region's one arena closes and its
 * bytes return when the stream's token and every batch and retain are gone, in any close order.
 * Saved segments read until then and fail after. A consumer that keeps one batch while it releases
 * the rest pins at most the retention cap of released bytes per epoch.
 */
class ResultStreamRegionLifetimeTest {

  private static final long LIMIT = 1L << 30;
  private static final List<String> NAMES = List.of("id", "name");
  private static final List<LogicalTypeId> TYPES =
      List.of(LogicalTypeId.INT64, LogicalTypeId.STRING);

  private static List<List<Object[]>> batches(int count, int rows) {
    List<List<Object[]>> batches = new ArrayList<>();
    for (int b = 0; b < count; b++) {
      Long[] ids = new Long[rows];
      String[] names = new String[rows];
      for (int r = 0; r < rows; r++) {
        ids[r] = (long) b * rows + r;
        names[r] = "name-" + b + "-" + r;
      }
      batches.add(List.of(ids, names));
    }
    return batches;
  }

  private static ResultHolder holder() {
    return ResultBatches.streamHolder(LIMIT, ResultStreamRegion.Settings.defaults(LIMIT));
  }

  private static MemoryMetrics metrics(ResultHolder holder) {
    return holder.governor().metrics();
  }

  @Test
  void batchesClosedBeforeTheStreamCloseTheRegionWithTheStream() {
    ResultHolder holder = holder();
    List<ResultBatch> taken = ResultBatches.of(NAMES, TYPES, batches(5, 100), holder);
    for (ResultBatch batch : taken) {
      batch.close();
    }
    assertFalse(holder.isClosed());
    assertEquals(1, metrics(holder).arenasCreated());
    assertEquals(0, metrics(holder).arenasClosed(), "closed batches only mark their slices");
    assertTrue(holder.governor().outstandingBytes() > 0, "the region keeps the bytes reserved");
    holder.release();
    assertTrue(holder.isClosed());
    assertEquals(1, metrics(holder).arenasClosed());
    assertEquals(0, holder.governor().outstandingBytes());
  }

  @Test
  void theStreamClosedBeforeItsBatchesLeavesThemReadableUntilTheLastCloses() {
    ResultHolder holder = holder();
    List<ResultBatch> taken = ResultBatches.of(NAMES, TYPES, batches(3, 50), holder);
    holder.release();
    assertFalse(holder.isClosed(), "every batch holds a token");
    for (int b = 0; b < taken.size(); b++) {
      assertEquals((long) b * 50 + 7, taken.get(b).getLong(7, 0));
      assertEquals("name-" + b + "-7", taken.get(b).getString(7, 1));
    }
    taken.get(1).close();
    taken.get(0).close();
    assertEquals(0, metrics(holder).arenasClosed());
    assertEquals("name-2-49", taken.get(2).getString(49, 1));
    taken.get(2).close();
    assertTrue(holder.isClosed());
    assertEquals(1, metrics(holder).arenasClosed());
    assertEquals(0, holder.governor().outstandingBytes());
    assertThrows(IllegalStateException.class, () -> taken.get(2).getLong(0, 0));
  }

  @Test
  void interleavedCloseOfBatchesRetainsAndTheStreamReleasesOnceAndSavedSegmentsFailAfter() {
    ResultHolder holder = holder();
    List<ResultBatch> taken = ResultBatches.of(NAMES, TYPES, batches(4, 20), holder);
    // An export holds a holder token for as long as it holds retains, as ExportedResult does.
    holder.acquire();
    ResultBatch.Published published = taken.get(2).publish();
    MemorySegment saved = published.columns().get(0).values().segment();
    long offset = published.columns().get(0).values().offset();
    assertEquals(40L, saved.get(ValueLayout.JAVA_LONG_UNALIGNED, 0));
    taken.get(0).close();
    taken.get(2).close();
    holder.release();
    taken.get(3).close();
    taken.get(1).close();
    assertFalse(holder.isClosed(), "the published batch's retains keep the region");
    // The batch closed; its saved segment still reads the slice, which is never handed out again.
    assertEquals(41L, saved.get(ValueLayout.JAVA_LONG_UNALIGNED, 8));
    List<PublicationRetain> retains = published.retains();
    for (int i = retains.size() - 1; i >= 0; i--) {
      assertEquals(0, metrics(holder).arenasClosed());
      retains.get(i).close();
    }
    assertEquals(0, holder.governor().resultRegion().openMemberBytes());
    assertTrue(offset >= 0);
    assertFalse(holder.isClosed());
    assertEquals(0, metrics(holder).arenasClosed(), "the export's token keeps the region");
    holder.release();
    assertTrue(holder.isClosed());
    assertEquals(1, metrics(holder).arenasClosed());
    assertEquals(0, holder.governor().outstandingBytes());
    assertThrows(IllegalStateException.class, () -> saved.get(ValueLayout.JAVA_LONG_UNALIGNED, 0));
  }

  @Test
  void aKeptBatchPinsAtMostTheRetentionCapOfReleasedBytesPerEpoch() {
    long chunk = ResultStreamRegion.Settings.DEFAULT_CHUNK_BYTES;
    ResultHolder holder =
        ResultBatches.streamHolder(LIMIT, new ResultStreamRegion.Settings(chunk, 4 * chunk));
    ResultBatch kept = ResultBatches.of(NAMES, TYPES, batches(1, 100), holder).getFirst();
    for (int round = 0; round < 40; round++) {
      for (ResultBatch batch : ResultBatches.of(NAMES, TYPES, batches(1, 1000), holder)) {
        batch.close();
      }
    }
    MemoryMetrics metrics = metrics(holder);
    assertTrue(metrics.arenasCreated() > 2, "the cap rolled epochs: " + metrics.arenasCreated());
    assertEquals(
        metrics.arenasCreated() - 2,
        metrics.arenasClosed(),
        "retired epochs closed with their last batch; the kept batch's and the current stay open");
    assertTrue(
        metrics.regionSnapshot().closedUnreleasedBytes() <= 2 * (4 * chunk + 2 * chunk),
        "pinned released bytes: " + metrics.regionSnapshot().closedUnreleasedBytes());
    assertEquals("name-0-99", kept.getString(99, 1));
    kept.close();
    holder.release();
    assertTrue(holder.isClosed());
    assertEquals(metrics.arenasCreated(), metrics.arenasClosed());
    assertEquals(0, holder.governor().outstandingBytes());
  }
}
