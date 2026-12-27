package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One decoded catalog set snapshot: the native next-OID watermark and the set's entries in the
 * order the native serializer wrote them. The ten sets appear in the native order recorded by
 * {@link Catalog}; the two highest identifiers of a set live in the internal OID space at or above
 * {@link #INTERNAL_SET_START_OID}.
 *
 * <p>Lifetime: immutable metadata decoded into pure Java heap ({@code IMMUTABLE_PLAN}).
 */
public record CatalogSet(String name, long nextOid, List<CatalogEntry> entries) {

  /**
   * Native {@code CatalogSet::INTERNAL_CATALOG_SET_START_OID}: the first OID of the internal
   * catalog sets (internal tables, internal sequences, internal functions).
   */
  public static final long INTERNAL_SET_START_OID = 1L << 63;

  public CatalogSet {
    if (name == null) {
      throw new IllegalArgumentException("catalog set name is missing");
    }
    entries = List.copyOf(entries);
  }

  /** Whether this set is one of the internal sets whose OID space starts at the boundary. */
  public boolean isInternal() {
    return Long.compareUnsigned(nextOid, INTERNAL_SET_START_OID) >= 0;
  }

  /** The number of decoded entries. */
  public int entryCount() {
    return entries.size();
  }

  /**
   * Case-insensitive lookup by entry name, matching the native {@code case_insensitive_map}
   * behavior. The snapshot validated duplicate names at decode time, so at most one entry matches.
   */
  public CatalogEntry entryByName(String name) {
    for (CatalogEntry entry : entries) {
      if (CatalogNames.equal(entry.name(), name)) {
        return entry;
      }
    }
    return null;
  }

  /** The entries indexed by natively-folded name; snapshot construction guarantees unique keys. */
  public Map<String, CatalogEntry> entriesByName() {
    Map<String, CatalogEntry> byName = new TreeMap<>();
    for (CatalogEntry entry : entries) {
      byName.put(CatalogNames.fold(entry.name()), entry);
    }
    return byName;
  }
}
