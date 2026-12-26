package io.github.semyonsinchenko.ladybug4j.function.spi;

import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import java.util.List;

/**
 * A named set of functions the binder resolves by name. The built-in functions are the library
 * registered first; a plugin library adds scalar functions whose overloads are evaluated by {@link
 * ScalarDefinition}s (see {@code FunctionOverload.plugin}).
 *
 * <p>Registration: explicitly through the database options, or by {@code ServiceLoader} when plugin
 * discovery is on. A function name may be registered once across all libraries, and a plugin may
 * not take the name of a native function.
 */
public interface FunctionLibrary {

  /** The library's name, unique in a registry. */
  String name();

  /**
   * The library's version: part of the registry version that prepared statements and cached plans
   * record, so a changed library invalidates them.
   */
  String version();

  /** The library's functions, in registration order. */
  List<FunctionDescriptor> functions();
}
