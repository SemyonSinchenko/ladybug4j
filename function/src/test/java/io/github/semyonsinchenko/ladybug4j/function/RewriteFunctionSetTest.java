package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Rewrite function sets and native rewrite overload matching. */
class RewriteFunctionSetTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static final String MISMATCH =
      "Function ID did not receive correct arguments:\n"
          + "Actual:   (INT64)\n"
          + "Expected: (NODE)\n"
          + "          (REL)\n"
          + "          (STRUCT)\n"
          + "\n";

  @Test
  void idRegistersNativeRewriteOverloadsInOrder() {
    Optional<RewriteFunctionSet> set = REGISTRY.rewrite("id");
    assertEquals(
        Optional.of(
            new RewriteFunctionSet(
                "ID",
                List.of(
                    List.of(LogicalTypeId.NODE),
                    List.of(LogicalTypeId.REL),
                    List.of(LogicalTypeId.STRUCT)))),
        set);
    // Native rowid_function.cpp: ROWID over (NODE) and (REL).
    assertEquals(
        List.of(List.of(LogicalTypeId.NODE), List.of(LogicalTypeId.REL)),
        REGISTRY.rewrite("rowid").orElseThrow().overloads());
    // Native label_function.cpp: LABEL over the same three types, and LABELS its alias.
    for (String label : List.of("label", "labels")) {
      assertEquals(
          List.of(
              List.of(LogicalTypeId.NODE),
              List.of(LogicalTypeId.REL),
              List.of(LogicalTypeId.STRUCT)),
          REGISTRY.rewrite(label).orElseThrow().overloads());
    }
    assertEquals(
        List.of("ID", "LABEL", "LABELS", "LENGTH", "COST", "ROWID"),
        REGISTRY.rewriteSets().stream().map(RewriteFunctionSet::name).toList());
    assertEquals(Optional.empty(), REGISTRY.rewrite("start_node"));
  }

  @Test
  void eachValueTypeSelectsItsOwnOverload() {
    RewriteFunctionSet set = REGISTRY.rewrite("ID").orElseThrow();
    assertEquals(List.of(LogicalTypeId.NODE), set.match(List.of(LogicalTypeId.NODE)));
    assertEquals(List.of(LogicalTypeId.REL), set.match(List.of(LogicalTypeId.REL)));
    assertEquals(List.of(LogicalTypeId.STRUCT), set.match(List.of(LogicalTypeId.STRUCT)));
  }

  @Test
  void aTypeOrArityMismatchUsesRewriteSignaturesWithoutReturnTypes() {
    RewriteFunctionSet set = REGISTRY.rewrite("ID").orElseThrow();
    FunctionMismatchException wrongType =
        assertThrows(
            FunctionMismatchException.class, () -> set.match(List.of(LogicalTypeId.INT64)));
    assertEquals(MISMATCH, wrongType.getMessage());
    FunctionMismatchException wrongArity =
        assertThrows(
            FunctionMismatchException.class,
            () -> set.match(List.of(LogicalTypeId.NODE, LogicalTypeId.NODE)));
    assertEquals(MISMATCH.replace("(INT64)", "(NODE,NODE)"), wrongArity.getMessage());
  }

  @Test
  void overloadsAreDefensivelyCopied() {
    List<LogicalTypeId> parameters = new ArrayList<>(List.of(LogicalTypeId.NODE));
    List<List<LogicalTypeId>> overloads = new ArrayList<>(List.of(parameters));
    RewriteFunctionSet set = new RewriteFunctionSet("ID", overloads);
    parameters.add(LogicalTypeId.REL);
    overloads.clear();
    assertEquals(List.of(List.of(LogicalTypeId.NODE)), set.overloads());
  }
}
