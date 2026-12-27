package io.github.semyonsinchenko.ladybug4j.catalog.internal;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryKind;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * The fixture-established on-disk entry-type tags of {@code v0.22.1}, mirroring the NAMES of native
 * {@code src/include/catalog/catalog_entry/catalog_entry_type.h}. The numeric values are the wire
 * bytes this reader dispatches on; they are recorded as named constants with their source, never
 * derived from a Java ordinal, and the {@link CatalogEntryKind} stable codes remain the Java-side
 * identity used by support metadata.
 *
 * <p>Version 49 never serializes function entries or foreign-table entries ({@code
 * CatalogSet::serialize} filters them), and the dummy tag is unreachable on disk ({@code
 * CatalogEntry::deserialize} treats it as {@code UNREACHABLE_CODE}). Every such tag fails with a
 * deterministic invalid-format diagnostic instead of guessing a payload layout.
 */
public final class CatalogEntryTags {

  /** Native {@code NODE_TABLE_ENTRY}. */
  public static final int NODE_TABLE = 0;

  /** Native {@code REL_GROUP_ENTRY}. */
  public static final int REL_GROUP = 2;

  /** Native {@code FOREIGN_TABLE_ENTRY}: defined but never serialized by version 49. */
  public static final int FOREIGN_TABLE = 4;

  /** Native {@code SCALAR_MACRO_ENTRY}. */
  public static final int SCALAR_MACRO = 10;

  /** Native {@code AGGREGATE_FUNCTION_ENTRY}: never serialized by version 49. */
  public static final int AGGREGATE_FUNCTION = 20;

  /** Native {@code SCALAR_FUNCTION_ENTRY}: never serialized by version 49. */
  public static final int SCALAR_FUNCTION = 21;

  /** Native {@code REWRITE_FUNCTION_ENTRY}: never serialized by version 49. */
  public static final int REWRITE_FUNCTION = 22;

  /** Native {@code TABLE_FUNCTION_ENTRY}: never serialized by version 49. */
  public static final int TABLE_FUNCTION = 23;

  /** Native {@code COPY_FUNCTION_ENTRY}: never serialized by version 49. */
  public static final int COPY_FUNCTION = 25;

  /** Native {@code STANDALONE_TABLE_FUNCTION_ENTRY}: never serialized by version 49. */
  public static final int STANDALONE_TABLE_FUNCTION = 26;

  /** Native {@code SEQUENCE_ENTRY}. */
  public static final int SEQUENCE = 40;

  /** Native {@code TYPE_ENTRY}. */
  public static final int TYPE = 41;

  /** Native {@code INDEX_ENTRY}. */
  public static final int INDEX = 42;

  /** Native {@code GRAPH_ENTRY}. */
  public static final int GRAPH = 50;

  /** Native {@code DUMMY_ENTRY}: unreachable on disk. */
  public static final int DUMMY = 100;

  /** Maps one on-disk tag to its {@link CatalogEntryKind}. */
  public static CatalogEntryKind kindFor(int tag) {
    return switch (tag) {
      case NODE_TABLE, REL_GROUP -> CatalogEntryKind.TABLE;
      case SCALAR_MACRO -> CatalogEntryKind.MACRO;
      case SEQUENCE -> CatalogEntryKind.SEQUENCE;
      case TYPE -> CatalogEntryKind.TYPE;
      case INDEX -> CatalogEntryKind.INDEX;
      case GRAPH -> CatalogEntryKind.GRAPH;
      default -> throw new FormatException("unknown catalog entry tag " + tag);
    };
  }

  /** The reason a defined-but-unserializable tag must never be decoded. */
  public static String rejectionReason(int tag) {
    return switch (tag) {
      case FOREIGN_TABLE -> "foreign-table entries are never serialized by version 49";
      case AGGREGATE_FUNCTION,
          SCALAR_FUNCTION,
          REWRITE_FUNCTION,
          TABLE_FUNCTION,
          COPY_FUNCTION,
          STANDALONE_TABLE_FUNCTION ->
          "function entries are never serialized by version 49";
      case DUMMY -> "the dummy entry tag is unreachable on disk";
      default -> "unknown catalog entry tag " + tag;
    };
  }

  private CatalogEntryTags() {}
}
