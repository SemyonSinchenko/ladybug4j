package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * The first evaluation error of a batch under the error-order protocol of {@link StagePlan}: the
 * failing node's number and the row (batch row, or edge index for {@link Stage.Driver#CSR}). Thrown
 * once per failing batch, without a stack trace, so the error benchmarks measure the protocol and
 * not exception construction.
 */
public final class EvaluationException extends RuntimeException {
  private final int node;
  private final int row;

  public EvaluationException(int node, int row) {
    super("overflow at node " + node + ", row " + row, null, false, false);
    this.node = node;
    this.row = row;
  }

  public int node() {
    return node;
  }

  public int row() {
    return row;
  }
}
