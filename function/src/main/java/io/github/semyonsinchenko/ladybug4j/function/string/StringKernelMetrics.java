package io.github.semyonsinchenko.ladybug4j.function.string;

/** Mutable evaluation-local string-kernel accounting with an immutable snapshot. */
public final class StringKernelMetrics {
  public record Snapshot(
      long rows,
      long bytesExamined,
      long comparisonsAvoided,
      long fallbacks,
      String fallbackReason) {}

  private long rows;
  private long bytesExamined;
  private long comparisonsAvoided;
  private long fallbacks;
  private String fallbackReason = "none";

  public void recordRow() {
    rows = Math.addExact(rows, 1);
  }

  public void recordBytesExamined(long bytes) {
    if (bytes < 0) throw new IllegalArgumentException("negative bytes examined: " + bytes);
    bytesExamined = Math.addExact(bytesExamined, bytes);
  }

  public void recordComparisonsAvoided(long comparisons) {
    if (comparisons < 0)
      throw new IllegalArgumentException("negative comparisons avoided: " + comparisons);
    comparisonsAvoided = Math.addExact(comparisonsAvoided, comparisons);
  }

  public void recordFallback(String reason) {
    if (reason == null || reason.isBlank()) throw new IllegalArgumentException("fallback reason");
    fallbacks = Math.addExact(fallbacks, 1);
    fallbackReason = reason;
  }

  public Snapshot snapshot() {
    return new Snapshot(rows, bytesExamined, comparisonsAvoided, fallbacks, fallbackReason);
  }
}
