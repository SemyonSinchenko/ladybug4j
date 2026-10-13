package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code codegen} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class CodegenContracts {

  /** Typed, validated IR of one evaluator chain; immutable plan-stage state. */
  public static final SupportEntry STAGE_IR =
      placeholder(
          "codegen", "StageIR", "LBJ-codegen-stage-ir", Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Compiled evaluator-chain backend borrowing the single runtime hierarchy. */
  public static final SupportEntry COMPILED_STAGE =
      placeholder(
          "codegen",
          "CompiledStage",
          "LBJ-codegen-compiled-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  private CodegenContracts() {}

  /** Every {@code codegen} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(STAGE_IR, COMPILED_STAGE);
  }
}
