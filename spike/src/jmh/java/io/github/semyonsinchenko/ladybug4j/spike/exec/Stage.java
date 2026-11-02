package io.github.semyonsinchenko.ladybug4j.spike.exec;

/**
 * One generated region: what its expression produces and how rows reach it.
 *
 * <ul>
 *   <li>{@link Kind#FILTER}: the ordered positions of the selected rows whose predicate is TRUE.
 *   <li>{@link Kind#PROJECT}: the value of every selected row in an output column.
 *   <li>{@link Kind#COUNT}: how many evaluated rows have a TRUE predicate.
 * </ul>
 *
 * <p>{@link Driver#ROWS} evaluates selected batch rows. {@link Driver#CSR} reads the source node ID
 * of every selected row from the batch {@code INT64} column {@code keyColumn}, expands it into its
 * edge range {@code [offsets[source], offsets[source + 1])}, and evaluates the predicate per edge
 * on inner (edge) columns. {@link Driver#PROBE} probes the hash table with the batch column {@code
 * keyColumn} and evaluates the predicate per match on batch columns and inner (build-side) columns.
 * A null key skips its row. The memory-bound drivers produce {@code COUNT} only.
 */
public record Stage(Kind kind, Expr expr, Driver driver, int keyColumn) {
  public enum Kind {
    FILTER,
    PROJECT,
    COUNT
  }

  public enum Driver {
    ROWS,
    CSR,
    PROBE
  }

  public Stage {
    if ((kind == Kind.PROJECT) == (expr.type() == Type.BOOL)) {
      throw new IllegalArgumentException(kind + " of " + expr.type());
    }
    if (driver != Driver.ROWS && kind != Kind.COUNT) {
      throw new IllegalArgumentException(driver + " drives COUNT stages only");
    }
  }

  public static Stage filter(Expr predicate) {
    return new Stage(Kind.FILTER, predicate, Driver.ROWS, -1);
  }

  public static Stage project(Expr value) {
    return new Stage(Kind.PROJECT, value, Driver.ROWS, -1);
  }

  public static Stage csrCount(int sourceColumn, Expr edgePredicate) {
    return new Stage(Kind.COUNT, edgePredicate, Driver.CSR, sourceColumn);
  }

  public static Stage probeCount(int keyColumn, Expr predicate) {
    return new Stage(Kind.COUNT, predicate, Driver.PROBE, keyColumn);
  }
}
