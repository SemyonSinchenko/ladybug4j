package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import java.nio.file.Path;

/**
 * The API-surface DDL execution path: the deferred entry point for schema statements.
 *
 * <p>Native counterpart: the DDL surface of {@code src/main}. DDL execution stays a placeholder
 * until a later proposal implements it; stage 06 delivered the read-only catalog decode beneath
 * this surface ({@code catalog.CatalogDdl} carries the matching catalog-scope placeholder), so
 * schema facts are readable while every mutation path still raises the stable unsupported-feature
 * diagnostic before any durable identifier is allocated, any file is accessed or mutated, or any
 * partial state is published.
 */
public final class DdlExecution {

  private DdlExecution() {}

  /** Rejects a DDL statement with the stable diagnostic before any side effect. */
  public static void execute(String statement, Path databaseDirectory) {
    Placeholder.fail(
        MainContracts.DDL_EXECUTION, "statement rejected before any side effect: " + statement);
  }
}
