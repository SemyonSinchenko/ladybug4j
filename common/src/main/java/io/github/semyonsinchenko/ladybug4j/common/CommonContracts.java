package io.github.semyonsinchenko.ladybug4j.common;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code common} contract catalog: exactly one support entry for every public contract type of
 * this module. Public support infrastructure is itself covered by the catalog.
 */
public final class CommonContracts {

  /** Support status metadata; the meanings are fixed by the stage design. */
  public static final SupportEntry SUPPORT_STATUS =
      implemented(
          "common",
          "SupportStatus",
          "LBJ-common-support-status",
          Set.of(),
          "JVM support metadata; statuses carry no native numeric encoding");

  /** State ownership classifications. */
  public static final SupportEntry STATE_OWNERSHIP =
      implemented(
          "common",
          "StateOwnership",
          "LBJ-common-state-ownership",
          Set.of(),
          "JVM support metadata; classifications carry no native numeric encoding");

  /** Per-contract support and ownership metadata record. */
  public static final SupportEntry SUPPORT_ENTRY =
      implemented(
          "common",
          "SupportEntry",
          "LBJ-common-support-entry",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "JVM metadata records; scope claims are carried per entry");

  /** Validated, deterministically ordered aggregation of support entries. */
  public static final SupportEntry SUPPORT_REGISTRY =
      implemented(
          "common",
          "SupportRegistry",
          "LBJ-common-support-registry",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "in-memory aggregation of catalog entries; no persistence");

  /** The single stable unsupported-feature error type. */
  public static final SupportEntry UNSUPPORTED_FEATURE_EXCEPTION =
      implemented(
          "common",
          "UnsupportedFeatureException",
          "LBJ-common-unsupported-feature-exception",
          Set.of(),
          "one stable error type for every unsupported public path");

  /** Side-effect-free rejection helper for placeholder paths. */
  public static final SupportEntry PLACEHOLDER =
      implemented(
          "common",
          "Placeholder",
          "LBJ-common-placeholder",
          Set.of(),
          "raises UnsupportedFeatureException without allocation, file access, or publication");

  /** Test-side coverage validation of catalogs against public contract types. */
  public static final SupportEntry CONTRACT_COVERAGE =
      implemented(
          "common",
          "ContractCoverage",
          "LBJ-common-contract-coverage",
          Set.of(),
          "test-side validation utility; no runtime behavior");

  /** Internal graph entity identifier with the native AoS encoding. */
  public static final SupportEntry INTERNAL_ID =
      implemented(
          "common",
          "InternalId",
          "LBJ-common-internal-id",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 AoS encoding: little-endian uint64 offset, then uint64 tableId");

  /** Explicit stable-code contract for boundary-crossing enums. */
  public static final SupportEntry STABLE_CODE =
      implemented(
          "common",
          "StableCode",
          "LBJ-common-stable-code",
          Set.of(),
          "explicit stable names/codes; never Java or Arrow ordinals");

  /** Declaration-order-independent lookup by stable code or name. */
  public static final SupportEntry STABLE_CODES =
      implemented(
          "common",
          "StableCodes",
          "LBJ-common-stable-codes",
          Set.of(),
          "lookups scan declared explicit values only");

  /** Stable Java-side logical-type identity, independent of Java and Arrow ordinals. */
  public static final SupportEntry TYPE_DESCRIPTOR =
      implemented(
          "common",
          "TypeDescriptor",
          "LBJ-common-type-descriptor",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "explicit Java-side type code and name; no native numeric encoding claimed");

  /** Column/buffer-view contract of the single runtime hierarchy. */
  public static final SupportEntry VALUE_VECTOR =
      placeholder(
          "common", "ValueVector", "LBJ-common-value-vector", Set.of(StateOwnership.BATCH_LOCAL));

  /** Ordered-selection contract of the single runtime hierarchy. */
  public static final SupportEntry SELECTION_VECTOR =
      placeholder(
          "common",
          "SelectionVector",
          "LBJ-common-selection-vector",
          Set.of(StateOwnership.BATCH_LOCAL));

  /** One-batch and row/factorization-domain contract of the single runtime hierarchy. */
  public static final SupportEntry DATA_CHUNK =
      placeholder(
          "common", "DataChunk", "LBJ-common-data-chunk", Set.of(StateOwnership.BATCH_LOCAL));

  private CommonContracts() {}

  /** Every {@code common} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        SUPPORT_STATUS,
        STATE_OWNERSHIP,
        SUPPORT_ENTRY,
        SUPPORT_REGISTRY,
        UNSUPPORTED_FEATURE_EXCEPTION,
        PLACEHOLDER,
        CONTRACT_COVERAGE,
        INTERNAL_ID,
        STABLE_CODE,
        STABLE_CODES,
        TYPE_DESCRIPTOR,
        VALUE_VECTOR,
        SELECTION_VECTOR,
        DATA_CHUNK);
  }
}
