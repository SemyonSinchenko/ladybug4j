package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageHandle;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;

/**
 * The built-in storage provider: native Ladybug v49 database files, read-only. It takes its
 * settings (exclusive reads, the statistics the configured rules read) from the engine's own
 * context, and the defaults of {@link DatabaseOptions#defaults()} from any other.
 */
public final class NativeStorageProvider implements StorageProvider {

  /** The provider's name: the default of the {@code storage_provider} option. */
  public static final String NAME = "native";

  /** The one instance; the provider holds no state. */
  public static final NativeStorageProvider INSTANCE = new NativeStorageProvider();

  private NativeStorageProvider() {}

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public StorageHandle open(String location, StorageContext context) {
    NativeStorage.NativeSettings settings =
        context instanceof EngineStorageContext engine
            ? engine.nativeSettings()
            : NativeStorage.NativeSettings.of(DatabaseOptions.defaults());
    return NativeStorage.open(location, context, settings);
  }
}
