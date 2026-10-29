package io.github.semyonsinchenko.ladybug4j.parser;

import java.util.List;

/**
 * What the grammar accepts at a cursor: the Cypher keywords, whether and where an identifier is
 * accepted, and the code-point offset where the word ending at the cursor starts.
 *
 * <p>The keywords and the identifier position come from a walk of the grammar's ATN over the tokens
 * before that word. Predicates are taken as true, so the result may over-approximate what the
 * parser accepts. A keyword the grammar accepts there only as an identifier is not listed. A text
 * that the lexer rejects or the grammar cannot continue yields no keywords and no identifier
 * position.
 *
 * @param keywords keyword texts in upper case, sorted, without duplicates
 * @param identifier the kind of identifier position, or {@link IdentifierPosition#NONE}
 * @param replaceStart the code-point offset where the word ending at the cursor starts
 */
public record Completions(List<String> keywords, IdentifierPosition identifier, int replaceStart) {

  /** The kind of identifier the grammar accepts at the cursor. */
  public enum IdentifierPosition {
    /** No identifier is accepted. */
    NONE,
    /** A node label inside a node pattern, after {@code :}. */
    NODE_LABEL,
    /** A relationship type inside a relationship pattern, after {@code :}. */
    REL_TYPE,
    /** A property key, after {@code .} or inside a property map. */
    PROPERTY,
    /** Any other identifier, such as a variable or a function name. */
    OTHER
  }

  public Completions {
    keywords = List.copyOf(keywords);
    if (identifier == null || replaceStart < 0) {
      throw new IllegalArgumentException("invalid completions");
    }
  }

  /** Whether the grammar accepts an identifier at the cursor. */
  public boolean identifierExpected() {
    return identifier != IdentifierPosition.NONE;
  }
}
