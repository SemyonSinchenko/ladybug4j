package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.antlr.CypherParser;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;

/**
 * Port of native {@code lbug_cypher_parser.cpp}: the grammar's {@code notify*} hooks report the
 * native custom diagnostics.
 *
 * <p>At {@code v0.21.1} the grammar invokes only the not-equal, empty-token, return-not-at-end, and
 * non-binary-comparison hooks; the other two are kept with their native messages.
 */
final class LbugCypherParser extends CypherParser {

  LbugCypherParser(TokenStream input) {
    super(input);
  }

  @Override
  protected void notifyQueryNotConcludeWithReturn(Token startToken) {
    notifyErrorListeners(startToken, "Query must conclude with RETURN clause", null);
  }

  @Override
  protected void notifyNodePatternWithoutParentheses(String nodeName, Token startToken) {
    notifyErrorListeners(
        startToken,
        "Parentheses are required to identify nodes in patterns, i.e. (" + nodeName + ")",
        null);
  }

  @Override
  protected void notifyInvalidNotEqualOperator(Token startToken) {
    notifyErrorListeners(
        startToken,
        "Unknown operation '!=' (you probably meant to use '<>', which is the operator for"
            + " inequality testing.)",
        null);
  }

  @Override
  protected void notifyEmptyToken(Token startToken) {
    notifyErrorListeners(
        startToken,
        "'' is not a valid token name. Token names cannot be empty or contain any null-bytes",
        null);
  }

  @Override
  protected void notifyReturnNotAtEnd(Token startToken) {
    notifyErrorListeners(startToken, "RETURN can only be used at the end of the query", null);
  }

  @Override
  protected void notifyNonBinaryComparison(Token startToken) {
    notifyErrorListeners(startToken, "Non-binary comparison (e.g. a=b=c) is not supported", null);
  }
}
