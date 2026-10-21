package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code function} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class FunctionContracts {

  /** Explicit function-kind vocabulary with stable codes. */
  public static final SupportEntry FUNCTION_KIND =
      implemented(
          "function",
          "FunctionKind",
          "LBJ-function-kind",
          Set.of(),
          "explicit stable codes 10-30; native numeric encodings are fixture-established "
              + "in later stages");

  /** Retained bounded byte-string views. */
  public static final SupportEntry BYTE_STRING_VIEW =
      implemented(
          "function",
          "ByteStringView",
          "LBJ-function-byte-string-view",
          Set.of(StateOwnership.BATCH_LOCAL),
          "retained lease plus checked byte offset and length");

  /** Conservative byte encoding facts. */
  public static final SupportEntry STRING_ENCODING_FACT =
      implemented(
          "function",
          "StringEncodingFact",
          "LBJ-function-string-encoding-fact",
          Set.of(),
          "ASCII, VALID_UTF8_NON_ASCII, and conservative UNKNOWN dispatch facts");

  /** Immutable encoded UTF-8 literal. */
  public static final SupportEntry UTF8_CONSTANT =
      implemented(
          "function",
          "Utf8Constant",
          "LBJ-function-utf8-constant",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "one immutable UTF-8 encoding with native hash");

  /** Shared literal constant pool. */
  public static final SupportEntry UTF8_CONSTANT_POOL =
      implemented(
          "function",
          "Utf8ConstantPool",
          "LBJ-function-utf8-constant-pool",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "plan-owned immutable encoding per distinct literal");

  /** Scalar native-compatible byte-string semantics. */
  public static final SupportEntry STRING_KERNELS =
      implemented(
          "function",
          "StringKernels",
          "LBJ-function-string-kernels",
          Set.of(),
          "v0.21.1 equality, inequality, byte length, contains, and native hash");

  /** Confirmed-ASCII Vector API kernels. */
  public static final SupportEntry ASCII_VECTOR_KERNELS =
      implemented(
          "function",
          "AsciiVectorKernels",
          "LBJ-function-ascii-vector-kernels",
          Set.of(),
          "bounded within-value equality and contains over confirmed ASCII bytes");

  /** Dictionary-aware predicate evaluation. */
  public static final SupportEntry DICTIONARY_STRING_FILTER =
      implemented(
          "function",
          "DictionaryStringFilter",
          "LBJ-function-dictionary-string-filter",
          Set.of(),
          "evaluate each referenced readable dictionary entry once into caller-owned vector"
              + " output");

  /** Evaluation-local deterministic string metrics. */
  public static final SupportEntry STRING_KERNEL_METRICS =
      implemented(
          "function",
          "StringKernelMetrics",
          "LBJ-function-string-kernel-metrics",
          Set.of(StateOwnership.WORKER_LOCAL),
          "rows by path, bytes, comparisons avoided, and fallbacks");

  /** Checked-in deterministic SIMD policy. */
  public static final SupportEntry STRING_KERNEL_POLICY =
      implemented(
          "function",
          "StringKernelPolicy",
          "LBJ-function-string-kernel-policy",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "baseline machine facts and margin-gated matrix");

  /** Selection and validity integration for one bounded morsel. */
  public static final SupportEntry STRING_MORSEL_KERNELS =
      implemented(
          "function",
          "StringMorselKernels",
          "LBJ-function-string-morsel-kernels",
          Set.of(),
          "ALL/BITMASK policy dispatch, INDEXED scalar order, and null propagation");

  /** Deferred code-point, case, and collation string operations. */
  public static final SupportEntry UNSUPPORTED_STRING_OPERATIONS =
      placeholder(
          "function", "UnsupportedStringOperations", "LBJ-function-unsupported-string-operations");

  /** Function descriptor root contract. */
  public static final SupportEntry FUNCTION_DESCRIPTOR =
      placeholder(
          "function",
          "FunctionDescriptor",
          "LBJ-function-descriptor",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Loadable extension functions placeholder. */
  public static final SupportEntry EXTENSION_FUNCTIONS =
      placeholder("function", "ExtensionFunctions", "LBJ-function-extension-functions");

  /** Arbitrary user-defined functions placeholder. */
  public static final SupportEntry ARBITRARY_USER_FUNCTIONS =
      placeholder("function", "ArbitraryUserFunctions", "LBJ-function-arbitrary-user-functions");

  private FunctionContracts() {}

  /** Every {@code function} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        FUNCTION_KIND,
        BYTE_STRING_VIEW,
        STRING_ENCODING_FACT,
        UTF8_CONSTANT,
        UTF8_CONSTANT_POOL,
        STRING_KERNELS,
        ASCII_VECTOR_KERNELS,
        DICTIONARY_STRING_FILTER,
        STRING_KERNEL_METRICS,
        STRING_KERNEL_POLICY,
        STRING_MORSEL_KERNELS,
        UNSUPPORTED_STRING_OPERATIONS,
        FUNCTION_DESCRIPTOR,
        EXTENSION_FUNCTIONS,
        ARBITRARY_USER_FUNCTIONS);
  }
}
