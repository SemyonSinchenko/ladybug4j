package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageContext;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageHandle;
import io.github.semyonsinchenko.ladybug4j.storage.spi.StorageProvider;

/**
 * The built-in storage provider: native Ladybug v49 database files, read-only. It takes its
 * settings (exclusive reads, the statistics the configured rules read) and its page cache budget
 * from the engine's own context, and refuses any other context with {@link
 * IllegalArgumentException} before it reads a file.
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
    // The native provider is built in and reads the engine's page cache budget directly.
    if (!(context instanceof EngineStorageContext engine)) {
      throw new IllegalArgumentException(
          "the native storage provider needs the engine's storage context");
    }
    return NativeStorage.open(location, engine, engine.nativeSettings());
  }
}
