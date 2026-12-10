package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code RecursiveRelPatternInfo}: the variable-length details of a relationship pattern.
 *
 * <p>Bounds are the raw digit texts native keeps until bind, because an empty upper bound means the
 * client maximum depth and an out-of-range text fails during binding, not parsing. The recursive
 * comprehension keeps both projection lists so the binder can reject them with a located
 * diagnostic; {@code hasProjectionLists} distinguishes two empty lists from no list at all. A
 * weighted shortest kind carries native's {@code weightPropertyName}, the key inside {@code
 * WSHORTEST(...)} (change 152).
 */
public record RecursiveRelPatternInfo(
    String lowerBound,
    String upperBound,
    Optional<String> relName,
    Optional<String> nodeName,
    Optional<ParsedExpression> where,
    List<ParsedExpression> relProjections,
    List<ParsedExpression> nodeProjections,
    boolean hasProjectionLists,
    Optional<SourceSpan> comprehensionSpan,
    SourceSpan span,
    Optional<String> weightProperty) {

  public RecursiveRelPatternInfo {
    Objects.requireNonNull(lowerBound, "lowerBound");
    Objects.requireNonNull(upperBound, "upperBound");
    Objects.requireNonNull(relName, "relName");
    Objects.requireNonNull(nodeName, "nodeName");
    Objects.requireNonNull(where, "where");
    relProjections = List.copyOf(relProjections);
    nodeProjections = List.copyOf(nodeProjections);
    Objects.requireNonNull(comprehensionSpan, "comprehensionSpan");
    Objects.requireNonNull(span, "span");
    Objects.requireNonNull(weightProperty, "weightProperty");
    if (hasProjectionLists && comprehensionSpan.isEmpty()) {
      throw new IllegalArgumentException("projection lists belong to a comprehension");
    }
  }

  /** The bounds and variables of a detail without a comprehension. */
  public RecursiveRelPatternInfo(String lowerBound, String upperBound, SourceSpan span) {
    this(
        lowerBound,
        upperBound,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        List.of(),
        List.of(),
        false,
        Optional.empty(),
        span,
        Optional.empty());
  }

  /** This detail with the weight property of a weighted shortest kind. */
  public RecursiveRelPatternInfo withWeightProperty(String property) {
    return new RecursiveRelPatternInfo(
        lowerBound,
        upperBound,
        relName,
        nodeName,
        where,
        relProjections,
        nodeProjections,
        hasProjectionLists,
        comprehensionSpan,
        span,
        Optional.of(property));
  }
}
