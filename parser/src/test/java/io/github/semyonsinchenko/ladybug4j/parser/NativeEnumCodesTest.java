package io.github.semyonsinchenko.ladybug4j.parser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.SubqueryType;
import io.github.semyonsinchenko.ladybug4j.parser.query.ArrowDirection;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryRelType;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Native enum codes transcribed from the v0.22.1 headers ({@code common/enums/statement_type.h},
 * {@code expression_type.h}, {@code clause_type.h}, {@code query_rel_type.h}, and {@code
 * parser/query/graph_pattern/rel_pattern.h}); every constant must match exactly.
 */
class NativeEnumCodesTest {

  private static final String STATEMENT_TYPE_H =
      "QUERY=0 CREATE_TABLE=1 DROP=2 ALTER=3 ANALYZE=4 COPY_TO=19 COPY_FROM=20"
          + " STANDALONE_CALL=21 STANDALONE_CALL_FUNCTION=22 EXPLAIN=23 CREATE_MACRO=24"
          + " TRANSACTION=30 EXTENSION=31 EXPORT_DATABASE=32 IMPORT_DATABASE=33"
          + " ATTACH_DATABASE=34 DETACH_DATABASE=35 USE_DATABASE=36 CREATE_SEQUENCE=37"
          + " CREATE_INDEX=38 CREATE_TYPE=39 EXTENSION_CLAUSE=40 CREATE_GRAPH=41 USE_GRAPH=42";
  private static final String EXPRESSION_TYPE_H =
      "OR=0 XOR=1 AND=2 NOT=3 EQUALS=10 NOT_EQUALS=11 GREATER_THAN=12 GREATER_THAN_EQUALS=13"
          + " LESS_THAN=14 LESS_THAN_EQUALS=15 IS_NULL=50 IS_NOT_NULL=51 PROPERTY=60 LITERAL=70"
          + " STAR=80 VARIABLE=90 PATH=91 PATTERN=92 PARAMETER=100 FUNCTION=110"
          + " AGGREGATE_FUNCTION=130 SUBQUERY=190 CASE_ELSE=200 GRAPH=210 LAMBDA=220 INVALID=255";
  private static final String MATCH_CLAUSE_TYPE_H = "MATCH=0 OPTIONAL_MATCH=1";
  private static final String SUBQUERY_TYPE_H = "COUNT=1 EXISTS=2";
  private static final String ARROW_DIRECTION_H = "LEFT=0 RIGHT=1 BOTH=2";
  private static final String QUERY_REL_TYPE_H =
      "NON_RECURSIVE=0 VARIABLE_LENGTH_WALK=1 VARIABLE_LENGTH_TRAIL=2 VARIABLE_LENGTH_ACYCLIC=3"
          + " SHORTEST=4 ALL_SHORTEST=5 WEIGHTED_SHORTEST=6 ALL_WEIGHTED_SHORTEST=7";

  @Test
  void statementTypeCodes() {
    assertCodes(StatementType.class, STATEMENT_TYPE_H);
  }

  @Test
  void expressionTypeCodes() {
    assertCodes(ExpressionType.class, EXPRESSION_TYPE_H);
  }

  @Test
  void matchClauseTypeCodes() {
    assertCodes(MatchClauseType.class, MATCH_CLAUSE_TYPE_H);
  }

  @Test
  void subqueryTypeCodes() {
    assertCodes(SubqueryType.class, SUBQUERY_TYPE_H);
  }

  @Test
  void arrowDirectionCodes() {
    assertCodes(ArrowDirection.class, ARROW_DIRECTION_H);
  }

  @Test
  void queryRelTypeCodes() {
    assertCodes(QueryRelType.class, QUERY_REL_TYPE_H);
  }

  private static <E extends Enum<E> & StableCode> void assertCodes(Class<E> type, String header) {
    Map<String, Integer> expected = new LinkedHashMap<>();
    for (String pair : header.split(" ")) {
      String[] parts = pair.split("=");
      expected.put(parts[0], Integer.parseInt(parts[1]));
    }
    Map<String, Integer> actual = new LinkedHashMap<>();
    for (E constant : type.getEnumConstants()) {
      assertEquals(constant.name(), constant.stableName());
      actual.put(constant.name(), constant.stableCode());
    }
    assertEquals(expected, actual, type.getSimpleName());
  }
}
