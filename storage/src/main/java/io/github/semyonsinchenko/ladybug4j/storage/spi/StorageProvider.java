package io.github.semyonsinchenko.ladybug4j.storage.spi;

/**
 * A storage format the engine can query: opens one database's storage as a {@link StorageHandle}.
 *
 * <p>Registration: explicitly through the database options, or by {@code ServiceLoader} when plugin
 * discovery is on. The built-in native Ladybug provider, named {@code native}, is registered first
 * through the same registry and is the default.
 *
 * <p>Threading: {@link #open} may be called for several databases at once, so an implementation
 * keeps no per-database state of its own.
 */
public interface StorageProvider {

  /** The provider's name, unique in a registry: what the {@code storage_provider} option names. */
  String name();

  /**
   * Opens the storage at {@code location} read-only: a plain local path or {@code scheme://rest},
   * whose bytes a provider reads through {@link StorageContext#byteSource}. Every check that can
   * refuse the storage runs here, before the engine plans anything; a failure leaves nothing open.
   *
   * @throws RuntimeException the provider's failure when the storage cannot be opened
   */
  StorageHandle open(String location, StorageContext context);
}
