package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogNames;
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

  void add(String name, BoundExpression expression) {
    index.putIfAbsent(CatalogNames.fold(name), expressions.size());
    expressions.add(expression);
  }

  /** Replaces every scope entry with {@code updated}'s unique name by {@code updated}. */
  void refresh(BoundExpression updated) {
    for (int i = 0; i < expressions.size(); i++) {
      if (expressions.get(i).uniqueName().equals(updated.uniqueName())) {
        expressions.set(i, updated);
      }
    }
  }

  void clear() {
    expressions.clear();
    index.clear();
  }

  /** An independent copy with the same expressions in the same order. */
  BinderScope copy() {
    BinderScope copy = new BinderScope();
    copy.expressions.addAll(expressions);
    copy.index.putAll(index);
    return copy;
  }

  /** Replaces this scope's contents with {@code saved}'s; {@code saved} stays unchanged. */
  void restore(BinderScope saved) {
    expressions.clear();
    index.clear();
    expressions.addAll(saved.expressions);
    index.putAll(saved.index);
  }
}
