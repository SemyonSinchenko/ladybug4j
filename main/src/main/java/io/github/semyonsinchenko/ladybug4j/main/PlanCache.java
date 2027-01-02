package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterSignature;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The plans of a database by query text, shared by its connections: per text, the parsed statement
 * and the planned forms of its successful preparations, one per parameter signature and session
 * time zone. Holds at most {@code capacity} texts, evicting the least recently used; a capacity of
 * {@code 0} caches nothing.
 *
 * <p>A cached form is used only after its caller re-collected planner statistics for the form's
 * bound statement and found them equal to those it was optimized with; the cache itself does not
 * validate. Value-dependent forms are never stored.
 *
 * <p>Thread safety: every method is synchronized; the critical sections are map operations only.
 */
final class PlanCache {

  /** The planned forms kept per text; a further signature or zone replaces the oldest. */
  static final int FORMS_PER_TEXT = 8;

  private final int capacity;
  private final LinkedHashMap<String, Cached> entries;
  private long hits;
  private long newTextMisses;
  private long newSignatureMisses;
  private long statisticsMisses;
  private long valueDependentMisses;

  PlanCache(int capacity) {
    if (capacity < 0) {
      throw new IllegalArgumentException("plan cache entries must not be negative: " + capacity);
    }
    this.capacity = capacity;
    this.entries =
        new LinkedHashMap<>(16, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Cached> eldest) {
            return size() > PlanCache.this.capacity;
          }
        };
  }

  private static final class Cached {
    final RegularQuery parsed;
    final List<PreparedStatement.Planned> forms = new ArrayList<>(1);

    /** Whether a preparation of this text planned a value-dependent form, which is not cached. */
    boolean valueDependent;

    Cached(RegularQuery parsed) {
      this.parsed = parsed;
    }
  }

  /** The parsed statement cached for {@code text}, or {@code null}. */
  synchronized RegularQuery parsed(String text) {
    Cached entry = entries.get(text);
    return entry == null ? null : entry.parsed;
  }

  /** Caches {@code parsed} as the statement of {@code text} unless one is cached already. */
  synchronized void putParsed(String text, RegularQuery parsed) {
    if (capacity > 0 && !entries.containsKey(text)) {
      entries.put(text, new Cached(parsed));
    }
  }

  /**
   * The cached form of {@code text} for {@code signature} and {@code timeZone}, or {@code null}.
   */
  synchronized PreparedStatement.Planned planned(
      String text, ParameterSignature signature, String timeZone) {
    Cached entry = entries.get(text);
    if (entry == null) {
      return null;
    }
    for (PreparedStatement.Planned form : entry.forms) {
      if (form.signature().equals(signature) && form.timeZone().equals(timeZone)) {
        return form;
      }
    }
    return null;
  }

  /**
   * Caches {@code planned}, a form of {@code text} parsed as {@code parsed}, replacing a form with
   * its signature and zone; a value-dependent form is not cached.
   */
  synchronized void putPlanned(
      String text, RegularQuery parsed, PreparedStatement.Planned planned) {
    if (capacity == 0) {
      return;
    }
    Cached entry = entries.get(text);
    if (planned.valueDependent()) {
      if (entry != null) {
        entry.valueDependent = true;
      }
      return;
    }
    if (entry == null) {
      entry = new Cached(parsed);
      entries.put(text, entry);
    }
    List<PreparedStatement.Planned> forms = entry.forms;
    for (int i = 0; i < forms.size(); i++) {
      PreparedStatement.Planned form = forms.get(i);
      if (form.signature().equals(planned.signature())
          && form.timeZone().equals(planned.timeZone())) {
        forms.set(i, planned);
        return;
      }
    }
    if (forms.size() == FORMS_PER_TEXT) {
      forms.removeFirst();
    }
    forms.add(planned);
  }

  /** Counts a preparation served from the cache. */
  synchronized void countHit() {
    hits++;
  }

  /**
   * Counts a preparation of {@code text} that bound and planned, by why it missed: {@code
   * statisticsChanged} when a cached form's statistics differed, otherwise by what the cache holds
   * for the text: no planned form or value-dependent marker is a new text. Called when the planning
   * succeeded, before it stores its form.
   */
  synchronized void countMiss(String text, boolean statisticsChanged) {
    Cached entry = entries.get(text);
    if (statisticsChanged) {
      statisticsMisses++;
    } else if (entry == null || (entry.forms.isEmpty() && !entry.valueDependent)) {
      // A text prepared without values has a parsed-only entry until its first planning.
      newTextMisses++;
    } else if (entry.valueDependent) {
      valueDependentMisses++;
    } else {
      newSignatureMisses++;
    }
  }

  /** Preparations served from the cache since the database opened. */
  synchronized long hits() {
    return hits;
  }

  /** Preparations and re-plannings that bound and planned since the database opened. */
  synchronized long plannings() {
    return status().plannings();
  }

  /** A consistent snapshot of the counters and the number of cached texts. */
  synchronized PlanCacheStatus status() {
    return new PlanCacheStatus(
        entries.size(),
        hits,
        newTextMisses,
        newSignatureMisses,
        statisticsMisses,
        valueDependentMisses);
  }

  /** The number of cached texts. */
  synchronized int size() {
    return entries.size();
  }

  /** Drops every entry; the database is closing. */
  synchronized void clear() {
    entries.clear();
  }
}
