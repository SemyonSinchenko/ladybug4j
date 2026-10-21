package io.github.semyonsinchenko.ladybug4j.function.string;

/** Mutable evaluation-local string-kernel accounting with an immutable snapshot. */
public final class StringKernelMetrics {
  public record Snapshot(
      long vectorRows,
      long scalarRows,
      long bytesExamined,
      long comparisonsAvoided,
      long fallbacks,
      String decisionReason) {}

  private long vectorRows;
  private long scalarRows;
  private long bytesExamined;
  private long comparisonsAvoided;
  private long fallbacks;
  private String decisionReason = "not-dispatched";

  public void recordVectorRow() {
    vectorRows = Math.addExact(vectorRows, 1);
  }

  public void recordScalarRow() {
    scalarRows = Math.addExact(scalarRows, 1);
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
    fallbacks = Math.addExact(fallbacks, 1);
    recordDecision(reason);
  }

  public void recordDecision(String reason) {
    if (reason == null || reason.isBlank()) throw new IllegalArgumentException("decision reason");
    decisionReason = reason;
  }

  public Snapshot snapshot() {
    return new Snapshot(
        vectorRows, scalarRows, bytesExamined, comparisonsAvoided, fallbacks, decisionReason);
  }
}
