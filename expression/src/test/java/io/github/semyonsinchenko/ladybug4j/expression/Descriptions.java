package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import java.util.ArrayList;
import java.util.List;

/** Test builders of expression descriptions over the built-in function registry. */
final class Descriptions {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private Descriptions() {}

  static SourceRef source(String text) {
    return new SourceRef(0, text.length(), 1, 0, text);
  }

  static ExpressionDescription.Reference ref(LogicalTypeId type, int chunk, int slot) {
    return new ExpressionDescription.Reference(
        type, new DataPos(chunk, slot), source("c" + chunk + "." + slot));
  }

  static ExpressionDescription.Literal literal(LogicalTypeId type, Object value) {
    return new ExpressionDescription.Literal(type, value, source(String.valueOf(value)));
  }

  static ExpressionDescription.Literal string(String value) {
    return new ExpressionDescription.Literal(
        LogicalTypeId.STRING, new Utf8ConstantPool().encode(value), source(value));
  }

  /** A call of the built-in {@code name} resolved by its children's types. */
  static ExpressionDescription.Function call(String name, ExpressionDescription... children) {
    List<LogicalTypeId> types = new ArrayList<>();
    StringBuilder text = new StringBuilder(name).append('(');
    for (int i = 0; i < children.length; i++) {
      types.add(children[i].type());
      text.append(i == 0 ? "" : ",").append(children[i].source().renderedText());
    }
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(types);
    return new ExpressionDescription.Function(
        overload,
        KernelDescriptors.forOverload(overload).orElseThrow(),
        List.of(children),
        overload.returnType(),
        source(text.append(')').toString()));
  }
}
