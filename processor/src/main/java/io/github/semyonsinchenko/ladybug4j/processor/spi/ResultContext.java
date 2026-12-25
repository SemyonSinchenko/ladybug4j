package io.github.semyonsinchenko.ladybug4j.processor.spi;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.List;

/** What a result writer may know and use: the result's columns, its batch size and its memory. */
public interface ResultContext {

  /** The result's column names, in output order. */
  List<String> columnNames();

  /** The result's column types, in output order. */
  List<LogicalType> columnTypes();

  /** The execution's vector capacity: the most rows one {@link ResultWriter#append} block holds. */
  int vectorCapacity();

  /**
   * Reserves {@code bytes} of the result's memory for a unit's output. The lease keeps the result's
   * memory open until it closes, so a unit that owns its leases stays valid after the stream and
   * the database closed.
   *
   * @throws RuntimeException the engine's memory-limit failure when the bytes do not fit
   */
  ResultLease lease(long bytes);
}
