package io.github.semyonsinchenko.ladybug4j.binder.spi;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.List;

/**
 * A table function that {@code CALL} binds by name: its whole table is computed at binding from its
 * constant arguments and the catalog snapshot, as native's catalog functions ({@code SHOW_TABLES},
 * {@code TABLE_INFO} and the others) are; the built-in ones implement this interface too.
 *
 * <p>A function rejects arguments it does not take by throwing {@link IllegalArgumentException},
 * which fails binding with a binder error naming the function. It must not keep the call.
 */
public interface TableFunction {

  /** The name {@code CALL} uses, matched case-insensitively. */
  String name();

  /** The table of one call. */
  Table call(TableFunctionCall call);

  /**
   * A table: column names and types, and rows of values of those types (a {@code STRING} made by
   * {@link TableFunctionCall#text}).
   */
  record Table(List<String> names, List<LogicalType> types, List<List<BoundValue>> rows) {

    /**
     * @throws IllegalArgumentException when names and types differ in number, a name repeats, or a
     *     row has another width
     */
    public Table {
      names = List.copyOf(names);
      types = List.copyOf(types);
      rows = List.copyOf(rows);
      if (names.size() != types.size()) {
        throw new IllegalArgumentException(names.size() + " names for " + types.size() + " types");
      }
      if (names.stream().distinct().count() != names.size()) {
        throw new IllegalArgumentException("repeated column name in " + names);
      }
      for (List<BoundValue> row : rows) {
        if (row.size() != names.size()) {
          throw new IllegalArgumentException(
              "a row of " + row.size() + " values for " + names.size() + " columns");
        }
      }
    }
  }
}
