package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;

/**
 * Valid syntax outside this stage's transformed subset, located on the original input.
 *
 * <p>Raised after a successful native-equivalent parse and before any statement is returned, so no
 * binder, catalog, or storage work can start. The diagnostic identifier is the placeholder entry of
 * the feature's {@link UnsupportedSyntax.Category}.
 */
public final class UnsupportedSyntaxException extends UnsupportedFeatureException {

  private final UnsupportedSyntax feature;
  private final SourceSpan span;

  UnsupportedSyntaxException(UnsupportedSyntax feature, SourceSpan span) {
    super(
        ParserContracts.unsupported(feature.category()),
        feature.stableName() + " at line " + span.line() + ", column " + span.column());
    this.feature = feature;
    this.span = span;
  }

  public UnsupportedSyntax feature() {
    return feature;
  }

  /** The unsupported construct on the original input. */
  public SourceSpan span() {
    return span;
  }
}
