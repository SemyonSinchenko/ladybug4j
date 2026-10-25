package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * Table functions (native {@code TableFunction} catalog entries such as {@code SHOW_TABLES}) are
 * deferred; {@link #reject(String)} raises the stable diagnostic before any lookup state is built.
 */
public final class TableFunctions {

  private TableFunctions() {}

  /** Rejects a table function with the stable diagnostic before any side effect; never returns. */
  public static UnsupportedFeatureException reject(String functionName) {
    throw Placeholder.fail(
        FunctionContracts.TABLE_FUNCTIONS, "table functions are deferred: " + functionName);
  }
}
