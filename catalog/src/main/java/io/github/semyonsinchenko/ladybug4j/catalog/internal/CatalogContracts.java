package io.github.semyonsinchenko.ladybug4j.catalog.internal;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code catalog} contract catalog: exactly one support entry for every public contract type of
 * this module. The read-implemented entries claim the F1 catalog/metadata decode scope only: DDL
 * mutation, transactions, extension types, and value-level type support stay placeholders.
 */
public final class CatalogContracts {

  /** The immutable decoded catalog snapshot with the ten native sets. */
  public static final SupportEntry CATALOG =
      implemented(
          "catalog",
          "Catalog",
          "LBJ-catalog-catalog",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE),
          "v0.22.1 storage-version-49 catalog decode: ten sets in native order, case-insensitive "
              + "lookup, typed payloads, and unsigned OID formatting; no mutation semantics");

  /** Catalog entry root contract. */
  public static final SupportEntry CATALOG_ENTRY =
      implemented(
          "catalog",
          "CatalogEntry",
          "LBJ-catalog-entry",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE),
          "v0.22.1 storage-version-49 entry frames decode for every persisted kind: table "
              + "entries concretely; sequence, type, macro, graph, and index at frame level "
              + "with explicit support notes; no DDL or version chains");

  /** Explicit entry-kind vocabulary with stable codes. */
  public static final SupportEntry CATALOG_ENTRY_KIND =
      implemented(
          "catalog",
          "CatalogEntryKind",
          "LBJ-catalog-entry-kind",
          Set.of(),
          "explicit stable codes 10-70; the wire tags are the fixture-established constants of "
              + "CatalogEntryTags");

  /** Fixture-established native wire tags of the version-49 entry frames. */
  public static final SupportEntry CATALOG_ENTRY_TAGS =
      implemented(
          "catalog",
          "CatalogEntryTags",
          "LBJ-catalog-entry-tags",
          Set.of(),
          "v0.22.1 catalog_entry_type.h tag bytes carried as named constants; unknown, "
              + "never-serialized, and dummy tags fail deterministically");

  /** The one native name comparison shared by duplicate validation, lookup, and reports. */
  public static final SupportEntry CATALOG_NAMES =
      implemented(
          "catalog",
          "CatalogNames",
          "LBJ-catalog-names",
          Set.of(),
          "native case_insensitive_map fold (ASCII A-Z only) shared by decode-time duplicate "
              + "validation, snapshot lookup, and reports");

  /** Catalog schema contract, implemented by the immutable Catalog snapshot. */
  public static final SupportEntry CATALOG_SCHEMA =
      implemented(
          "catalog",
          "CatalogSchema",
          "LBJ-catalog-schema",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE),
          "read-only schema contract of the decoded v0.22.1 version-49 catalog snapshot; DDL "
              + "and transactions are placeholders");

  /** One decoded catalog set with its next-OID watermark and entries. */
  public static final SupportEntry CATALOG_SET =
      implemented(
          "catalog",
          "CatalogSet",
          "LBJ-catalog-set",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE),
          "v0.22.1 catalog set framing: next-OID, bounded entry count, entries, and the "
              + "internal-set OID boundary 2^63");

  /** Catalog entry identifier contract. */
  public static final SupportEntry CATALOG_ENTRY_ID =
      implemented(
          "catalog",
          "CatalogEntryId",
          "LBJ-catalog-entry-id",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE),
          "unsigned oid_t carried in two's-complement long with checked construction and "
              + "unsigned diagnostics");

  /** A decoded catalog with its durable identity. */
  public static final SupportEntry CATALOG_SNAPSHOT =
      implemented(
          "catalog",
          "CatalogSnapshot",
          "LBJ-catalog-snapshot",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "immutable v0.22.1 catalog decode paired with its database ID and consumed-section "
              + "SHA-256");

  /** Durable catalog identity for binding dependency checks. */
  public static final SupportEntry CATALOG_VERSION =
      implemented(
          "catalog",
          "CatalogVersion",
          "LBJ-catalog-version",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "database ID plus SHA-256 of the exact consumed catalog section bytes");

  /** Catalog DDL mutation and entry version chains placeholder. */
  public static final SupportEntry CATALOG_DDL =
      placeholder("catalog", "CatalogDdl", "LBJ-catalog-ddl");

  /** Catalog transactions placeholder. */
  public static final SupportEntry CATALOG_TRANSACTIONS =
      placeholder("catalog", "CatalogTransactions", "LBJ-catalog-transactions");

  /** One decoded native LogicalType frame (metadata only). */
  public static final SupportEntry LOGICAL_TYPE_FRAME =
      implemented(
          "catalog",
          "LogicalTypeFrame",
          "LBJ-catalog-logical-type-frame",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "v0.22.1 version-49 type frames of every internal type, including the parameterized "
              + "DECIMAL, LIST, ARRAY, STRUCT, MAP, and UNION declarations decoded recursively "
              + "into common LogicalType with counts, name lengths, and a nesting depth of 32 "
              + "bounded before use; whether a column of such a type is scanned or bound is "
              + "decided by the recursive type admission, not by the frame; UDT and extension "
              + "frames reject through the stable placeholder");

  /** One decoded unevaluated parsed-expression frame. */
  public static final SupportEntry PARSED_EXPRESSION =
      implemented(
          "catalog",
          "ParsedExpression",
          "LBJ-catalog-parsed-expression",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "unevaluated default-expression frames: literal, variable, property, function, and "
              + "case variants consumed or preserved as bounded metadata, with list, array, and "
              + "struct literal bodies consumed structurally and kept opaque; never evaluated");

  /** Extension-provided types placeholder. */
  public static final SupportEntry EXTENSION_TYPES =
      placeholder("catalog", "ExtensionTypes", "LBJ-catalog-extension-types");

  private CatalogContracts() {}

  /** Every {@code catalog} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        CATALOG,
        CATALOG_ENTRY,
        CATALOG_ENTRY_KIND,
        CATALOG_ENTRY_TAGS,
        CATALOG_NAMES,
        CATALOG_SCHEMA,
        CATALOG_SET,
        CATALOG_ENTRY_ID,
        CATALOG_SNAPSHOT,
        CATALOG_VERSION,
        CATALOG_DDL,
        CATALOG_TRANSACTIONS,
        LOGICAL_TYPE_FRAME,
        PARSED_EXPRESSION,
        EXTENSION_TYPES);
  }
}
