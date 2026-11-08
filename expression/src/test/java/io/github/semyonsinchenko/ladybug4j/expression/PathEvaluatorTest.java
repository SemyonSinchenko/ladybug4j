package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 114, design D6: the path evaluator assembles {@code RECURSIVE_REL} values from node,
 * recursive relationship and node segments through {@code PATH_PACK}, with per-segment field maps
 * that null the fields a segment's tables lack, and the path functions read them back. Each case
 * runs under ALL, INDEXED and BITMASK selections; expected values are hand-derived from native
 * {@code PathExpressionEvaluator} and the path function definitions.
 */
@Timeout(120)
class PathEvaluatorTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final Utf8ConstantPool POOL = new Utf8ConstantPool();

  /** The path's node type: the union of {@code P}'s and {@code Q}'s fields. */
  private static final LogicalType NODE =
      LogicalType.node(
          List.of(
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("name", LogicalType.STRING)));

  /** {@code Q} declares no {@code name}. */
  private static final LogicalType NODE_Q =
      LogicalType.node(
          List.of(
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING)));

  private static final LogicalType REL =
      LogicalType.rel(
          List.of(
              new StructField("_SRC", LogicalType.INTERNAL_ID),
              new StructField("_DST", LogicalType.INTERNAL_ID),
              new StructField("_LABEL", LogicalType.STRING),
              new StructField("_ID", LogicalType.INTERNAL_ID),
              new StructField("w", LogicalType.INT64)));

  private static final LogicalType PATH = LogicalType.recursiveRel(NODE, REL);
  private static final int ROWS = 6;
  private static final int[] SUBSET = {0, 2, 3, 5};

  private static NestedTestValues.Struct p(int offset) {
    return NestedTestValues.struct(new InternalId(0, offset), "P", "p" + offset);
  }

  private static NestedTestValues.Struct q(int row) {
    return NestedTestValues.struct(B_IDS[row], "Q");
  }

  /** {@code q(row)} as a path element: the missing {@code name} is null. */
  private static NestedTestValues.Struct qElement(int row) {
    return NestedTestValues.struct(B_IDS[row], "Q", null);
  }

  private static NestedTestValues.Struct r(int id, int src, int dst, Long w) {
    return NestedTestValues.struct(
        new InternalId(0, src), new InternalId(0, dst), "R", new InternalId(2, id), w);
  }

  /**
   * Per row: the source node, the recursive relationship's intermediate nodes and relationships,
   * and the destination node of table {@code Q}.
   */
  private static final Object[] A = {p(0), p(4), p(0), p(0), p(0), p(0)};

  private static final Object[] E_NODES = {
    List.of(p(1)), List.of(), List.of(p(1)), List.of(p(1)), List.of(p(1)), List.of(p(1), p(2))
  };

  private static final Object[] E_RELS = {
    List.of(r(0, 0, 1, 5L), r(1, 1, 2, 7L)),
    List.of(),
    // The walk 0 -> 1 -> 0: a trail, not acyclic.
    List.of(r(5, 0, 1, 1L), r(6, 1, 0, 2L)),
    // The walk 0 -> 1 -> 2: a trail and acyclic.
    List.of(r(0, 0, 1, 5L), r(1, 1, 2, 7L)),
    // One relationship twice over distinct nodes: acyclic, not a trail.
    List.of(r(7, 0, 1, 3L), r(7, 0, 1, 3L)),
    List.of(r(0, 0, 1, 5L), r(8, 1, 2, null), r(1, 2, 3, 7L))
  };

  /** The destination of each row; row 2's closes the cycle at the source's ID. */
  private static final InternalId[] B_IDS = {
    new InternalId(1, 2),
    new InternalId(1, 4),
    new InternalId(0, 0),
    new InternalId(1, 2),
    new InternalId(1, 1),
    new InternalId(1, 3)
  };

  /** The expected path of each row; a path without relationships holds only its first node. */
  private static Object expectedPath(int row) {
    List<Object> nodes = new ArrayList<>();
    nodes.add(A[row]);
    if (!((List<?>) E_RELS[row]).isEmpty()) {
      nodes.addAll((List<?>) E_NODES[row]);
      nodes.add(qElement(row));
    }
    return NestedTestValues.struct(nodes, E_RELS[row]);
  }

  private static final Object[] TRAIL = {true, true, true, true, false, true};
  private static final Object[] ACYCLIC = {true, true, false, true, true, true};

  private static Batch batch() {
    Batch batch = new Batch();
    int chunk = batch.addChunk(ROWS);
    List<Object> recursive = new ArrayList<>();
    List<Object> destinations = new ArrayList<>();
    for (int row = 0; row < ROWS; row++) {
      recursive.add(NestedTestValues.struct(E_NODES[row], E_RELS[row]));
      destinations.add(q(row));
    }
    batch.add(chunk, vector(batch, chunk, NODE, Arrays.asList(A)));
    batch.add(chunk, vector(batch, chunk, PATH, recursive));
    batch.add(chunk, vector(batch, chunk, NODE_Q, destinations));
    // A path column with null rows 1 and 4.
    List<Object> paths = new ArrayList<>();
    for (int row = 0; row < ROWS; row++) {
      paths.add(row == 1 || row == 4 ? null : expectedPath(row));
    }
    batch.add(chunk, vector(batch, chunk, PATH, paths));
    return batch;
  }

  private static io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector vector(
      Batch batch, int chunk, LogicalType type, List<Object> values) {
    return NestedTestValues.vector(
        type, values, batch.chunk(chunk).state(), batch.governor, batch.scope);
  }

  private static ExpressionDescription.Reference ref(LogicalType type, int slot) {
    return new ExpressionDescription.Reference(type, new DataPos(0, slot), source("c" + slot));
  }

  private static ExpressionDescription pathPack() {
    return new ExpressionDescription.Function(
        FunctionRegistry.PATH_PACK,
        KernelDescriptors.lookup(ScalarImplementation.PATH_PACK, List.of(PhysicalTypeId.ANY))
            .orElseThrow(),
        List.of(ref(NODE, 0), ref(PATH, 1), ref(NODE_Q, 2)),
        PATH,
        source("p"));
  }

  /** {@code name(path)} for a path function of one path argument. */
  private static ExpressionDescription function(
      String name, LogicalType result, ExpressionDescription path) {
    FunctionOverload overload =
        REGISTRY.lookup(name).orElseThrow().matchScalar(List.of(LogicalTypeId.RECURSIVE_REL));
    return new ExpressionDescription.Function(
        overload,
        KernelDescriptors.lookup(overload.scalarImplementation(), List.of(PhysicalTypeId.STRUCT))
            .orElseThrow(),
        List.of(path),
        result,
        source(name));
  }

  private static ExpressionDescription properties(ExpressionDescription list, String key) {
    FunctionOverload overload =
        REGISTRY
            .lookup("PROPERTIES")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.LIST, LogicalTypeId.STRING));
    return new ExpressionDescription.Function(
        overload,
        KernelDescriptors.lookup(
                ScalarImplementation.PROPERTIES,
                List.of(PhysicalTypeId.LIST, PhysicalTypeId.STRING))
            .orElseThrow(),
        List.of(
            list,
            new ExpressionDescription.Literal(LogicalType.STRING, POOL.encode(key), source(key))),
        LogicalType.list(LogicalType.INT64),
        source("properties"));
  }

  /** Evaluates {@code expression} under each selection form; checks the selected rows. */
  private static void check(ExpressionDescription expression, Object[] expected) {
    for (SelectionForm form :
        List.of(SelectionForm.ALL, SelectionForm.INDEXED, SelectionForm.BITMASK)) {
      int[] positions = form == SelectionForm.ALL ? new int[] {0, 1, 2, 3, 4, 5} : SUBSET;
      Batch batch = batch();
      batch.select(0, form, form == SelectionForm.ALL ? null : SUBSET, ROWS);
      ExpressionEvaluator evaluator = batch.evaluator(expression);
      evaluator.evaluate();
      for (int row : positions) {
        assertEquals(
            expected[row],
            NestedTestValues.read(evaluator.resultVector().view(), row),
            form + " row " + row);
      }
      batch.close();
      assertEquals(0, batch.governor.outstandingBytes(), form.name());
    }
  }

  @Test
  void pathsInterleaveEndpointsAndTheRecursiveElements() {
    Object[] expected = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      expected[row] = expectedPath(row);
    }
    assertEquals(EvaluatorFamily.PATH, pathPack().family());
    check(pathPack(), expected);
    // Scenario "Zero-length path": row 1 holds only its first node.
    assertEquals(NestedTestValues.struct(List.of(p(4)), List.of()), expected[1]);
    // Scenario "Missing fields": the Q endpoint's name is null.
    assertEquals(
        qElement(0), ((List<?>) ((NestedTestValues.Struct) expected[0]).fields().get(0)).get(2));
  }

  @Test
  void nodesAndRelsReadThePathLists() {
    Object[] nodes = new Object[ROWS];
    Object[] rels = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      NestedTestValues.Struct path = (NestedTestValues.Struct) expectedPath(row);
      nodes[row] = path.fields().get(0);
      rels[row] = path.fields().get(1);
    }
    check(function("NODES", LogicalType.list(NODE), pathPack()), nodes);
    check(function("RELS", LogicalType.list(REL), pathPack()), rels);
  }

  @Test
  void trailAndAcyclicChecksCompareElementIds() {
    check(function("IS_TRAIL", LogicalType.BOOL, pathPack()), TRAIL);
    check(function("IS_ACYCLIC", LogicalType.BOOL, pathPack()), ACYCLIC);
  }

  @Test
  void propertiesListsEachElementsFieldWithNulls() {
    Object[] expected = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      List<Object> weights = new ArrayList<>();
      for (Object rel : (List<?>) E_RELS[row]) {
        weights.add(((NestedTestValues.Struct) rel).fields().get(4));
      }
      expected[row] = weights;
    }
    // Scenario "Weights of a path": row 5 is [5, NULL, 7].
    assertEquals(Arrays.asList(5L, null, 7L), expected[5]);
    check(properties(function("RELS", LogicalType.list(REL), pathPack()), "w"), expected);
  }

  @Test
  void pathFunctionsOfANullPathAreNull() {
    Object[] nodes = new Object[ROWS];
    Object[] rels = new Object[ROWS];
    Object[] trail = new Object[ROWS];
    Object[] acyclic = new Object[ROWS];
    for (int row = 0; row < ROWS; row++) {
      boolean isNull = row == 1 || row == 4;
      NestedTestValues.Struct path = (NestedTestValues.Struct) expectedPath(row);
      nodes[row] = isNull ? null : path.fields().get(0);
      rels[row] = isNull ? null : path.fields().get(1);
      trail[row] = isNull ? null : TRAIL[row];
      acyclic[row] = isNull ? null : ACYCLIC[row];
    }
    check(function("NODES", LogicalType.list(NODE), ref(PATH, 3)), nodes);
    check(function("RELS", LogicalType.list(REL), ref(PATH, 3)), rels);
    check(function("IS_TRAIL", LogicalType.BOOL, ref(PATH, 3)), trail);
    check(function("IS_ACYCLIC", LogicalType.BOOL, ref(PATH, 3)), acyclic);
  }
}
