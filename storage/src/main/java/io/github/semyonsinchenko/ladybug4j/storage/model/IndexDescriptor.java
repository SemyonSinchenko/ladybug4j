package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexConstraintType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexDefinitionType;
import java.util.List;

/**
 * Immutable planning/inspection view of one declared index: declaration, key capability, storage
 * form/entries, planned and effective access mode, rebuild estimate, and unsupported reason.
 *
 * <p>The descriptor is created from decoded catalog/storage metadata without reading index pages.
 * Before first use its effective mode is {@code SCAN} and its access reason names the planned path;
 * the planned mode names the path a successful first use would take. Loading the index updates the
 * store's descriptor to the actual {@link IndexAccessMode}; a native corruption therefore never
 * leaves a {@code NATIVE} claim behind, and an evicted rebuilt index returns to {@code SCAN} until
 * its next use rebuilds it. A declaration-level placeholder is never selectable and rejects lookups
 * with the stable unsupported-feature diagnostic. A denied rebuild ends in an unselectable {@code
 * SCAN} whose lookups stay answerable by scanning the key column ({@link #scanLookups()}).
 *
 * <p>Lifetime: immutable plan metadata ({@code IMMUTABLE_PLAN}); {@link IndexStore} replaces its
 * map entry when a lazy load changes the effective mode.
 */
public record IndexDescriptor(
    IndexInfo info,
    String tableName,
    IndexConstraintType constraintType,
    IndexDefinitionType definitionType,
    String keyType,
    int keyTypeCode,
    boolean keyTypeSupported,
    boolean fixedWidthKey,
    boolean supportsEquality,
    boolean supportsRange,
    IndexStorageInfo storageInfo,
    List<IndexStorageEntry> storageEntries,
    IndexAccessMode plannedMode,
    IndexAccessMode effectiveMode,
    boolean selectable,
    boolean placeholder,
    boolean scanLookups,
    long estimatedRebuildBytes,
    String unavailableReason,
    IndexAccessPath accessPath) {

  public IndexDescriptor {
    if (info == null) {
      throw new IllegalArgumentException("info");
    }
    if (tableName == null || tableName.isBlank()) {
      throw new IllegalArgumentException("tableName");
    }
    if (keyType == null || keyType.isBlank()) {
      throw new IllegalArgumentException("keyType");
    }
    if (storageInfo == null || plannedMode == null || effectiveMode == null) {
      throw new IllegalArgumentException("index descriptor requires storage info and modes");
    }
    if (placeholder && selectable) {
      throw new IllegalArgumentException("a placeholder index cannot be selectable");
    }
    if (placeholder && effectiveMode != IndexAccessMode.SCAN) {
      throw new IllegalArgumentException("a placeholder index cannot have a loaded access mode");
    }
    if (scanLookups && (placeholder || selectable || effectiveMode != IndexAccessMode.SCAN)) {
      throw new IllegalArgumentException(
          "only an unselectable SCAN fallback serves its lookups by scanning");
    }
    if (estimatedRebuildBytes < 0) {
      throw new IllegalArgumentException("negative rebuild estimate");
    }
    storageEntries = List.copyOf(storageEntries);
    unavailableReason = unavailableReason == null ? "" : unavailableReason;
    if (accessPath == null) {
      accessPath =
          new IndexAccessPath(effectiveMode, info.name(), unavailableReason, estimatedRebuildBytes);
    }
  }

  /** Whether this is the table's primary-key index. */
  public boolean primary() {
    return info.primary();
  }

  /** A descriptor with a new effective mode and access-path reason. */
  public IndexDescriptor withEffectiveMode(IndexAccessMode mode, String reason) {
    String text = reason == null ? "" : reason;
    return new IndexDescriptor(
        info,
        tableName,
        constraintType,
        definitionType,
        keyType,
        keyTypeCode,
        keyTypeSupported,
        fixedWidthKey,
        supportsEquality,
        supportsRange,
        storageInfo,
        storageEntries,
        plannedMode,
        mode,
        selectable,
        placeholder,
        scanLookups && mode == IndexAccessMode.SCAN,
        estimatedRebuildBytes,
        unavailableReason,
        new IndexAccessPath(mode, info.name(), text, estimatedRebuildBytes));
  }

  /** The disclosed reason of a descriptor whose rebuilt index was evicted. */
  public static final String EVICTED_REASON = "evicted under memory pressure; rebuilds on next use";

  /**
   * A descriptor back in its before-first-use state after its rebuilt index was evicted: effective
   * mode {@code SCAN} with {@link #EVICTED_REASON}, planned mode and selectability unchanged.
   */
  public IndexDescriptor withEvicted() {
    return withEffectiveMode(IndexAccessMode.SCAN, EVICTED_REASON);
  }

  /** A descriptor that records a disclosed SCAN fallback and removes planner selectability. */
  public IndexDescriptor withScanFallback(String reason) {
    return withScanFallback(reason, false);
  }

  /**
   * A descriptor of a denied rebuild: like {@link #withScanFallback(String)}, but its lookups stay
   * answerable and are served by scanning the key column ({@link #scanLookups()}).
   */
  public IndexDescriptor withDeniedRebuild(String reason) {
    return withScanFallback(reason, true);
  }

  private IndexDescriptor withScanFallback(String reason, boolean servedByScan) {
    String text = reason == null ? "" : reason;
    return new IndexDescriptor(
        info,
        tableName,
        constraintType,
        definitionType,
        keyType,
        keyTypeCode,
        keyTypeSupported,
        fixedWidthKey,
        supportsEquality,
        supportsRange,
        storageInfo,
        storageEntries,
        plannedMode,
        IndexAccessMode.SCAN,
        false,
        false,
        servedByScan,
        estimatedRebuildBytes,
        text,
        new IndexAccessPath(IndexAccessMode.SCAN, info.name(), text, estimatedRebuildBytes));
  }

  /** A descriptor that records a failed load and makes the index unavailable. */
  public IndexDescriptor withFailure(String reason) {
    String text = reason == null ? "" : reason;
    return new IndexDescriptor(
        info,
        tableName,
        constraintType,
        definitionType,
        keyType,
        keyTypeCode,
        keyTypeSupported,
        fixedWidthKey,
        supportsEquality,
        supportsRange,
        storageInfo,
        storageEntries,
        plannedMode,
        IndexAccessMode.SCAN,
        false,
        false,
        false,
        estimatedRebuildBytes,
        text,
        new IndexAccessPath(IndexAccessMode.SCAN, info.name(), text, estimatedRebuildBytes));
  }

  /** A descriptor with the native loader's materialized storage entries. */
  public IndexDescriptor withStorageEntries(List<IndexStorageEntry> entries) {
    return new IndexDescriptor(
        info,
        tableName,
        constraintType,
        definitionType,
        keyType,
        keyTypeCode,
        keyTypeSupported,
        fixedWidthKey,
        supportsEquality,
        supportsRange,
        storageInfo,
        entries,
        plannedMode,
        effectiveMode,
        selectable,
        placeholder,
        scanLookups,
        estimatedRebuildBytes,
        unavailableReason,
        accessPath);
  }

  /**
   * The access-path disclosure of this descriptor: mode, selected index, reason, and rebuild
   * estimate. The optimizer and physical runtime can consume it without re-deriving capabilities.
   */
  public record IndexAccessPath(
      IndexAccessMode mode, String indexName, String reason, long estimatedRebuildBytes) {
    public IndexAccessPath {
      if (mode == null || indexName == null || indexName.isBlank()) {
        throw new IllegalArgumentException("access path requires a mode and index name");
      }
      reason = reason == null ? "" : reason;
      if (estimatedRebuildBytes < 0) {
        throw new IllegalArgumentException("negative rebuild estimate");
      }
    }
  }
}
