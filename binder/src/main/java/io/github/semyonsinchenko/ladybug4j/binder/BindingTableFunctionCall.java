package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;

/**
 * The binder's {@link TableFunctionCall}: it also carries the call's source span and binding state,
 * which the built-in catalog functions use for native's messages.
 */
record BindingTableFunctionCall(
    BindingState state, String typedName, List<BoundExpression> arguments, SourceSpan span)
    implements TableFunctionCall {

  @Override
  public BoundValue constant(int index) {
    return TableFunctionBinder.constant(arguments.get(index));
  }

  @Override
  public Catalog catalog() {
    return state.catalog;
  }

  @Override
  public BoundValue text(String text) {
    return new BoundValue.StringValue(state.constants.encode(text));
  }
}
