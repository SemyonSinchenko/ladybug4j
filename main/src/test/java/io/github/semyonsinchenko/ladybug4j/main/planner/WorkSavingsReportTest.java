package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter.WorkCounters;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The work-savings report: logical interpreter work of each optimized benchmark plan against its
 * reference plan on a fixed seeded graph, with statistics derived from that graph. These are
 * logical counts, not physical claims.
 *
 * <p>The golden records, per query, the totals line (rows summed over operators, property values
 * read, expanded edges, flattened rows) and the rows of every operator of both plans, keyed by
 * operator ID and kind, so a shift of rows between operators fails even when the totals stay equal.
 * A query <em>regresses</em> when its optimized plan exceeds the reference in any total; each
 * regression carries a reviewed reason line. Per-operator rows are not compared between the plans,
 * whose operators differ, but are pinned by the golden for review.
 *
 * <p>Regenerate after a deliberate optimizer change with {@code ./gradlew :main:test --tests
 * '*WorkSavingsReportTest' -Dladybug4j.updateGoldens=true}, then review the diff. A reason is kept
 * only while its query's totals line is unchanged; otherwise it becomes {@code UNREVIEWED} with the
 * previous reason quoted, and the test fails until a reviewer rewrites it.
 */
class WorkSavingsReportTest {

  static final Path GOLDEN = Path.of("src/test/resources/golden/optimizer/work-savings.txt");

  private static final String UNREVIEWED = "UNREVIEWED";

  private static final String REASON = "  regression: ";

  /** Queries where a rewrite, not a cost choice, removes work (design Risks). */
  private static final List<Integer> STRICT = List.of(3, 21, 26, 30);

  /** One plan's work: the kind and rows of each operator by ID, and the four totals. */
  record Work(List<String> kinds, long[] rows, long props, long edges, long flattened) {

    long totalRows() {
      long total = 0;
      for (long value : rows) {
        total += value;
      }
      return total;
    }

    long[] totals() {
      return new long[] {totalRows(), props, edges, flattened};
    }

    String renderTotals() {
      return "rows=%d props=%d edges=%d flattened=%d"
          .formatted(totalRows(), props, edges, flattened);
    }

    String renderOperators() {
      StringBuilder out = new StringBuilder();
      for (int id = 0; id < rows.length; id++) {
        out.append(id == 0 ? "" : " ")
            .append('#')
            .append(id)
            .append(' ')
            .append(kinds.get(id))
            .append('=')
            .append(rows[id]);
      }
      return out.toString();
    }
  }

  /** One query's work: reference then optimized. */
  record Line(int query, long seed, Work reference, Work optimized) {

    boolean regression() {
      long[] before = reference.totals();
      long[] after = optimized.totals();
      for (int i = 0; i < before.length; i++) {
        if (after[i] > before[i]) {
          return true;
        }
      }
      return false;
    }

    String header() {
      return "q%02d seed=%d reference %s optimized %s"
          .formatted(query, seed, reference.renderTotals(), optimized.renderTotals());
    }

    /** The measured block: totals, then the per-operator rows of each plan. */
    String render() {
      return header()
          + "\n  reference: "
          + reference.renderOperators()
          + "\n  optimized: "
          + optimized.renderOperators();
    }
  }

  /** The first seed whose graph makes the query match, so savings are visible. */
  static long seedFor(BoundStatement statement, int query) {
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      List<List<Object>> result =
          NaiveMatcher.evaluate(statement, BenchmarkOptimizationTest.graph(statement, query, seed));
      if (!result.isEmpty() && !result.equals(List.of(List.of(false)))) {
        return seed;
      }
    }
    throw new AssertionError("q" + query + " matches on no seeded graph");
  }

  static Line measure(int query) {
    BoundStatement statement = PlanEquivalenceTest.bound(query);
    long seed = seedFor(statement, query);
    InMemoryGraph graph = BenchmarkOptimizationTest.graph(statement, query, seed);
    LogicalPlan reference = Planner.plan(statement);
    LogicalPlan optimized =
        Optimizer.optimize(
                statement, Optional.of(TestStatistics.of(graph)), TestStatistics.SNAPSHOT)
            .plan();
    return new Line(query, seed, work(reference, graph), work(optimized, graph));
  }

  private static Work work(LogicalPlan plan, InMemoryGraph graph) {
    WorkCounters counters = LogicalPlanInterpreter.run(plan, graph).counters();
    List<String> kinds = new ArrayList<>();
    for (LogicalOperator operator : plan.operators()) {
      kinds.add(operator.type().printName());
    }
    return new Work(
        List.copyOf(kinds),
        counters.rowsPerOperator(),
        counters.propertyValuesRead(),
        counters.edgesExpanded(),
        counters.flattenedRows());
  }

  /** One golden block per query: its measured lines, and its recorded reason, if any. */
  record Block(String measured, String reason) {

    String header() {
      int end = measured.indexOf('\n');
      return end < 0 ? measured : measured.substring(0, end);
    }
  }

  static List<Block> parse(String golden) {
    List<Block> blocks = new ArrayList<>();
    StringBuilder measured = null;
    String reason = null;
    for (String line : golden.split("\n")) {
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      if (line.startsWith(REASON)) {
        reason = line.substring(REASON.length());
      } else if (line.startsWith("  ")) {
        measured.append('\n').append(line);
      } else {
        if (measured != null) {
          blocks.add(new Block(measured.toString(), reason));
        }
        measured = new StringBuilder(line);
        reason = null;
      }
    }
    if (measured != null) {
      blocks.add(new Block(measured.toString(), reason));
    }
    return blocks;
  }

  /** Fails unless {@code golden} holds exactly {@code lines}, each regression with a reason. */
  static void compare(List<Block> golden, List<Line> lines) {
    List<String> expected = new ArrayList<>();
    for (Line line : lines) {
      expected.add(line.render());
    }
    List<String> recorded = new ArrayList<>();
    for (Block block : golden) {
      recorded.add(block.measured());
    }
    assertEquals(expected, recorded, "work differs from the golden");
    for (int i = 0; i < lines.size(); i++) {
      Line line = lines.get(i);
      String reason = golden.get(i).reason();
      if (line.regression()) {
        assertTrue(
            reason != null && !reason.isBlank() && !reason.startsWith(UNREVIEWED),
            "q%02d does more work than its reference and needs a reviewed reason"
                .formatted(line.query()));
      } else {
        assertEquals(
            null, reason, "q%02d records a reason but does no extra work".formatted(line.query()));
      }
    }
  }

  /** The golden text for {@code lines}, keeping each reason whose totals line is unchanged. */
  static String render(List<Line> lines, List<Block> previous) {
    Map<Integer, Block> byQuery = new LinkedHashMap<>();
    for (Block block : previous) {
      byQuery.put(Integer.parseInt(block.measured().substring(1, 3)), block);
    }
    StringBuilder out =
        new StringBuilder(
            "# Interpreter work per benchmark query on its first matching seeded graph:\n"
                + "# reference plan, then optimized plan with the graph's statistics.\n"
                + "# Totals: rows summed over operators, property values read, expanded edges,\n"
                + "# flattened rows. Then each plan's rows per operator, as #ID KIND=rows.\n"
                + "# Logical counts, not physical claims. A query whose optimized plan exceeds\n"
                + "# the reference in any total records a reviewed reason.\n"
                + "# Regenerate: ./gradlew :main:test --tests '*WorkSavingsReportTest'\n"
                + "#   -Dladybug4j.updateGoldens=true\n");
    for (Line line : lines) {
      out.append(line.render()).append('\n');
      if (!line.regression()) {
        continue;
      }
      Block old = byQuery.get(line.query());
      String reason;
      if (old == null || old.reason() == null) {
        reason = UNREVIEWED;
      } else if (old.header().equals(line.header()) || old.reason().startsWith(UNREVIEWED)) {
        reason = old.reason();
      } else {
        reason = UNREVIEWED + " (previous: " + old.header() + ": " + old.reason() + ")";
      }
      out.append(REASON).append(reason).append('\n');
    }
    return out.toString();
  }

  private static List<Line> report() {
    List<Line> lines = new ArrayList<>();
    for (int query = 1; query <= 30; query++) {
      lines.add(measure(query));
    }
    return lines;
  }

  @Test
  void workEqualsTheReviewedGolden() throws IOException {
    List<Line> lines = report();
    if (Boolean.getBoolean("ladybug4j.updateGoldens")) {
      List<Block> previous =
          Files.isRegularFile(GOLDEN) ? parse(Files.readString(GOLDEN)) : List.of();
      Files.createDirectories(GOLDEN.getParent());
      Files.writeString(GOLDEN, render(lines, previous));
    }
    compare(parse(Files.readString(GOLDEN)), lines);
  }

  @Test
  void rewritesSaveWorkStrictly() {
    for (int query : STRICT) {
      Line line = measure(query);
      assertTrue(
          line.optimized().props() < line.reference().props()
              || line.optimized().edges() < line.reference().edges(),
          line.render());
    }
  }

  @Test
  void aPerturbedGoldenFails() throws IOException {
    List<Line> lines = report();
    String golden = Files.readString(GOLDEN);
    assertFalse(golden.contains(UNREVIEWED), "every regression reason is reviewed");
    compare(parse(golden), lines);

    Line line = lines.get(2);
    String header = line.header();
    String perturbed = golden.replace(header, header.replaceFirst("props=(\\d+)", "props=999999"));
    assertNotEquals(golden, perturbed, "the perturbation must change a total");
    assertThrows(AssertionError.class, () -> compare(parse(perturbed), lines));

    // Move one row between two operators of the optimized plan: the totals stay equal.
    long[] rows = line.optimized().rows().clone();
    int from = 0;
    while (rows[from] == 0) {
      from++;
    }
    int to = from == rows.length - 1 ? 0 : from + 1;
    rows[from]--;
    rows[to]++;
    Work optimized = line.optimized();
    Work shifted =
        new Work(
            optimized.kinds(), rows, optimized.props(), optimized.edges(), optimized.flattened());
    assertEquals(optimized.renderTotals(), shifted.renderTotals());
    String moved = golden.replace(optimized.renderOperators(), shifted.renderOperators());
    assertNotEquals(golden, moved, "the perturbation must change an operator's rows");
    assertThrows(AssertionError.class, () -> compare(parse(moved), lines));
  }
}
