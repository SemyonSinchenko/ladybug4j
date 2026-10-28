package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Builds mutated copies of the committed native-version-47 database fixtures. */
final class CatalogFixtures {

  private CatalogFixtures() {}

  /** The bytes of one committed fixture database. */
  static byte[] database(String name) {
    byte[] bytes = Fixtures.bytes("databases/" + name);
    return java.util.Arrays.copyOf(bytes, bytes.length);
  }

  /** Writes {@code bytes} into {@code tempDir} under {@code name} and returns the path. */
  static Path write(byte[] bytes, String name, Path tempDir) {
    Path target = tempDir.resolve(name);
    try {
      Files.write(target, bytes);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return target;
  }

  /** A copy of the fixture with one byte replaced. */
  static byte[] withByte(byte[] bytes, int offset, int value) {
    byte[] copy = java.util.Arrays.copyOf(bytes, bytes.length);
    copy[offset] = (byte) value;
    return copy;
  }

  /**
   * Rebuilds one manifest database from its committed catalog and metadata sections and the
   * recorded header fields of {@code catalog/catalog-manifest.json}.
   */
  static Path rebuild(Map<String, Object> header, String name, Path tempDir) {
    int catalogStart = (int) ((Number) header.get("catalogStart")).longValue();
    int catalogPages = (int) ((Number) header.get("catalogNumPages")).longValue();
    int metadataStart = (int) ((Number) header.get("metadataStart")).longValue();
    int metadataPages = (int) ((Number) header.get("metadataNumPages")).longValue();
    int dataFilePages = (int) ((Number) header.get("dataFileNumPages")).longValue();
    byte[] file = new byte[dataFilePages * NativeFormat.PAGE_SIZE];
    ByteBuffer out = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
    out.put((byte) 'L').put((byte) 'B').put((byte) 'U').put((byte) 'G');
    out.putLong(((Number) header.get("storageVersion")).longValue());
    out.putInt(catalogStart).putInt(catalogPages);
    out.putInt(metadataStart).putInt(metadataPages);
    byte[] databaseId = java.util.HexFormat.of().parseHex(String.valueOf(header.get("databaseId")));
    out.position(28);
    out.put(databaseId);
    out.position(44);
    out.put((byte) ((Number) header.get("headerFormatVersion")).longValue());
    out.putInt(dataFilePages);
    byte[] catalogBytes = Fixtures.bytes("catalog/" + name + "/catalog.bin");
    byte[] metadataBytes = Fixtures.bytes("catalog/" + name + "/metadata.bin");
    System.arraycopy(
        catalogBytes, 0, file, catalogStart * NativeFormat.PAGE_SIZE, catalogBytes.length);
    System.arraycopy(
        metadataBytes, 0, file, metadataStart * NativeFormat.PAGE_SIZE, metadataBytes.length);
    return CatalogFixtures.write(file, name + ".bin", tempDir);
  }
}
