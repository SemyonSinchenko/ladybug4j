package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.List;

/** Test shortcuts into the AST of single-statement queries. */
final class Parsed {

  private Parsed() {}

  static SingleQuery single(String query) {
    List<Statement> statements = Parser.parseQuery(query);
    assertEquals(1, statements.size());
    RegularQuery regularQuery = (RegularQuery) statements.get(0);
    assertEquals(1, regularQuery.singleQueries().size());
    return regularQuery.singleQueries().get(0);
  }

  static SingleQuery benchmark(int number) {
    try {
      return single(Files.readString(BenchmarkAstTest.query(number)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static MatchClause match(SingleQuery query) {
    assertEquals(1, query.readingClauses().size());
    return (MatchClause) query.readingClauses().get(0);
  }

  static ProjectionBody projection(SingleQuery query) {
    return query.returnClause().projectionBody();
  }

  static ParsedExpression where(String query) {
    return match(single(query)).where().orElseThrow();
  }

  static ParsedExpression returned(String expression) {
    return projection(single("RETURN " + expression)).items().get(0).requireExpression();
  }
}
