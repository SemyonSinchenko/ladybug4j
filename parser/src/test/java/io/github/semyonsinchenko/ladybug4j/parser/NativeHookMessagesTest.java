package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.parser.antlr.CypherLexer;
import java.util.function.Consumer;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;
import org.junit.jupiter.api.Test;

/**
 * All six native {@code lbug_cypher_parser.cpp} hooks report their native message, including the
 * two the v0.21.1 grammar never invokes.
 */
class NativeHookMessagesTest {

  private static String report(Consumer<LbugCypherParser> hook) {
    String query = "MATCH a RETURN a";
    InputPositions positions = InputPositions.trim(query);
    CommonTokenStream tokens =
        new CommonTokenStream(new CypherLexer(CharStreams.fromString(query)));
    tokens.fill();
    LbugCypherParser parser = new LbugCypherParser(tokens);
    parser.removeErrorListeners();
    parser.addErrorListener(new ParserErrorListener(positions));
    ParserException failure = assertThrows(ParserException.class, () -> hook.accept(parser));
    return failure.body().substring(0, failure.body().indexOf(" (line: "));
  }

  private static Token first(LbugCypherParser parser) {
    return parser.getTokenStream().get(0);
  }

  @Test
  void hooksCarryTheNativeMessages() {
    assertEquals(
        "Query must conclude with RETURN clause",
        report(parser -> parser.notifyQueryNotConcludeWithReturn(first(parser))));
    assertEquals(
        "Parentheses are required to identify nodes in patterns, i.e. (a)",
        report(parser -> parser.notifyNodePatternWithoutParentheses("a", first(parser))));
    assertEquals(
        "Unknown operation '!=' (you probably meant to use '<>', which is the operator for"
            + " inequality testing.)",
        report(parser -> parser.notifyInvalidNotEqualOperator(first(parser))));
    assertEquals(
        "'' is not a valid token name. Token names cannot be empty or contain any null-bytes",
        report(parser -> parser.notifyEmptyToken(first(parser))));
    assertEquals(
        "RETURN can only be used at the end of the query",
        report(parser -> parser.notifyReturnNotAtEnd(first(parser))));
    assertEquals(
        "Non-binary comparison (e.g. a=b=c) is not supported",
        report(parser -> parser.notifyNonBinaryComparison(first(parser))));
  }
}
