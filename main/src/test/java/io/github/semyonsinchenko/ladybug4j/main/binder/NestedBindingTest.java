package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Nested-type binding over the benchmark schema, hand-derived from the pinned native bind functions
 * ({@code src/function/struct}, {@code src/function/map}, {@code src/function/union}, {@code
 * src/binder/bind_expression/bind_property_expression.cpp}, {@code bind_comparison_expression.cpp},
 * {@code src/common/types/types.cpp}): complete result types and native result names, field access,
 * the function tranche's bind errors, comparison and key admission, and the unsupported boundaries.
 * The native names, type IDs, and messages are also pinned by the binder oracle corpus.
 */
class NestedBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static List<BoundStatementResult.Column> columns(String query) {
    return Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.benchmark(),
            REGISTRY,
            TestConstants.evaluator())
        .statementResult()
        .columns();
  }

  private static List<LogicalType> types(String query) {
    List<LogicalType> types = new ArrayList<>();
    for (BoundStatementResult.Column column : columns(query)) {
      types.add(column.type());
    }
    return types;
  }

  private static List<String> names(String query) {
    List<String> names = new ArrayList<>();
    for (BoundStatementResult.Column column : columns(query)) {
      names.add(column.name());
    }
    return names;
  }

  private static String binderError(String query) {
    return assertThrows(BinderException.class, () -> columns(query), query).getMessage();
  }

  private static String unsupported(String query) {
    return assertThrows(UnsupportedFeatureException.class, () -> columns(query), query)
        .diagnosticId();
  }

  private static LogicalType struct(Object... namesAndTypes) {
    List<StructField> fields = new ArrayList<>();
    for (int i = 0; i < namesAndTypes.length; i += 2) {
      fields.add(new StructField((String) namesAndTypes[i], (LogicalType) namesAndTypes[i + 1]));
    }
    return LogicalType.struct(fields);
  }

  private static LogicalType union(Object... namesAndTypes) {
    List<StructField> members = new ArrayList<>();
    for (int i = 0; i < namesAndTypes.length; i += 2) {
      members.add(new StructField((String) namesAndTypes[i], (LogicalType) namesAndTypes[i + 1]));
    }
    return LogicalType.union(members);
  }

  @Test
  void constructorsReturnCompleteTypesWithNativeNames() {
    String query = "RETURN {a: 1, b: 'x'}, map(['k'], [1]), union_value(n := 2), [{a: 1}, {a: 2}]";
    assertEquals(
        List.of(
            struct("a", LogicalType.INT64, "b", LogicalType.STRING),
            LogicalType.map(LogicalType.STRING, LogicalType.INT64),
            union("n", LogicalType.INT64),
            LogicalType.list(struct("a", LogicalType.INT64))),
        types(query));
    assertEquals(
        List.of(
            "STRUCT_PACK(1,x)",
            "MAP(LIST_CREATION(k),LIST_CREATION(1))",
            "UNION_VALUE(n)",
            "LIST_CREATION(STRUCT_PACK(1),STRUCT_PACK(2))"),
        names(query));
  }

  @Test
  void aCastNativeResolvesAtRuntimeIsTheUnsupportedCastDiagnostic() {
    for (String query : List.of("RETURN [{a: 1}, {b: 2}]", "RETURN {a: 1} = {a: 'x'}")) {
      assertEquals("LBJ-binder-unsupported-casts", unsupported(query), query);
    }
  }

  /**
   * A null field of a struct literal takes the type of the field it meets, under native's name for
   * the cast; native folds the same comparison but rejects the list and CASE forms.
   */
  @Test
  void aNullStructFieldTakesTheTypeItMeets() {
    assertEquals(
        List.of("EQUALS(CAST(STRUCT_PACK(), STRUCT(a INT64)),STRUCT_PACK(1))"),
        names("RETURN {a: NULL} = {a: 1}"));
    assertEquals(
        List.of(LogicalType.list(struct("count", LogicalType.INT64))),
        types("RETURN [{count: 5}, {count: NULL}]"));
    assertEquals(
        List.of(LogicalType.list(struct("count", LogicalType.INT64))),
        types("RETURN [{count: NULL}, {count: 5}]"));
    assertEquals(
        List.of(struct("a", LogicalType.list(LogicalType.STRING))),
        types("RETURN CASE WHEN true THEN {a: NULL} ELSE {a: ['x']} END"));
  }

  /** Struct literals with the same field names in another order combine by field name. */
  @Test
  void structLiteralsCombineByFieldName() {
    assertEquals(
        List.of(LogicalType.list(struct("a", LogicalType.INT64, "b", LogicalType.STRING))),
        types("RETURN [{a: 1, b: 'x'}, {b: 'y', a: 2}]"));
    assertEquals(
        List.of(struct("a", LogicalType.INT64, "b", LogicalType.STRING)),
        types("RETURN CASE WHEN true THEN {a: 1, b: 'x'} ELSE {b: 'y', a: 2} END"));
  }

  @Test
  void fieldAccessBindsAsStructExtract() {
    String query = "RETURN {a: 1}.A, struct_extract({a: [1,2], b: {c: 1}}, 'b').c";
    assertEquals(List.of(LogicalType.INT64, LogicalType.INT64), types(query));
    assertEquals(
        List.of(
            "STRUCT_EXTRACT(STRUCT_PACK(1),A)",
            "STRUCT_EXTRACT(STRUCT_EXTRACT(STRUCT_PACK(LIST_CREATION(1,2),STRUCT_PACK(1)),b),c)"),
        names(query));
  }

  /**
   * Beyond native: a property lookup on a number literal fails as on the other literal types, with
   * native's message for {@code RETURN (5).x}; native {@code v0.22.1} drops the lookup of {@code
   * RETURN 5.x} and returns 5.
   */
  @Test
  void aPropertyLookupOnANumberLiteralFails() {
    assertEquals(
        "Binder exception: 5 has data type INT64 but (NODE,REL,STRUCT,ANY) was expected.",
        binderError("RETURN 5.x"));
    assertEquals(
        "Binder exception: 5 has data type INT64 but (NODE,REL,STRUCT,ANY) was expected.",
        binderError("RETURN -5.x"));
    assertEquals(
        "Binder exception: 5.500000 has data type DOUBLE but (NODE,REL,STRUCT,ANY) was expected.",
        binderError("RETURN 5.5.x"));
    assertEquals(
        "Binder exception: 5 has data type INT64 but (NODE,REL,STRUCT,ANY) was expected.",
        binderError("RETURN (5).x"));
    assertEquals(
        "Binder exception: a has data type STRING but (NODE,REL,STRUCT,ANY) was expected.",
        binderError("RETURN 'a'.x"));
    assertEquals(
        "Binder exception: True has data type BOOL but (NODE,REL,STRUCT,ANY) was expected.",
        binderError("RETURN true.x"));
  }

  @Test
  void fieldAccessErrorsCarryNativeMessages() {
    assertEquals("Binder exception: Invalid struct field name: z.", binderError("RETURN {a: 1}.z"));
    assertEquals(
        "Binder exception: Invalid struct field name: .",
        binderError("RETURN struct_extract({a: 1}, 1)"));
    assertEquals(
        "Binder exception: Invalid struct field name: z.",
        binderError("RETURN union_extract(union_value(a := 1), 'z')"));
    assertEquals(
        "Binder exception: MAP(LIST_CREATION(a),LIST_CREATION(1)) has data type MAP(STRING,"
            + " INT64) but (NODE,REL,STRUCT,ANY) was expected.",
        binderError("RETURN map(['a'], [1]).a"));
    assertEquals(
        "Binder exception: Key name for struct/union extract must be STRING literal.",
        binderError("MATCH (p:Person) RETURN struct_extract({a: 1}, p.firstName)"));
  }

  @Test
  void idOfAStructIsItsIdField() {
    assertEquals(List.of(LogicalType.INT64), types("RETURN id({_ID: 7})"));
    assertEquals(List.of("STRUCT_EXTRACT(STRUCT_PACK(7),_ID)"), names("RETURN id({_ID: 7})"));
    assertEquals(
        "Binder exception: Invalid struct field name: _ID.", binderError("RETURN id({a: 1})"));
  }

  @Test
  void structPackNamesItsFieldsFromNamedArguments() {
    assertEquals(
        List.of(struct("a", LogicalType.INT64, "b", LogicalType.INT64)),
        types("RETURN struct_pack(a := 1, b := 2)"));
    assertEquals(List.of("STRUCT_PACK(a,b)"), names("RETURN struct_pack(a := 1, b := 2)"));
    assertEquals(
        "Binder exception: Cannot infer field name for 1.", binderError("RETURN struct_pack(1)"));
    assertEquals(
        "Binder exception: Found duplicate field a in STRUCT.", binderError("RETURN {a: 1, a: 2}"));
    // An untyped NULL field is STRING, as native's bind casts ANY arguments.
    assertEquals(
        List.of(struct("a", LogicalType.STRING), union("a", LogicalType.STRING)),
        types("RETURN struct_pack(a := NULL), union_value(a := NULL)"));
  }

  @Test
  void mapFunctionsReturnTheirNativeTypes() {
    assertEquals(
        List.of(
            LogicalType.list(LogicalType.INT64),
            LogicalType.list(LogicalType.STRING),
            LogicalType.list(LogicalType.INT64),
            LogicalType.INT64,
            LogicalType.list(LogicalType.INT64)),
        types(
            "MATCH (p:Person) RETURN map_extract(map([p.firstName], [p.ID]), 'a'),"
                + " map_keys(map([p.firstName], [p.ID])), map_values(map([p.firstName], [p.ID])),"
                + " size(map([p.firstName], [p.ID])), element_at(map([p.firstName], [p.ID]),"
                + " 'b')"));
    assertEquals(
        "Runtime exception: Unmatched map key type and extract key type",
        binderError("RETURN map_extract(map([1],[2]), 'x')"));
    assertEquals(
        "Runtime exception: Unmatched map key type and extract key type",
        binderError("RETURN map_extract(map([1],[2]), NULL)"));
  }

  @Test
  void unionFunctionsReturnTheirNativeTypes() {
    assertEquals(
        List.of(union("", LogicalType.INT64), union("k", LogicalType.STRING)),
        types("RETURN union_value(5), union_value(k := 'z')"));
    assertEquals(
        List.of("UNION_VALUE(5)", "UNION_VALUE(k)"),
        names("RETURN union_value(5), union_value(k := 'z')"));
    assertEquals(
        List.of(LogicalType.STRING, LogicalType.STRING),
        types(
            "MATCH (p:Person) RETURN union_tag(union_value(x := p.ID)),"
                + " union_extract(union_value(y := p.firstName), 'y')"));
    assertTrue(
        binderError("RETURN union_value(a := 1, b := 2)")
            .startsWith(
                "Binder exception: Function UNION_VALUE did not receive correct arguments:\n"
                    + "Actual:   (INT64,INT64)\n"
                    + "Expected: (ANY) -> UNION"));
    // The tag is native's UINT16, now a query type.
    assertEquals(
        List.of(LogicalType.of(LogicalTypeId.UINT16)),
        types("RETURN union_extract(union_value(a := 1), 'tag')"));
  }

  @Test
  void untypedNullArgumentsNativeCannotBindAreUnsupported() {
    for (String query :
        List.of(
            "RETURN struct_extract(NULL, 'a')",
            "RETURN map(NULL, [1])",
            "RETURN map([1], NULL)",
            "RETURN map_extract(NULL, 1)",
            "RETURN element_at(NULL, 1)",
            "RETURN map_keys(NULL)",
            "RETURN map_values(NULL)",
            "RETURN union_tag(NULL)",
            "RETURN union_extract(NULL, 'a')")) {
      assertEquals("LBJ-binder-unsupported-types", unsupported(query), query);
    }
  }

  @Test
  void comparisonsAdmitStructsMapsAndUnions() {
    assertEquals(
        List.of(LogicalType.BOOL, LogicalType.BOOL, LogicalType.BOOL, LogicalType.BOOL),
        types(
            "MATCH (p:Person) RETURN {a: p.ID} = {a: 1}, {a: p.ID} < {b: 1}, map([p.ID], [1]) <>"
                + " map([1], [1]), union_value(a := p.ID) >= union_value(b := 1)"));
    assertEquals(
        "Binder exception: Type Mismatch: Cannot compare types INT64[] and MAP(INT64, INT64)",
        binderError("RETURN [1,2] = map([1],[2])"));
    assertEquals(
        "Conversion exception: Union casting is not supported",
        binderError("RETURN union_value(a := 1) = union_value(a := 'x')"));
    // Names that differ below the top level compare value by value natively; they stay unsupported.
    assertEquals(
        "LBJ-binder-unsupported-types",
        unsupported("MATCH (p:Person) RETURN [{a: p.ID}] = [{b: p.ID}]"));
    assertEquals("LBJ-binder-unsupported-types", unsupported("RETURN [{a: 1}] = [{b: 1}]"));
    assertEquals(
        "LBJ-binder-unsupported-types",
        unsupported("RETURN map_extract(map([{a: 1}], [2]), {b: 1})"));
  }

  @Test
  void keysAdmitStructsMapsAndUnionsButOrderingAndMinMaxFail() {
    assertEquals(
        List.of(struct("a", LogicalType.STRING), LogicalType.INT64, LogicalType.INT64),
        types(
            "MATCH (p:Person) RETURN {a: p.firstName} AS s, COUNT(*),"
                + " COUNT(DISTINCT map([p.ID], [1]))"));
    assertEquals(
        List.of(struct("a", LogicalType.INT64)),
        types("MATCH (p:Person) RETURN DISTINCT {a: p.ID}"));
    assertEquals(
        "Binder exception: Cannot order by STRUCT_PACK(p.ID). Order by STRUCT(a INT64) is not"
            + " supported.",
        binderError("MATCH (p:Person) RETURN p.ID ORDER BY {a: p.ID}"));
    assertTrue(
        binderError("MATCH (p:Person) RETURN min({a: p.ID})")
            .startsWith(
                "Binder exception: Function MIN did not receive correct arguments:\n"
                    + "Actual:   (STRUCT(a INT64))"));
  }

  /**
   * Task 1.3 call sites reached through a graph-typed operand: a node is never query-admitted, so a
   * struct, union or list function over it fails with the stable diagnostic at the function's own
   * child check (the nested-function site for STRUCT_PACK and UNION_VALUE, the list-function site
   * for LIST_CREATION), also when the value would be a grouping or DISTINCT key or an aggregate
   * argument. The aggregate-child and key sites are not reachable separately: every child they see
   * was already admitted where it was bound.
   */
  @Test
  void nestedOperandsOfAGraphTypeFailAtTheirFunctionsChildCheck() {
    for (String query :
        List.of(
            "MATCH (p:Person) RETURN {a: p}",
            "MATCH (p:Person) RETURN union_value(a := p)",
            "MATCH (p:Person) RETURN [p]",
            "MATCH (p:Person) RETURN map([p], [1])",
            "MATCH (p:Person) RETURN count({a: p})",
            "MATCH (p:Person) RETURN DISTINCT {a: p}",
            "MATCH (p:Person) RETURN count(*), [p]")) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, () -> columns(query), query);
      assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId(), query);
      assertTrue(failure.getMessage().contains(" over NODE: "), failure.getMessage());
    }
  }

  @Test
  void listFunctionsTakeStructElements() {
    assertEquals(
        List.of(LogicalType.BOOL, LogicalType.list(LogicalType.INT64)),
        types(
            "MATCH (p:Person) RETURN list_contains([{a: p.ID}], {a: 1}),"
                + " list_transform([{a: p.ID}], x -> x.a)"));
  }
}
