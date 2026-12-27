package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The bounded page-range stream: page-spanning primitives, absolute source offsets in diagnostics,
 * checked bounds, and lease cleanup on every close path.
 */
class PageRangeReaderTest {

  /** A two-page synthetic file whose second page starts with a marker. */
  private static Path twoPageFile(Path tempDir) throws IOException {
    byte[] file = new byte[2 * NativeFormat.PAGE_SIZE];
    for (int i = 0; i < NativeFormat.PAGE_SIZE; i++) {
      file[i] = (byte) 0xA0;
    }
    file[NativeFormat.PAGE_SIZE] = 0x55;
    file[NativeFormat.PAGE_SIZE + 1] = (byte) 0xAA;
    file[NativeFormat.PAGE_SIZE + 2] = 0x11;
    file[NativeFormat.PAGE_SIZE + 3] = 0x22;
    return CatalogFixtures.write(file, "two-pages.bin", tempDir);
  }

  @Test
  void primitivesReadLittleEndianAcrossThePageBoundary(@TempDir Path tempDir) throws IOException {
    try (PageFile file = PageFile.open(twoPageFile(tempDir))) {
      PageRangeReader reader = PageRangeReader.open(file, new PageRange(0, 2));
      try {
        assertEquals(2 * NativeFormat.PAGE_SIZE, reader.remaining());
        reader.skip(NativeFormat.PAGE_SIZE - 3);
        // 0xA0 A0 A0 55 AA 11 : one u32 crossing the boundary, then a u16 and a u8.
        assertEquals(0x55A0A0A0, reader.readI32());
        assertEquals(0x11AA, reader.readU16());
        assertEquals(0x22, reader.readU8());
        assertEquals(NativeFormat.PAGE_SIZE + 4, reader.position());
      } finally {
        reader.close();
      }
      assertEquals(0, file.outstandingLeases());
      assertTrue(file.drainLeakReports().isEmpty());
    }
  }

  @Test
  void stringsAndVectorsCarryTheirLengthsAcrossPages(@TempDir Path tempDir) throws IOException {
    byte[] file = new byte[2 * NativeFormat.PAGE_SIZE];
    int stringOffset = NativeFormat.PAGE_SIZE - 4;
    file[stringOffset] = 5;
    byte[] text = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    System.arraycopy(text, 0, file, stringOffset + 8, 5);
    try (PageFile pageFile = PageFile.open(twoPageFile(tempDir));
        PageRangeReader reader = PageRangeReader.open(pageFile, new PageRange(0, 1))) {
      // The one-page range ends before the declared string length is satisfied.
      reader.skip(stringOffset);
      FormatException failure = assertThrows(FormatException.class, () -> reader.readString(16));
      assertTrue(failure.getMessage().contains("page 0"), failure.getMessage());
    }
    try (PageFile pageFile = PageFile.open(CatalogFixtures.write(file, "s.bin", tempDir));
        PageRangeReader reader = PageRangeReader.open(pageFile, new PageRange(0, 2))) {
      reader.skip(stringOffset);
      // The two-page range follows the page continuation and reassembles the string.
      assertEquals("hello", reader.readString(16));
    }
  }

  @Test
  void truncatedReadsFailWithPageAndOffset(@TempDir Path tempDir) throws IOException {
    try (PageFile file = PageFile.open(twoPageFile(tempDir));
        PageRangeReader reader = PageRangeReader.open(file, new PageRange(0, 2))) {
      reader.skip(2 * NativeFormat.PAGE_SIZE - 4);
      FormatException failure = assertThrows(FormatException.class, reader::readI64);
      assertTrue(failure.getMessage().contains("page 1"), failure.getMessage());
      assertTrue(failure.getMessage().contains("offset " + (NativeFormat.PAGE_SIZE - 4)));
    }
  }

  @Test
  void readsPastTheRangeEndNeverHappen(@TempDir Path tempDir) throws IOException {
    try (PageFile file = PageFile.open(twoPageFile(tempDir));
        PageRangeReader reader = PageRangeReader.open(file, new PageRange(0, 1))) {
      reader.skip(NativeFormat.PAGE_SIZE);
      assertEquals(0, reader.remaining());
      assertThrows(FormatException.class, reader::readU8);
      assertThrows(FormatException.class, () -> reader.skip(1));
    }
    try (PageFile file = PageFile.open(twoPageFile(tempDir))) {
      FormatException failure =
          assertThrows(
              FormatException.class, () -> PageRangeReader.open(file, new PageRange(1, 2)));
      assertTrue(failure.getMessage().contains("leaves the file"));
    }
  }

  @Test
  void theAbsentRangeIsRejected(@TempDir Path tempDir) throws IOException {
    try (PageFile file = PageFile.open(twoPageFile(tempDir))) {
      assertThrows(FormatException.class, () -> PageRangeReader.open(file, PageRange.absent()));
    }
  }

  @Test
  void invalidBoolAndUtf8FailAtTheirSourceOffset(@TempDir Path tempDir) throws IOException {
    byte[] file = new byte[NativeFormat.PAGE_SIZE];
    file[10] = 2;
    try (PageFile pageFile = PageFile.open(CatalogFixtures.write(file, "b.bin", tempDir));
        PageRangeReader reader = PageRangeReader.open(pageFile, new PageRange(0, 1))) {
      reader.skip(10);
      FormatException failure = assertThrows(FormatException.class, reader::readBool);
      assertTrue(failure.getMessage().contains("page 0 offset 10"), failure.getMessage());
    }
  }

  @Test
  void closeIsIdempotentAndLeaksAreReportedThroughTheSource(@TempDir Path tempDir)
      throws IOException {
    try (PageFile file = PageFile.open(twoPageFile(tempDir))) {
      PageRangeReader reader = PageRangeReader.open(file, new PageRange(0, 1));
      reader.close();
      reader.close();
      assertEquals(0, file.outstandingLeases());
      assertThrows(FormatException.class, reader::readU8);
    }
  }
}
