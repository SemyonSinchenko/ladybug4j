package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.spi.FunctionLibrary;
import java.util.List;

/**
 * The built-in functions as the first {@link FunctionLibrary} of every registry: the descriptors
 * {@link FunctionRegistry#builtIn()} builds, in registration order, versioned by {@link
 * FunctionRegistry#VERSION}.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public final class BuiltInFunctions implements FunctionLibrary {

  /** The built-in library's name. */
  public static final String NAME = "built-in";

  private final List<FunctionDescriptor> functions;

  BuiltInFunctions(List<FunctionDescriptor> functions) {
    this.functions = functions;
  }

  @Override
  public String name() {
    return NAME;
  }

  @Override
  public String version() {
    return FunctionRegistry.VERSION;
  }

  @Override
  public List<FunctionDescriptor> functions() {
    return functions;
  }
}
