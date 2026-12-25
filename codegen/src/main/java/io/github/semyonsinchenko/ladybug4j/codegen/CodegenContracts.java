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
              + " construction; filters, projections, comparisons, AND, OR, NOT, IS_NULL,"
              + " IS_NOT_NULL, CONTAINS, TO_DATE, checked + - * / %, NEGATE and casts of every"
              + " integer width written at their physical width, INT128 and UINT128 values as two"
              + " 64-bit words, DECIMAL kernels with their precision bound and rescaling factor as"
              + " stage constants, and fixed-width CASE nodes over"
              + " branches in CASE order,"
              + " fused as branch-free selects or guarded per-row branches");

  /** The ABI of generated stage classes. */
  public static final SupportEntry COMPILED_STAGE =
      implemented(
          "codegen",
          "CompiledStage",
          "LBJ-codegen-compiled-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one generated class per region shape evaluating a batch over a borrowed frame; plain"
              + " Java row loops calling the kernel definition methods, owning no state or buffer");

  /** The generated operator stage class ABI. */
  public static final SupportEntry COMPILED_OPERATOR_STAGE =
      implemented(
          "codegen",
          "CompiledOperatorStage",
          "LBJ-codegen-compiled-operator-stage",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one generated class per operator key schema running a phase of a hash, aggregate or"
              + " top-k operator over a borrowed frame; calls the definition methods, owns no"
              + " state");

  /** The database's code generation backend. */
  public static final SupportEntry CODEGEN_BACKEND =
      implemented(
          "codegen",
          "CodegenBackend",
          "LBJ-codegen-backend",
          Set.of(StateOwnership.EXECUTION_GLOBAL),
          "the kernel emitter's database backend: lowers mapped regions, emits plain Java fused"
              + " stages as bytecode through the JDK ClassFile API, calling the kernel definition"
              + " methods, defines eligible ones as hidden classes without a loader of their own"
              + " through a bounded single-flight cache, and falls back to the build-time kernels"
              + " with a recorded reason; interpreted execution is the default mode, and eager,"
              + " tiered, adaptive, and verified compilation are opt-in. Adaptive mode owns one"
              + " bounded background compile service per database");

  /** The code generation settings. */
  public static final SupportEntry CODEGEN_OPTIONS =
      implemented(
          "codegen",
          "CodegenOptions",
          "LBJ-codegen-options",
          Set.of(),
          "interpreted (default), eager, tiered, and adaptive modes, cache capacity, bytecode"
              + " budget, compile timeout, the adaptive batch threshold, compile worker count and"
              + " queue capacity, verification, and test fault injection");

  /** The code generation state of one prepared statement. */
  public static final SupportEntry STATEMENT_STAGES =
      implemented(
          "codegen",
          "StatementStages",
          "LBJ-codegen-statement-stages",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "per-region stage IR, classification, partition, compilation, one binding per execution"
              + " (per worker and morsel in adaptive mode, where the binding is published through"
              + " the shared compile service), and the code generation explain report");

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
          "per-batch input segments, working masks, scratch, outputs, step results, the reused"
              + " error sink, and the deferred first-error rows and failures, refreshed without"
              + " allocation");

  /** The per-worker frame of a generated operator stage. */
  public static final SupportEntry OPERATOR_FRAME =
      implemented(
          "codegen",
          "OperatorFrame",
          "LBJ-codegen-operator-frame",
          Set.of(StateOwnership.WORKER_LOCAL),
          "per-batch key segments, tuple rows and the hash output of a generated operator stage,"
              + " refreshed from the operator's views without allocation");

  /** Byte-offset state loads and stores of generated aggregate updates. */
  public static final SupportEntry STATE_OPS =
      implemented(
          "codegen",
          "StateOps",
          "LBJ-codegen-state-ops",
          Set.of(),
          "little-endian loads and stores at byte offsets of an aggregate state area and its seen"
              + " bits, the operand access of generated aggregate updates");

  /** Big-endian loads and stores of order-key records for generated top-k stages. */
  public static final SupportEntry ORDER_KEY_OPS =
      implemented(
          "codegen",
          "OrderKeyOps",
          "LBJ-codegen-order-key-ops",
          Set.of(),
          "big-endian loads and stores of order-key records at byte offsets, the byte movement of"
              + " generated top-k stages");

  /** The typed constant slots of a stage instance. */
  public static final SupportEntry STAGE_CONSTANTS =
      implemented(
          "codegen",
          "StageConstants",
          "LBJ-codegen-stage-constants",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "literal values, UTF-8 constants, and source references; never in generated classes");

  /** Precompiled little-endian, bit, and checked UTF-8 helpers. */
  public static final SupportEntry VECTOR_OPS =
      implemented(
          "codegen",
          "VectorOps",
          "LBJ-codegen-vector-ops",
          Set.of(),
          "little-endian value and bit-word access plus checked UTF-8 start and length reads");

  /** The compare-to-bitmask flavor of compiled filter stages. */
  public static final SupportEntry VECTOR_FLAVORS =
      implemented(
          "codegen",
          "VectorFlavors",
          "LBJ-codegen-vector-flavors",
          Set.of(),
          "Vector API comparison of one whole 64-row word of a 32- or 64-bit column with a"
              + " constant, called by compiled filter stages on ALL selections; stages compile"
              + " without it when the Vector API module is absent");

  private CodegenContracts() {}

  /** Every {@code codegen} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        STAGE_IR,
        COMPILED_STAGE,
        COMPILED_OPERATOR_STAGE,
        CODEGEN_BACKEND,
        CODEGEN_OPTIONS,
        STATEMENT_STAGES,
        CODEGEN_VERIFICATION_EXCEPTION,
        STAGE_FRAME,
        OPERATOR_FRAME,
        STATE_OPS,
        ORDER_KEY_OPS,
        STAGE_CONSTANTS,
        VECTOR_OPS,
        VECTOR_FLAVORS);
  }
}
