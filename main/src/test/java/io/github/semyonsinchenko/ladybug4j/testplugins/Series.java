package io.github.semyonsinchenko.ladybug4j.testplugins;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.ArrayList;
import java.util.List;

/**
 * A test table function: {@code name(start, end)} over two integer constants yields the column
 * {@code value} with every {@code INT64} from {@code start} to {@code end} and the column {@code
 * label} with its decimal text.
 */
public record Series(String name) implements TableFunction {

  @Override
  public Table call(TableFunctionCall call) {
    if (call.arguments().size() != 2
        || !(call.constant(0) instanceof BoundValue.IntegerValue start)
        || !(call.constant(1) instanceof BoundValue.IntegerValue end)) {
      throw new IllegalArgumentException("takes two integer constants");
    }
    List<List<BoundValue>> rows = new ArrayList<>();
    for (long value = start.value(); value <= end.value(); value++) {
      rows.add(
          List.of(
              new BoundValue.IntegerValue(LogicalTypeId.INT64, value),
              call.text(Long.toString(value))));
    }
    return new Table(
        List.of("value", "label"),
        List.of(LogicalType.of(LogicalTypeId.INT64), LogicalType.STRING),
        rows);
  }
}
