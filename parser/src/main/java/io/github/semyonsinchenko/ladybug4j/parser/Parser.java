package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.antlr.CypherLexer;
import java.util.List;
import java.util.Objects;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;

/**
 * The Cypher parser entry point, mirroring native {@code Parser::parseQuery} at {@code v0.21.1}.
 *
 * <p>The whole input is lexed, parsed, and transformed before anything is returned, so a failure in
 * any statement yields no statements. The method is thread-safe and keeps no state between calls.
 */
public final class Parser {

  private static final String EMPTY_QUERY =
      "Cannot parse empty query. This should be handled in connection.";

  private Parser() {}

  /**
   * Parses one or more {@code ;}-separated statements.
   *
   * @return the statements in source order, unmodifiable
   * @throws ParserException on a syntax error or an input that is empty after the native trim
   * @throws UnsupportedSyntaxException for valid syntax outside the transformed subset
   * @throws ConversionException for a number literal the native cast rejects
   */
  public static List<Statement> parseQuery(String query) {
    Objects.requireNonNull(query, "query");
    InputPositions positions = InputPositions.trim(query);
    String trimmed = positions.trimmed();
    if (trimmed.isEmpty()) {
      throw new ParserException(EMPTY_QUERY, 0, 0, null);
    }
    ParserErrorListener errorListener = new ParserErrorListener(positions);
    CypherLexer lexer = new CypherLexer(CharStreams.fromString(trimmed));
    lexer.removeErrorListeners();
    lexer.addErrorListener(errorListener);
    CommonTokenStream tokens = new CommonTokenStream(lexer);
    tokens.fill();

    LbugCypherParser parser = new LbugCypherParser(tokens);
    parser.removeErrorListeners();
    parser.addErrorListener(errorListener);
    parser.setErrorHandler(new ParserErrorStrategy());
    return new Transformer(positions, tokens).transform(parser.iC_Statements());
  }
}
