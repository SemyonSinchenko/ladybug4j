package io.github.semyonsinchenko.ladybug4j.processor.spi;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.List;

/**
 * An output format of query results: the root result collector expands every result row through one
 * writer per worker and hands the writers' units to the result's consumer.
 *
 * <p>Registration: explicitly through the database options, or by {@code ServiceLoader} when plugin
 * discovery is on. The built-in Arrow format, named {@code arrow}, is registered first through the
 * same registry and is every connection's default.
 *
 * <p>Threading: {@link #open} is called once per worker of a result-producing pipeline, possibly
 * from several threads at once, so an implementation keeps no per-execution state of its own.
 */
public interface ResultFormat {

  /** The format's name, unique in a database: what a connection selects it by. */
  String name();

  /**
   * Checks, before anything runs, that this format can write every result column: called when a
   * statement is prepared under the format, and again when an execution writes in it, so a column
   * the format cannot write fails before the query starts rather than from a writer.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException with the
   *     format's stable diagnostic, naming the first column it cannot write
   */
  void check(List<String> columnNames, List<LogicalType> columnTypes);

  /**
   * One worker's writer of one execution, over the result's columns and memory in {@code context}.
   * The writer is used by one thread at a time and closed by the collector.
   */
  ResultWriter open(ResultContext context);
}
