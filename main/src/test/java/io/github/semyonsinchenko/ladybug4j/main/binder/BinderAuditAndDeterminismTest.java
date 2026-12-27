package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogVersion;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.io.IOException;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The bound statements of all 30 benchmark queries contain no parser AST node and no string-typed
 * executable constant, and binding is deterministic across repeated and concurrent calls.
 */
class BinderAuditAndDeterminismTest {

  /** Immutable metadata a bound statement may reference without being bound state itself. */
  private static final Set<Class<?>> LEAVES =
      Set.of(
          String.class,
          Boolean.class,
          Integer.class,
          Long.class,
          Double.class,
          Float.class,
          OptionalLong.class,
          SourceSpan.class,
          LogicalType.class,
          FunctionOverload.class,
          CatalogEntry.class,
          CatalogVersion.class,
          Utf8Constant.class);

  private static List<String> queries() throws IOException {
    List<String> queries = new ArrayList<>();
    for (int number = 1; number <= 30; number++) {
      queries.add(
          Files.readString(
              BinderFixtures.repositoryRoot()
                  .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number))));
    }
    return queries;
  }

  private static BoundStatement bind(String query) {
    return bind(query, ParameterValues.empty());
  }

  private static BoundStatement bind(String query, ParameterValues values) {
    return bind(query, values, TestSchemas.benchmark());
  }

  private static BoundStatement bind(
      String query, ParameterValues values, CatalogSnapshot catalog) {
    return Binder.bind(
        BinderFixtures.parse(query),
        catalog,
        FunctionRegistry.builtIn(),
        TestConstants.evaluator(),
        values);
  }

  @Test
  void noParserNodeOrStringConstantIsReachable() throws IOException {
    for (String query : queries()) {
      Map<Object, Boolean> seen = new IdentityHashMap<>();
      walk(bind(query), seen, "statement");
      assertTrue(seen.size() > 10, "the walk must reach the bound graph");
    }
  }

  @Test
  void everyPatternReferenceCarriesTheFinalPatternState() throws IOException {
    Map<String, ParameterValues> statements = new LinkedHashMap<>();
    for (String query : queries()) {
      statements.put(query, ParameterValues.empty());
    }
    Map<String, CatalogSnapshot> catalogs = new LinkedHashMap<>();
    for (NativeFixtures.CorpusEntry entry : NativeFixtures.corpusEntries()) {
      if (entry.intent().equals("bound")) {
        statements.put(entry.query(), entry.parameters());
        catalogs.put(entry.query(), schemaOf(entry));
      }
    }
    for (Map.Entry<String, ParameterValues> statement : statements.entrySet()) {
      String query = statement.getKey();
      Map<Object, Boolean> seen = new IdentityHashMap<>();
      walk(
          bind(query, statement.getValue(), catalogs.getOrDefault(query, TestSchemas.benchmark())),
          seen,
          "statement");
      Map<String, List<Object>> states = new HashMap<>();
      for (Object value : seen.keySet()) {
        List<Object> state = patternState(value);
        if (state == null) {
          continue;
        }
        String uniqueName = ((BoundExpression) value).uniqueName();
        List<Object> previous = states.putIfAbsent(uniqueName, state);
        assertTrue(
            previous == null || previous.equals(state),
            "references to "
                + uniqueName
                + " disagree in "
                + query
                + ": "
                + previous
                + " vs "
                + state);
      }
    }
  }

  /** Pattern facts that variable reuse, the self-loop rewrite, or label pruning can change. */
  private static List<Object> patternState(Object value) {
    if (value instanceof NodeExpression node) {
      return List.of(node.entries());
    }
    if (value instanceof RelExpression rel) {
      return List.of(rel.entries(), rel.srcNodeName(), rel.dstNodeName());
    }
    return null;
  }

  private static void walk(Object value, Map<Object, Boolean> seen, String path) {
    if (value == null || value.getClass().isEnum() || seen.put(value, Boolean.TRUE) != null) {
      return;
    }
    Class<?> type = value.getClass();
    assertFalse(
        value instanceof Statement
            || value instanceof ParsedExpression
            || value instanceof LiteralValue
            || type.getPackageName().startsWith("io.github.semyonsinchenko.ladybug4j.parser.query"),
        "parser AST node reachable at " + path + ": " + type.getName());
    if (value instanceof BoundValue && type.isRecord()) {
      for (RecordComponent component : type.getRecordComponents()) {
        assertFalse(
            component.getType() == String.class,
            "string-typed executable constant at " + path + "." + component.getName());
      }
    }
    if (LEAVES.contains(type)) {
      return;
    }
    if (value instanceof Collection<?> collection) {
      int index = 0;
      for (Object element : collection) {
        walk(element, seen, path + "[" + index++ + "]");
      }
      return;
    }
    if (value instanceof Optional<?> optional) {
      optional.ifPresent(element -> walk(element, seen, path + ".get()"));
      return;
    }
    assertTrue(type.isRecord(), "unexpected bound-state type at " + path + ": " + type.getName());
    for (RecordComponent component : type.getRecordComponents()) {
      try {
        walk(component.getAccessor().invoke(value), seen, path + "." + component.getName());
      } catch (ReflectiveOperationException e) {
        throw new AssertionError(e);
      }
    }
  }

  @Test
  void repeatedBindsRenderIdentically() throws IOException {
    for (String query : queries()) {
      String first = BoundStatementRenderer.render(bind(query));
      for (int i = 0; i < 3; i++) {
        assertEquals(first, BoundStatementRenderer.render(bind(query)));
      }
      assertEquals(bind(query).statementResult(), bind(query).statementResult());
    }
  }

  @Test
  void concurrentBindsRenderIdentically() throws Exception {
    List<String> queries = queries();
    List<String> expected = new ArrayList<>();
    for (String query : queries) {
      expected.add(BoundStatementRenderer.render(bind(query)));
    }
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      List<Future<String>> futures = new ArrayList<>();
      for (int round = 0; round < 4; round++) {
        for (String query : queries) {
          futures.add(executor.submit(() -> BoundStatementRenderer.render(bind(query))));
        }
      }
      for (int i = 0; i < futures.size(); i++) {
        assertEquals(
            expected.get(i % queries.size()),
            futures.get(i).get(60, TimeUnit.SECONDS),
            "task " + i);
      }
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "binder tasks did not stop");
    }
  }

  /** The schema built in code that a corpus entry binds against. */
  private static CatalogSnapshot schemaOf(NativeFixtures.CorpusEntry entry) {
    String schema = NativeFixtures.corpusSchema(entry);
    return switch (schema == null ? "" : schema) {
      case "int-widths" -> TestSchemas.intWidths();
      case "float-types" -> TestSchemas.floatTypes();
      case "exact-types" -> TestSchemas.exactTypes();
      case "temporal-types" -> TestSchemas.temporalTypes();
      case "interval-types" -> TestSchemas.intervalTypes();
      default -> TestSchemas.benchmark();
    };
  }
}
