package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.CommonContracts;

/**
 * The stable rejection path for nested and extension vector layouts. Every construction entry of
 * {@link ValueVector} calls {@link #reject} before any owner creation, reservation, metric update,
 * or scope registration, so an unsupported layout request observes no side effect.
 */
public final class NestedVectors {

  private NestedVectors() {}

  /** Raises the stable {@code LBJ-common-nested-vectors} unsupported-feature diagnostic. */
  public static void reject(String kind) {
    io.github.semyonsinchenko.ladybug4j.common.support.Placeholder.fail(
        CommonContracts.NESTED_VECTORS, "unsupported nested/extension layout: " + kind);
  }
}
