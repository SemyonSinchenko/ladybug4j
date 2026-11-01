package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code codegen} contract catalog: exactly one support entry for every public contract type of
 * this module, the {@code codegen.runtime} types generated classes link against included.
 */
public final class CodegenContracts {

  /** Typed, validated IR of one expression-stage region; immutable plan-stage state. */
  public static final SupportEntry STAGE_IR =
      implemented(
          "codegen",
          "StageIR",
          "LBJ-codegen-stage-ir",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "SSA nodes in scalar post-order with types, nullability, encoding, row domain, effects,"
              + " errors, source spans, last uses, actions, and typed constant slots; validated at"
              + " construction; filters, projections, comparisons, AND, IS_NOT_NULL, CONTAINS, and"
              + " TO_DATE");

  /** The ABI of generated stage classes. */
  public static final SupportEntry COMPILED_STAGE =
      implemented(
          "codegen",
          "CompiledStage",
          "LBJ-codegen-compiled-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one generated class per region shape evaluating a batch over a borrowed frame; Vector"
              + " API blocks and scalar islands, owning no state or buffer");

  /** The database's code generation backend. */
  public static final SupportEntry CODEGEN_BACKEND =
      implemented(
          "codegen",
          "CodegenBackend",
          "LBJ-codegen-backend",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "lowers mapped regions, compiles eligible ones with Janino through a bounded"
              + " single-flight cache, and falls back to scalar evaluators with a recorded reason;"
              + " interpreted execution is the default mode, and eager, tiered, and verified"
              + " compilation are opt-in");

  /** The code generation settings. */
  public static final SupportEntry CODEGEN_OPTIONS =
      implemented(
          "codegen",
          "CodegenOptions",
          "LBJ-codegen-options",
          Set.of(),
          "interpreted (default), eager, and tiered modes, cache capacity, source budget, compile"
              + " timeout, dense threshold, verification, and test fault injection");

  /** The code generation state of one prepared statement. */
  public static final SupportEntry STATEMENT_STAGES =
      implemented(
          "codegen",
          "StatementStages",
          "LBJ-codegen-statement-stages",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "per-region stage IR, classification, partition, compilation, one binding per execution,"
              + " and the code generation explain report");

  /** A verification-mode mismatch. */
  public static final SupportEntry CODEGEN_VERIFICATION_EXCEPTION =
      implemented(
          "codegen",
          "CodegenVerificationException",
          CodegenVerificationException.DIAGNOSTIC,
          Set.of(),
          "a generated stage and its scalar evaluators disagreed on a batch; names region and row");

  /** The per-worker frame of a generated stage. */
  public static final SupportEntry STAGE_FRAME =
      implemented(
          "codegen",
          "StageFrame",
          "LBJ-codegen-stage-frame",
          Set.of(StateOwnership.WORKER_LOCAL),
          "per-batch input segments, working masks, scratch, outputs, and step results, refreshed"
              + " without allocation");

  /** The typed constant slots of a stage instance. */
  public static final SupportEntry STAGE_CONSTANTS =
      implemented(
          "codegen",
          "StageConstants",
          "LBJ-codegen-stage-constants",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "literal values, UTF-8 constants, and source references; never in generated source");

  /** Precompiled Vector API and bit-word helpers. */
  public static final SupportEntry VECTOR_OPS =
      implemented(
          "codegen",
          "VectorOps",
          "LBJ-codegen-vector-ops",
          Set.of(),
          "unsigned comparison constants and little-endian value and bit-word access");

  /** Byte-string semantics of generated stages. */
  public static final SupportEntry STRING_OPS =
      implemented(
          "codegen",
          "StringOps",
          "LBJ-codegen-string-ops",
          Set.of(StateOwnership.WORKER_LOCAL),
          "stage-08 equality, containment, and ordering with the StringKernelPolicy per batch");

  /** String-to-date conversion of generated stages. */
  public static final SupportEntry DATE_OPS =
      implemented(
          "codegen",
          "DateOps",
          "LBJ-codegen-date-ops",
          Set.of(),
          "DateParser conversion raising the scalar engine's exception on failure");

  private CodegenContracts() {}

  /** Every {@code codegen} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        STAGE_IR,
        COMPILED_STAGE,
        CODEGEN_BACKEND,
        CODEGEN_OPTIONS,
        STATEMENT_STAGES,
        CODEGEN_VERIFICATION_EXCEPTION,
        STAGE_FRAME,
        STAGE_CONSTANTS,
        VECTOR_OPS,
        STRING_OPS,
        DATE_OPS);
  }
}
