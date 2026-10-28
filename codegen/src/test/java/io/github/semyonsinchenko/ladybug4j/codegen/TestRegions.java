package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Hand-built expression-stage regions for codegen unit tests. */
final class TestRegions {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final Utf8ConstantPool STRINGS = new Utf8ConstantPool();

  private TestRegions() {}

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
    return literal(LogicalTypeId.STRING, utf8(value));
  }

  static Utf8Constant utf8(String value) {
    return STRINGS.encode(value);
  }

  static ExpressionDescription.Function call(String name, ExpressionDescription... children) {
    List<LogicalTypeId> types = new ArrayList<>();
    for (ExpressionDescription child : children) {
      types.add(child.type());
    }
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(types);
    return new ExpressionDescription.Function(
        overload,
        KernelDescriptors.forOverload(overload).orElseThrow(),
        List.of(children),
        overload.returnType(),
        source(name));
  }

  static ExpressionStageRegion.FilterStep filter(
      int operatorId, ExpressionDescription predicate, int rowDomain) {
    return new ExpressionStageRegion.FilterStep(operatorId, predicate, rowDomain, List.of(0));
  }

  static ExpressionStageRegion.ProjectionStep projection(
      int operatorId, ExpressionStageRegion.Computed... computed) {
    return new ExpressionStageRegion.ProjectionStep(
        operatorId, List.of(computed), List.of(), List.of(0));
  }

  static ExpressionStageRegion.Computed computed(
      ExpressionDescription description, int chunk, int slot, boolean flat) {
    return new ExpressionStageRegion.Computed(description, new DataPos(chunk, slot), flat);
  }

  /** A region of {@code steps}; chunk positions in {@code flatChunks} are flat. */
  static ExpressionStageRegion region(
      Set<Integer> flatChunks, ExpressionStageRegion.Step... steps) {
    List<Integer> ids = new ArrayList<>();
    for (ExpressionStageRegion.Step step : steps) {
      ids.add(step.operatorId());
    }
    return new ExpressionStageRegion(ids, List.of(), List.of(), List.of(steps), flatChunks);
  }

  static ExpressionStageRegion region(ExpressionStageRegion.Step... steps) {
    return region(Set.of(), steps);
  }
}
