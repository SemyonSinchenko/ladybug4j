package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.antlr.CypherLexer;
import io.github.semyonsinchenko.ladybug4j.parser.antlr.CypherParser;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedCaseExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedOperatorExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedParameterExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedSubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.model.QueryRelType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.model.SubqueryType;
import io.github.semyonsinchenko.ladybug4j.parser.query.ArrowDirection;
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
import io.github.semyonsinchenko.ladybug4j.parser.query.RecursiveRelPatternInfo;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.RelPattern;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReturnClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SortItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.UnwindClause;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;
import org.antlr.v4.runtime.tree.TerminalNode;

/**
 * Port of native {@code Transformer} for the benchmark subset: converts the generated parse tree
 * into the immutable AST, reproducing native raw-name rules, and rejects every other accepted
 * construct with {@link UnsupportedSyntaxException} at its first occurrence in source order.
 *
 * <p>Context text ({@code getText()}) concatenates every token of the context, including {@code SP}
 * tokens and therefore comments, exactly as the C++ runtime does; native raw names depend on that.
 */
final class Transformer {

  private static final BigInteger INT64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger INT64_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  private final InputPositions positions;
  private final TokenStream tokens;

  /** Parameters of the statement being transformed, in transformation order. */
  private final List<ParsedParameterExpression> parameters = new ArrayList<>();

  Transformer(InputPositions positions, TokenStream tokens) {
    this.positions = positions;
    this.tokens = tokens;
  }

  List<Statement> transform(CypherParser.IC_StatementsContext root) {
    List<Statement> statements = new ArrayList<>();
    for (CypherParser.OC_CypherContext cypher : root.oC_Cypher()) {
      CypherParser.OC_AnyCypherOptionContext option = cypher.oC_AnyCypherOption();
      if (option != null) {
        throw unsupported(
            option.oC_Explain() != null ? UnsupportedSyntax.EXPLAIN : UnsupportedSyntax.PROFILE,
            option);
      }
      statements.add(transformStatement(cypher.oC_Statement()));
    }
    return List.copyOf(statements);
  }

  private Statement transformStatement(CypherParser.OC_StatementContext ctx) {
    if (ctx.oC_Query() != null) {
      return transformQuery(ctx.oC_Query());
    }
    if (ctx.iC_CreateUser() != null || ctx.iC_CreateRole() != null) {
      // Native hands these to transformer extensions; with none loaded it raises this error.
      throw new ParserException(
          "Failed parse the statement. Do you forget to load the extension?", 0, 0, null);
    }
    throw unsupported(statementFeature(ctx), ctx);
  }

  private static UnsupportedSyntax statementFeature(CypherParser.OC_StatementContext ctx) {
    if (ctx.iC_Analyze() != null) {
      return UnsupportedSyntax.ANALYZE;
    } else if (ctx.iC_CreateNodeTable() != null || ctx.iC_CreateRelTable() != null) {
      return UnsupportedSyntax.CREATE_TABLE;
    } else if (ctx.iC_CreateIndex() != null) {
      return UnsupportedSyntax.CREATE_INDEX;
    } else if (ctx.iC_CreateSequence() != null) {
      return UnsupportedSyntax.CREATE_SEQUENCE;
    } else if (ctx.iC_CreateType() != null) {
      return UnsupportedSyntax.CREATE_TYPE;
    } else if (ctx.iC_Drop() != null) {
      return UnsupportedSyntax.DROP;
    } else if (ctx.iC_AlterTable() != null || ctx.iC_CommentOn() != null) {
      return UnsupportedSyntax.ALTER;
    } else if (ctx.iC_CopyFrom() != null || ctx.iC_CopyFromByColumn() != null) {
      return UnsupportedSyntax.COPY_FROM;
    } else if (ctx.iC_CopyTO() != null) {
      return UnsupportedSyntax.COPY_TO;
    } else if (ctx.iC_StandaloneCall() != null) {
      return ctx.iC_StandaloneCall().oC_FunctionInvocation() != null
          ? UnsupportedSyntax.STANDALONE_CALL_FUNCTION
          : UnsupportedSyntax.STANDALONE_CALL;
    } else if (ctx.iC_CreateMacro() != null) {
      return UnsupportedSyntax.CREATE_MACRO;
    } else if (ctx.iC_Transaction() != null) {
      return UnsupportedSyntax.TRANSACTION;
    } else if (ctx.iC_Extension() != null) {
      return UnsupportedSyntax.EXTENSION;
    } else if (ctx.iC_ExportDatabase() != null) {
      return UnsupportedSyntax.EXPORT_DATABASE;
    } else if (ctx.iC_ImportDatabase() != null) {
      return UnsupportedSyntax.IMPORT_DATABASE;
    } else if (ctx.iC_AttachDatabase() != null) {
      return UnsupportedSyntax.ATTACH_DATABASE;
    } else if (ctx.iC_DetachDatabase() != null) {
      return UnsupportedSyntax.DETACH_DATABASE;
    } else if (ctx.iC_UseDatabase() != null) {
      return UnsupportedSyntax.USE_DATABASE;
    } else if (ctx.iC_CreateGraph() != null) {
      return UnsupportedSyntax.CREATE_GRAPH;
    } else if (ctx.iC_UseGraph() != null) {
      return UnsupportedSyntax.USE_GRAPH;
    }
    throw new IllegalStateException("unhandled statement alternative: " + ctx.getText());
  }

  // Queries and clauses

  private RegularQuery transformQuery(CypherParser.OC_QueryContext ctx) {
    parameters.clear();
    CypherParser.OC_RegularQueryContext regularQuery = ctx.oC_RegularQuery();
    if (!regularQuery.oC_Return().isEmpty()) {
      throw new IllegalStateException("RETURN-not-at-end must have been reported by the parser");
    }
    List<SingleQuery> singleQueries = new ArrayList<>();
    List<Boolean> unionAll = new ArrayList<>();
    singleQueries.add(transformSingleQuery(regularQuery.oC_SingleQuery()));
    // Native transformQuery: every UNION arm in order, with its ALL flag.
    for (CypherParser.OC_UnionContext union : regularQuery.oC_Union()) {
      singleQueries.add(transformSingleQuery(union.oC_SingleQuery()));
      unionAll.add(union.ALL() != null);
    }
    return new RegularQuery(singleQueries, unionAll, firstParameters(), span(ctx));
  }

  /**
   * The first occurrence of each parameter name of the statement, in source order. Clauses are not
   * always transformed in source order, so the order comes from the spans.
   */
  private List<ParsedParameterExpression> firstParameters() {
    List<ParsedParameterExpression> bySource = new ArrayList<>(parameters);
    bySource.sort(Comparator.comparingInt(parameter -> parameter.span().startOffset()));
    Set<String> names = new HashSet<>();
    List<ParsedParameterExpression> first = new ArrayList<>();
    for (ParsedParameterExpression parameter : bySource) {
      if (names.add(parameter.name())) {
        first.add(parameter);
      }
    }
    return first;
  }

  private SingleQuery transformSingleQuery(CypherParser.OC_SingleQueryContext ctx) {
    List<QueryPart> queryParts = new ArrayList<>();
    CypherParser.OC_SinglePartQueryContext singlePart;
    if (ctx.oC_MultiPartQuery() != null) {
      for (CypherParser.IC_QueryPartContext queryPart : ctx.oC_MultiPartQuery().iC_QueryPart()) {
        queryParts.add(transformQueryPart(queryPart));
      }
      singlePart = ctx.oC_MultiPartQuery().oC_SinglePartQuery();
    } else {
      singlePart = ctx.oC_SinglePartQuery();
    }
    List<ReadingClause> readingClauses = transformReadingClauses(singlePart.oC_ReadingClause());
    if (!singlePart.oC_UpdatingClause().isEmpty()) {
      throw unsupportedUpdatingClause(singlePart.oC_UpdatingClause(0));
    }
    return new SingleQuery(
        queryParts, readingClauses, transformReturn(singlePart.oC_Return()), span(ctx));
  }

  private QueryPart transformQueryPart(CypherParser.IC_QueryPartContext ctx) {
    List<ReadingClause> readingClauses = transformReadingClauses(ctx.oC_ReadingClause());
    if (!ctx.oC_UpdatingClause().isEmpty()) {
      throw unsupportedUpdatingClause(ctx.oC_UpdatingClause(0));
    }
    CypherParser.OC_WithContext with = ctx.oC_With();
    ProjectionBody projection = transformProjectionBody(with.oC_ProjectionBody());
    Optional<ParsedExpression> where =
        with.oC_Where() == null
            ? Optional.empty()
            : Optional.of(transformExpression(with.oC_Where().oC_Expression()));
    return new QueryPart(readingClauses, projection, where, span(ctx));
  }

  private List<ReadingClause> transformReadingClauses(
      List<CypherParser.OC_ReadingClauseContext> contexts) {
    List<ReadingClause> readingClauses = new ArrayList<>(contexts.size());
    for (CypherParser.OC_ReadingClauseContext readingClause : contexts) {
      readingClauses.add(transformReadingClause(readingClause));
    }
    return readingClauses;
  }

  private ReadingClause transformReadingClause(CypherParser.OC_ReadingClauseContext ctx) {
    if (ctx.oC_Match() != null) {
      return transformMatch(ctx.oC_Match());
    } else if (ctx.oC_Unwind() != null) {
      CypherParser.OC_UnwindContext unwind = ctx.oC_Unwind();
      return new UnwindClause(
          transformExpression(unwind.oC_Expression()),
          transformVariable(unwind.oC_Variable()),
          span(unwind));
    } else if (ctx.iC_InQueryCall() != null) {
      return transformInQueryCall(ctx.iC_InQueryCall());
    }
    throw unsupported(UnsupportedSyntax.LOAD_FROM, ctx);
  }

  /** Native {@code transformInQueryCall}. */
  private CallClause transformInQueryCall(CypherParser.IC_InQueryCallContext ctx) {
    List<CallClause.YieldItem> yieldItems = new ArrayList<>();
    if (ctx.oC_YieldItems() != null) {
      for (CypherParser.OC_YieldItemContext item : ctx.oC_YieldItems().oC_YieldItem()) {
        List<CypherParser.OC_VariableContext> variables = item.oC_Variable();
        yieldItems.add(
            variables.size() == 2
                ? new CallClause.YieldItem(
                    transformVariable(variables.get(0)),
                    Optional.of(transformVariable(variables.get(1))))
                : new CallClause.YieldItem(transformVariable(variables.get(0)), Optional.empty()));
      }
    }
    return new CallClause(
        transformFunctionInvocation(ctx.oC_FunctionInvocation()),
        ctx.oC_Where() == null
            ? Optional.empty()
            : Optional.of(transformExpression(ctx.oC_Where().oC_Expression())),
        yieldItems,
        span(ctx));
  }

  private UnsupportedSyntaxException unsupportedUpdatingClause(
      CypherParser.OC_UpdatingClauseContext ctx) {
    UnsupportedSyntax feature;
    if (ctx.oC_Create() != null) {
      feature = UnsupportedSyntax.CREATE_CLAUSE;
    } else if (ctx.oC_Merge() != null) {
      feature = UnsupportedSyntax.MERGE_CLAUSE;
    } else if (ctx.oC_Set() != null) {
      feature = UnsupportedSyntax.SET_CLAUSE;
    } else {
      feature = UnsupportedSyntax.DELETE_CLAUSE;
    }
    return unsupported(feature, ctx);
  }

  private MatchClause transformMatch(CypherParser.OC_MatchContext ctx) {
    List<PatternElement> patternElements = transformPattern(ctx.oC_Pattern());
    Optional<ParsedExpression> where =
        ctx.oC_Where() == null
            ? Optional.empty()
            : Optional.of(transformExpression(ctx.oC_Where().oC_Expression()));
    if (ctx.iC_Hint() != null) {
      throw unsupported(UnsupportedSyntax.JOIN_HINT, ctx.iC_Hint());
    }
    MatchClauseType type =
        ctx.OPTIONAL() == null ? MatchClauseType.MATCH : MatchClauseType.OPTIONAL_MATCH;
    return new MatchClause(patternElements, type, where, span(ctx));
  }

  // Graph patterns

  private List<PatternElement> transformPattern(CypherParser.OC_PatternContext ctx) {
    List<PatternElement> patternElements = new ArrayList<>();
    for (CypherParser.OC_PatternPartContext patternPart : ctx.oC_PatternPart()) {
      Optional<String> pathName =
          patternPart.oC_Variable() == null
              ? Optional.empty()
              : Optional.of(transformVariable(patternPart.oC_Variable()));
      patternElements.add(
          transformPatternElement(
              patternPart.oC_AnonymousPatternPart().oC_PatternElement(),
              pathName,
              span(patternPart)));
    }
    return patternElements;
  }

  private PatternElement transformPatternElement(
      CypherParser.OC_PatternElementContext ctx, Optional<String> pathName, SourceSpan span) {
    if (ctx.oC_PatternElement() != null) {
      // Parenthesized pattern element; native unwraps it.
      return transformPatternElement(ctx.oC_PatternElement(), pathName, span);
    }
    NodePattern firstNode = transformNodePattern(ctx.oC_NodePattern());
    List<PatternElementChain> chains = new ArrayList<>();
    for (CypherParser.OC_PatternElementChainContext chain : ctx.oC_PatternElementChain()) {
      chains.add(transformPatternElementChain(chain));
    }
    return new PatternElement(pathName, firstNode, chains, span);
  }

  private PatternElementChain transformPatternElementChain(
      CypherParser.OC_PatternElementChainContext ctx) {
    RelPattern relationship = transformRelationshipPattern(ctx.oC_RelationshipPattern());
    NodePattern node = transformNodePattern(ctx.oC_NodePattern());
    return new PatternElementChain(relationship, node, span(ctx));
  }

  private NodePattern transformNodePattern(CypherParser.OC_NodePatternContext ctx) {
    Optional<String> variable =
        ctx.oC_Variable() == null
            ? Optional.empty()
            : Optional.of(transformVariable(ctx.oC_Variable()));
    List<String> labels = new ArrayList<>();
    if (ctx.oC_NodeLabels() != null) {
      for (CypherParser.OC_LabelNameContext label : ctx.oC_NodeLabels().oC_LabelName()) {
        labels.add(transformLabelName(label));
      }
    }
    List<PropertyEntry> properties =
        ctx.iC_Properties() == null ? List.of() : transformProperties(ctx.iC_Properties());
    return new NodePattern(variable, labels, properties, span(ctx));
  }

  private RelPattern transformRelationshipPattern(CypherParser.OC_RelationshipPatternContext ctx) {
    CypherParser.OC_RelationshipDetailContext detail = ctx.oC_RelationshipDetail();
    Optional<String> variable = Optional.empty();
    List<String> relTypes = new ArrayList<>();
    List<PropertyEntry> properties = List.of();
    QueryRelType relType = QueryRelType.NON_RECURSIVE;
    Optional<RecursiveRelPatternInfo> recursive = Optional.empty();
    if (detail != null) {
      if (detail.oC_Variable() != null) {
        variable = Optional.of(transformVariable(detail.oC_Variable()));
      }
      if (detail.oC_RelationshipTypes() != null) {
        for (CypherParser.OC_RelTypeNameContext relTypeName :
            detail.oC_RelationshipTypes().oC_RelTypeName()) {
          relTypes.add(transformSchemaName(relTypeName.oC_SchemaName()));
        }
      }
      if (detail.iC_RecursiveDetail() != null) {
        relType = recursiveRelType(detail.iC_RecursiveDetail());
        RecursiveRelPatternInfo info = transformRecursiveDetail(detail.iC_RecursiveDetail());
        CypherParser.IC_RecursiveTypeContext type = detail.iC_RecursiveDetail().iC_RecursiveType();
        if (type != null && type.WSHORTEST() != null) {
          info =
              info.withWeightProperty(
                  transformSymbolicName(type.oC_PropertyKeyName().oC_SymbolicName()));
        }
        recursive = Optional.of(info);
      }
      if (detail.iC_Properties() != null) {
        properties = transformProperties(detail.iC_Properties());
      }
    }
    ArrowDirection direction;
    if (ctx.oC_LeftArrowHead() != null) {
      direction = ArrowDirection.LEFT;
    } else if (ctx.oC_RightArrowHead() != null) {
      direction = ArrowDirection.RIGHT;
    } else {
      direction = ArrowDirection.BOTH;
    }
    return new RelPattern(variable, relTypes, relType, direction, properties, recursive, span(ctx));
  }

  /** Native {@code transformRelationshipPattern}: the kind comes only from the type keyword. */
  private static QueryRelType recursiveRelType(CypherParser.IC_RecursiveDetailContext detail) {
    CypherParser.IC_RecursiveTypeContext type = detail.iC_RecursiveType();
    if (type == null) return QueryRelType.VARIABLE_LENGTH_WALK;
    if (type.WSHORTEST() != null) {
      return type.ALL() != null
          ? QueryRelType.ALL_WEIGHTED_SHORTEST
          : QueryRelType.WEIGHTED_SHORTEST;
    }
    if (type.SHORTEST() != null) {
      return type.ALL() != null ? QueryRelType.ALL_SHORTEST : QueryRelType.SHORTEST;
    }
    if (type.TRAIL() != null) return QueryRelType.VARIABLE_LENGTH_TRAIL;
    if (type.ACYCLIC() != null) return QueryRelType.VARIABLE_LENGTH_ACYCLIC;
    return QueryRelType.VARIABLE_LENGTH_WALK;
  }

  /**
   * Native bounds defaults: no range is {@code ("1", "")}, {@code *k} sets both texts to {@code k},
   * {@code *..u} leaves the lower bound at {@code 1}, and {@code *l..} leaves the upper bound
   * empty.
   */
  private RecursiveRelPatternInfo transformRecursiveDetail(
      CypherParser.IC_RecursiveDetailContext detail) {
    String lowerBound = "1";
    String upperBound = "";
    CypherParser.OC_RangeLiteralContext range = detail.oC_RangeLiteral();
    if (range != null) {
      if (range.oC_IntegerLiteral() != null) {
        lowerBound = range.oC_IntegerLiteral().getText();
        upperBound = lowerBound;
      }
      if (range.oC_LowerBound() != null) lowerBound = range.oC_LowerBound().getText();
      if (range.oC_UpperBound() != null) upperBound = range.oC_UpperBound().getText();
    }
    CypherParser.IC_RecursiveComprehensionContext comprehension =
        detail.iC_RecursiveComprehension();
    if (comprehension == null) {
      return new RecursiveRelPatternInfo(lowerBound, upperBound, span(detail));
    }
    Optional<ParsedExpression> where =
        comprehension.oC_Where() == null
            ? Optional.empty()
            : Optional.of(transformExpression(comprehension.oC_Where().oC_Expression()));
    List<CypherParser.IC_RecursiveProjectionItemsContext> projectionLists =
        comprehension.iC_RecursiveProjectionItems();
    boolean hasProjectionLists = !projectionLists.isEmpty();
    List<ParsedExpression> relProjections =
        hasProjectionLists ? transformComprehensionProjections(projectionLists.get(0)) : List.of();
    List<ParsedExpression> nodeProjections =
        hasProjectionLists ? transformComprehensionProjections(projectionLists.get(1)) : List.of();
    return new RecursiveRelPatternInfo(
        lowerBound,
        upperBound,
        Optional.of(transformVariable(comprehension.oC_Variable(0))),
        Optional.of(transformVariable(comprehension.oC_Variable(1))),
        where,
        relProjections,
        nodeProjections,
        hasProjectionLists,
        Optional.of(span(comprehension)),
        span(detail),
        Optional.empty());
  }

  /**
   * A comprehension projection list is transformed only because native keeps it; the binder rejects
   * the list before its items are used, so a {@code *} item is not expanded here.
   */
  private List<ParsedExpression> transformComprehensionProjections(
      CypherParser.IC_RecursiveProjectionItemsContext ctx) {
    CypherParser.OC_ProjectionItemsContext items = ctx.oC_ProjectionItems();
    if (items == null || items.STAR() != null) return List.of();
    List<ParsedExpression> expressions = new ArrayList<>();
    for (CypherParser.OC_ProjectionItemContext item : items.oC_ProjectionItem()) {
      expressions.add(transformExpression(item.oC_Expression()));
    }
    return expressions;
  }

  private List<PropertyEntry> transformProperties(CypherParser.IC_PropertiesContext ctx) {
    List<PropertyEntry> properties = new ArrayList<>();
    for (int i = 0; i < ctx.oC_PropertyKeyName().size(); i++) {
      String key = transformSymbolicName(ctx.oC_PropertyKeyName(i).oC_SymbolicName());
      properties.add(new PropertyEntry(key, transformExpression(ctx.oC_Expression(i))));
    }
    return properties;
  }

  // Projection

  private ReturnClause transformReturn(CypherParser.OC_ReturnContext ctx) {
    return new ReturnClause(transformProjectionBody(ctx.oC_ProjectionBody()), span(ctx));
  }

  private ProjectionBody transformProjectionBody(CypherParser.OC_ProjectionBodyContext ctx) {
    CypherParser.OC_ProjectionItemsContext itemsContext = ctx.oC_ProjectionItems();
    List<ProjectionItem> items = new ArrayList<>();
    if (itemsContext.STAR() != null) {
      items.add(ProjectionItem.star(positions.span(itemsContext.STAR().getSymbol())));
    }
    for (CypherParser.OC_ProjectionItemContext item : itemsContext.oC_ProjectionItem()) {
      ParsedExpression expression = transformExpression(item.oC_Expression());
      Optional<String> alias =
          item.AS() == null ? Optional.empty() : Optional.of(transformVariable(item.oC_Variable()));
      items.add(new ProjectionItem(expression, alias, span(item)));
    }
    List<SortItem> orderBy = new ArrayList<>();
    if (ctx.oC_Order() != null) {
      for (CypherParser.OC_SortItemContext sortItem : ctx.oC_Order().oC_SortItem()) {
        boolean ascending = sortItem.DESC() == null && sortItem.DESCENDING() == null;
        orderBy.add(
            new SortItem(transformExpression(sortItem.oC_Expression()), ascending, span(sortItem)));
      }
    }
    Optional<ParsedExpression> skip =
        ctx.oC_Skip() == null
            ? Optional.empty()
            : Optional.of(transformExpression(ctx.oC_Skip().oC_Expression()));
    Optional<ParsedExpression> limit =
        ctx.oC_Limit() == null
            ? Optional.empty()
            : Optional.of(transformExpression(ctx.oC_Limit().oC_Expression()));
    Optional<SourceSpan> orderBySpan =
        ctx.oC_Order() == null ? Optional.empty() : Optional.of(span(ctx.oC_Order()));
    return new ProjectionBody(
        ctx.DISTINCT() != null, items, orderBy, orderBySpan, skip, limit, span(ctx));
  }

  // Expressions, in native precedence order

  private ParsedExpression transformExpression(CypherParser.OC_ExpressionContext ctx) {
    return transformOrExpression(ctx.oC_OrExpression());
  }

  private ParsedExpression transformOrExpression(CypherParser.OC_OrExpressionContext ctx) {
    ParsedExpression expression = null;
    for (CypherParser.OC_XorExpressionContext xorExpression : ctx.oC_XorExpression()) {
      ParsedExpression next = transformXorExpression(xorExpression);
      expression = expression == null ? next : binary(ExpressionType.OR, " OR ", expression, next);
    }
    return expression;
  }

  private ParsedExpression transformXorExpression(CypherParser.OC_XorExpressionContext ctx) {
    ParsedExpression expression = null;
    for (CypherParser.OC_AndExpressionContext andExpression : ctx.oC_AndExpression()) {
      ParsedExpression next = transformAndExpression(andExpression);
      expression =
          expression == null ? next : binary(ExpressionType.XOR, " XOR ", expression, next);
    }
    return expression;
  }

  private ParsedExpression transformAndExpression(CypherParser.OC_AndExpressionContext ctx) {
    ParsedExpression expression = null;
    for (CypherParser.OC_NotExpressionContext notExpression : ctx.oC_NotExpression()) {
      ParsedExpression next = transformNotExpression(notExpression);
      expression =
          expression == null ? next : binary(ExpressionType.AND, " AND ", expression, next);
    }
    return expression;
  }

  private static ParsedExpression binary(
      ExpressionType type, String separator, ParsedExpression left, ParsedExpression right) {
    return new ParsedOperatorExpression(
        type,
        List.of(left, right),
        left.rawName() + separator + right.rawName(),
        SourceSpan.cover(left.span(), right.span()));
  }

  private ParsedExpression transformNotExpression(CypherParser.OC_NotExpressionContext ctx) {
    ParsedExpression result = transformComparisonExpression(ctx.oC_ComparisonExpression());
    List<TerminalNode> nots = ctx.NOT();
    // Native wraps once per NOT, innermost first; each wrapper's span starts at its own NOT.
    for (int i = nots.size() - 1; i >= 0; i--) {
      SourceSpan span = SourceSpan.cover(positions.span(nots.get(i).getSymbol()), result.span());
      result =
          new ParsedOperatorExpression(
              ExpressionType.NOT, List.of(result), "NOT " + result.rawName(), span);
    }
    return result;
  }

  private ParsedExpression transformComparisonExpression(
      CypherParser.OC_ComparisonExpressionContext ctx) {
    List<CypherParser.IC_BitwiseOrOperatorExpressionContext> operands =
        ctx.iC_BitwiseOrOperatorExpression();
    if (operands.size() == 1) {
      return transformBitwiseOrOperatorExpression(operands.get(0));
    }
    if (ctx.iC_ComparisonOperator().size() != 1) {
      throw new IllegalStateException(
          "non-binary comparison must have been reported by the parser");
    }
    ParsedExpression left = transformBitwiseOrOperatorExpression(operands.get(0));
    ParsedExpression right = transformBitwiseOrOperatorExpression(operands.get(1));
    ExpressionType type =
        switch (ctx.iC_ComparisonOperator(0).getText()) {
          case "=" -> ExpressionType.EQUALS;
          case "<>" -> ExpressionType.NOT_EQUALS;
          case ">" -> ExpressionType.GREATER_THAN;
          case ">=" -> ExpressionType.GREATER_THAN_EQUALS;
          case "<" -> ExpressionType.LESS_THAN;
          case "<=" -> ExpressionType.LESS_THAN_EQUALS;
          default ->
              throw new IllegalStateException(
                  "unknown comparison operator " + ctx.iC_ComparisonOperator(0).getText());
        };
    return new ParsedOperatorExpression(type, List.of(left, right), ctx.getText(), span(ctx));
  }

  /** Native: {@code a | b} is a left-deep {@code BITWISE_OR} call with raw name "a | b". */
  private ParsedExpression transformBitwiseOrOperatorExpression(
      CypherParser.IC_BitwiseOrOperatorExpressionContext ctx) {
    ParsedExpression expression = null;
    for (CypherParser.IC_BitwiseAndOperatorExpressionContext operand :
        ctx.iC_BitwiseAndOperatorExpression()) {
      ParsedExpression next = transformBitwiseAndOperatorExpression(operand);
      expression = expression == null ? next : bitwise("BITWISE_OR", "|", expression, next);
    }
    return expression;
  }

  /** Native: {@code a & b} is a left-deep {@code BITWISE_AND} call with raw name "a & b". */
  private ParsedExpression transformBitwiseAndOperatorExpression(
      CypherParser.IC_BitwiseAndOperatorExpressionContext ctx) {
    ParsedExpression expression = null;
    for (CypherParser.IC_BitShiftOperatorExpressionContext operand :
        ctx.iC_BitShiftOperatorExpression()) {
      ParsedExpression next = transformBitShiftOperatorExpression(operand);
      expression = expression == null ? next : bitwise("BITWISE_AND", "&", expression, next);
    }
    return expression;
  }

  /** Native: {@code <<} and {@code >>} are left-deep {@code BITSHIFT_LEFT}/{@code _RIGHT} calls. */
  private ParsedExpression transformBitShiftOperatorExpression(
      CypherParser.IC_BitShiftOperatorExpressionContext ctx) {
    List<CypherParser.OC_AddOrSubtractExpressionContext> operands =
        ctx.oC_AddOrSubtractExpression();
    ParsedExpression expression = transformAddOrSubtractExpression(operands.get(0));
    for (int i = 1; i < operands.size(); i++) {
      ParsedExpression next = transformAddOrSubtractExpression(operands.get(i));
      String operator = ctx.iC_BitShiftOperator(i - 1).getText();
      expression =
          bitwise(
              operator.equals("<<") ? "BITSHIFT_LEFT" : "BITSHIFT_RIGHT",
              operator,
              expression,
              next);
    }
    return expression;
  }

  private static ParsedExpression bitwise(
      String function, String operator, ParsedExpression left, ParsedExpression right) {
    return new ParsedFunctionExpression(
        function,
        false,
        List.of(left, right),
        left.rawName() + " " + operator + " " + right.rawName(),
        SourceSpan.cover(left.span(), right.span()));
  }

  /** Native: binary arithmetic is a left-deep function call named by the operator symbol. */
  private ParsedExpression transformAddOrSubtractExpression(
      CypherParser.OC_AddOrSubtractExpressionContext ctx) {
    List<CypherParser.OC_MultiplyDivideModuloExpressionContext> operands =
        ctx.oC_MultiplyDivideModuloExpression();
    ParsedExpression expression = transformMultiplyDivideModuloExpression(operands.get(0));
    for (int i = 1; i < operands.size(); i++) {
      ParsedExpression next = transformMultiplyDivideModuloExpression(operands.get(i));
      expression = arithmetic(ctx.iC_AddOrSubtractOperator(i - 1).getText(), expression, next);
    }
    return expression;
  }

  private ParsedExpression transformMultiplyDivideModuloExpression(
      CypherParser.OC_MultiplyDivideModuloExpressionContext ctx) {
    List<CypherParser.OC_PowerOfExpressionContext> operands = ctx.oC_PowerOfExpression();
    ParsedExpression expression = transformPowerOfExpression(operands.get(0));
    for (int i = 1; i < operands.size(); i++) {
      ParsedExpression next = transformPowerOfExpression(operands.get(i));
      expression =
          arithmetic(ctx.iC_MultiplyDivideModuloOperator(i - 1).getText(), expression, next);
    }
    return expression;
  }

  private ParsedExpression transformPowerOfExpression(
      CypherParser.OC_PowerOfExpressionContext ctx) {
    ParsedExpression expression = null;
    for (CypherParser.OC_StringListNullOperatorExpressionContext operand :
        ctx.oC_StringListNullOperatorExpression()) {
      ParsedExpression next = transformStringListNullOperatorExpression(operand);
      expression = expression == null ? next : arithmetic("^", expression, next);
    }
    return expression;
  }

  /** Native's {@code ParsedFunctionExpression(op, left, right, "<left> <op> <right>")}. */
  private static ParsedExpression arithmetic(
      String operator, ParsedExpression left, ParsedExpression right) {
    return new ParsedFunctionExpression(
        operator,
        false,
        List.of(left, right),
        left.rawName() + " " + operator + " " + right.rawName(),
        SourceSpan.cover(left.span(), right.span()));
  }

  private ParsedExpression transformStringListNullOperatorExpression(
      CypherParser.OC_StringListNullOperatorExpressionContext ctx) {
    ParsedExpression left =
        transformUnaryAddSubtractOrFactorialExpression(
            ctx.oC_UnaryAddSubtractOrFactorialExpression());
    CypherParser.OC_NullOperatorExpressionContext nullOperator = ctx.oC_NullOperatorExpression();
    if (nullOperator != null) {
      return new ParsedOperatorExpression(
          nullOperator.NOT() != null ? ExpressionType.IS_NOT_NULL : ExpressionType.IS_NULL,
          List.of(left),
          left.rawName() + " " + nullOperator.getText(),
          SourceSpan.cover(left.span(), span(nullOperator)));
    }
    if (!ctx.oC_ListOperatorExpression().isEmpty()) {
      return transformListOperators(ctx.oC_ListOperatorExpression(), left);
    }
    CypherParser.OC_StringOperatorExpressionContext stringOperator =
        ctx.oC_StringOperatorExpression();
    if (stringOperator == null) {
      return left;
    }
    String functionName;
    if (stringOperator.oC_RegularExpression() != null) {
      functionName = "REGEXP_FULL_MATCH";
    } else if (stringOperator.STARTS() != null) {
      functionName = "STARTS_WITH";
    } else if (stringOperator.ENDS() != null) {
      functionName = "ENDS_WITH";
    } else {
      functionName = "CONTAINS";
    }
    ParsedExpression right =
        transformPropertyOrLabelsExpression(stringOperator.oC_PropertyOrLabelsExpression());
    return new ParsedFunctionExpression(
        functionName,
        false,
        List.of(left, right),
        left.rawName() + " " + stringOperator.getText(),
        SourceSpan.cover(left.span(), right.span()));
  }

  /**
   * The list operators written after {@code left}, in order. Indexes and slices that follow an
   * {@code IN} apply to the {@code IN}'s list, as openCypher binds postfix operators tighter than
   * {@code IN}: {@code x IN l[2..2]} is {@code x IN (l[2..2])}. The grammar gives {@code IN} only
   * the bare operand and native applied the postfix operators to the {@code IN}'s result, so its
   * {@code x IN l[2..2]} sliced a boolean.
   */
  private ParsedExpression transformListOperators(
      List<CypherParser.OC_ListOperatorExpressionContext> operators, ParsedExpression left) {
    ParsedExpression result = left;
    int i = 0;
    while (i < operators.size()) {
      CypherParser.OC_ListOperatorExpressionContext operator = operators.get(i);
      i++;
      if (operator.IN() == null) {
        result = transformListOperatorExpression(operator, result);
        continue;
      }
      ParsedExpression list =
          transformPropertyOrLabelsExpression(operator.oC_PropertyOrLabelsExpression());
      StringBuilder rawName = new StringBuilder(result.rawName()).append(operator.getText());
      while (i < operators.size() && operators.get(i).IN() == null) {
        list = transformListOperatorExpression(operators.get(i), list);
        rawName.append(operators.get(i).getText());
        i++;
      }
      result =
          new ParsedFunctionExpression(
              "LIST_CONTAINS",
              false,
              List.of(list, result),
              rawName.toString(),
              SourceSpan.cover(result.span(), list.span()));
    }
    return result;
  }

  /**
   * Native {@code transformListOperatorExpression} of an index or a slice: a colon or dot-dot slice
   * {@code LIST_SLICE(list, begin, end)} with the missing endpoints as the INT32 literals 1 and -1,
   * and an index {@code LIST_EXTRACT(list, index)}. The raw name appends the operator's text,
   * leading whitespace included, to the operand's.
   */
  private ParsedExpression transformListOperatorExpression(
      CypherParser.OC_ListOperatorExpressionContext ctx, ParsedExpression child) {
    String rawName = child.rawName() + ctx.getText();
    SourceSpan span = SourceSpan.cover(child.span(), span(ctx));
    if (ctx.COLON() != null || ctx.DOTDOT() != null) {
      ParsedExpression begin;
      ParsedExpression end;
      List<CypherParser.OC_ExpressionContext> bounds = ctx.oC_Expression();
      if (bounds.size() == 2) {
        begin = transformExpression(bounds.get(0));
        end = transformExpression(bounds.get(1));
      } else if (bounds.isEmpty()) {
        begin = sliceDefault(1, span);
        end = sliceDefault(-1, span);
      } else if (ctx.getChild(1).getText().equals(":") || ctx.getChild(1).getText().equals("..")) {
        begin = sliceDefault(1, span);
        end = transformExpression(bounds.get(0));
      } else {
        begin = transformExpression(bounds.get(0));
        end = sliceDefault(-1, span);
      }
      return new ParsedFunctionExpression(
          "LIST_SLICE", false, List.of(child, begin, end), rawName, span);
    }
    return new ParsedFunctionExpression(
        "LIST_EXTRACT",
        false,
        List.of(child, transformExpression(ctx.oC_Expression(0))),
        rawName,
        span);
  }

  /** Native's {@code ParsedLiteralExpression(Value(endpoint), "<endpoint>")}, an INT32 constant. */
  private static ParsedExpression sliceDefault(int endpoint, SourceSpan span) {
    return new ParsedLiteralExpression(
        new LiteralValue.Int32Value(endpoint), Integer.toString(endpoint), span);
  }

  private ParsedExpression transformUnaryAddSubtractOrFactorialExpression(
      CypherParser.OC_UnaryAddSubtractOrFactorialExpressionContext ctx) {
    CypherParser.OC_AtomContext atom = ctx.oC_PropertyOrLabelsExpression().oC_Atom();
    // Native also ignores property lookups written on a number literal (the ".x" of "5.x") and
    // folds it to the literal. Beyond native, a number literal with lookups
    // is transformed as any other atom, so the binder rejects the lookup as it does on the other
    // literal types, and its minus signs wrap NEGATE around the lookup.
    boolean isNumberLiteral =
        atom.oC_Literal() != null
            && atom.oC_Literal().oC_NumberLiteral() != null
            && ctx.oC_PropertyOrLabelsExpression().oC_PropertyLookup().isEmpty();
    ParsedExpression result;
    if (isNumberLiteral) {
      // Native folds the minus signs into the literal.
      boolean negative = ctx.MINUS().size() % 2 == 1;
      SourceSpan span = ctx.MINUS().isEmpty() ? span(atom) : span(ctx.getStart(), atom.getStop());
      result = transformNumberLiteral(atom.oC_Literal().oC_NumberLiteral(), negative, span);
    } else {
      result = transformPropertyOrLabelsExpression(ctx.oC_PropertyOrLabelsExpression());
    }
    if (ctx.FACTORIAL() != null) {
      // Native applies the factorial to the operand before any NEGATE wrapper, so its span ends
      // at "!" and starts at the operand (a folded number literal includes its minus signs).
      throw new UnsupportedSyntaxException(
          UnsupportedSyntax.UNARY_OPERATOR,
          SourceSpan.cover(result.span(), positions.span(ctx.FACTORIAL().getSymbol())));
    }
    if (!isNumberLiteral) {
      // Native wraps one NEGATE per minus sign, innermost first, each with raw name "-" + child;
      // each wrapper's span starts at its own minus sign and ends with the operand's source text,
      // a closing parenthesis included.
      List<TerminalNode> minuses = ctx.MINUS();
      SourceSpan operand =
          SourceSpan.cover(result.span(), span(ctx.oC_PropertyOrLabelsExpression()));
      for (int i = minuses.size() - 1; i >= 0; i--) {
        SourceSpan span = SourceSpan.cover(positions.span(minuses.get(i).getSymbol()), operand);
        result =
            new ParsedFunctionExpression(
                "NEGATE", false, List.of(result), "-" + result.rawName(), span);
      }
    }
    return result;
  }

  private ParsedExpression transformPropertyOrLabelsExpression(
      CypherParser.OC_PropertyOrLabelsExpressionContext ctx) {
    ParsedExpression result = transformAtom(ctx.oC_Atom());
    for (CypherParser.OC_PropertyLookupContext lookup : ctx.oC_PropertyLookup()) {
      // Native createPropertyExpression: a star lookup's key is InternalKeyword::STAR.
      String key =
          lookup.STAR() != null
              ? ParsedPropertyExpression.STAR
              : transformSymbolicName(lookup.oC_PropertyKeyName().oC_SymbolicName());
      result =
          new ParsedPropertyExpression(
              key,
              result,
              result.rawName() + lookup.getText(),
              SourceSpan.cover(result.span(), span(lookup)));
    }
    return result;
  }

  /** Native {@code transformParameterExpression}: the name keeps backquotes, as native's does. */
  private ParsedExpression transformParameter(CypherParser.OC_ParameterContext ctx) {
    String name =
        ctx.oC_SymbolicName() != null
            ? ctx.oC_SymbolicName().getText()
            : ctx.DecimalInteger().getText();
    ParsedParameterExpression parameter =
        new ParsedParameterExpression(name, ctx.getText(), span(ctx));
    parameters.add(parameter);
    return parameter;
  }

  private ParsedExpression transformAtom(CypherParser.OC_AtomContext ctx) {
    if (ctx.oC_Literal() != null) {
      if (ctx.oC_Literal().iC_StructLiteral() != null) {
        return transformStructLiteral(
            ctx.oC_Literal().iC_StructLiteral(), ctx.getText(), span(ctx));
      }
      return transformLiteral(ctx.oC_Literal());
    } else if (ctx.oC_Parameter() != null) {
      return transformParameter(ctx.oC_Parameter());
    } else if (ctx.oC_CaseExpression() != null) {
      return transformCaseExpression(ctx.oC_CaseExpression());
    } else if (ctx.oC_ParenthesizedExpression() != null) {
      return transformExpression(ctx.oC_ParenthesizedExpression().oC_Expression());
    } else if (ctx.oC_FunctionInvocation() != null) {
      return transformFunctionInvocation(ctx.oC_FunctionInvocation());
    } else if (ctx.oC_PathPatterns() != null) {
      return transformPathPatterns(ctx.oC_PathPatterns());
    } else if (ctx.oC_ExistCountSubquery() != null) {
      return transformExistCountSubquery(ctx.oC_ExistCountSubquery());
    } else if (ctx.oC_Quantifier() != null) {
      return transformQuantifier(ctx.oC_Quantifier());
    }
    return new ParsedVariableExpression(
        transformVariable(ctx.oC_Variable()), ctx.getText(), span(ctx));
  }

  /**
   * Native {@code transformCaseExpression}: with an ELSE, one expression is the ELSE and two are
   * the operand and the ELSE; without one, a single expression is the operand. Parts are
   * transformed in source order, so the first unsupported construct in the text is the one
   * reported.
   */
  private ParsedExpression transformCaseExpression(CypherParser.OC_CaseExpressionContext ctx) {
    List<CypherParser.OC_ExpressionContext> expressions = ctx.oC_Expression();
    boolean hasOperand = ctx.ELSE() != null ? expressions.size() == 2 : expressions.size() == 1;
    Optional<ParsedExpression> operand =
        hasOperand ? Optional.of(transformExpression(expressions.get(0))) : Optional.empty();
    List<ParsedCaseExpression.Alternative> alternatives = new ArrayList<>();
    for (CypherParser.OC_CaseAlternativeContext alternative : ctx.oC_CaseAlternative()) {
      alternatives.add(
          new ParsedCaseExpression.Alternative(
              transformExpression(alternative.oC_Expression(0)),
              transformExpression(alternative.oC_Expression(1))));
    }
    Optional<ParsedExpression> elseExpression =
        ctx.ELSE() != null
            ? Optional.of(transformExpression(expressions.get(expressions.size() - 1)))
            : Optional.empty();
    return new ParsedCaseExpression(
        operand, alternatives, elseExpression, ctx.getText(), span(ctx));
  }

  /** Native {@code transformPathPattern}: a pattern expression is an {@code EXISTS} subquery. */
  private ParsedExpression transformPathPatterns(CypherParser.OC_PathPatternsContext ctx) {
    NodePattern firstNode = transformNodePattern(ctx.oC_NodePattern());
    List<PatternElementChain> chains = new ArrayList<>();
    for (CypherParser.OC_PatternElementChainContext chain : ctx.oC_PatternElementChain()) {
      chains.add(transformPatternElementChain(chain));
    }
    PatternElement element = new PatternElement(Optional.empty(), firstNode, chains, span(ctx));
    return new ParsedSubqueryExpression(
        SubqueryType.EXISTS, List.of(element), Optional.empty(), ctx.getText(), span(ctx));
  }

  /**
   * Native {@code transformExistCountSubquery}. Native accepts a join hint inside the braces;
   * Ladybug4j rejects it as it does on a {@code MATCH}.
   */
  private ParsedExpression transformExistCountSubquery(
      CypherParser.OC_ExistCountSubqueryContext ctx) {
    SubqueryType type = ctx.EXISTS() != null ? SubqueryType.EXISTS : SubqueryType.COUNT;
    List<PatternElement> patternElements = transformPattern(ctx.oC_Pattern());
    Optional<ParsedExpression> where =
        ctx.oC_Where() == null
            ? Optional.empty()
            : Optional.of(transformExpression(ctx.oC_Where().oC_Expression()));
    if (ctx.iC_Hint() != null) {
      throw unsupported(UnsupportedSyntax.JOIN_HINT, ctx.iC_Hint());
    }
    return new ParsedSubqueryExpression(type, patternElements, where, ctx.getText(), span(ctx));
  }

  /**
   * Native {@code transformOcQuantifier}: {@code ALL|ANY|NONE|SINGLE(x IN list WHERE p)} becomes a
   * function call over the list and the lambda {@code x->p}, whose raw name joins the variable and
   * the predicate's raw name. The variable and the predicate are transformed before the list, as
   * native does.
   */
  private ParsedExpression transformQuantifier(CypherParser.OC_QuantifierContext ctx) {
    CypherParser.OC_FilterExpressionContext filter = ctx.oC_FilterExpression();
    String variable = transformVariable(filter.oC_IdInColl().oC_Variable());
    ParsedExpression predicate = transformExpression(filter.oC_Where().oC_Expression());
    ParsedLambdaExpression lambda =
        new ParsedLambdaExpression(
            List.of(variable), predicate, variable + "->" + predicate.rawName(), span(filter));
    String name =
        ctx.ALL() != null
            ? "ALL"
            : ctx.ANY() != null ? "ANY" : ctx.NONE() != null ? "NONE" : "SINGLE";
    ParsedExpression list = transformExpression(filter.oC_IdInColl().oC_Expression());
    return new ParsedFunctionExpression(
        name, false, List.of(list, lambda), ctx.getText(), span(ctx));
  }

  private ParsedExpression transformFunctionInvocation(
      CypherParser.OC_FunctionInvocationContext ctx) {
    if (ctx.STAR() != null) {
      return new ParsedFunctionExpression("COUNT_STAR", false, List.of(), ctx.getText(), span(ctx));
    }
    String functionName =
        ctx.COUNT() != null
            ? "COUNT"
            : ctx.CAST() != null
                ? "CAST"
                : transformSymbolicName(ctx.oC_FunctionName().oC_SymbolicName());
    List<ParsedExpression> children = new ArrayList<>();
    List<String> optionalArgumentNames = new ArrayList<>();
    List<String> childAliases = new ArrayList<>();
    for (CypherParser.IC_FunctionParameterContext parameter : ctx.iC_FunctionParameter()) {
      if (parameter.iC_LambdaParameter() != null) {
        children.add(transformLambdaParameter(parameter.iC_LambdaParameter()));
        childAliases.add("");
        continue;
      }
      children.add(transformExpression(parameter.oC_Expression()));
      if (ctx.CAST() != null) {
        // Native adds every CAST parameter as a positional child, aliased by its name if any.
        childAliases.add(
            parameter.oC_SymbolicName() == null
                ? ""
                : transformSymbolicName(parameter.oC_SymbolicName()));
      } else if (parameter.oC_SymbolicName() != null) {
        // Native's addOptionalParams appends the name, and transformFunctionParameterExpression
        // sets the same text as the child's alias.
        String name = transformSymbolicName(parameter.oC_SymbolicName());
        optionalArgumentNames.add(name);
        childAliases.add(name);
      } else {
        childAliases.add("");
      }
    }
    if (ctx.iC_DataType() != null) {
      // Native appends ParsedLiteralExpression(Value(typeName)), whose raw name is empty.
      children.add(
          new ParsedLiteralExpression(
              new LiteralValue.StringValue(transformDataType(ctx.iC_DataType())),
              "",
              span(ctx.iC_DataType())));
      childAliases.add("");
    }
    return new ParsedFunctionExpression(
        functionName,
        ctx.DISTINCT() != null,
        children,
        optionalArgumentNames,
        childAliases,
        ctx.getText(),
        span(ctx));
  }

  /** Native {@code transformDataType}: the type-name text the binder parses into a type. */
  private static String transformDataType(CypherParser.IC_DataTypeContext ctx) {
    if (ctx.oC_SymbolicName() != null) {
      return transformSymbolicName(ctx.oC_SymbolicName());
    } else if (ctx.iC_UnionType() != null) {
      return ctx.iC_UnionType().UNION().getText()
          + "("
          + columnDefinitions(ctx.iC_UnionType().iC_ColumnDefinitions())
          + ")";
    } else if (ctx.iC_StructType() != null) {
      return ctx.iC_StructType().STRUCT().getText()
          + "("
          + columnDefinitions(ctx.iC_StructType().iC_ColumnDefinitions())
          + ")";
    } else if (ctx.iC_MapType() != null) {
      return ctx.iC_MapType().MAP().getText()
          + "("
          + transformDataType(ctx.iC_MapType().iC_DataType(0))
          + ","
          + transformDataType(ctx.iC_MapType().iC_DataType(1))
          + ")";
    } else if (ctx.iC_DecimalType() != null) {
      return ctx.iC_DecimalType().getText();
    }
    return transformDataType(ctx.iC_DataType()) + ctx.iC_ListIdentifiers().getText();
  }

  /** Native {@code convertColumnDefinitionsToString}: {@code name type} pairs joined by commas. */
  private static String columnDefinitions(CypherParser.IC_ColumnDefinitionsContext ctx) {
    List<String> definitions = new ArrayList<>();
    for (CypherParser.IC_ColumnDefinitionContext definition : ctx.iC_ColumnDefinition()) {
      definitions.add(
          transformSymbolicName(definition.oC_PropertyKeyName().oC_SymbolicName())
              + " "
              + transformDataType(definition.iC_DataType()));
    }
    return String.join(",", definitions);
  }

  /**
   * Native {@code transformLambdaParameter}: the variable names and the transformed body, named by
   * the parameter's text, which keeps the trailing whitespace the grammar includes.
   */
  private ParsedExpression transformLambdaParameter(CypherParser.IC_LambdaParameterContext ctx) {
    List<String> variables = new ArrayList<>();
    for (CypherParser.OC_SymbolicNameContext name : ctx.iC_LambdaVars().oC_SymbolicName()) {
      variables.add(transformSymbolicName(name));
    }
    return new ParsedLambdaExpression(
        variables, transformExpression(ctx.oC_Expression()), ctx.getText(), span(ctx));
  }

  // Literals and names

  private ParsedExpression transformLiteral(CypherParser.OC_LiteralContext ctx) {
    if (ctx.oC_NumberLiteral() != null) {
      return transformNumberLiteral(ctx.oC_NumberLiteral(), false, span(ctx));
    }
    LiteralValue value;
    if (ctx.oC_BooleanLiteral() != null) {
      value = new LiteralValue.BooleanValue(ctx.oC_BooleanLiteral().TRUE() != null);
    } else if (ctx.StringLiteral() != null) {
      value =
          new LiteralValue.StringValue(
              StringLiterals.unescape(ctx.StringLiteral().getText(), span(ctx)));
    } else if (ctx.NULL() != null) {
      value = new LiteralValue.NullValue();
    } else {
      return transformListLiteral(ctx.oC_ListLiteral());
    }
    return new ParsedLiteralExpression(value, ctx.getText(), span(ctx));
  }

  /**
   * Native {@code transformStructLiteral}: {@code STRUCT_PACK} over the fields in source order,
   * each named by its symbolic name (backtick unescaped) or its unescaped string-literal key. The
   * pinned grammar has no map literal; {@code map([...], [...])} stays an ordinary call.
   */
  private ParsedExpression transformStructLiteral(
      CypherParser.IC_StructLiteralContext literal, String rawName, SourceSpan span) {
    List<ParsedExpression> children = new ArrayList<>();
    List<String> names = new ArrayList<>();
    for (CypherParser.IC_StructFieldContext field : literal.iC_StructField()) {
      if (field.oC_SymbolicName() != null) {
        names.add(transformSymbolicName(field.oC_SymbolicName()));
      } else {
        names.add(
            StringLiterals.unescape(
                field.StringLiteral().getText(),
                positions.span(field.StringLiteral().getSymbol())));
      }
      children.add(transformExpression(field.oC_Expression()));
    }
    // Native's struct transform uses addOptionalParams without setting a child alias.
    return new ParsedFunctionExpression("STRUCT_PACK", false, children, names, rawName, span);
  }

  /**
   * Native {@code transformListLiteral}: {@code LIST_CREATION} over the entries in order; a missing
   * entry, as in {@code [1,,3]}, is an untyped NULL literal whose raw name is empty, the native
   * rendering of a null value, and whose span is the entry's comma.
   */
  private ParsedExpression transformListLiteral(CypherParser.OC_ListLiteralContext ctx) {
    List<ParsedExpression> children = new ArrayList<>();
    if (ctx.oC_Expression() != null) {
      children.add(transformExpression(ctx.oC_Expression()));
      for (CypherParser.IC_ListEntryContext entry : ctx.iC_ListEntry()) {
        if (entry.oC_Expression() == null) {
          children.add(new ParsedLiteralExpression(new LiteralValue.NullValue(), "", span(entry)));
        } else {
          children.add(transformExpression(entry.oC_Expression()));
        }
      }
    }
    return new ParsedFunctionExpression("LIST_CREATION", false, children, ctx.getText(), span(ctx));
  }

  /**
   * The raw name is the signed literal text, as in native: a minus sign when {@code negative} (an
   * odd number of unary minuses), then the digits.
   */
  private ParsedExpression transformNumberLiteral(
      CypherParser.OC_NumberLiteralContext ctx, boolean negative, SourceSpan span) {
    String sign = negative ? "-" : "";
    if (ctx.oC_IntegerLiteral() != null) {
      String text = sign + ctx.oC_IntegerLiteral().DecimalInteger().getText();
      return new ParsedLiteralExpression(integerValue(text, span), text, span);
    }
    CypherParser.OC_DoubleLiteralContext doubleLiteral = ctx.oC_DoubleLiteral();
    TerminalNode digits =
        doubleLiteral.ExponentDecimalReal() != null
            ? doubleLiteral.ExponentDecimalReal()
            : doubleLiteral.RegularDecimalReal();
    String text = sign + digits.getText();
    return new ParsedLiteralExpression(doubleValue(text, span), text, span);
  }

  /**
   * Native {@code tryDoubleCast}: rejects a leading zero followed by a digit. The check sees the
   * signed text, so {@code -01.5} passes it, as in native. The lexer admits only decimal digits,
   * {@code .}, and an exponent, which {@link Double#parseDouble} and native {@code fast_float} read
   * alike, including overflow to infinity and underflow to zero.
   */
  private static LiteralValue doubleValue(String text, SourceSpan span) {
    if (text.length() > 1 && text.charAt(0) == '0' && isAsciiDigit(text.charAt(1))) {
      throw new ConversionException("Cast failed. " + text + " is not in DOUBLE range.", span);
    }
    return new LiteralValue.DoubleValue(Double.parseDouble(text));
  }

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  /** Native {@code transformIntegerLiteral}: INT64, then INT128, then UINT128. */
  private static LiteralValue integerValue(String text, SourceSpan span) {
    BigInteger value = new BigInteger(text);
    if (value.compareTo(INT64_MIN) >= 0 && value.compareTo(INT64_MAX) <= 0) {
      return new LiteralValue.Int64Value(value.longValueExact());
    }
    if (value.compareTo(LiteralValue.INT128_MIN) >= 0
        && value.compareTo(LiteralValue.INT128_MAX) <= 0) {
      return new LiteralValue.Int128Value(value);
    }
    if (value.signum() > 0 && value.compareTo(LiteralValue.UINT128_MAX) <= 0) {
      return new LiteralValue.Uint128Value(value);
    }
    throw new ConversionException(
        "Cast failed. Could not convert \"" + text + "\" to UINT128.", span);
  }

  private String transformVariable(CypherParser.OC_VariableContext ctx) {
    return transformSymbolicName(ctx.oC_SymbolicName());
  }

  private String transformLabelName(CypherParser.OC_LabelNameContext ctx) {
    List<CypherParser.OC_SchemaNameContext> schemaNames = ctx.oC_SchemaName();
    if (schemaNames.size() == 1) {
      return transformSchemaName(schemaNames.get(0));
    }
    return transformSchemaName(schemaNames.get(0)) + "." + transformSchemaName(schemaNames.get(1));
  }

  private String transformSchemaName(CypherParser.OC_SchemaNameContext ctx) {
    List<CypherParser.OC_SymbolicNameContext> names = ctx.oC_SymbolicName();
    if (names.size() == 1) {
      return transformSymbolicName(names.get(0));
    }
    return transformSymbolicName(names.get(0)) + "." + transformSymbolicName(names.get(1));
  }

  /**
   * Native {@code transformSymbolicName}: an escaped name drops its outer backticks and collapses
   * each doubled backtick; any other name is its token text.
   */
  private static String transformSymbolicName(CypherParser.OC_SymbolicNameContext ctx) {
    if (ctx.EscapedSymbolicName() == null) {
      return ctx.getText();
    }
    String escaped = ctx.EscapedSymbolicName().getText();
    String inner = escaped.substring(1, escaped.length() - 1);
    StringBuilder name = new StringBuilder(inner.length());
    for (int i = 0; i < inner.length(); i++) {
      char c = inner.charAt(i);
      name.append(c);
      if (c == '`' && i + 1 < inner.length() && inner.charAt(i + 1) == '`') {
        i++;
      }
    }
    return name.toString();
  }

  // Spans and diagnostics

  /** The context's span without leading or trailing {@code SP} (whitespace/comment) tokens. */
  private SourceSpan span(ParserRuleContext ctx) {
    return span(ctx.getStart(), ctx.getStop());
  }

  private SourceSpan span(Token start, Token stop) {
    int first = start.getTokenIndex();
    int last = stop.getTokenIndex();
    while (first < last && tokens.get(first).getType() == CypherLexer.SP) {
      first++;
    }
    while (last > first && tokens.get(last).getType() == CypherLexer.SP) {
      last--;
    }
    return positions.span(tokens.get(first), tokens.get(last));
  }

  private UnsupportedSyntaxException unsupported(UnsupportedSyntax feature, ParserRuleContext ctx) {
    return new UnsupportedSyntaxException(feature, span(ctx));
  }

  private UnsupportedSyntaxException unsupported(UnsupportedSyntax feature, TerminalNode node) {
    return new UnsupportedSyntaxException(feature, positions.span(node.getSymbol()));
  }
}
