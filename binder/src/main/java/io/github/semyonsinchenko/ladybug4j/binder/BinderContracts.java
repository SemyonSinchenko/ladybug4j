package io.github.semyonsinchenko.ladybug4j.binder;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code binder} contract catalog: exactly one support entry for every public contract type of
 * this module. The implemented entries claim the v0.22.1 benchmark binding subset only: a single
 * {@code MATCH ... [WHERE] RETURN} query over the benchmark types; everything else is a stable
 * placeholder.
 */
public final class BinderContracts {

  private static final Set<StateOwnership> PLAN = Set.of(StateOwnership.IMMUTABLE_PLAN);

  /** The binder entry point. */
  public static final SupportEntry BINDER =
      partial(
          "binder",
          "Binder",
          "LBJ-binder-binder",
          Set.of(),
          "v0.22.1 binding of MATCH and OPTIONAL MATCH ... [WHERE] queries (an optional clause"
              + " binds like MATCH, blocks match merging in its part, skips label pruning and makes"
              + " its new variables nullable) with WITH parts (native projection checks and"
              + " messages, star expansion, the scope reset to the projected names, WITH ... WHERE,"
              + " fresh names for colliding aggregates, each item's own alias where items project"
              + " one expression (beyond native), and the WITH projection rewrite of carried nodes"
              + " and relationships) closed by RETURN, over NODE, REL, INTERNAL_ID, BOOL, the"
              + " integers INT64, INT32, INT16, INT8, UINT64, UINT32, UINT16, UINT8, SERIAL, INT128"
              + " and UINT128, DECIMAL(p, s) with native's decimal arithmetic, comparison and cast"
              + " rules (comparisons of two exact types whose native common type is DOUBLE are"
              + " exact, and decimal + and - add an integer digit, at most precision 18 over two"
              + " INT64-backed operands, with an integer column typed DECIMAL(digits, 0), an"
              + " integer constant by its value's digits, and products past precision 38 capped and"
              + " checked, beyond native), the floating types DOUBLE and FLOAT, STRING with"
              + " native's casts to and from BOOL, every integer width, INT128, UINT128, DECIMAL(p,"
              + " s), FLOAT and DOUBLE and from DATE and the timestamp types (constants folded at"
              + " binding with native's conversion messages, BOOL to and from a number failing as"
              + " native does, a comparison casting its STRING side to the other operand's type,"
              + " and any argument cast to a STRING parameter), DATE, the timestamp types"
              + " TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ with"
              + " native's temporal common types, casts among DATE and the timestamp types, and"
              + " TIMESTAMP(), CAST and comparison STRING constants folded by native's timestamp"
              + " parser (overflowing temporal casts fail beyond native), INTERVAL with interval()"
              + " and duration(), CAST and comparison STRING constants folded by native's interval"
              + " parser, native's operators over DATE, TIMESTAMP and INTERVAL, and INTERVAL *"
              + " INT64 in both orders beyond native, BLOB, UUID and JSON with native's casts to"
              + " and from STRING, BLOB(), UUID(), OCTET_LENGTH, ENCODE and DECODE, and LIST,"
              + " ARRAY, STRUCT, MAP and UNION values whose every descendant is admitted, node and"
              + " relationship values with the native field order (an undirected relationship's"
              + " stored endpoints, from its extend's direction) and the LABEL rewrite for _LABEL"
              + " and the user functions label() and labels() (its expression for a pattern, from"
              + " the tables bound before label pruning, else the _LABEL field), keyed by their"
              + " internal ID for DISTINCT and grouping, RECURSIVE_REL values of named paths and"
              + " recursive relationships (comprehension projection lists, the native field union,"
              + " intermediate nodes only for a recursive relationship), the path functions nodes,"
              + " rels/relationships, is_trail, is_acyclic and two-argument properties, graph lists"
              + " through size, extraction, slices, list_reverse, list_transform, list_filter and"
              + " the quantifiers all, any, none and single, field access on node and relationship"
              + " values that are not pattern variables and on grouped or DISTINCT nodes and"
              + " relationships in the ORDER BY after the aggregation, with struct literals, named"
              + " arguments, struct field access and id() over structs, the list functions and"
              + " lambdas, the struct, map and union functions (STRUCT_PACK, STRUCT_EXTRACT, MAP,"
              + " MAP_EXTRACT/ELEMENT_AT, MAP_KEYS, MAP_VALUES, SIZE/CARDINALITY over MAP,"
              + " UNION_VALUE, UNION_TAG, UNION_EXTRACT) with native bind errors, the six"
              + " comparisons over nested values (native's name-sensitive struct equality when two"
              + " struct or union types differ only in their own names; names differing below the"
              + " top level are unsupported), grouping, DISTINCT and COUNT keys, native unique"
              + " names, scoping, label pruning, three-valued NOT and OR, IS NULL, native"
              + " simplification of NOT, AND, OR, CASE and the arithmetic identities before folding"
              + " (a simplification that would drop an aggregate keeps the expression, beyond"
              + " native; folding errors fail binding with native's message), + - * / % ^ and"
              + " NEGATE over every native overload with the INT64 overloads bound and the rest"
              + " failing with stable diagnostics, + over two strings (CONCAT, null when an operand"
              + " is, where native skips it) and over two lists (LIST_CONCAT), simple and searched"
              + " CASE with native result types and unique names (a null WHEN value of a simple"
              + " CASE matches no row, where native matches every row), COALESCE, IFNULL and NULLIF"
              + " bound as CASE over the arguments' common type with native names (a later argument"
              + " is evaluated only where the earlier ones are null), EXISTS and COUNT subqueries"
              + " and pattern expressions (native binding order, saved scope, unique names, the"
              + " COUNT_STAR projection; excluded in an OPTIONAL MATCH WHERE, a lambda or"
              + " quantifier body and an unprojected ORDER BY key; recursive relationships and"
              + " named paths inside bind), constant folding (nested constants through the caller's"
              + " constant evaluator), query parameters ($name and $<n>) typed by their BOOL,"
              + " integer of any width from INT8 to UINT64, DATE, timestamp, STRING or untyped-null"
              + " value with native names, an untyped null retyped by its context, never folded or"
              + " simplified, native's missing parameter error, and parameter SKIP/LIMIT read at"
              + " binding, variable-length patterns with native bounds, TRAIL and ACYCLIC"
              + " semantics, comprehension predicates and the length rewrite with its + chain, and"
              + " error text; nested runtime casts and field-name relabeling fail with the"
              + " unsupported-cast diagnostic, untyped NULL struct, map and union arguments native"
              + " cannot bind with the unsupported-types diagnostic; node and relationship values"
              + " inside other values or list functions other than COLLECT and membership, or with"
              + " a property that is unreadable, has no common type, or is declared with a"
              + " different type by one bound table fail with the unsupported-types diagnostic; the"
              + " named-path cost() stays an unsupported built-in; path values with conflicting"
              + " field types, and comparisons, keys, DISTINCT, grouping and aggregates over paths,"
              + " graph lists and graph values that are not pattern variables fail with the"
              + " unsupported-types diagnostic; quantifier predicates that do not use their"
              + " variable fail with the unsupported-expressions diagnostic; other valid constructs"
              + " fail with stable diagnostics");

  /** Native binder failures with exact text and source span. */
  public static final SupportEntry BINDER_EXCEPTION =
      implemented(
          "binder",
          "BinderException",
          "LBJ-binder-exception",
          Set.of(),
          "exact v0.22.1 client message with its exception prefix plus the offending span");

  /** The caller-supplied bind-time evaluation of constants involving list values. */
  public static final SupportEntry CONSTANT_EVALUATOR =
      implemented(
          "binder",
          "ConstantEvaluator",
          "LBJ-binder-constant-evaluator",
          Set.of(),
          "native foldExpression of constants involving list values: scalar results become"
              + " literals, list results are evaluated only, and the first error fails binding");

  /** Bind-time evaluation of a constant expression, reused to build storage column predicates. */
  public static final SupportEntry CONSTANT_FOLDER =
      implemented(
          "binder",
          "ConstantFolder",
          "LBJ-binder-constant-folder",
          Set.of(),
          "native foldExpression over scalar constants (a literal or a constant function of"
              + " literals) through the per-value implementations; a value error fails with the"
              + " native message; the physical mapper evaluates a literal cast to a property's type"
              + " with it to build a zone-map predicate");

  /** The value of a constant interval for planning after binding. */
  public static final SupportEntry INTERVAL_CONSTANTS =
      implemented(
          "binder",
          "IntervalConstants",
          "LBJ-binder-interval-constants",
          Set.of(),
          "the value of a constant INTERVAL expression (a literal or a constant call such as"
              + " INTERVAL('6 hours')) by the binder's folder; null for a non-constant, a null or a"
              + " constant that fails");

  /** Stale catalog or registry dependency failure. */
  public static final SupportEntry STALE_BINDING_EXCEPTION =
      implemented(
          "binder",
          "StaleBindingException",
          "LBJ-binder-stale-binding",
          Set.of(),
          "deterministic rejection of a bound statement against another catalog version or "
              + "function registry version");

  /** Catalog and function-registry versions of a bound statement. */
  public static final SupportEntry BINDING_DEPENDENCIES =
      implemented(
          "binder",
          "BindingDependencies",
          "LBJ-binder-binding-dependencies",
          PLAN,
          "catalog database ID and section SHA-256 plus registry version, checked by "
              + "requireCompatible");

  /** Root contract of every bound statement. */
  public static final SupportEntry BOUND_STATEMENT =
      implemented(
          "binder",
          "BoundStatement",
          "LBJ-binder-bound-statement",
          PLAN,
          "sealed root with result schema and binding dependencies");

  /** A bound QUERY statement. */
  public static final SupportEntry BOUND_REGULAR_QUERY =
      implemented(
          "binder",
          "BoundRegularQuery",
          "LBJ-binder-bound-regular-query",
          PLAN,
          "normalized single queries, several joined by UNION or UNION ALL with native's column"
              + " count, column type and mixing checks; the first single query's columns, each"
              + " nullable when nullable in any single query");

  /** One normalized single query. */
  public static final SupportEntry NORMALIZED_SINGLE_QUERY =
      implemented(
          "binder",
          "NormalizedSingleQuery",
          "LBJ-binder-normalized-single-query",
          PLAN,
          "one query part per WITH plus the final RETURN part, and the statement result");

  /** One normalized query part. */
  public static final SupportEntry NORMALIZED_QUERY_PART =
      implemented(
          "binder",
          "NormalizedQueryPart",
          "LBJ-binder-normalized-query-part",
          PLAN,
          "reading clauses, the projection body, and the optional projection-body predicate of "
              + "one part; MATCH clauses merge inside a part made only of MATCH clauses, a part "
              + "with an OPTIONAL MATCH keeps every clause with its own predicate, a WITH part "
              + "carries its WHERE as the predicate, and the final part is closed by RETURN");

  /** The closed set of bound reading clauses. */
  public static final SupportEntry BOUND_READING_CLAUSE =
      implemented(
          "binder",
          "BoundReadingClause",
          "LBJ-binder-bound-reading-clause",
          PLAN,
          "sealed over BoundMatchClause, BoundUnwindClause and BoundCallClause, dispatched"
              + " exhaustively by every consumer");

  /** A bound in-query CALL of a table function. */
  public static final SupportEntry BOUND_CALL_CLAUSE =
      implemented(
          "binder",
          "BoundCallClause",
          "LBJ-binder-bound-call-clause",
          PLAN,
          "in-query CALL of the catalog table functions, rows computed at binding; standalone"
              + " CALL and the session, storage and projected-graph table functions are not"
              + " implemented");

  /** A bound UNWIND clause. */
  public static final SupportEntry BOUND_UNWIND_CLAUSE =
      implemented(
          "binder",
          "BoundUnwindClause",
          "LBJ-binder-bound-unwind-clause",
          PLAN,
          "the list expression, an ARRAY cast to its list and a null literal unwinding as a"
              + " STRING list, and the alias variable of the element type; an untyped null"
              + " parameter and node or relationship lists fail as unsupported types");

  /** A bound MATCH clause. */
  public static final SupportEntry BOUND_MATCH_CLAUSE =
      implemented(
          "binder",
          "BoundMatchClause",
          "LBJ-binder-bound-match-clause",
          PLAN,
          "query graph collection plus the native-ordered self-loop, inline-map, and WHERE "
              + "predicate, of type MATCH or OPTIONAL_MATCH; an optional clause keeps its labels "
              + "unpruned, its new variables are nullable, and recursive relationships and named "
              + "paths in it fail with the unsupported-patterns diagnostic");

  /** A bound projection body. */
  public static final SupportEntry BOUND_PROJECTION_BODY =
      implemented(
          "binder",
          "BoundProjectionBody",
          "LBJ-binder-bound-projection-body",
          PLAN,
          "projection, implicit grouping keys with internal-ID extension, aggregates, order keys, "
              + "and validated SKIP/LIMIT counts");

  /** The table-function extension interface. */
  public static final SupportEntry TABLE_FUNCTION =
      implemented(
          "binder",
          "TableFunction",
          "LBJ-binder-table-function",
          PLAN,
          "a table function CALL binds by name: its whole table, names, types and rows of bound"
              + " values, is computed at binding from constant arguments and the catalog; the"
              + " built-in catalog functions implement it, plugins add more per database");

  /** One table-function call while binding. */
  public static final SupportEntry TABLE_FUNCTION_CALL =
      implemented(
          "binder",
          "TableFunctionCall",
          "LBJ-binder-table-function-call",
          PLAN,
          "the typed name, bound arguments, constant argument values, catalog snapshot and"
              + " STRING value encoding of one CALL, valid only during the call");

  /** The table functions of a database. */
  public static final SupportEntry TABLE_FUNCTION_REGISTRY =
      implemented(
          "binder",
          "TableFunctionRegistry",
          "LBJ-binder-table-function-registry",
          PLAN,
          "the table functions CALL binds, by case-insensitive name: the built-in catalog"
              + " functions, then plugins; a repeated name is refused");

  /** The bound result schema. */
  public static final SupportEntry BOUND_STATEMENT_RESULT =
      implemented(
          "binder",
          "BoundStatementResult",
          "LBJ-binder-bound-statement-result",
          PLAN,
          "native column names, logical types, and nullability");

  /** Query-graph contract. */
  public static final SupportEntry QUERY_GRAPH =
      implemented(
          "binder",
          "QueryGraph",
          "LBJ-binder-query-graph",
          PLAN,
          "connected node and relationship patterns in native order");

  /** Query-graph collection contract. */
  public static final SupportEntry QUERY_GRAPH_COLLECTION =
      implemented(
          "binder",
          "QueryGraphCollection",
          "LBJ-binder-query-graph-collection",
          PLAN,
          "connected components in native merge order");

  /** Root contract of every bound expression. */
  public static final SupportEntry BOUND_EXPRESSION =
      implemented(
          "binder",
          "BoundExpression",
          "LBJ-binder-bound-expression",
          PLAN,
          "node, relationship, property, literal, scalar-function, aggregate, lambda, and lambda"
              + " variable expressions with native unique names, complete types, nullability,"
              + " spans, and renderings");

  /** UnboundLambdaBody. */
  public static final SupportEntry UNBOUND_LAMBDA_BODY =
      implemented(
          "binder",
          "UnboundLambdaBody",
          "LBJ-binder-unbound-lambda-body",
          PLAN,
          "the opaque parsed body of an unbound lambda; only the binder reads it, and a bound"
              + " lambda drops it");

  /** Typed bound constants. */
  public static final SupportEntry BOUND_VALUE =
      implemented(
          "binder",
          "BoundValue",
          "LBJ-binder-bound-value",
          PLAN,
          "NULL, BOOL, every integer width, INT128 and UINT128 (two 64-bit words), DECIMAL(p, s)"
              + " (its scaled integer as two words, with its type), DOUBLE and FLOAT, DATE day"
              + " counts, and pooled UTF-8 STRING constants");

  /** Query parameter values of one bind. */
  public static final SupportEntry PARAMETER_VALUES =
      implemented(
          "binder",
          "ParameterValues",
          "LBJ-binder-parameter-values",
          PLAN,
          "parameter values by name: untyped null (ANY), BOOL, every integer width from INT8 to"
              + " UINT64, INT128, DECIMAL(p, s) with its precision and scale in the signature,"
              + " DOUBLE, FLOAT, DATE, STRING, BLOB, UUID, and lists of BOOL, INT64, DOUBLE or"
              + " STRING at any depth typed as native types a list parameter");

  /** Parameter names and supplied types of a bound statement. */
  public static final SupportEntry PARAMETER_SIGNATURE =
      implemented(
          "binder",
          "ParameterSignature",
          "LBJ-binder-parameter-signature",
          PLAN,
          "parameter names in source order with their supplied types, the plan reuse key");

  /** Path semantics of a variable-length pattern. */
  public static final SupportEntry PATH_SEMANTIC =
      implemented(
          "binder",
          "PathSemantic",
          "LBJ-binder-path-semantic",
          PLAN,
          "native walk, trail and ACYCLIC kinds as bound from the pattern keyword; every"
              + " shortest-path kind is ACYCLIC");

  /** The search kind of a recursive relationship. */
  public static final SupportEntry RECURSIVE_SEARCH =
      implemented(
          "binder",
          "RecursiveSearch",
          "LBJ-binder-recursive-search",
          PLAN,
          "every path within the bounds, or native's SHORTEST, ALL SHORTEST, WSHORTEST and ALL"
              + " WSHORTEST kinds");

  /** Recursive details of a variable-length relationship. */
  public static final SupportEntry RECURSIVE_INFO =
      implemented(
          "binder",
          "RecursiveInfo",
          "LBJ-binder-recursive-info",
          PLAN,
          "bounds, semantic, the comprehension's intermediate node and relationship, the split"
              + " predicates, and the virtual INT64 path length; a shortest-path kind's search,"
              + " and a weighted one's weight property and virtual DOUBLE cost");

  /** A recognized time-respecting path condition. */
  public static final SupportEntry TIME_RESPECTING_CONDITION =
      implemented(
          "binder",
          "TimeRespectingCondition",
          "LBJ-binder-time-respecting-condition",
          PLAN,
          "the order, gap and window conjuncts over one TIMESTAMP, DATE, INT64 or INT32"
              + " relationship property of a path, with literal or parameter bounds, as the planner"
              + " recognized them, or why it declined to rewrite them, and the result form the"
              + " optimizer proved for the extend's consumers");

  /** Path-value admission of named paths and recursive relationship variables. */
  public static final SupportEntry RECURSIVE_PATH =
      implemented(
          "binder",
          "RecursivePath",
          "LBJ-binder-recursive-path",
          PLAN,
          "named path and recursive relationship values as complete RECURSIVE_REL types:"
              + " intermediate nodes only for a recursive relationship, the native field union for"
              + " a named path, comprehension projection lists, NODES, RELS, IS_TRAIL, IS_ACYCLIC,"
              + " two-argument PROPERTIES and the quantifiers over their lists, undirected segments"
              + " with each relationship's stored endpoints; conflicting field types are"
              + " unsupported types; paths and graph values are never compared, ordered, grouped or"
              + " deduplicated; START_NODE and END_NODE are unsupported builtins; one-argument"
              + " PROPERTIES of a node, relationship or struct value is a struct of its fields"
              + " without the internal ones, null where the value is null (an untyped NULL"
              + " argument, which crashes native, is an unsupported builtin); a property star a.*"
              + " in a RETURN or WITH list expands to a pattern's properties without _ID, or to"
              + " STRUCT_EXTRACT of every field of another value, and fails with native's binder"
              + " errors elsewhere; ROWID and x.rowid bind as OFFSET of the internal ID; a list"
              + " literal shaped like a pattern comprehension that fails to bind fails with the"
              + " unsupported-expressions diagnostic; COST of an unweighted recursive relationship"
              + " fails with native's binder error");

  /** Parsed operators and expression forms outside the subset. */
  public static final SupportEntry UNSUPPORTED_EXPRESSIONS =
      placeholder("binder", "UnsupportedExpressions", "LBJ-binder-unsupported-expressions");

  /** Runtime casts. */
  public static final SupportEntry UNSUPPORTED_CASTS =
      placeholder("binder", "UnsupportedCasts", "LBJ-binder-unsupported-casts");

  /** Operations over non-benchmark types. */
  public static final SupportEntry UNSUPPORTED_TYPES =
      placeholder("binder", "UnsupportedTypes", "LBJ-binder-unsupported-types");

  /** Pattern forms whose native order or context is not reproducible. */
  public static final SupportEntry UNSUPPORTED_PATTERNS =
      placeholder("binder", "UnsupportedPatterns", "LBJ-binder-unsupported-patterns");

  private BinderContracts() {}

  /** Every {@code binder} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        BINDER,
        TABLE_FUNCTION,
        TABLE_FUNCTION_CALL,
        TABLE_FUNCTION_REGISTRY,
        BINDER_EXCEPTION,
        CONSTANT_EVALUATOR,
        CONSTANT_FOLDER,
        INTERVAL_CONSTANTS,
        STALE_BINDING_EXCEPTION,
        BINDING_DEPENDENCIES,
        BOUND_STATEMENT,
        BOUND_REGULAR_QUERY,
        NORMALIZED_SINGLE_QUERY,
        NORMALIZED_QUERY_PART,
        BOUND_READING_CLAUSE,
        BOUND_MATCH_CLAUSE,
        BOUND_UNWIND_CLAUSE,
        BOUND_CALL_CLAUSE,
        BOUND_PROJECTION_BODY,
        BOUND_STATEMENT_RESULT,
        QUERY_GRAPH,
        QUERY_GRAPH_COLLECTION,
        BOUND_EXPRESSION,
        UNBOUND_LAMBDA_BODY,
        BOUND_VALUE,
        PARAMETER_VALUES,
        PARAMETER_SIGNATURE,
        PATH_SEMANTIC,
        RECURSIVE_SEARCH,
        RECURSIVE_INFO,
        TIME_RESPECTING_CONDITION,
        RECURSIVE_PATH,
        UNSUPPORTED_EXPRESSIONS,
        UNSUPPORTED_CASTS,
        UNSUPPORTED_TYPES,
        UNSUPPORTED_PATTERNS);
  }
}
