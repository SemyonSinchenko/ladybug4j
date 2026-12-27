package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;

/**
 * Small read-only page helper for index loaders: one validated page lease per call, no retained
 * segment, and deterministic page accounting.
 */
final class IndexPageReader {

  private IndexPageReader() {}

  static byte[] readPage(PageFile file, int page, IndexMetrics metrics) {
    try (PageFile.Lease lease = file.leasePage(page)) {
      byte[] bytes = lease.readPage(0);
      metrics.recordPageRead();
      return bytes;
    }
  }

  /** Reads {@code count} consecutive pages from {@code first} with one byte-source request. */
  static byte[] readPages(PageFile file, int first, int count, IndexMetrics metrics) {
    try (PageFile.Lease lease = file.lease(new PageRange(first, count))) {
      byte[] bytes = new byte[count * NativeFormat.PAGE_SIZE];
      lease.readPages(0, count, bytes, 0);
      for (int i = 0; i < count; i++) {
        metrics.recordPageRead();
      }
      return bytes;
    }
  }

  static void readPage(
      PageFile file, int page, byte[] destination, int offset, IndexMetrics metrics) {
    try (PageFile.Lease lease = file.leasePage(page)) {
      lease.readPage(0, destination, offset);
      metrics.recordPageRead();
    }
  }
}
