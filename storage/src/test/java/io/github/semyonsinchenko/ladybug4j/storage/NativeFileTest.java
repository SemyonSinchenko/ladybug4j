package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedPlatformException;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NativeFileTest {

  private static final int PAGES = 3;

  private static Path pagedFile(Path dir) throws IOException {
    byte[] bytes = new byte[PAGES * NativeFormat.PAGE_SIZE];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) (i * 31 + i / NativeFormat.PAGE_SIZE);
    }
    Path file = dir.resolve("paged.bin");
    Files.write(file, bytes);
    return file;
  }

  private static byte[] page(Path file, int pageIdx) throws IOException {
    byte[] all = Files.readAllBytes(file);
    return Arrays.copyOfRange(
        all, pageIdx * NativeFormat.PAGE_SIZE, (pageIdx + 1) * NativeFormat.PAGE_SIZE);
  }

  @Test
  void readsWholePagesIntoNativeAndHeapDestinations(@TempDir Path dir) throws IOException {
    Path path = pagedFile(dir);
    try (NativeFile file = NativeFile.open(path);
        Arena arena = Arena.ofConfined()) {
      assertEquals((long) PAGES * NativeFormat.PAGE_SIZE, file.sizeBytes());
      MemorySegment nativePage = arena.allocate(NativeFormat.PAGE_SIZE);
      assertEquals(NativeFormat.PAGE_SIZE, file.read(nativePage.asByteBuffer(), 0));
      assertArrayEquals(page(path, 0), nativePage.toArray(ValueLayout.JAVA_BYTE));
      byte[] heapPage = new byte[NativeFormat.PAGE_SIZE];
      assertEquals(
          NativeFormat.PAGE_SIZE,
          file.read(heapPage, 0, NativeFormat.PAGE_SIZE, NativeFormat.PAGE_SIZE));
      assertArrayEquals(page(path, 1), heapPage);
    }
  }

  @Test
  void readsTheLastPageAndReportsAShortReadAtEndOfFile(@TempDir Path dir) throws IOException {
    Path path = pagedFile(dir);
    long lastPage = (long) (PAGES - 1) * NativeFormat.PAGE_SIZE;
    try (NativeFile file = NativeFile.open(path)) {
      byte[] last = new byte[NativeFormat.PAGE_SIZE];
      assertEquals(NativeFormat.PAGE_SIZE, file.read(last, 0, NativeFormat.PAGE_SIZE, lastPage));
      assertArrayEquals(page(path, PAGES - 1), last);
      byte[] straddling = new byte[NativeFormat.PAGE_SIZE];
      assertEquals(
          NativeFormat.PAGE_SIZE / 2,
          file.read(straddling, 0, NativeFormat.PAGE_SIZE, lastPage + NativeFormat.PAGE_SIZE / 2));
      assertEquals(0, file.read(straddling, 0, NativeFormat.PAGE_SIZE, file.sizeBytes()));
    }
  }

  @Test
  void missingFileKeepsThePageFileDiagnostic(@TempDir Path dir) {
    Path absent = dir.resolve("absent.bin");
    assertThrows(NoSuchFileException.class, () -> NativeFile.open(absent));
    FormatException failure = assertThrows(FormatException.class, () -> PageFile.open(absent));
    assertEquals("database file does not exist", failure.getMessage());
  }

  @Test
  void closedHandleRejectsReadsAndCloseIsIdempotent(@TempDir Path dir) throws IOException {
    NativeFile file = NativeFile.open(pagedFile(dir));
    file.close();
    file.close();
    IOException failure =
        assertThrows(
            IOException.class,
            () -> file.read(new byte[NativeFormat.PAGE_SIZE], 0, NativeFormat.PAGE_SIZE, 0));
    assertTrue(failure.getMessage().contains("closed"));
  }

  @Test
  void pendingInterruptNeitherFailsTheReadNorIsCleared(@TempDir Path dir) throws Exception {
    Path path = pagedFile(dir);
    byte[] expected = page(path, 2);
    try (NativeFile file = NativeFile.open(path)) {
      AtomicReference<Object> outcome = new AtomicReference<>();
      Thread reader =
          new Thread(
              () -> {
                Thread.currentThread().interrupt();
                try (Arena arena = Arena.ofConfined()) {
                  MemorySegment dest = arena.allocate(NativeFormat.PAGE_SIZE);
                  file.read(dest.asByteBuffer(), 2L * NativeFormat.PAGE_SIZE);
                  byte[] heap = new byte[NativeFormat.PAGE_SIZE];
                  file.read(heap, 0, NativeFormat.PAGE_SIZE, 2L * NativeFormat.PAGE_SIZE);
                  boolean same =
                      Arrays.equals(expected, dest.toArray(ValueLayout.JAVA_BYTE))
                          && Arrays.equals(expected, heap);
                  outcome.set(same && Thread.currentThread().isInterrupted());
                } catch (Throwable t) {
                  outcome.set(t);
                }
              });
      reader.start();
      reader.join(10_000);
      assertEquals(Boolean.TRUE, outcome.get());
    }
  }

  @Test
  void missingNativeAccessFailsWithAClearDiagnostic() {
    NativeFile.requireNativeAccess(true);
    FormatException failure =
        assertThrows(FormatException.class, () -> NativeFile.requireNativeAccess(false));
    assertTrue(failure.getMessage().contains("--enable-native-access=ALL-UNNAMED"));
    assertTrue(failure.getMessage().contains("database open"));
    assertTrue(NativeFileTest.class.getModule().isNativeAccessEnabled());
  }

  @Test
  void unsupportedArchitectureFailsBeforeTheFileOpens(@TempDir Path dir) throws IOException {
    Path path = pagedFile(dir);
    String arch = System.setProperty("os.arch", "aarch64");
    try {
      UnsupportedPlatformException failure =
          assertThrows(UnsupportedPlatformException.class, () -> NativeFile.open(path));
      assertTrue(failure.getMessage().contains("aarch64"));
    } finally {
      System.setProperty("os.arch", arch);
    }
  }
}
