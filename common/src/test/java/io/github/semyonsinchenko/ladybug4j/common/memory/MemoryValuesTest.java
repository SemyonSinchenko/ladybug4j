package io.github.semyonsinchenko.ladybug4j.common.memory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import io.github.semyonsinchenko.ladybug4j.common.compat.internal.StableCodes;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Stable identities of the memory vocabulary and the MemoryMetrics recording surface. */
class MemoryValuesTest {

  @Test
  void memoryPurposesCarryExplicitStableCodes() {
    assertEquals(1, MemoryPurpose.DATA.stableCode());
    assertEquals(2, MemoryPurpose.VALIDITY.stableCode());
    assertEquals(3, MemoryPurpose.OFFSET.stableCode());
    assertEquals(4, MemoryPurpose.AUXILIARY.stableCode());
    assertEquals(5, MemoryPurpose.SELECTION.stableCode());
    assertEquals(6, MemoryPurpose.TABLE_ID.stableCode());
    assertEquals(7, MemoryPurpose.SCRATCH.stableCode());
    // Declaration order can never change identity: lookups go by explicit code and name.
    assertEquals(MemoryPurpose.TABLE_ID, StableCodes.byCode(MemoryPurpose.class, 6));
    assertEquals(MemoryPurpose.SCRATCH, StableCodes.byName(MemoryPurpose.class, "SCRATCH"));
    assertCodesAreUniqueAndMatchNames(MemoryPurpose.values());
  }

  @Test
  void scopeRolesCarryExplicitStableCodes() {
    assertEquals(1, ScopeRole.QUERY.stableCode());
    assertEquals(2, ScopeRole.WORKER.stableCode());
    assertEquals(3, ScopeRole.POOL.stableCode());
    assertEquals(4, ScopeRole.SINK.stableCode());
    assertEquals(5, ScopeRole.PAGE_PIN.stableCode());
    assertEquals(6, ScopeRole.RESULT.stableCode());
    assertEquals(ScopeRole.RESULT, StableCodes.byCode(ScopeRole.class, 6));
    assertEquals(ScopeRole.PAGE_PIN, StableCodes.byName(ScopeRole.class, "PAGE_PIN"));
    assertCodesAreUniqueAndMatchNames(ScopeRole.values());
  }

  @Test
  void copyReasonsCarryExplicitStableCodes() {
    assertEquals(1, CopyReason.DECODE.stableCode());
    assertEquals(2, CopyReason.COMPACT.stableCode());
    assertEquals(3, CopyReason.INTEROP.stableCode());
    assertEquals(4, CopyReason.SPILL.stableCode());
    assertEquals(5, CopyReason.GROW.stableCode());
    assertEquals(6, CopyReason.RESULT.stableCode());
    assertEquals(7, CopyReason.DECIMAL_WIDENING.stableCode());
    assertEquals(8, CopyReason.INTERVAL_NANOS.stableCode());
    assertEquals(CopyReason.INTEROP, StableCodes.byCode(CopyReason.class, 3));
    assertEquals(CopyReason.SPILL, StableCodes.byName(CopyReason.class, "SPILL"));
    assertCodesAreUniqueAndMatchNames(CopyReason.values());
  }

  private static void assertCodesAreUniqueAndMatchNames(StableCode[] values) {
    Set<Integer> codes = new HashSet<>();
    for (StableCode value : values) {
      assertTrue(codes.add(value.stableCode()), "duplicate stable code " + value.stableCode());
      assertEquals(((Enum<?>) value).name(), value.stableName());
    }
  }

  @Test
  void snapshotCountersReconcile() {
    MemoryMetrics metrics = new MemoryMetrics();
    metrics.recordOwnerAllocated();
    metrics.recordOwnerAllocated();
    metrics.recordLeaseRetained();
    metrics.recordLeaseReleased();
    metrics.recordLeaseRetained();
    metrics.recordResize();
    metrics.recordSegmentView();
    metrics.recordArenaCreated();
    metrics.recordArenaCreated();
    metrics.recordArenaClosed();
    metrics.recordArrowWrapper();
    metrics.recordPagePin();
    metrics.recordPageUnpin();
    metrics.recordPoolAllocation();
    metrics.recordPoolReuse();
    metrics.recordPoolDiscard();
    metrics.recordCompaction(4, 128);
    metrics.recordCopy(CopyReason.DECODE, 16);
    metrics.recordCopy(CopyReason.INTEROP, 32);
    metrics.recordCopy(CopyReason.SPILL, 64);
    metrics.recordOwnerReleased();
    metrics.recordOwnerReleased();
    MemoryMetrics.Snapshot snapshot = metrics.snapshot();
    assertEquals(2, snapshot.ownersAllocated());
    assertEquals(2, snapshot.ownersReleased());
    assertEquals(0, snapshot.ownersOutstanding());
    assertEquals(1, snapshot.leasesOutstanding());
    assertEquals(1, snapshot.resizes());
    assertEquals(1, snapshot.segmentViews());
    assertEquals(2, snapshot.arenasCreated());
    assertEquals(1, snapshot.arenasClosed());
    assertEquals(1, snapshot.arenasOutstanding());
    assertEquals(1, snapshot.arrowWrappers());
    assertEquals(1, snapshot.pagePins());
    assertEquals(1, snapshot.pageUnpins());
    assertEquals(1, snapshot.poolAllocations());
    assertEquals(1, snapshot.poolReuses());
    assertEquals(1, snapshot.poolDiscards());
    assertEquals(1, snapshot.compactions());
    assertEquals(4, snapshot.compactedRows());
    assertEquals(128, snapshot.compactedBytes());
    assertEquals(16, snapshot.decodedCopyBytes());
    assertEquals(32, snapshot.interopCopyBytes());
    assertEquals(64, snapshot.spillCopyBytes());
    // Compaction bytes are attributed as COMPACT copied bytes inside the total.
    assertEquals(240, snapshot.totalCopiedBytes());
  }

  @Test
  void everyRecordedCopyByteIsAttributedToAReason() {
    // No public API can increase copied bytes without naming a reason.
    for (Method method : MemoryMetrics.class.getMethods()) {
      if (method.getName().startsWith("record")) {
        long copyParams =
            Arrays.stream(method.getParameterTypes()).filter(t -> t == CopyReason.class).count();
        if (method.getName().toLowerCase().contains("copy")) {
          assertTrue(copyParams >= 1, method + " must take a CopyReason");
        }
      }
    }
    MemoryMetrics metrics = new MemoryMetrics();
    assertThrows(NullPointerException.class, () -> metrics.recordCopy(null, 10));
    assertEquals(0, metrics.snapshot().totalCopiedBytes());
  }

  @Test
  void byteGaugesFollowReservationsAndAllocations() {
    MemoryMetrics metrics = new MemoryMetrics();
    metrics.reserveBytes(100);
    assertEquals(100, metrics.reservedBytes());
    assertEquals(100, metrics.highWaterBytes());
    metrics.commitReservation(60);
    assertEquals(40, metrics.reservedBytes());
    assertEquals(60, metrics.currentBytes());
    assertEquals(100, metrics.highWaterBytes());
    metrics.reserveBytes(20);
    assertEquals(120, metrics.highWaterBytes());
    metrics.abandonReservation(20);
    assertEquals(60, metrics.currentBytes());
    metrics.releaseBytes(60);
    assertEquals(0, metrics.currentBytes());
    assertEquals(120, metrics.highWaterBytes());
  }

  @Test
  void lastSelectionConversionIsRecorded() {
    MemoryMetrics metrics = new MemoryMetrics();
    assertNull(metrics.lastSelectionConversion());
    metrics.recordSelectionConversion(ScopeRole.QUERY, ScopeRole.RESULT, 5, 20);
    assertNotNull(metrics.lastSelectionConversion());
    assertEquals(ScopeRole.QUERY, metrics.lastSelectionConversion().sourceForm());
    assertEquals(ScopeRole.RESULT, metrics.lastSelectionConversion().targetForm());
    assertEquals(5, metrics.lastSelectionConversion().selectedCount());
    assertEquals(20, metrics.lastSelectionConversion().metadataBytes());
  }
}
