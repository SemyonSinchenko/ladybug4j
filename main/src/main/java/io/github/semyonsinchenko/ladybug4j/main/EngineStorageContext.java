package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageContext;
import java.util.ArrayList;
import java.util.List;

/**
 * The engine's {@link StorageContext} of one database: its memory manager and scope, its byte
 * sources, the {@code DERIVED} governors handed out, which the database closes after the storage
 * handle, and the native provider's settings.
 *
 * <p>Lifetime: the database's; governors are handed out only while it opens.
 */
final class EngineStorageContext implements StorageContext {

  private final MemoryManager memory;
  private final MemoryScope scope;
  private final ByteSources byteSources;
  private final NativeStorage.NativeSettings nativeSettings;
  private final List<MemoryGovernor> governors = new ArrayList<>();

  EngineStorageContext(
      MemoryManager memory,
      MemoryScope scope,
      ByteSources byteSources,
      NativeStorage.NativeSettings nativeSettings) {
    this.memory = memory;
    this.scope = scope;
    this.byteSources = byteSources;
    this.nativeSettings = nativeSettings;
  }

  @Override
  public MemoryManager memory() {
    return memory;
  }

  /** A {@code DERIVED} governor with no floor, limited to the effective per-query limit. */
  @Override
  public synchronized MemoryGovernor derivedGovernor(String holderName) {
    MemoryGovernor governor =
        MemoryGovernor.child(
            memory,
            MemoryPool.DERIVED,
            holderName,
            memory.queryLimitBytes(),
            0,
            new MemoryMetrics());
    governors.add(governor);
    return governor;
  }

  @Override
  public MemoryScope scope() {
    return scope;
  }

  @Override
  public ByteSourceProvider byteSource(String location) {
    return byteSources.forLocation(location);
  }

  NativeStorage.NativeSettings nativeSettings() {
    return nativeSettings;
  }

  /** Closes every governor handed out, in order. */
  synchronized void closeGovernors() {
    for (MemoryGovernor governor : governors) {
      governor.close();
    }
    governors.clear();
  }
}
