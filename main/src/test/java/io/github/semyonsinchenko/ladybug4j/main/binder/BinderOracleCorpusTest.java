package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderContracts;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.common.contract.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors;
import io.github.semyonsinchenko.ladybug4j.function.FunctionContracts;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Differential binding against the released Ladybug {@code v0.22.1} library: every natively bound
 * entry binds with the native column names and type IDs (and, for constant projections, the native
 * folded values), every error entry fails with the exact native message at the recorded span, and
 * every unsupported entry fails with its stable feature.
 */
class BinderOracleCorpusTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  /** Native message templates in scope; each needs at least one corpus entry. */
  private static final List<String> TEMPLATES =
      List.of(
          "Binder exception: Table ",
          "Binder exception: Cannot bind ",
          "Binder exception: Variable ",
          "Binder exception: Cannot find property ",
          "Binder exception: Bind relationship ",
          "Binder exception: Type Mismatch: Cannot compare types ",
          "Binder exception: Expression ",
          "Binder exception: Function ",
          "Binder exception: The number of rows to skip/limit must be a parameter/literal",
          " is reserved for system usage. External access is not allowed.",
          " but (NODE,REL,STRUCT,ANY) was expected.",
          " contains nested aggregation.",
          "Implicit cast is not supported.",
          "Scalar function, aggregate function or macro was expected. ",
          "Catalog exception: function ",
          "Conversion exception: Error occurred during parsing date.",
          "Runtime exception: The number of rows to skip/limit must be a non-negative integer.",
          "Cannot evaluate expression with type AGGREGATE_FUNCTION.",
          "Binder exception: Expression in WITH must be aliased (use AS).",
          "Binder exception: Multiple result columns with the same name ",
          "Binder exception: In WITH clause, ORDER BY must be followed by SKIP or LIMIT.",
          "Binder exception: RETURN or WITH * is not allowed when there are no variables in"
              + " scope.",
          "Parameter ",
          "Runtime exception: Cannot evaluate ");

  /**
   * Non-implemented binder contracts that never raise their own diagnostic while binding: the
   * partial {@code Binder} entry describes the module while its unsupported constructs fail through
   * the specific entries. Every other non-implemented binder contract needs a corpus entry naming
   * its feature, including {@code RecursivePath}, which path values and comprehension projection
   * lists reach.
   */
  private static final Set<String> NOT_REACHABLE_BY_BINDING =
      Set.of(BinderContracts.BINDER.diagnosticId());

  /** The difference between the binder's outcome and the oracle record, or null when they agree. */
  static String mismatch(NativeFixtures.CorpusEntry entry) {
    io.github.semyonsinchenko.ladybug4j.parser.Statement statement;
    try {
      statement = BinderFixtures.parse(entry.query());
    } catch (io.github.semyonsinchenko.ladybug4j.parser.ConversionException e) {
      // Native's transformer rejects a literal it cannot convert, such as an integer beyond
      // UINT128, before binding.
      String outcome = outcomeMismatch(entry.message(), e.getMessage());
      if (outcome != null) {
        return outcome;
      }
      return e.span().startOffset() == entry.spanStart()
          ? null
          : "span " + e.span() + " but expected " + entry.spanStart();
    }
    BoundStatement bound;
    try {
      bound =
          Binder.bind(
              statement,
              NativeFixtures.snapshotFor(entry),
              REGISTRY,
              TestConstants.evaluator(),
              entry.parameters());
    } catch (BinderException e) {
      // Native's binder error names the wrong function; Ladybug4j's corrected message is pinned by
      // unit tests, so only the binder error itself is required here.
      if (entry.intent().equals("beyond-native") && "error-message".equals(entry.nativeFailure())) {
        return null;
      }
      // Native folds a wrapped value; Ladybug4j's overflow error is pinned by unit tests.
      if (entry.intent().equals("beyond-native") && "wraps".equals(entry.nativeFailure())) {
        return e.getMessage().startsWith("Overflow exception: ")
            ? null
            : "native wraps, but Ladybug4j fails with " + e.getMessage();
      }
      if (entry.intent().equals("bound")
          || entry.intent().equals("unsupported")
          || entry.intent().equals("beyond-native")) {
        return "unexpected binder error: " + e.getMessage();
      }
      String outcome = outcomeMismatch(withDecimalCount(entry.message()), e.getMessage());
      if (outcome != null) {
        return outcome;
      }
      String text = e.span().textOf(entry.query());
      if (e.span().startOffset() != entry.spanStart() || !text.equals(entry.spanText())) {
        return "span "
            + e.span()
            + " '"
            + text
            + "' but expected '"
            + entry.spanText()
            + "' at "
            + entry.spanStart();
      }
      return null;
    } catch (UnsupportedFeatureException e) {
      if (!entry.intent().equals("unsupported")) {
        return "unexpected unsupported feature: " + e.getMessage();
      }
      // A native crash or internal error is reported as the stable unsupported diagnostic.
      if (!entry.outcome().equals("bound") && entry.nativeFailure() == null) {
        return "unsupported, but native does not bind it: " + entry.outcome();
      }
      return e.diagnosticId().equals(entry.feature())
          ? null
          : "feature " + e.diagnosticId() + " but expected " + entry.feature();
    }
    if (entry.intent().equals("beyond-native") && "error-message".equals(entry.nativeFailure())) {
      return "bound, but native and Ladybug4j reject it";
    }
    if (entry.intent().equals("beyond-native") && "wraps".equals(entry.nativeFailure())) {
      return "bound, but Ladybug4j rejects the value native wraps";
    }
    // Native fails internally; Ladybug4j binds on purpose, and unit tests pin the result.
    if (entry.intent().equals("beyond-native")) {
      return null;
    }
    // A value error over a parameter, which neither native nor Ladybug4j folds, is raised when the
    // statement executes; the execution tests pin it.
    if (entry.intent().equals("overflow-error") && "execute".equals(entry.phase())) {
      return null;
    }
    if (!entry.intent().equals("bound")) {
      return "bound, but native intent is " + entry.intent();
    }
    List<BoundStatementResult.Column> columns = bound.statementResult().columns();
    List<String> actual = new ArrayList<>();
    for (BoundStatementResult.Column column : columns) {
      // A decimal column also carries its precision and scale, which native's type ID lacks.
      boolean decimal = column.type().id() == LogicalTypeId.DECIMAL;
      actual.add(
          column.name()
              + ":"
              + column.type().id().nativeCode()
              + (decimal ? ":" + column.type() : ""));
    }
    List<String> expected = new ArrayList<>();
    for (NativeFixtures.CorpusColumn column : entry.columns()) {
      expected.add(
          column.name()
              + ":"
              + column.typeId()
              + (column.type() == null ? "" : ":" + column.type()));
    }
    if (!actual.equals(expected)) {
      return "columns " + actual + " but native " + expected;
    }
    BoundRegularQuery query = (BoundRegularQuery) bound;
    NormalizedQueryPart part = query.singleQueries().get(0).queryParts().get(0);
    // A parameter projection is never folded; its values are execution tests.
    if (part.readingClauses().isEmpty()
        && entry.rows().size() == 1
        && entry.parameters().asMap().isEmpty()) {
      List<String> values = new ArrayList<>();
      List<String> nativeValues = new ArrayList<>(entry.rows().get(0));
      List<BoundExpression> items = part.projectionBody().projectionExpressions();
      for (int i = items.size() - 1; i >= 0; i--) {
        // A list-valued constant has no literal form and an aggregate is never folded; both stay
        // bound, and execution tests pin their values.
        if (!(items.get(i) instanceof LiteralExpression) && unfoldable(items.get(i))) {
          nativeValues.remove(i);
        }
      }
      for (BoundExpression expression : items) {
        if (!(expression instanceof LiteralExpression literal)) {
          if (unfoldable(expression)) {
            continue;
          }
          return "projection " + expression.render() + " is not folded to a constant";
        }
        values.add(literal.isNull() ? null : literal.value().render());
      }
      if (!values.equals(nativeValues)) {
        return "folded values " + values + " but native " + nativeValues;
      }
    }
    return null;
  }

  /**
   * Why {@code actual} lacks the outcome of native's captured message, or null when it has it: the
   * same category and every quoted fragment of native's message (test-policy "Open-question
   * categories of the semantic oracle area"), not native's exact wording.
   */
  private static String outcomeMismatch(String nativeMessage, String actual) {
    if (!NativeErrors.category(nativeMessage).equals(NativeErrors.category(actual))) {
      return "message " + actual + " but native " + nativeMessage;
    }
    for (String fragment : NativeErrors.quotedFragments(nativeMessage)) {
      if (!actual.contains(fragment)) {
        return "message " + actual + " does not name " + fragment + ", native " + nativeMessage;
      }
    }
    return null;
  }

  /**
   * Native's message, with Ladybug4j's two COUNT-over-decimal overloads at the end of a COUNT
   * mismatch's "Expected:" list.
   */
  private static String withDecimalCount(String nativeMessage) {
    if (nativeMessage == null
        || !nativeMessage.startsWith("Binder exception: Function COUNT did not receive")) {
      return nativeMessage;
    }
    return nativeMessage.substring(0, nativeMessage.length() - 1)
        + "          DISTINCT (DECIMAL) -> INT64\n          (DECIMAL) -> INT64\n\n";
  }

  private static boolean unfoldable(BoundExpression expression) {
    return isNested(expression)
        || expression instanceof BoundExpression.AggregateFunctionExpression;
  }

  private static boolean isNested(BoundExpression expression) {
    return switch (expression.type().id()) {
      case LIST, ARRAY, STRUCT, MAP, UNION -> true;
      default -> false;
    };
  }

  @Test
  void everyCorpusEntryAgreesWithTheNativeOracle() {
    List<String> failures = new ArrayList<>();
    for (NativeFixtures.CorpusEntry entry : NativeFixtures.corpusEntries()) {
      String mismatch;
      try {
        mismatch = mismatch(entry);
      } catch (RuntimeException e) {
        mismatch = "crashed: " + e;
      }
      if (mismatch != null) {
        failures.add(entry.id() + ": " + mismatch);
      }
    }
    assertTrue(
        failures.isEmpty(), failures.size() + " mismatches:\n" + String.join("\n", failures));
  }

  @Test
  void aPerturbedExpectationIsDetected() {
    NativeFixtures.CorpusEntry q1 = NativeFixtures.corpusEntry("benchmark-q01");
    NativeFixtures.CorpusEntry renamed =
        new NativeFixtures.CorpusEntry(
            q1.id(),
            q1.intent(),
            q1.query(),
            q1.feature(),
            q1.nativeFailure(),
            q1.spanText(),
            q1.spanStart(),
            q1.outcome(),
            q1.phase(),
            q1.message(),
            List.of(new NativeFixtures.CorpusColumn("p.firstNameX", 50), q1.columns().get(1)),
            q1.rows(),
            q1.parameters());
    assertNotNull(mismatch(renamed));
    NativeFixtures.CorpusEntry error = NativeFixtures.corpusEntry("variable-unknown");
    String message = error.message();
    String otherCategory = "Catalog exception" + message.substring(message.indexOf(": "));
    assertNotNull(mismatch(withMessage(error, otherCategory)));
    assertNotNull(mismatch(withMessage(error, message + " \"absent\"")));
  }

  private static NativeFixtures.CorpusEntry withMessage(
      NativeFixtures.CorpusEntry entry, String message) {
    return new NativeFixtures.CorpusEntry(
        entry.id(),
        entry.intent(),
        entry.query(),
        entry.feature(),
        entry.nativeFailure(),
        entry.spanText(),
        entry.spanStart(),
        entry.outcome(),
        entry.phase(),
        message,
        entry.columns(),
        entry.rows(),
        entry.parameters());
  }

  @Test
  void coverageOfFunctionsTemplatesAndFeatures() {
    Set<String> usedFunctions = new TreeSet<>();
    Set<String> features = new TreeSet<>();
    List<String> messages = new ArrayList<>();
    for (NativeFixtures.CorpusEntry entry : NativeFixtures.corpusEntries()) {
      if (entry.feature() != null) {
        features.add(entry.feature());
      }
      if (entry.message() != null) {
        messages.add(entry.message());
      }
      if (entry.intent().equals("bound")) {
        BoundRegularQuery query =
            (BoundRegularQuery)
                Binder.bind(
                    BinderFixtures.parse(entry.query()),
                    NativeFixtures.snapshotFor(entry),
                    REGISTRY,
                    TestConstants.evaluator(),
                    entry.parameters());
        for (NormalizedSingleQuery single : query.singleQueries()) {
          for (NormalizedQueryPart part : single.queryParts()) {
            for (BoundReadingClause reading : part.readingClauses()) {
              switch (reading) {
                case BoundMatchClause match ->
                    match.predicate().ifPresent(p -> collectFunctions(p, usedFunctions));
                case io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause unwind ->
                    collectFunctions(unwind.inExpression(), usedFunctions);
                case io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause call ->
                    call.predicate().ifPresent(p -> collectFunctions(p, usedFunctions));
              }
            }
            BoundProjectionBody body = part.projectionBody();
            List<BoundExpression> expressions = new ArrayList<>(body.projectionExpressions());
            expressions.addAll(body.aggregateExpressions());
            expressions.addAll(body.orderByExpressions());
            for (BoundExpression expression : expressions) {
              collectFunctions(expression, usedFunctions);
            }
          }
        }
      }
    }
    for (var descriptor : REGISTRY.descriptors()) {
      // The underscore names are internal kernels, covered by their own differential tests.
      if (!descriptor.name().startsWith("_")
          && descriptor.overloads().stream().anyMatch(o -> o.isImplemented())) {
        // An alias entry binds to its function's overloads, e.g. DATE to TO_DATE and
        // ARRAY_APPEND to LIST_APPEND, so the bound name is the overloads' name.
        String name = descriptor.overloads().getFirst().name();
        assertTrue(usedFunctions.contains(name), "no bound corpus entry exercises " + name);
      }
    }
    for (String template : TEMPLATES) {
      assertTrue(
          messages.stream().anyMatch(message -> message.contains(template)),
          "no corpus entry for native message template " + template);
    }
    Set<String> reachable = new TreeSet<>();
    for (SupportEntry contract : BinderContracts.all()) {
      if (contract.status() != SupportStatus.IMPLEMENTED
          && !NOT_REACHABLE_BY_BINDING.contains(contract.diagnosticId())) {
        reachable.add(contract.diagnosticId());
      }
    }
    reachable.add(FunctionContracts.UNSUPPORTED_BUILTIN.diagnosticId());
    // The table functions this engine does not implement fail while binding a CALL.
    reachable.add(FunctionContracts.TABLE_FUNCTIONS.diagnosticId());
    assertEquals(reachable, features);
  }

  private static void collectFunctions(BoundExpression expression, Set<String> names) {
    switch (expression) {
      case BoundExpression.ScalarFunctionExpression function ->
          names.add(function.overload().name());
      case BoundExpression.AggregateFunctionExpression aggregate ->
          names.add(aggregate.overload().name());
      case LiteralExpression literal -> {
        if (literal.alias() != null) {
          // Folded constants keep their call rendering, e.g. LESS_THAN(1,2) or TO_DATE(...).
          int paren = literal.alias().indexOf('(');
          if (paren > 0) {
            names.add(literal.alias().substring(0, paren));
          }
        }
      }
      default -> {}
    }
    for (BoundExpression child : expression.children()) {
      collectFunctions(child, names);
    }
  }
}
