package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * One lazy index slot: owns the loaded native/rebuilt index and its rebuild memory, and publishes
 * the effective access mode only after a successful load. A failed native load stays failed; it is
 * never silently converted into a rebuild while the capability gate is open.
 */
final class IndexSlot implements AutoCloseable {

  private final IndexStore store;
  private final NodeTable table;
  private final IndexMetrics metrics = new IndexMetrics();
  private IndexDescriptor descriptor;
  private StorageIndex index;
  private boolean attempted;
  private boolean failed;
  private boolean closed;
  private String failure;

  IndexSlot(IndexStore store, IndexDescriptor descriptor, NodeTable table) {
    this.store = store;
    this.descriptor = descriptor;
    this.table = table;
  }

  synchronized IndexDescriptor descriptor() {
    return descriptor;
  }

  /**
   * Rejects a lookup on a declaration-level placeholder before it can be mistaken for a miss. SCAN
   * fallbacks (for example a denied rebuild) are not placeholders and remain reportable.
   */
  synchronized void requireLookupSupported() {
    if (descriptor.placeholder()) {
      String reason =
          descriptor.unavailableReason().isEmpty()
              ? descriptor.accessPath().reason()
              : descriptor.unavailableReason();
      throw new UnsupportedFeatureException(
          StorageContracts.STORAGE_INDEX,
          "index " + descriptor.info().name() + " is unavailable: " + reason);
    }
  }

  /** Loads an index for a lookup, rejecting placeholder declarations first. */
  synchronized StorageIndex lookupIndex() {
    requireLookupSupported();
    return get();
  }

  synchronized StorageIndex get() {
    if (closed) {
      throw new FormatException("index store is closed");
    }
    if (store.isClosed() || store.scope().isClosed()) {
      throw new FormatException("index store or owning scope is closed");
    }
    if (failed) {
      throw new FormatException("index " + descriptor.info().name() + " is unusable: " + failure);
    }
    if (index != null) {
      return index;
    }
    if (!descriptor.selectable() || attempted) {
      if (!descriptor.selectable()) {
        metrics.setMode(IndexAccessMode.SCAN);
      }
      return null;
    }
    attempted = true;
    try {
      if (descriptor.plannedMode() == IndexAccessMode.NATIVE) {
        index = loadNative();
        descriptor =
            descriptor
                .withStorageEntries(index.storageEntries())
                .withEffectiveMode(
                    IndexAccessMode.NATIVE,
                    "loaded from validated native " + descriptor.info().indexType() + " pages");
        return index;
      }
      if (descriptor.plannedMode() == IndexAccessMode.REBUILT) {
        index =
            IndexRebuilder.rebuild(
                descriptor.info(), descriptor, table, store.governor(), store.scope(), metrics);
        descriptor =
            descriptor.withEffectiveMode(
                IndexAccessMode.REBUILT,
                descriptor.accessPath().reason().isEmpty()
                    ? "rebuilt from committed node scan"
                    : descriptor.accessPath().reason());
        return index;
      }
      return null;
    } catch (IndexRebuildDeniedException denied) {
      descriptor =
          descriptor.withScanFallback("rebuild denied; scan fallback: " + denied.getMessage());
      metrics.setMode(IndexAccessMode.SCAN);
      return null;
    } catch (UnsupportedFeatureException unsupported) {
      if (descriptor.plannedMode() == IndexAccessMode.NATIVE) {
        throw unsupported;
      }
      descriptor =
          descriptor.withScanFallback(
              "unsupported rebuild path; scan fallback: " + unsupported.getMessage());
      metrics.setMode(IndexAccessMode.SCAN);
      return null;
    } catch (RuntimeException failure) {
      failed = true;
      this.failure = failure.getMessage();
      descriptor = descriptor.withFailure(failure.getMessage());
      metrics.setMode(IndexAccessMode.SCAN);
      throw failure;
    }
  }

  synchronized void fail(RuntimeException failure) {
    if (failed) {
      return;
    }
    failed = true;
    this.failure = failure.getMessage();
    descriptor = descriptor.withFailure(failure.getMessage());
    metrics.setMode(IndexAccessMode.SCAN);
  }

  private StorageIndex loadNative() {
    IndexInfo info = descriptor.info();
    IndexKeyType keyType = IndexKeyType.of(descriptor.keyTypeCode());
    if (descriptor.storageInfo() instanceof IndexStorageInfo.Hash hash) {
      if (!store.capabilities().nativeHash()) {
        throw new FormatException("F2-HASH gate is closed");
      }
      return HashIndexLoader.load(
          info, hash, keyType, table.cardinality(), store.file(), store.scope(), metrics);
    }
    if (descriptor.storageInfo() instanceof IndexStorageInfo.Art art) {
      if (!store.capabilities().nativeArt()) {
        throw new FormatException("F2-ART gate is closed");
      }
      return ArtIndexLoader.load(
          info, art, keyType, table.cardinality(), store.file(), store.scope(), metrics);
    }
    throw new FormatException(
        "index " + info.name() + " has no native loader for " + descriptor.storageInfo().form());
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (index != null) {
      index.close();
      index = null;
    }
  }
}
