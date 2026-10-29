package io.github.semyonsinchenko.ladybug4j.storage;

import java.util.concurrent.CancellationException;

/**
 * The failure a scan raises when its thread is interrupted between batches. It is a cancellation,
 * which the execution layer reports with the stable cancellation diagnostic, not an internal-state
 * or format error.
 */
final class ScanCancellation {

  private ScanCancellation() {}

  static CancellationException interrupted(String detail) {
    return new CancellationException(detail);
  }
}
