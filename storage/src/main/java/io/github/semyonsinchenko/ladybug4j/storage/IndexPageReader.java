package io.github.semyonsinchenko.ladybug4j.storage;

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

  static void readPage(
      PageFile file, int page, byte[] destination, int offset, IndexMetrics metrics) {
    try (PageFile.Lease lease = file.leasePage(page)) {
      lease.readPage(0, destination, offset);
      metrics.recordPageRead();
    }
  }
}
