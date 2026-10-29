package io.github.semyonsinchenko.ladybug4j.main.client;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A small immutable table of named, typed columns that a {@link ClientSession} method returns:
 * catalog, completions, explain, profile, and memory status. All columns have the same row count.
 *
 * <p>These tables are diagnostics-sized, never data-sized, so a heap representation is acceptable
 * at the client boundary. Every array is copied on the way in and on the way out.
 */
public record ClientTable(List<Column> columns) {

  /** The value type of a column. */
  public enum ColumnType {
    /** {@code String[]} values; a cell may be null. */
    STRING,
    /** {@code long[]} values. */
    INT64,
    /** {@code boolean[]} values. */
    BOOL
  }

  /**
   * @throws IllegalArgumentException if a column name repeats or the columns differ in length
   */
  public ClientTable {
    columns = List.copyOf(columns);
    Set<String> names = new HashSet<>();
    for (Column column : columns) {
      if (!names.add(column.name())) {
        throw new IllegalArgumentException("duplicate column " + column.name());
      }
      if (column.rowCount() != columns.getFirst().rowCount()) {
        throw new IllegalArgumentException(
            "column "
                + column.name()
                + " has "
                + column.rowCount()
                + " rows, column "
                + columns.getFirst().name()
                + " has "
                + columns.getFirst().rowCount());
      }
    }
  }

  /** The number of rows; zero for a table without columns. */
  public int rowCount() {
    return columns.isEmpty() ? 0 : columns.getFirst().rowCount();
  }

  /** The column named {@code name}. */
  public Column column(String name) {
    for (Column column : columns) {
      if (column.name().equals(name)) {
        return column;
      }
    }
    throw new IllegalArgumentException("no column " + name);
  }

  /**
   * One column: its name, its type, and its values, a {@code String[]}, {@code long[]}, or {@code
   * boolean[]} matching the type.
   */
  public record Column(String name, ColumnType type, Object values) {

    /**
     * @throws IllegalArgumentException if the values array does not match the type
     */
    public Column {
      if (name == null || name.isEmpty()) {
        throw new IllegalArgumentException("column name");
      }
      values = copy(type, values);
    }

    /** A {@code STRING} column; cells may be null. */
    public static Column strings(String name, String[] values) {
      return new Column(name, ColumnType.STRING, values);
    }

    /** An {@code INT64} column. */
    public static Column int64s(String name, long[] values) {
      return new Column(name, ColumnType.INT64, values);
    }

    /** A {@code BOOL} column. */
    public static Column bools(String name, boolean[] values) {
      return new Column(name, ColumnType.BOOL, values);
    }

    /** A copy of the values array. */
    @Override
    public Object values() {
      return copy(type, values);
    }

    /** The number of cells. */
    public int rowCount() {
      return switch (type) {
        case STRING -> ((String[]) values).length;
        case INT64 -> ((long[]) values).length;
        case BOOL -> ((boolean[]) values).length;
      };
    }

    /** The {@code STRING} cell of {@code row}, possibly null. */
    public String string(int row) {
      return ((String[]) require(ColumnType.STRING))[row];
    }

    /** The {@code INT64} cell of {@code row}. */
    public long int64(int row) {
      return ((long[]) require(ColumnType.INT64))[row];
    }

    /** The {@code BOOL} cell of {@code row}. */
    public boolean bool(int row) {
      return ((boolean[]) require(ColumnType.BOOL))[row];
    }

    private Object require(ColumnType expected) {
      if (type != expected) {
        throw new IllegalStateException("column " + name + " is " + type + ", not " + expected);
      }
      return values;
    }

    private static Object copy(ColumnType type, Object values) {
      if (type == null) {
        throw new IllegalArgumentException("column type");
      }
      return switch (type) {
        case STRING -> {
          if (!(values instanceof String[] strings)) {
            throw new IllegalArgumentException("STRING column needs String[] values");
          }
          yield strings.clone();
        }
        case INT64 -> {
          if (!(values instanceof long[] longs)) {
            throw new IllegalArgumentException("INT64 column needs long[] values");
          }
          yield longs.clone();
        }
        case BOOL -> {
          if (!(values instanceof boolean[] bools)) {
            throw new IllegalArgumentException("BOOL column needs boolean[] values");
          }
          yield bools.clone();
        }
      };
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Column column
          && name.equals(column.name)
          && type == column.type
          && Arrays.deepEquals(new Object[] {values}, new Object[] {column.values});
    }

    @Override
    public int hashCode() {
      return 31 * (31 * name.hashCode() + type.hashCode())
          + Arrays.deepHashCode(new Object[] {values});
    }
  }
}
