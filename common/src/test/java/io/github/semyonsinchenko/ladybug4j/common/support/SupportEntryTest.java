package io.github.semyonsinchenko.ladybug4j.common.support;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SupportEntryTest {

  @Test
  void placeholderEntriesClaimNothing() {
    SupportEntry entry =
        SupportEntry.placeholder("storage", "WalReplayer", "LBJ-storage-wal-replay");
    assertEquals(SupportStatus.PLACEHOLDER, entry.status());
    assertEquals(Set.of(), entry.ownership());
    assertEquals("", entry.supportedScope());
  }

  @Test
  void placeholderEntriesRejectScopeClaims() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SupportEntry(
                "storage",
                "WalReplayer",
                SupportStatus.PLACEHOLDER,
                "LBJ-storage-wal-replay",
                Set.of(),
                "v0.21.1"));
  }

  @Test
  void implementedEntriesRequireScope() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SupportEntry(
                "common",
                "InternalId",
                SupportStatus.IMPLEMENTED,
                "LBJ-common-internal-id",
                Set.of(),
                ""));
    SupportEntry entry =
        SupportEntry.implemented(
            "common",
            "InternalId",
            "LBJ-common-internal-id",
            Set.of(StateOwnership.IMMUTABLE_PLAN),
            "v0.21.1 AoS bytes");
    assertEquals(SupportStatus.IMPLEMENTED, entry.status());
  }

  @Test
  void diagnosticIdsAreStableNamesNotOrdinals() {
    assertThrows(
        IllegalArgumentException.class,
        () -> SupportEntry.placeholder("storage", "WalReplayer", "3"));
    assertThrows(
        IllegalArgumentException.class,
        () -> SupportEntry.placeholder("storage", "WalReplayer", "LBJ-storage-WalReplay"));
  }

  @Test
  void ownershipCopyIsDefensive() {
    SupportEntry entry =
        SupportEntry.implemented(
            "common",
            "InternalId",
            "LBJ-common-internal-id",
            Set.of(StateOwnership.IMMUTABLE_PLAN),
            "v0.21.1");
    assertEquals(Set.of(StateOwnership.IMMUTABLE_PLAN), entry.ownership());
  }
}
