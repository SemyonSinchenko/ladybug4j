package io.github.semyonsinchenko.ladybug4j.processor.spi;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;

/**
 * One worker's result writer: appends blocks of expanded result rows into its current unit and
 * hands finished units over.
 *
 * <p>Threading: one thread at a time; the collector hands a parked worker's writer to another
 * scheduler thread only through the scheduler's queues.
 *
 * <p>Ownership: the views and positions given to {@link #append} are borrowed for the call only and
 * must not be retained; the writer copies what it keeps. A unit returned by {@link #take} belongs
 * to the result's consumer; the writer keeps nothing of it.
 */
public interface ResultWriter extends AutoCloseable {

  /**
   * Appends {@code rows} rows, at most {@link #room()}: column {@code c}'s value of row {@code r}
   * is {@code columns[c]} at position {@code positions[groupOf[c]][r]}. Starts a new unit when none
   * is open.
   */
  void append(VectorView[] columns, int[] groupOf, int[][] positions, int rows);

  /** The most rows the next {@link #append} may take; positive unless {@link #full()}. */
  int room();

  /** Whether the current unit must be handed over before more rows are appended. */
  boolean full();

  /** The rows of the current unit; zero when none is open. */
  int rowCount();

  /**
   * Hands the current unit over; the next {@link #append} starts a new one.
   *
   * @throws IllegalStateException when no unit is open
   */
  ResultUnit take();

  /** Bytes appended since the writer opened, reported as the collector's copied bytes. */
  long copiedBytes();

  /** Releases a unit that was not taken and the writer's scratch; idempotent. */
  @Override
  void close();
}
