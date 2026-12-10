package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * Native {@code TableFunction} catalog entries this engine does not implement: the binder computes
 * the catalog table functions of change 157, and {@link #reject(String)} raises the stable
 * diagnostic for every other one, before any lookup state is built.
 */
public final class TableFunctions {

  private TableFunctions() {}

  /** Rejects a table function with the stable diagnostic before any side effect; never returns. */
  public static UnsupportedFeatureException reject(String functionName) {
    throw Placeholder.fail(
        FunctionContracts.TABLE_FUNCTIONS, "table function is not implemented: " + functionName);
  }
}
