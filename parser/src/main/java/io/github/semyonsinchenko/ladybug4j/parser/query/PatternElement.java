package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code PatternElement}: a start node followed by relationship/node chains. This stage
 * rejects named paths, so {@code pathName} is always empty.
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
