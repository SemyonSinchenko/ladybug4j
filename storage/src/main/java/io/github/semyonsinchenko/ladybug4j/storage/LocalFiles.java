package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSource;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ByteSourceProvider;
import io.github.semyonsinchenko.ladybug4j.storage.spi.SourceVersion;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.TimeUnit;

/**
 * The built-in byte source of scheme {@value #SCHEME}: local files read through one read-only
 * {@link NativeFile} descriptor each. A location is a plain path or a {@code file:} URI.
 *
 * <p>Lifetime: stateless ({@code IMMUTABLE_PLAN}).
 */
public final class LocalFiles implements ByteSourceProvider {

  /** The scheme of local files. */
  public static final String SCHEME = "file";

  /** The one instance. */
  public static final LocalFiles INSTANCE = new LocalFiles();

  private LocalFiles() {}

  @Override
  public String scheme() {
    return SCHEME;
  }

  /** The identity is the file key (device and inode), read from the path, not a descriptor. */
  @Override
  public SourceVersion version(String location) throws IOException {
    BasicFileAttributes attributes =
        Files.readAttributes(path(location), BasicFileAttributes.class);
    return new SourceVersion(
        attributes.fileKey(),
        attributes.size(),
        attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS));
  }

  @Override
  public boolean exists(String location) {
    return Files.exists(path(location));
  }

  @Override
  public ByteSource open(String location) throws IOException {
    return NativeFile.open(path(location));
  }

  /** The local path of {@code location}: a {@code file:} URI or a plain path. */
  static Path path(String location) {
    return location.startsWith(SCHEME + ":") ? Path.of(URI.create(location)) : Path.of(location);
  }
}
