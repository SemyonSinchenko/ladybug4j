package io.github.semyonsinchenko.ladybug4j.function.kernel;

/**
 * Borrowed access to every argument of a variable-arity structural kernel, such as list
 * construction, for one batch: one {@link ValueAccess} per argument and the branch-free row mapping
 * of each argument's flatness. The evaluator fills the mapping once per batch; a definition reads
 * argument {@code i} at result position {@code p} from row {@link #row(int, int)}.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), borrow-only, like its accesses. Not
 * thread-safe.
 */
public final class ArgumentAccess {

  private final ValueAccess[] accesses;
  private final int[] rowMasks;
  private final int[] fixedRows;

  /** The accesses of the arguments in order; the array is owned by this object. */
  public ArgumentAccess(ValueAccess[] accesses) {
    this.accesses = accesses;
    this.rowMasks = new int[accesses.length];
    this.fixedRows = new int[accesses.length];
  }

  /** The number of arguments. */
  public int count() {
    return accesses.length;
  }

  /** The access of argument {@code index}. */
  public ValueAccess access(int index) {
    return accesses[index];
  }

  /**
   * Sets argument {@code index}'s row mapping for the batch: an unflat argument reads the result
   * position, a flat one its single row.
   */
  public void mapRows(int index, int rowMask, int fixedRow) {
    rowMasks[index] = rowMask;
    fixedRows[index] = fixedRow;
  }

  /** The row argument {@code index} is read at for result position {@code position}. */
  public int row(int index, int position) {
    return (position & rowMasks[index]) | fixedRows[index];
  }
}
