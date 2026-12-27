package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code PatternElement}: a start node followed by relationship/node chains. {@code
 * pathName} is the {@code p} of {@code p = <pattern>}, empty for an anonymous pattern.
 */
public record PatternElement(
    Optional<String> pathName,
    NodePattern firstNode,
    List<PatternElementChain> chains,
    SourceSpan span) {

  public PatternElement {
    Objects.requireNonNull(pathName, "pathName");
    Objects.requireNonNull(firstNode, "firstNode");
    chains = List.copyOf(chains);
    Objects.requireNonNull(span, "span");
  }
}
