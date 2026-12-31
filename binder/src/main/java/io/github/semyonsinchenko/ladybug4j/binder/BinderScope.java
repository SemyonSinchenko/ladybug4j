package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Native {@code BinderScope}: ordered expressions plus a case-insensitive name index. Adding a name
 * that is already present keeps the first binding, as {@code unordered_map::insert} does.
 *
 * <p>As native's, the scope also remembers the node tables of each {@code collect(n) AS name} and
 * the query node an {@code UNWIND} of such a list binds its variable to. Clearing the scope keeps
 * both; a {@link #copy()} keeps the remembered tables only, as native's copy constructor does.
 */
final class BinderScope {

  private final List<BoundExpression> expressions = new ArrayList<>();
  private final List<String> names = new ArrayList<>();
  private final Map<String, Integer> index = new HashMap<>();
  private final Map<String, List<CatalogEntry>> memorizedEntries = new HashMap<>();
  private final Map<String, NodeState> nodeReplacements = new HashMap<>();

  boolean contains(String name) {
    return index.containsKey(CatalogNames.fold(name));
  }

  BoundExpression get(String name) {
    return expressions.get(index.get(CatalogNames.fold(name)));
  }

  /** Native {@code BinderScope::getExpressions}: the bound expressions in insertion order. */
  List<BoundExpression> expressions() {
    return List.copyOf(expressions);
  }

  /** The name each expression was added under, parallel to {@link #expressions()}. */
  List<String> names() {
    return List.copyOf(names);
  }

  boolean isEmpty() {
    return expressions.isEmpty();
  }

  void add(String name, BoundExpression expression) {
    index.putIfAbsent(CatalogNames.fold(name), expressions.size());
    expressions.add(expression);
    names.add(name);
  }

  /**
   * Adds {@code expression} under {@code name}, which then resolves to it even when an earlier
   * entry has the name: a projection alias hides the variable it renames, as openCypher scopes
   * {@code ORDER BY} ({@code RETURN -x AS x ORDER BY x} orders by the alias).
   */
  void shadow(String name, BoundExpression expression) {
    index.put(CatalogNames.fold(name), expressions.size());
    expressions.add(expression);
    names.add(name);
  }

  /**
   * Replaces every scope entry with {@code updated}'s unique name by {@code updated}, keeping the
   * entry's alias: native mutates one shared object, so a node renamed by {@code WITH a AS k} keeps
   * its alias when a later pattern adds labels to it.
   */
  void refresh(BoundExpression updated) {
    for (int i = 0; i < expressions.size(); i++) {
      BoundExpression existing = expressions.get(i);
      if (existing.uniqueName().equals(updated.uniqueName())) {
        expressions.set(
            i,
            existing.alias() == null || existing.alias().equals(updated.alias())
                ? updated
                : updated.withAlias(existing.alias()));
      }
    }
  }

  /** Native {@code memorizeTableEntries}: the first entries remembered under a name stay. */
  void memorizeTableEntries(String name, List<CatalogEntry> entries) {
    memorizedEntries.putIfAbsent(CatalogNames.fold(name), List.copyOf(entries));
  }

  /** The node tables remembered under {@code name}, or {@code null}. */
  List<CatalogEntry> memorizedTableEntries(String name) {
    return memorizedEntries.get(CatalogNames.fold(name));
  }

  /** Native {@code addNodeReplacement}: the first node added under a variable name stays. */
  void addNodeReplacement(String name, NodeState node) {
    nodeReplacements.putIfAbsent(CatalogNames.fold(name), node);
  }

  /** The query node that replaces variable {@code name} in a pattern, or {@code null}. */
  NodeState nodeReplacement(String name) {
    return nodeReplacements.get(CatalogNames.fold(name));
  }

  void clear() {
    expressions.clear();
    names.clear();
    index.clear();
  }

  /** An independent copy with the same expressions in the same order. */
  BinderScope copy() {
    BinderScope copy = new BinderScope();
    copy.expressions.addAll(expressions);
    copy.names.addAll(names);
    copy.index.putAll(index);
    copy.memorizedEntries.putAll(memorizedEntries);
    return copy;
  }

  /** Replaces this scope's contents with {@code saved}'s; {@code saved} stays unchanged. */
  void restore(BinderScope saved) {
    expressions.clear();
    names.clear();
    index.clear();
    expressions.addAll(saved.expressions);
    names.addAll(saved.names);
    index.putAll(saved.index);
    memorizedEntries.clear();
    memorizedEntries.putAll(saved.memorizedEntries);
    nodeReplacements.clear();
    nodeReplacements.putAll(saved.nodeReplacements);
  }
}
