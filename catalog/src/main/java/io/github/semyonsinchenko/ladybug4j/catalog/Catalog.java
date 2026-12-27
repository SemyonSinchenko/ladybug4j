package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogEntryTags;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The immutable decoded catalog snapshot: the ten native catalog sets in native order (tables,
 * sequences, functions, types, indexes, macros, internal tables, internal sequences, internal
 * functions, graphs), each with its next-OID watermark and entries. Lookup is case-insensitive per
 * the native {@code case_insensitive_map} behavior; duplicate names were rejected at decode time,
 * so plain maps are safe. Entry and set identifiers format as unsigned native values. {@link
 * #consumedBytes()} is the exact number of section bytes the decoder consumed; the page tail after
 * it is unverified recycled-page padding (native checkpoints never zero it), never interpreted.
 *
 * <p>The snapshot is pure Java heap: it owns no buffers, leases, or file handles, and repeated
 * decodes of the same bytes produce equal snapshots. DDL mutation, entry version chains, and
 * catalog transactions are not part of a snapshot; see {@link CatalogDdl} and {@link
 * CatalogTransactions} placeholders.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}); the decoded facts describe persisted
 * state ({@code DURABLE}).
 */
public record Catalog(
    CatalogSet tables,
    CatalogSet sequences,
    CatalogSet functions,
    CatalogSet types,
    CatalogSet indexes,
    CatalogSet macros,
    CatalogSet internalTables,
    CatalogSet internalSequences,
    CatalogSet internalFunctions,
    CatalogSet graphs,
    long consumedBytes)
    implements CatalogSchema {

  /** The ten set names in native serialization order. */
  public static final List<String> SET_ORDER =
      List.of(
          "tables",
          "sequences",
          "functions",
          "types",
          "indexes",
          "macros",
          "internalTables",
          "internalSequences",
          "internalFunctions",
          "graphs");

  public Catalog {
    tables = requireNamed(tables, "tables");
    sequences = requireNamed(sequences, "sequences");
    functions = requireNamed(functions, "functions");
    types = requireNamed(types, "types");
    indexes = requireNamed(indexes, "indexes");
    macros = requireNamed(macros, "macros");
    internalTables = requireNamed(internalTables, "internalTables");
    internalSequences = requireNamed(internalSequences, "internalSequences");
    internalFunctions = requireNamed(internalFunctions, "internalFunctions");
    graphs = requireNamed(graphs, "graphs");
  }

  private static CatalogSet requireNamed(CatalogSet set, String name) {
    if (set == null) {
      throw new IllegalArgumentException("catalog set " + name + " is missing");
    }
    if (!set.name().equals(name)) {
      throw new IllegalArgumentException(
          "catalog set at position " + name + " carries name " + set.name());
    }
    return set;
  }

  /** The sets as one list in native order. */
  public List<CatalogSet> sets() {
    return List.of(
        tables,
        sequences,
        functions,
        types,
        indexes,
        macros,
        internalTables,
        internalSequences,
        internalFunctions,
        graphs);
  }

  /** The decoded entries of every set, flattened in native set order. */
  public List<CatalogEntry> allEntries() {
    List<CatalogEntry> all = new ArrayList<>();
    for (CatalogSet set : sets()) {
      all.addAll(set.entries());
    }
    return all;
  }

  /** Case-insensitive table-entry lookup by name across the public and internal table sets. */
  public CatalogEntry tableByName(String name) {
    CatalogEntry entry = tables.entryByName(name);
    return entry != null ? entry : internalTables.entryByName(name);
  }

  /** Case-insensitive lookup in a named set; {@code null} when absent or the set is unknown. */
  public CatalogEntry entryByName(String setName, String name) {
    CatalogSet set = setByName(setName);
    return set == null ? null : set.entryByName(name);
  }

  /** The set with the given native name, or {@code null}. */
  public CatalogSet setByName(String setName) {
    return switch (setName.toLowerCase(Locale.ROOT)) {
      case "tables" -> tables;
      case "sequences" -> sequences;
      case "functions" -> functions;
      case "types" -> types;
      case "indexes" -> indexes;
      case "macros" -> macros;
      case "internaltables" -> internalTables;
      case "internalsequences" -> internalSequences;
      case "internalfunctions" -> internalFunctions;
      case "graphs" -> graphs;
      default -> null;
    };
  }

  /** The node-table entries of the public and internal table sets, in native set order. */
  public List<CatalogEntry> nodeTables() {
    return tableEntriesByTag(CatalogEntryTags.NODE_TABLE);
  }

  /** The relationship-group entries, in native set order. */
  public List<CatalogEntry> relGroups() {
    return tableEntriesByTag(CatalogEntryTags.REL_GROUP);
  }

  private List<CatalogEntry> tableEntriesByTag(int tag) {
    List<CatalogEntry> found = new ArrayList<>();
    for (CatalogEntry entry : tables.entries()) {
      if (entry.nativeTag() == tag) {
        found.add(entry);
      }
    }
    for (CatalogEntry entry : internalTables.entries()) {
      if (entry.nativeTag() == tag) {
        found.add(entry);
      }
    }
    return found;
  }

  /** Table entries (node plus rel-group) keyed by their unsigned table ID. */
  public Map<Long, CatalogEntry> tableEntriesById() {
    Map<Long, CatalogEntry> byId = new LinkedHashMap<>();
    for (CatalogEntry entry : tables.entries()) {
      if (entry.isTableEntry()) {
        byId.put(entry.oid().value(), entry);
      }
    }
    for (CatalogEntry entry : internalTables.entries()) {
      if (entry.isTableEntry()) {
        byId.put(entry.oid().value(), entry);
      }
    }
    return byId;
  }

  /** The node-table payload of the entry with the given table ID, or {@code null}. */
  public CatalogEntry.NodeTablePayload nodeTablePayload(long tableId) {
    CatalogEntry entry = tableEntriesById().get(tableId);
    if (entry != null && entry.payload() instanceof CatalogEntry.NodeTablePayload payload) {
      return payload;
    }
    return null;
  }
}
