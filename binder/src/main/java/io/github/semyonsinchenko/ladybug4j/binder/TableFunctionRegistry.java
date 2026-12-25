package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The table functions {@code CALL} binds, by upper-cased name: the built-in catalog functions first
 * ({@link #builtIn()}), then plugins ({@link #with}).
 *
 * <p>Lifetime: immutable; one per database.
 */
public final class TableFunctionRegistry {

  private final Map<String, TableFunction> functions;

  private TableFunctionRegistry(Map<String, TableFunction> functions) {
    this.functions = functions;
  }

  /** Native {@code v0.22.1}'s catalog table functions this engine implements. */
  public static TableFunctionRegistry builtIn() {
    Map<String, TableFunction> functions = new LinkedHashMap<>();
    for (String name : CatalogTableFunction.NAMES) {
      functions.put(name, new CatalogTableFunction(name));
    }
    return new TableFunctionRegistry(java.util.Collections.unmodifiableMap(functions));
  }

  /**
   * This registry and then {@code function}.
   *
   * @throws IllegalArgumentException when a function of the same name is registered
   */
  public TableFunctionRegistry with(TableFunction function) {
    String name = key(function.name());
    if (functions.containsKey(name)) {
      throw new IllegalArgumentException("table function " + name + " is registered twice");
    }
    Map<String, TableFunction> next = new LinkedHashMap<>(functions);
    next.put(name, function);
    return new TableFunctionRegistry(java.util.Collections.unmodifiableMap(next));
  }

  /** The function named {@code name}, case-insensitively. */
  public Optional<TableFunction> lookup(String name) {
    return Optional.ofNullable(functions.get(key(name)));
  }

  /** Every registered function, the built-in ones first. */
  public List<TableFunction> functions() {
    return new ArrayList<>(functions.values());
  }

  private static String key(String name) {
    return name.toUpperCase(Locale.ROOT);
  }
}
