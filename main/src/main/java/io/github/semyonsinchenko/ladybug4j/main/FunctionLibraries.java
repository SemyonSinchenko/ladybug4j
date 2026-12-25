package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.TableFunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.spi.FunctionLibrary;
import java.util.ArrayList;
import java.util.List;

/**
 * The plugin function libraries and table functions a database registers after the built-in ones,
 * in registration order, and the registries they make.
 *
 * <p>Lifetime: immutable, owned by the database's options.
 */
public final class FunctionLibraries {

  private static final FunctionLibraries BUILT_IN = new FunctionLibraries(List.of(), List.of());

  private final List<FunctionLibrary> plugins;
  private final List<TableFunction> tablePlugins;

  private FunctionLibraries(List<FunctionLibrary> plugins, List<TableFunction> tablePlugins) {
    this.plugins = plugins;
    this.tablePlugins = tablePlugins;
  }

  /** The built-in functions only. */
  public static FunctionLibraries builtIn() {
    return BUILT_IN;
  }

  /**
   * These libraries and then {@code library}; checked as a whole by {@link #registry()}.
   *
   * @throws NullPointerException if {@code library} is null
   */
  public FunctionLibraries with(FunctionLibrary library) {
    List<FunctionLibrary> next = new ArrayList<>(plugins);
    next.add(java.util.Objects.requireNonNull(library, "library"));
    return new FunctionLibraries(List.copyOf(next), tablePlugins);
  }

  /**
   * These and then the table function {@code function}; checked by {@link #tableFunctions}.
   *
   * @throws NullPointerException if {@code function} is null
   */
  public FunctionLibraries withTableFunction(TableFunction function) {
    List<TableFunction> next = new ArrayList<>(tablePlugins);
    next.add(java.util.Objects.requireNonNull(function, "function"));
    return new FunctionLibraries(plugins, List.copyOf(next));
  }

  /** The plugin table functions in registration order. */
  public List<TableFunction> tablePlugins() {
    return tablePlugins;
  }

  /** The plugin libraries in registration order. */
  public List<FunctionLibrary> plugins() {
    return plugins;
  }

  /**
   * The registry of the built-in functions and then every plugin library.
   *
   * @throws IllegalArgumentException for a clashing library or function name or a function a plugin
   *     may not register
   */
  public FunctionRegistry registry() {
    FunctionRegistry registry = FunctionRegistry.builtIn();
    for (FunctionLibrary library : plugins) {
      registry = registry.with(library);
    }
    return registry;
  }

  /**
   * The built-in table functions and then every plugin table function, whose names are neither
   * registered table functions nor names of {@code functions} or native functions.
   *
   * @throws IllegalArgumentException for a clashing name
   */
  public TableFunctionRegistry tableFunctions(FunctionRegistry functions) {
    TableFunctionRegistry registry = TableFunctionRegistry.builtIn();
    for (TableFunction function : tablePlugins) {
      String name = function.name();
      if (functions.lookup(name).isPresent() || functions.nativeEntryKind(name).isPresent()) {
        throw new IllegalArgumentException(
            "table function " + name + ": the name is already a function");
      }
      registry = registry.with(function);
    }
    return registry;
  }
}
