package io.github.semyonsinchenko.ladybug4j.storage.spi;

/**
 * What the engine lends a provider while it opens and for the life of its handle: memory for
 * derived structures and the byte sources registered for the database.
 *
 * <p>Lifetime: the database's; the engine closes the derived memory holders after the handle
 * closed.
 */
public interface StorageContext {

  /**
   * Memory of a {@code DERIVED} holder named {@code holderName}, limited to the per-query limit,
   * for state the provider derives from its storage, such as rebuilt indexes. The engine closes the
   * holder after the handle closed.
   */
  ProviderMemory derivedMemory(String holderName);

  /**
   * The registered byte source serving {@code location}: the provider of its scheme, or of scheme
   * {@code file} for a plain path.
   *
   * @throws IllegalArgumentException when no byte source serves the location's scheme
   */
  ByteSourceProvider byteSource(String location);
}
