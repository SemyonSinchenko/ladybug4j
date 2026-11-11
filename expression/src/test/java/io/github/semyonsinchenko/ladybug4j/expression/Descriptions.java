package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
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

  /** A reference of a complete type, such as a {@code DECIMAL(p, s)}. */
  static ExpressionDescription.Reference ref(LogicalType type, int chunk, int slot) {
    return new ExpressionDescription.Reference(
        type, new DataPos(chunk, slot), source("c" + chunk + "." + slot));
  }

  /**
   * A call of the built-in {@code name} resolved by its operands' type IDs, with an explicit result
   * type and the kernel the physical mapper chooses (change 123).
   */
  static ExpressionDescription call(
      String name, LogicalType result, ExpressionDescription... operands) {
    List<LogicalTypeId> ids = new ArrayList<>();
    for (ExpressionDescription operand : operands) {
      ids.add(operand.logicalType().id());
    }
    return function(REGISTRY.lookup(name).orElseThrow().matchScalar(ids), result, operands);
  }

  /**
   * The binder's {@code CAST} of {@code operand} to {@code target}: the overload of the two type
   * IDs with the kernel the physical mapper chooses; {@code operand} itself when it already has the
   * type, as the binder drops such a cast.
   */
  static ExpressionDescription cast(ExpressionDescription operand, LogicalType target) {
    if (operand.logicalType().equals(target)) {
      return operand;
    }
    FunctionOverload overload =
        REGISTRY.lookup("CAST").orElseThrow().overloads().stream()
            .filter(
                o ->
                    o.parameterTypes().equals(List.of(operand.logicalType().id()))
                        && o.returnType() == target.id())
            .findFirst()
            .orElseThrow(() -> new AssertionError("no CAST " + operand.logicalType() + target));
    return function(overload, target, operand);
  }

  /** A function description with the kernel the physical mapper chooses for its logical types. */
  static ExpressionDescription function(
      FunctionOverload overload, LogicalType result, ExpressionDescription... operands) {
    List<LogicalType> types = new ArrayList<>();
    StringBuilder text = new StringBuilder(overload.name()).append('(');
    for (int i = 0; i < operands.length; i++) {
      types.add(operands[i].logicalType());
      text.append(i == 0 ? "" : ",").append(operands[i].source().renderedText());
    }
    KernelDescriptor kernel =
        KernelDescriptors.forTypes(overload.scalarImplementation(), types, result)
            .orElseThrow(() -> new AssertionError("no kernel for " + overload + " " + types));
    return new ExpressionDescription.Function(
        overload, kernel, List.of(operands), result, source(text.append(')').toString()));
  }
}
