package io.github.semyonsinchenko.ladybug4j.binder.bound;

import io.github.semyonsinchenko.ladybug4j.binder.StaleBindingException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogVersion;
import java.util.Objects;

/**
 * The catalog snapshot identity and function registry version a statement was bound against. A
 * prepared statement checks them before execution; any difference fails deterministically, and
 * rebinding against a changed catalog stays behind the catalog DDL placeholder.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BindingDependencies(CatalogVersion catalogVersion, String functionRegistryVersion) {

  public BindingDependencies {
    Objects.requireNonNull(catalogVersion, "catalogVersion");
    Objects.requireNonNull(functionRegistryVersion, "functionRegistryVersion");
  }

  /**
   * Passes when {@code snapshot} and {@code registryVersion} are the ones the statement was bound
   * against.
   *
   * @throws StaleBindingException when either differs
   */
  public void requireCompatible(CatalogSnapshot snapshot, String registryVersion) {
    if (!catalogVersion.equals(snapshot.version())) {
      throw new StaleBindingException(
          "statement was bound against catalog "
              + catalogVersion
              + " but the current catalog is "
              + snapshot.version());
    }
    if (!functionRegistryVersion.equals(registryVersion)) {
      throw new StaleBindingException(
          "statement was bound against function registry "
              + functionRegistryVersion
              + " but the current registry is "
              + registryVersion);
    }
  }
}
