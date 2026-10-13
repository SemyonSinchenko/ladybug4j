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

  /** Bounded little-endian reader with the version-47 primitive encodings. */
  public static final SupportEntry FORMAT_READER =
      implemented(
          "common",
          "FormatReader",
          "LBJ-common-format-reader",
          Set.of(StateOwnership.BATCH_LOCAL),
          "v0.21.1 storage-version-47 primitive serialization: raw little-endian fields, "
              + "uint64-length UTF-8 strings, bounded uint64-count vectors, one-byte optional "
              + "isNull flags, one-byte enumeration tags, and int128/uuid halves");

  /** Malformed native-format input diagnostic. */
  public static final SupportEntry FORMAT_EXCEPTION =
      implemented(
          "common",
          "FormatException",
          "LBJ-common-format-exception",
          Set.of(),
          "stable invalid-format diagnostic for truncated, oversized, or mistyped input");

  /** Supported-native-format mismatch diagnostic. */
  public static final SupportEntry UNSUPPORTED_FORMAT_EXCEPTION =
      implemented(
          "common",
          "UnsupportedFormatException",
          "LBJ-common-unsupported-format-exception",
          Set.of(),
          "stable diagnostic for well-formed input outside the supported version-47 format");

  /** Java-side system representation of native int128_t. */
  public static final SupportEntry INT128 =
      implemented(
          "common",
          "Int128",
          "LBJ-common-int128",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 int128_t halves: little-endian uint64 low, then little-endian int64 high");

  /** Java-side value of native uuid with the pinned rendering. */
  public static final SupportEntry NATIVE_UUID =
      implemented(
          "common",
          "NativeUuid",
          "LBJ-common-native-uuid",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.21.1 uuid: int128 storage with the sign-bit-flipped 8-4-4-4-12 rendering");

  /** The single platform gate for native-file access. */
  public static final SupportEntry PLATFORM_SUPPORT =
      implemented(
          "common",
          "PlatformSupport",
          "LBJ-common-platform-support",
          Set.of(),
          "little-endian x86-64 Linux/POSIX; checked before any native file is opened");

  /** Stable unsupported-host-platform diagnostic. */
  public static final SupportEntry UNSUPPORTED_PLATFORM_EXCEPTION =
      implemented(
          "common",
          "UnsupportedPlatformException",
          "LBJ-common-unsupported-platform-exception",
          Set.of(),
          "stable diagnostic naming the unmet platform requirement");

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
        FORMAT_READER,
        FORMAT_EXCEPTION,
        UNSUPPORTED_FORMAT_EXCEPTION,
        INT128,
        NATIVE_UUID,
        PLATFORM_SUPPORT,
        UNSUPPORTED_PLATFORM_EXCEPTION,
        VALUE_VECTOR,
        SELECTION_VECTOR,
        DATA_CHUNK);
  }
}
