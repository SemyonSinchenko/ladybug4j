package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.SideEffect;
import java.util.List;

/**
 * Classifies stage IR nodes: one deterministic switch over the operation, the physical input types,
 * flatness, and the species policy (design D3).
 *
 * <table>
 *   <caption>Classes</caption>
 *   <tr><th>Node</th><th>Class</th></tr>
 *   <tr><td>comparison on unflat {@code INT64}/{@code INT32}/{@code INTERNAL_ID}</td>
 *       <td>{@code VECTOR_MASKED}, or {@code SCALAR_LANE} without a species</td></tr>
 *   <tr><td>comparison on unflat {@code BOOL}</td><td>{@code VECTOR_MASKED} (word lanes)</td></tr>
 *   <tr><td>{@code AND}, {@code IS_NOT_NULL} on unflat inputs</td><td>{@code VECTOR_DENSE}</td></tr>
 *   <tr><td>{@code STRING} comparisons, {@code CONTAINS}, unflat {@code TO_DATE}</td>
 *       <td>{@code SCALAR_LANE}</td></tr>
 *   <tr><td>any call whose inputs are all flat</td><td>{@code SCALAR_BATCH}</td></tr>
 *   <tr><td>a side effect</td><td>{@code SIDE_EFFECT}</td></tr>
 *   <tr><td>a placeholder, an unknown implementation, or a type without a template</td>
 *       <td>{@code UNSUPPORTED}</td></tr>
 * </table>
 */
final class Capabilities {

  /** One node's class and the reason it was chosen, for explain. */
  record Classification(NodeClass nodeClass, String reason) {}

  private Capabilities() {}

  /** Classifies every node of {@code ir}. */
  static List<Classification> classify(StageIR ir, SpeciesPolicy policy) {
    return ir.nodes().stream().map(node -> classify(ir, node, policy)).toList();
  }

  static Classification classify(StageIR ir, StageIR.Node node, SpeciesPolicy policy) {
    switch (node.op()) {
      case UNSUPPORTED -> {
        return new Classification(
            NodeClass.UNSUPPORTED, "placeholder expression family or literal type");
      }
      case LITERAL -> {
        return new Classification(NodeClass.SCALAR_BATCH, "constant slot");
      }
      case COLUMN -> {
        return node.domain() == StageIR.FLAT
            ? new Classification(NodeClass.SCALAR_BATCH, "flat input")
            : new Classification(NodeClass.VECTOR_DENSE, "input buffer");
      }
      case CALL -> {}
    }
    if (node.sideEffect() != SideEffect.NONE) {
      return new Classification(NodeClass.SIDE_EFFECT, "side effect " + node.sideEffect());
    }
    PhysicalTypeId input =
        node.inputs().isEmpty()
            ? PhysicalTypeId.ANY
            : ir.nodes().get(node.inputs().getFirst()).physicalType();
    boolean flat = node.domain() == StageIR.FLAT;
    return switch (node.kernel().implementation()) {
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          comparison(ir, node, input, flat, policy);
      case AND, IS_NOT_NULL ->
          flat
              ? batch()
              : new Classification(NodeClass.VECTOR_DENSE, "64-row validity and value words");
      case CONTAINS ->
          flat
              ? batch()
              : new Classification(
                  NodeClass.SCALAR_LANE,
                  constantOperand(ir, node, 1)
                      ? "string template: containment of a constant"
                      : "string containment per row");
      case TO_DATE ->
          flat ? batch() : new Classification(NodeClass.SCALAR_LANE, "fallible conversion per row");
      case COUNT, SUM, AVG, MIN, MAX, UNIMPLEMENTED ->
          new Classification(
              NodeClass.UNSUPPORTED, "no template for " + node.kernel().implementation());
    };
  }

  private static Classification comparison(
      StageIR ir, StageIR.Node node, PhysicalTypeId type, boolean flat, SpeciesPolicy policy) {
    return switch (type) {
      case INT64, INT32, INTERNAL_ID -> {
        if (flat) {
          yield batch();
        }
        if (!policy.supports(type)) {
          yield new Classification(
              NodeClass.SCALAR_LANE, "species policy has no vector support for " + type + " lanes");
        }
        yield new Classification(NodeClass.VECTOR_MASKED, type + " lanes, masked tail");
      }
      case BOOL -> {
        yield flat ? batch() : new Classification(NodeClass.VECTOR_MASKED, "64-row value words");
      }
      case STRING -> {
        if (flat) {
          yield batch();
        }
        boolean equality =
            switch (node.kernel().implementation()) {
              case EQUALS, NOT_EQUALS -> true;
              case UNIMPLEMENTED,
                  LESS_THAN,
                  LESS_THAN_EQUALS,
                  GREATER_THAN,
                  GREATER_THAN_EQUALS,
                  AND,
                  IS_NOT_NULL,
                  CONTAINS,
                  TO_DATE,
                  COUNT,
                  SUM,
                  AVG,
                  MIN,
                  MAX ->
                  false;
            };
        boolean constant = constantOperand(ir, node, 0) || constantOperand(ir, node, 1);
        yield new Classification(
            NodeClass.SCALAR_LANE,
            equality && constant
                ? "string template: length prefilter and byte equality"
                : "string byte ordering per row");
      }
      case ANY,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER -> {
        yield new Classification(
            NodeClass.UNSUPPORTED, "no template for the physical encoding " + type);
      }
    };
  }

  private static boolean constantOperand(StageIR ir, StageIR.Node node, int input) {
    return ir.nodes().get(node.inputs().get(input)).domain() == StageIR.FLAT;
  }

  private static Classification batch() {
    return new Classification(NodeClass.SCALAR_BATCH, "flat inputs, once per batch");
  }
}
