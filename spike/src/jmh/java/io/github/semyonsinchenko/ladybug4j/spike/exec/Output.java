package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * Where a stage writes: the ordered selected positions of a {@code FILTER} (at most one per batch
 * row) and the value column of a {@code PROJECT}. Reused across batches.
 */
public final class Output {
  final int[] positions;
  final Column column;

  public Output(int capacity, Column column) {
    this.positions = new int[capacity];
    this.column = column;
  }

  public int position(int index) {
    return positions[index];
  }

  public Column column() {
    return column;
  }
}
