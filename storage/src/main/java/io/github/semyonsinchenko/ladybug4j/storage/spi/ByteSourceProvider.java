package io.github.semyonsinchenko.ladybug4j.storage.spi;

import java.io.IOException;

/**
 * Where the bytes of a storage location live: the local file system, or a blob store such as S3 or
 * HDFS in a plugin. A storage provider decides what the bytes mean and reads them through the byte
 * source the engine resolves for its location.
 *
 * <p>A location is a plain local path, served by the built-in provider of scheme {@code file}, or
 * {@code scheme://rest}, served by the provider registered for {@code scheme}. A provider derives a
 * sibling's location by appending a suffix, such as {@code .wal}, to the location.
 *
 * <p>Registration: explicitly through the database options, or by {@code ServiceLoader} when plugin
 * discovery is on; the built-in {@code file} provider is registered first through the same
 * registry. A provider keeps no per-database state: it may serve several databases at once.
 */
public interface ByteSourceProvider {

  /**
   * The URI scheme this provider serves, unique in a registry, such as {@code file} or {@code s3}.
   */
  String scheme();

  /**
   * The current version of the object at {@code location}, read without opening it, so a reader can
   * take a baseline before it opens and see an object replaced at the location afterwards.
   *
   * @throws java.nio.file.NoSuchFileException when nothing exists at the location
   * @throws IOException when the version cannot be read
   */
  SourceVersion version(String location) throws IOException;

  /** Whether an object exists at {@code location}. */
  boolean exists(String location) throws IOException;

  /**
   * Opens the object at {@code location} read-only.
   *
   * @throws java.nio.file.NoSuchFileException when nothing exists at the location
   * @throws IOException for every other failure
   */
  ByteSource open(String location) throws IOException;
}
