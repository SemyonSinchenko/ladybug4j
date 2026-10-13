package io.github.semyonsinchenko.ladybug4j.catalog;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code catalog} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class CatalogContracts {

  /** Catalog entry root contract. */
  public static final SupportEntry CATALOG_ENTRY =
      placeholder(
          "catalog",
          "CatalogEntry",
          "LBJ-catalog-entry",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE));

  /** Explicit entry-kind vocabulary with stable codes. */
  public static final SupportEntry CATALOG_ENTRY_KIND =
      implemented(
          "catalog",
          "CatalogEntryKind",
          "LBJ-catalog-entry-kind",
          Set.of(),
          "explicit stable codes 10-70; native numeric encodings are fixture-established "
              + "in later stages");

  /** Catalog schema contract. */
  public static final SupportEntry CATALOG_SCHEMA =
      placeholder(
          "catalog",
          "CatalogSchema",
          "LBJ-catalog-schema",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE));

  /** Catalog entry identifier contract. */
  public static final SupportEntry CATALOG_ENTRY_ID =
      placeholder(
          "catalog",
          "CatalogEntryId",
          "LBJ-catalog-entry-id",
          Set.of(StateOwnership.IMMUTABLE_PLAN, StateOwnership.DURABLE));

  /** Nested/structured types placeholder. */
  public static final SupportEntry NESTED_TYPES =
      placeholder("catalog", "NestedTypes", "LBJ-catalog-nested-types");

  /** Extension-provided types placeholder. */
  public static final SupportEntry EXTENSION_TYPES =
      placeholder("catalog", "ExtensionTypes", "LBJ-catalog-extension-types");

  private CatalogContracts() {}

  /** Every {@code catalog} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        CATALOG_ENTRY,
        CATALOG_ENTRY_KIND,
        CATALOG_SCHEMA,
        CATALOG_ENTRY_ID,
        NESTED_TYPES,
        EXTENSION_TYPES);
  }
}
