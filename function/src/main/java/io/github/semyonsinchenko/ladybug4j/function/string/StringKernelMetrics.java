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
  private StringKernelPolicy.Decision decision;

  public void recordVectorRow() {
    vectorRows = Math.addExact(vectorRows, 1);
  }

  public void recordScalarRow() {
    scalarRows = Math.addExact(scalarRows, 1);
  }

  /** Adds a morsel's vector-path row count at once; kernels count locally per morsel. */
  public void recordVectorRows(long rows) {
    if (rows < 0) throw new IllegalArgumentException("negative rows: " + rows);
    vectorRows = Math.addExact(vectorRows, rows);
  }

  /** Adds a morsel's scalar-path row count at once; kernels count locally per morsel. */
  public void recordScalarRows(long rows) {
    if (rows < 0) throw new IllegalArgumentException("negative rows: " + rows);
    scalarRows = Math.addExact(scalarRows, rows);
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
    decision = null;
  }

  /**
   * Records a policy decision by reference; the reason text with its matrix row is built only when
   * a snapshot is taken, so per-morsel dispatch builds no string.
   */
  public void recordDecision(StringKernelPolicy.Decision decision) {
    if (decision == null) throw new IllegalArgumentException("decision");
    this.decision = decision;
  }

  public Snapshot snapshot() {
    String reason =
        decision == null ? decisionReason : decision.reason() + " [" + decision.matrixRow() + "]";
    return new Snapshot(
        vectorRows, scalarRows, bytesExamined, comparisonsAvoided, fallbacks, reason);
  }
}
