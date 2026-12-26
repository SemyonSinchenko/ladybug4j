package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.processor.scan.PrimaryKeyScanNodeTable;
import java.util.List;

/**
 * Native {@code TableFunctionCall} of an in-query {@code CALL}: the source emitting the rows the
 * binder computed for a catalog table function, one value per output column at vector slot {@code
 * i} of its chunk, at most the chunk's capacity per batch. One worker claims the one morsel. Values
 * are {@code BOOL}, {@code INT32}, {@code INT64}, {@code UINT64}, {@code STRING} and {@code STRING}
 * lists.
 *
 * <p>Lifetime: immutable prototype ({@code IMMUTABLE_PLAN}); the rows are immutable bound values of
 * the plan, and every batch writes them into worker-owned vectors.
 */
public final class TableFunctionCall implements PhysicalOperator {

  private final int id;
  private final String functionName;
  private final int chunkPosition;
  private final List<VectorLayout> layouts;
  private final List<List<BoundValue>> rows;
  private final int hash;

  TableFunctionCall(
      int id,
      String functionName,
      int chunkPosition,
      List<VectorLayout> layouts,
      List<List<BoundValue>> rows) {
    this.id = id;
    this.functionName = functionName;
    this.chunkPosition = chunkPosition;
    this.layouts = List.copyOf(layouts);
    this.rows = List.copyOf(rows);
    this.hash = 31 * id + PhysicalOperatorType.TABLE_FUNCTION_CALL.stableCode();
  }

  @Override
  public int id() {
    return id;
  }

  @Override
  public PhysicalOperatorType type() {
    return PhysicalOperatorType.TABLE_FUNCTION_CALL;
  }

  @Override
  public List<PhysicalOperator> children() {
    return List.of();
  }

  @Override
  public boolean isSource() {
    return true;
  }

  @Override
  public boolean repeatableSource() {
    return true;
  }

  @Override
  public int maxParallelism(ExecutionOptions options) {
    return 1;
  }

  @Override
  public OperatorSharedState createSharedState(ExecutionContext context) {
    return new PrimaryKeyScanNodeTable.SingleMorsel();
  }

  @Override
  public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
    PrimaryKeyScanNodeTable.SingleMorsel morsel =
        (PrimaryKeyScanNodeTable.SingleMorsel) worker.execution().sharedState(id);
    DataChunk chunk = worker.chunk(chunkPosition);
    ValueVector[] vectors = VectorLayouts.install(chunk, layouts, worker);
    return new StreamingState(id, worker) {
      private boolean claimed;
      private int done;

      @Override
      public boolean next() {
        if (!claimed) {
          if (!morsel.claim()) {
            worker.morsels().sourceExhausted();
            return false;
          }
          claimed = true;
          profile.add(QueryProfile.Metric.MORSELS, operatorId, 1);
          worker.morsels().morselClaimed(operatorId, 0, rows.size(), null);
        }
        if (done == rows.size()) {
          worker.morsels().sourceExhausted();
          return false;
        }
        int take = Math.min(rows.size() - done, chunk.capacity());
        chunk.reset(take);
        for (int column = 0; column < vectors.length; column++) {
          write(vectors[column], column, done, take);
        }
        done += take;
        profile.add(QueryProfile.Metric.OUTPUT_ROWS, operatorId, take);
        profile.add(QueryProfile.Metric.SELECTED_ROWS, operatorId, take);
        return true;
      }
    };
  }

  /** Column {@code column} of rows {@code [from, from + count)} into {@code vector}. */
  private void write(ValueVector vector, int column, int from, int count) {
    int elements = 0;
    for (int i = 0; i < count; i++) {
      BoundValue value = rows.get(from + i).get(column);
      switch (value) {
        case BoundValue.NullValue _ -> {
          if (vector.layout().form() == VectorLayout.Form.UTF8) {
            vector.appendUtf8(i, new byte[0]);
          }
          vector.setNull(i);
        }
        case BoundValue.BooleanValue bool -> vector.setBoolean(i, bool.value());
        case BoundValue.IntegerValue integer -> {
          if (vector.layout().byteWidth() == Integer.BYTES) {
            vector.setInt(i, (int) integer.value());
          } else {
            vector.setLong(i, integer.value());
          }
        }
        case BoundValue.StringValue string -> {
          Utf8Constant text = string.value();
          vector.appendUtf8(i, text.bytes(), 0, text.length());
        }
        case BoundValue.StringListValue list -> {
          ValueVector child = vector.child(0);
          vector.ensureChildCapacity(0, elements + list.values().size());
          vector.setListOffset(i, elements);
          for (Utf8Constant text : list.values()) {
            child.appendUtf8(elements++, text.bytes(), 0, text.length());
          }
          vector.setListOffset(i + 1, elements);
        }
        case BoundValue.Int128Value _,
            BoundValue.Uint128Value _,
            BoundValue.DecimalValue _,
            BoundValue.DoubleValue _,
            BoundValue.FloatValue _,
            BoundValue.DateValue _,
            BoundValue.TimestampValue _,
            BoundValue.IntervalValue _,
            BoundValue.BlobValue _,
            BoundValue.UuidValue _,
            BoundValue.ListValue _ ->
            throw new IllegalStateException("table function value " + value);
      }
    }
    if (vector.layout().form() == VectorLayout.Form.LIST) {
      vector.child(0).setBaseAndCount(0, elements);
    }
  }

  @Override
  public String describe() {
    return "table function "
        + functionName
        + " rows="
        + rows.size()
        + " out=chunk "
        + chunkPosition;
  }

  @Override
  public int hashCode() {
    return hash;
  }

  @Override
  public boolean equals(Object other) {
    return this == other;
  }
}
