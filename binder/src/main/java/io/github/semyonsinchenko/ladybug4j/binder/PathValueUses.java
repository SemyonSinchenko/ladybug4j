package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedCaseExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedSubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.query.CallClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.NodePattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElementChain;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.PropertyEntry;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReadingClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.RelPattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SortItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.UnwindClause;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * Which parts of a named path or recursive relationship value a statement reads, by variable name,
 * from the parsed statement before binding. A variable is <em>whole</em> when some use may need the
 * entire value (returned, compared, collected, passed to a function other than the part readers
 * below); otherwise its uses read only parts:
 *
 * <ul>
 *   <li>{@code length(v)}, {@code v IS NULL}, {@code v IS NOT NULL}, {@code is_trail(v)}, {@code
 *       is_acyclic(v)}: no property;
 *   <li>{@code properties(nodes(v), 'x')} and {@code properties(rels(v), 'x')}: property {@code x}
 *       of the node or relationship elements;
 *   <li>{@code size(nodes(v))}, {@code id(nodes(v)[k])}, {@code label(rels(v)[k])}: base fields
 *       only; {@code nodes(v)[k].x}: property {@code x};
 *   <li>a bare {@code v} carried by a {@code WITH} that neither deduplicates nor aggregates.
 * </ul>
 *
 * <p>The scan is by name and covers every single query, part and subquery of the statement, so a
 * name used for two different variables reads as the union of both, and a name reused for another
 * kind of variable reads as whole: both only keep more fields. A {@code *} projection other than a
 * plain {@code WITH *} makes every variable whole.
 *
 * <p>Lifetime: built once per statement before binding; immutable afterwards.
 */
final class PathValueUses {

  /**
   * The parts of one variable's value that its uses read; property names upper-case, as the binder
   * matches them case-insensitively.
   */
  record Parts(boolean whole, Set<String> nodeProperties, Set<String> relProperties) {}

  private static final Parts WHOLE = new Parts(true, Set.of(), Set.of());

  private final Predicate<String> isAggregate;
  private final Set<String> whole = new HashSet<>();
  private final Map<String, Set<String>> nodeProperties = new HashMap<>();
  private final Map<String, Set<String>> relProperties = new HashMap<>();
  private boolean everythingWhole;

  private PathValueUses(Predicate<String> isAggregate) {
    this.isAggregate = isAggregate;
  }

  /**
   * The uses in {@code query}; {@code isAggregate} tells an aggregate function from a scalar one by
   * its upper-case name.
   */
  static PathValueUses of(RegularQuery query, Predicate<String> isAggregate) {
    PathValueUses uses = new PathValueUses(isAggregate);
    for (SingleQuery single : query.singleQueries()) {
      uses.visitSingle(single);
    }
    return uses;
  }

  /** The parts the uses of {@code variableName} read; an empty name is never read. */
  Parts parts(String variableName) {
    if (variableName.isEmpty()) {
      return new Parts(false, Set.of(), Set.of());
    }
    if (everythingWhole || whole.contains(variableName)) {
      return WHOLE;
    }
    return new Parts(
        false,
        Set.copyOf(nodeProperties.getOrDefault(variableName, Set.of())),
        Set.copyOf(relProperties.getOrDefault(variableName, Set.of())));
  }

  private void visitSingle(SingleQuery single) {
    for (QueryPart part : single.queryParts()) {
      for (ReadingClause reading : part.readingClauses()) {
        visitReading(reading);
      }
      visitBody(part.withProjection(), true);
      part.withWhere().ifPresent(this::visit);
    }
    for (ReadingClause reading : single.readingClauses()) {
      visitReading(reading);
    }
    if (single.returnClause() != null) {
      visitBody(single.returnClause().projectionBody(), false);
    }
  }

  private void visitReading(ReadingClause reading) {
    switch (reading) {
      case MatchClause match -> {
        for (PatternElement element : match.patternElements()) {
          visitPattern(element);
        }
        match.where().ifPresent(this::visit);
      }
      case UnwindClause unwind -> visit(unwind.expression());
      case CallClause call -> {
        visit(call.function());
        call.where().ifPresent(this::visit);
      }
    }
  }

  private void visitPattern(PatternElement element) {
    visitNode(element.firstNode());
    for (PatternElementChain chain : element.chains()) {
      visitRel(chain.relationship());
      visitNode(chain.node());
    }
  }

  private void visitNode(NodePattern node) {
    for (PropertyEntry entry : node.properties()) {
      visit(entry.value());
    }
  }

  private void visitRel(RelPattern rel) {
    for (PropertyEntry entry : rel.properties()) {
      visit(entry.value());
    }
    rel.recursive()
        .ifPresent(
            recursive -> {
              recursive.where().ifPresent(this::visit);
              recursive.relProjections().forEach(this::visit);
              recursive.nodeProjections().forEach(this::visit);
            });
  }

  /**
   * A projection: a bare variable item of a {@code WITH} that neither deduplicates nor aggregates
   * only carries its value; every other item is a use.
   */
  private void visitBody(ProjectionBody body, boolean with) {
    boolean carries = with && !body.distinct() && !aggregates(body);
    for (ProjectionItem item : body.items()) {
      if (item.kind() == ProjectionItem.Kind.STAR) {
        if (!carries) {
          everythingWhole = true;
        }
        continue;
      }
      ParsedExpression expression = item.requireExpression();
      if (carries
          && expression instanceof ParsedVariableExpression variable
          && item.alias().map(alias -> alias.equals(variable.variableName())).orElse(true)) {
        continue;
      }
      visit(expression);
    }
    for (SortItem sort : body.orderBy()) {
      visit(sort.expression());
    }
    body.skip().ifPresent(this::visit);
    body.limit().ifPresent(this::visit);
  }

  private boolean aggregates(ProjectionBody body) {
    for (ProjectionItem item : body.items()) {
      if (item.expression().isPresent() && containsAggregate(item.expression().get())) {
        return true;
      }
    }
    return false;
  }

  private boolean containsAggregate(ParsedExpression expression) {
    if (expression instanceof ParsedFunctionExpression function
        && isAggregate.test(upper(function.functionName()))) {
      return true;
    }
    for (ParsedExpression child : expression.children()) {
      if (containsAggregate(child)) {
        return true;
      }
    }
    return false;
  }

  private void visit(ParsedExpression expression) {
    if (expression instanceof ParsedVariableExpression variable) {
      whole.add(variable.variableName());
      return;
    }
    if (expression instanceof ParsedSubqueryExpression subquery) {
      for (PatternElement element : subquery.patternElements()) {
        visitPattern(element);
      }
      subquery.where().ifPresent(this::visit);
      return;
    }
    if (readsParts(expression)) {
      return;
    }
    if (expression instanceof ParsedLambdaExpression lambda) {
      // The body is held apart from the (empty) child list; a lambda variable that shadows a path
      // name only makes that name whole.
      visit(lambda.body());
      return;
    }
    if (expression instanceof ParsedCaseExpression caseExpression) {
      caseExpression.caseOperand().ifPresent(this::visit);
      for (ParsedCaseExpression.Alternative alternative : caseExpression.alternatives()) {
        visit(alternative.when());
        visit(alternative.then());
      }
      caseExpression.elseExpression().ifPresent(this::visit);
      return;
    }
    for (ParsedExpression child : expression.children()) {
      visit(child);
    }
  }

  /**
   * Records {@code expression} when it is one of the part reads of a variable, visiting only its
   * other operands; false when it is not one.
   */
  private boolean readsParts(ParsedExpression expression) {
    if (expression instanceof ParsedOperatorExpression operator
        && (operator.type() == ExpressionType.IS_NULL
            || operator.type() == ExpressionType.IS_NOT_NULL)
        && operator.children().size() == 1
        && operator.children().getFirst() instanceof ParsedVariableExpression variable) {
      touch(variable.variableName());
      return true;
    }
    // A star lookup reads every field, so it is a whole use.
    if (expression instanceof ParsedPropertyExpression property && !property.isStar()) {
      Optional<Element> element = element(property.child());
      if (element.isEmpty()) {
        return false;
      }
      element.get().add(this, property.propertyName());
      visit(element.get().index());
      return true;
    }
    if (!(expression instanceof ParsedFunctionExpression function)) {
      return false;
    }
    String name = upper(function.functionName());
    var children = function.children();
    switch (name) {
      case "LENGTH", "IS_TRAIL", "IS_ACYCLIC" -> {
        if (children.size() == 1 && children.getFirst() instanceof ParsedVariableExpression v) {
          touch(v.variableName());
          return true;
        }
        return false;
      }
      case "SIZE" -> {
        Optional<Elements> elements = children.size() == 1 ? elements(children.getFirst()) : null;
        if (elements == null || elements.isEmpty()) {
          return false;
        }
        touch(elements.get().variable());
        return true;
      }
      case "PROPERTIES" -> {
        if (children.size() != 2
            || !(children.get(1) instanceof ParsedLiteralExpression literal)
            || !(literal.value() instanceof LiteralValue.StringValue key)) {
          return false;
        }
        Optional<Elements> elements = elements(children.getFirst());
        if (elements.isEmpty()) {
          return false;
        }
        elements.get().add(this, key.value());
        return true;
      }
      case "ID", "LABEL", "LABELS" -> {
        Optional<Element> element = children.size() == 1 ? element(children.getFirst()) : null;
        if (element == null || element.isEmpty()) {
          return false;
        }
        touch(element.get().elements().variable());
        visit(element.get().index());
        return true;
      }
      default -> {
        return false;
      }
    }
  }

  /** {@code nodes(v)} or {@code rels(v)} of a variable {@code v}. */
  private record Elements(String variable, boolean nodes) {
    void add(PathValueUses uses, String property) {
      uses.touch(variable);
      (nodes ? uses.nodeProperties : uses.relProperties)
          .computeIfAbsent(variable, ignored -> new TreeSet<>())
          .add(upper(property));
    }
  }

  /** {@code nodes(v)[k]} or {@code rels(v)[k]}: {@code list_extract} of the elements. */
  private record Element(Elements elements, ParsedExpression index) {
    void add(PathValueUses uses, String property) {
      elements.add(uses, property);
    }
  }

  private static Optional<Elements> elements(ParsedExpression expression) {
    if (expression instanceof ParsedFunctionExpression function
        && function.children().size() == 1
        && function.children().getFirst() instanceof ParsedVariableExpression variable) {
      String name = upper(function.functionName());
      if (name.equals("NODES") || name.equals("RELS")) {
        return Optional.of(new Elements(variable.variableName(), name.equals("NODES")));
      }
    }
    return Optional.empty();
  }

  private static Optional<Element> element(ParsedExpression expression) {
    if (expression instanceof ParsedFunctionExpression function
        && function.children().size() == 2) {
      String name = upper(function.functionName());
      if (name.equals("LIST_EXTRACT") || name.equals("LIST_ELEMENT")) {
        return elements(function.children().getFirst())
            .map(elements -> new Element(elements, function.children().get(1)));
      }
    }
    return Optional.empty();
  }

  /** Records that {@code variable} is used, so it has an (empty) entry. */
  private void touch(String variable) {
    nodeProperties.computeIfAbsent(variable, ignored -> new TreeSet<>());
    relProperties.computeIfAbsent(variable, ignored -> new TreeSet<>());
  }

  private static String upper(String name) {
    return name.toUpperCase(Locale.ROOT);
  }
}
