package io.github.semyonsinchenko.ladybug4j.common.support;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A validated, deterministically ordered collection of {@link SupportEntry support entries}.
 *
 * <p>The registry is dependency-neutral: it accepts entries from any module and never imports a
 * higher-layer catalog. {@code main} is the composition root that assembles the complete registry
 * from the per-module catalogs. Validation rejects missing metadata (enforced by {@link
 * SupportEntry}), duplicate diagnostic identifiers, and duplicate contracts within one area.
 *
 * <p>Lifetime: a registry is immutable configuration assembled once by the composition root ({@code
 * IMMUTABLE_PLAN}).
 */
public final class SupportRegistry {

  private final Map<String, SupportEntry> byDiagnosticId;

  private SupportRegistry(Map<String, SupportEntry> byDiagnosticId) {
    this.byDiagnosticId = byDiagnosticId;
  }

  /** Validates {@code entries} and returns an immutable registry ordered by diagnostic ID. */
  public static SupportRegistry of(Collection<SupportEntry> entries) {
    Map<String, SupportEntry> byDiagnosticId = new TreeMap<>();
    Map<String, String> byAreaContract = new TreeMap<>();
    for (SupportEntry entry : entries) {
      SupportEntry previous = byDiagnosticId.putIfAbsent(entry.diagnosticId(), entry);
      if (previous != null) {
        throw new IllegalArgumentException(
            "duplicate diagnostic identifier " + entry.diagnosticId());
      }
      String location = entry.area() + "." + entry.contract();
      String previousId = byAreaContract.putIfAbsent(location, entry.diagnosticId());
      if (previousId != null) {
        throw new IllegalArgumentException(
            "duplicate support entry for "
                + location
                + ": "
                + previousId
                + ", "
                + entry.diagnosticId());
      }
    }
    return new SupportRegistry(byDiagnosticId);
  }

  /** Every entry, sorted by diagnostic identifier. */
  public List<SupportEntry> entries() {
    return List.copyOf(byDiagnosticId.values());
  }

  /** Sorted distinct area names present in the registry. */
  public List<String> areas() {
    return byDiagnosticId.values().stream().map(SupportEntry::area).distinct().sorted().toList();
  }

  /** Entries of one area, sorted by diagnostic identifier. */
  public List<SupportEntry> area(String area) {
    return byDiagnosticId.values().stream().filter(e -> e.area().equals(area)).toList();
  }

  /** The entry registered under {@code diagnosticId}. */
  public SupportEntry byDiagnosticId(String diagnosticId) {
    SupportEntry entry = byDiagnosticId.get(diagnosticId);
    if (entry == null) {
      throw new IllegalArgumentException("unknown diagnostic identifier: " + diagnosticId);
    }
    return entry;
  }

  public int size() {
    return byDiagnosticId.size();
  }
}
