package io.github.semyonsinchenko.ladybug4j.common.compat;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Stable Java-side identity of a logical type.
 *
 * <p>The code and name are explicit metadata values and never come from a Java enum ordinal or an
 * Arrow type ordinal. This name-level stage-02 contract does not claim that its code is a native
 * {@code LogicalTypeID} encoding; later storage stages may introduce native encodings only after
 * fixture verification.
 *
 * <p>Lifetime: a type descriptor is immutable metadata fixed for the lifetime of a plan or catalog
 * snapshot ({@code IMMUTABLE_PLAN}).
 */
public record TypeDescriptor(int stableCode, String stableName) implements StableCode {

  private static final Pattern STABLE_NAME = Pattern.compile("[A-Z][A-Z0-9_]*");

  public TypeDescriptor {
    if (stableCode < 0) {
      throw new IllegalArgumentException("stableCode must be non-negative: " + stableCode);
    }
    stableName = Objects.requireNonNull(stableName, "stableName");
    if (!STABLE_NAME.matcher(stableName).matches()) {
      throw new IllegalArgumentException(
          "stableName must be an uppercase stable identifier: " + stableName);
    }
  }
}
