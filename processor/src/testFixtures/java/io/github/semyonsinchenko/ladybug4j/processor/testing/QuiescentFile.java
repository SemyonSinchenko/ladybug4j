package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.ReadOnlyTransaction;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;

/**
 * A one-page file of zero bytes that holds no database content and that no test operator reads.
 * Streamed executions validate the checkpoint fingerprint of their snapshot's file, so plans over
 * test operators or in-memory tables run inside read-only transactions over this quiescent file. It
 * stays open for the life of the test JVM and is deleted on exit.
 */
public final class QuiescentFile {

  private static final PageFile FILE = open();

  private QuiescentFile() {}

  private static PageFile open() {
    try {
      Path path = Files.createTempFile("ladybug4j-test-plans", ".db");
      path.toFile().deleteOnExit();
      Files.write(path, new byte[NativeFormat.PAGE_SIZE]);
      // An hour-old file: open does not wait for the fingerprint's racy window.
      Files.setLastModifiedTime(
          path, FileTime.fromMillis(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(1) - 7));
      return PageFile.open(path);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The quiescent file, for tests that change it. */
  public static PageFile file() {
    return FILE;
  }

  /** A new read-only transaction over the quiescent file; the caller closes it. */
  public static Transaction transaction() {
    return ReadOnlyTransaction.open(FILE.acquireQuerySnapshot());
  }
}
