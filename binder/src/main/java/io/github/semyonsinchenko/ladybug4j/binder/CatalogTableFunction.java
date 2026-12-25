package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunctionCall;
import java.util.List;

/**
 * One of native {@code v0.22.1}'s catalog table functions as a {@link TableFunction}; {@link
 * TableFunctionBinder} computes its table. It is only called by the binder, whose call carries the
 * span and binding state native's messages need.
 *
 * <p>Lifetime: immutable.
 */
record CatalogTableFunction(String name) implements TableFunction {

  /** The implemented catalog functions. */
  static final List<String> NAMES =
      List.of(
          "SHOW_TABLES",
          "TABLE_INFO",
          "SHOW_CONNECTION",
          "SHOW_SEQUENCES",
          "SHOW_MACROS",
          "SHOW_INDEXES",
          "DB_VERSION",
          "STORAGE_VERSION",
          "SHOW_OFFICIAL_EXTENSIONS",
          "SHOW_ATTACHED_DATABASES",
          "SHOW_WARNINGS",
          "SHOW_LOADED_EXTENSIONS",
          "SHOW_PROJECTED_GRAPHS");

  @Override
  public Table call(TableFunctionCall call) {
    BindingTableFunctionCall binding = (BindingTableFunctionCall) call;
    return new TableFunctionBinder(binding.state())
        .bind(name, binding.typedName(), binding.arguments(), binding.span());
  }
}
