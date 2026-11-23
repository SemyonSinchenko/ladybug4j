package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.SideEffect;
import java.util.List;

/**
 * Classifies stage IR nodes as exactly one of {@link NodeClass#SCALAR_LANE}, {@link
 * NodeClass#SCALAR_BATCH}, {@link NodeClass#SIDE_EFFECT}, or {@link NodeClass#UNSUPPORTED}. The
 * class is a deterministic function of the operation, the descriptor's fusion facts, and flatness:
 * an unflat node with a fusable definition is {@code SCALAR_LANE}, a flat one {@code SCALAR_BATCH};
 * a node without a definition or with a recorded reason is {@code UNSUPPORTED}, and the reason is
 * recorded for explain and the profile.
 */
final class Capabilities {

  /** One node's class and the reason it was chosen, for explain. */
  record Classification(NodeClass nodeClass, String reason) {}

  private Capabilities() {}

  /** Classifies every node of {@code ir}. */
  static List<Classification> classify(StageIR ir) {
    return ir.nodes().stream().map(node -> classify(ir, node)).toList();
  }

  /**
   * A CASE with a fixed-width result is fused: as a branch-free select when no branch node can
   * fail, else as guarded per-row branches. A fallible flat node in a branch after the first WHEN
   * would run once per batch, outside the rows of its branch, so such a CASE stays scalar; the
   * first WHEN runs over every row of the CASE, so its flat nodes may fail.
   */
  private static Classification caseClass(StageIR ir, StageIR.Node node) {
    PhysicalTypeId type = node.physicalType();
    if (type == PhysicalTypeId.INTERNAL_ID) {
      return new Classification(
          NodeClass.UNSUPPORTED,
          "CASE result is an internal ID, which generated stages do not write");
    }
    // Change 123, design D6: a CASE selects one local per value, so a two-word result stays scalar.
    if (type == PhysicalTypeId.INT128 || type == PhysicalTypeId.UINT128) {
      return new Classification(NodeClass.UNSUPPORTED, "CASE result is a 128-bit value");
    }
    if (type == PhysicalTypeId.INTERVAL) {
      return new Classification(NodeClass.UNSUPPORTED, "CASE result is an INTERVAL value");
    }
    if (type != PhysicalTypeId.BOOL && !GeneratedRegionStage.isFixedWidthValue(type)) {
      return new Classification(NodeClass.UNSUPPORTED, "CASE result is not fixed-width");
    }
    boolean guarded = false;
    for (int branch = 0; branch < node.inputs().size(); branch++) {
      for (int member : ir.caseBranch(node, branch)) {
        StageIR.Node inner = ir.nodes().get(member);
        if (branch > 0 && inner.fallible() && inner.domain() == StageIR.FLAT) {
          return new Classification(
              NodeClass.UNSUPPORTED, "CASE branch can fail outside the rows it produces");
        }
        guarded |= inner.fallible();
      }
    }
    if (node.domain() == StageIR.FLAT) {
      return new Classification(NodeClass.SCALAR_BATCH, "flat CASE select, once per batch");
    }
    return new Classification(
        NodeClass.SCALAR_LANE,
        guarded ? "guarded CASE branches per selected row" : "branch-free CASE select per row");
  }

  static Classification classify(StageIR ir, StageIR.Node node) {
    switch (node.op()) {
      case UNSUPPORTED -> {
        // A list kernel keeps its descriptor and reports the boundary it names.
        return new Classification(
            NodeClass.UNSUPPORTED,
            node.kernel() != null && !node.kernel().unfusableReason().isEmpty()
                ? node.kernel().unfusableReason()
                : "placeholder expression family or literal type");
      }
      case LITERAL, PARAMETER -> {
        return new Classification(NodeClass.SCALAR_BATCH, "constant slot");
      }
      case COLUMN -> {
        return node.domain() == StageIR.FLAT
            ? new Classification(NodeClass.SCALAR_BATCH, "flat input")
            : new Classification(NodeClass.SCALAR_LANE, "input buffer");
      }
      case CASE -> {
        return caseClass(ir, node);
      }
      case CALL -> {}
    }
    if (node.sideEffect() != SideEffect.NONE) {
      return new Classification(NodeClass.SIDE_EFFECT, "side effect " + node.sideEffect());
    }
    KernelMethod definition = node.kernel().definition();
    if (definition.isNone()) {
      return new Classification(NodeClass.UNSUPPORTED, "no kernel definition");
    }
    if (!node.kernel().unfusableReason().isEmpty()) {
      return new Classification(NodeClass.UNSUPPORTED, node.kernel().unfusableReason());
    }
    if (node.domain() == StageIR.FLAT) {
      return new Classification(NodeClass.SCALAR_BATCH, "flat inputs, once per batch");
    }
    return new Classification(
        NodeClass.SCALAR_LANE, "inlined " + node.kernel().implementation() + " per selected row");
  }
}
