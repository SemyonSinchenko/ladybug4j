package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;

/**
 * One native {@code IndexStorageEntry}: a named component's page range and logical byte size.
 *
 * <p>Native counterpart: {@code IndexStorageEntry} in {@code src/include/storage/index/index.h}.
 * Values are metadata only; the pages are read lazily by a native loader.
 */
public record IndexStorageEntry(String component, PageRange pageRange, long sizeBytes) {

  public IndexStorageEntry {
    if (component == null || component.isBlank()) {
      throw new FormatException("index storage entry has an empty component name");
    }
    if (pageRange == null) {
      throw new FormatException("index storage entry " + component + " has no page range");
    }
    if (sizeBytes < 0) {
      throw new FormatException(
          "index storage entry " + component + " declares negative size " + sizeBytes);
    }
    if (!pageRange.isAbsent() && pageRange.startPageIdx() == 0) {
      throw new FormatException(
          "index storage entry " + component + " starts at page 0, the database header");
    }
    if (!pageRange.isAbsent() && sizeBytes > (long) pageRange.numPages() * NativeFormat.PAGE_SIZE) {
      throw new FormatException(
          "index storage entry "
              + component
              + " claims "
              + sizeBytes
              + " bytes over a "
              + pageRange
              + " page range");
    }
  }
}
