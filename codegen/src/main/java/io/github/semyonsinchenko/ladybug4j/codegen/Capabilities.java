package io.github.semyonsinchenko.ladybug4j.codegen;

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
      case LITERAL -> {
        return new Classification(NodeClass.SCALAR_BATCH, "constant slot");
      }
      case COLUMN -> {
        return node.domain() == StageIR.FLAT
            ? new Classification(NodeClass.SCALAR_BATCH, "flat input")
            : new Classification(NodeClass.SCALAR_LANE, "input buffer");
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
