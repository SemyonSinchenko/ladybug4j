package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Contiguous ranges cost one byte-source request per window, not per page: the round-trip count a
 * remote source pays for catalog and metadata ranges and index headers.
 */
class RangeReadRequestTest {

  private static final int PAGES = 20;

  /** A file whose every byte is its page index plus its in-page offset, modulo 251. */
  private static byte[] pagedBytes(int pages) {
    byte[] bytes = new byte[pages * NativeFormat.PAGE_SIZE];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) ((i / NativeFormat.PAGE_SIZE + i % NativeFormat.PAGE_SIZE) % 251);
    }
    return bytes;
  }

  @Test
  void aRangeReaderReadsSixteenPagesPerRequest(@TempDir Path tempDir) throws IOException {
    byte[] content = pagedBytes(PAGES);
    Path path = CatalogFixtures.write(content, "pages.bin", tempDir);
    CountingByteSources bytes = new CountingByteSources();
    try (PageFile file = PageFile.open(bytes, path.toString())) {
      bytes.resetReads();
      try (PageRangeReader reader = PageRangeReader.open(file, new PageRange(0, PAGES))) {
        assertArrayEquals(content, reader.readBytes(content.length));
      }
      assertEquals(2, bytes.reads(), "16 pages, then the last 4");

      bytes.resetReads();
      try (PageRangeReader reader = PageRangeReader.open(file, new PageRange(0, PAGES))) {
        reader.skip((long) (PAGES - 1) * NativeFormat.PAGE_SIZE + 7);
        assertEquals(content[(PAGES - 1) * NativeFormat.PAGE_SIZE + 7] & 0xFF, reader.readU8());
      }
      assertEquals(1, bytes.reads(), "skipped bytes are not read");
      assertEquals(0, file.outstandingLeases());
    }
    assertEquals(bytes.opened(), bytes.closed());
  }

  @Test
  void leasedPagesReadInOneRequestWithinTheLease(@TempDir Path tempDir) throws IOException {
    byte[] content = pagedBytes(PAGES);
    Path path = CatalogFixtures.write(content, "pages.bin", tempDir);
    CountingByteSources bytes = new CountingByteSources();
    try (PageFile file = PageFile.open(bytes, path.toString());
        PageFile.Lease lease = file.lease(new PageRange(3, 5))) {
      bytes.resetReads();
      byte[] dest = new byte[1 + 4 * NativeFormat.PAGE_SIZE];
      lease.readPages(1, 4, dest, 1);
      assertEquals(1, bytes.reads());
      assertArrayEquals(
          Arrays.copyOfRange(content, 4 * NativeFormat.PAGE_SIZE, 8 * NativeFormat.PAGE_SIZE),
          Arrays.copyOfRange(dest, 1, dest.length));

      assertThrows(FormatException.class, () -> lease.readPages(2, 4, dest, 0));
      assertThrows(FormatException.class, () -> lease.readPages(0, 0, dest, 0));
      assertThrows(FormatException.class, () -> lease.readPages(0, 4, dest, 2));
      assertEquals(1, bytes.reads(), "rejected ranges read nothing");
    }
  }
}
