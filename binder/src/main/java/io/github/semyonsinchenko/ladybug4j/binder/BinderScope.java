package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Native {@code BinderScope}: ordered expressions plus a case-insensitive name index. Adding a name
 * that is already present keeps the first binding, as {@code unordered_map::insert} does.
 */
final class BinderScope {

  private final List<BoundExpression> expressions = new ArrayList<>();
  private final List<String> names = new ArrayList<>();
  private final Map<String, Integer> index = new HashMap<>();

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
  }
}
