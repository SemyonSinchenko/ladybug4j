package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * A test fixture that reads a forward-only result to its end and keeps its rows as Java values, so
 * tests can read rows at random. It copies every value on purpose and is test-only.
 */
public final class QueryResults {

  private QueryResults() {}

  /**
   * Drains {@code result} batch by batch, copying every value, then closes every batch and the
   * result; on failure the result is closed and the failure rethrown.
   */
  public static Rows materialize(QueryResult result) {
    List<Object[]> rows = new ArrayList<>();
    List<Integer> batchSizes = new ArrayList<>();
    try (result) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          batchSizes.add(batch.rowCount());
          for (int row = 0; row < batch.rowCount(); row++) {
            Object[] values = new Object[batch.columnCount()];
            for (int c = 0; c < values.length; c++) {
              values[c] = value(batch, row, c);
            }
            rows.add(values);
          }
        }
      }
      List<String> names = new ArrayList<>();
      List<LogicalTypeId> types = new ArrayList<>();
      for (int c = 0; c < result.columnCount(); c++) {
        names.add(result.columnName(c));
        types.add(result.columnType(c));
      }
      return new Rows(
          rows,
          List.copyOf(batchSizes),
          names,
          types,
          result.executionId(),
          result.profile(),
          result.renderProfile());
    }
  }

  private static Object value(ResultBatch batch, int row, int column) {
    if (batch.isNull(row, column)) {
      return null;
    }
    return switch (batch.columnType(column)) {
      case LIST, ARRAY, STRUCT, MAP, UNION, NODE, REL ->
          NestedTestValues.read(batch.nestedView(column), row);
      case BOOL -> batch.getBoolean(row, column);
      case STRING -> batch.getString(row, column);
      case INTERNAL_ID -> batch.getInternalId(row, column);
      case DOUBLE, FLOAT -> batch.getDouble(row, column);
      case INT128, UINT128, INTERVAL -> batch.getBigInteger(row, column);
      case DECIMAL -> batch.getBigDecimal(row, column);
      default -> batch.getLong(row, column);
    };
  }

  /** The rows of a drained result as Java values, with its columns and profile. */
  public record Rows(
      List<Object[]> rows,
      List<Integer> batchSizes,
      List<String> names,
      List<LogicalTypeId> types,
      long executionId,
      QueryProfile profile,
      String renderProfile)
      implements AutoCloseable {

    public long rowCount() {
      return rows.size();
    }

    public int columnCount() {
      return names.size();
    }

    public String columnName(int column) {
      return names.get(column);
    }

    public LogicalTypeId columnType(int column) {
      return types.get(column);
    }

    public boolean isNull(long row, int column) {
      return rows.get((int) row)[column] == null;
    }

    public long getLong(long row, int column) {
      Object value = rows.get((int) row)[column];
      return value instanceof Boolean flag ? (flag ? 1 : 0) : (Long) value;
    }

    public double getDouble(long row, int column) {
      return (Double) rows.get((int) row)[column];
    }

    public boolean getBoolean(long row, int column) {
      return (Boolean) rows.get((int) row)[column];
    }

    public String getString(long row, int column) {
      return (String) rows.get((int) row)[column];
    }

    public InternalId getInternalId(long row, int column) {
      return (InternalId) rows.get((int) row)[column];
    }

    public BigInteger getBigInteger(long row, int column) {
      return (BigInteger) rows.get((int) row)[column];
    }

    /** Nothing to release: the result and its batches closed when it was drained. */
    @Override
    public void close() {}
  }
}
