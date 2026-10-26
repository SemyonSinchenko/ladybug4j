package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter.WorkCounters;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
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
 * The work-savings report (task 7.2): logical interpreter work of each optimized benchmark plan
 * against its reference plan on a fixed seeded graph, with statistics derived from that graph. Work
 * is total rows over operators, property values read, expanded edges, and flattened rows; these are
 * logical counts, not physical claims. The report is a reviewed golden: each query whose optimized
 * plan does more of any kind of work carries a recorded reason line. Run with {@code
 * -Dladybug4j.updateGoldens=true} to rewrite the counter lines (recorded reasons are kept, new
 * regressions get a placeholder reason that fails until reviewed).
 */
class WorkSavingsReportTest {

  static final Path GOLDEN = Path.of("src/test/resources/golden/optimizer/work-savings.txt");

  private static final String UNREVIEWED = "UNREVIEWED";

  /** Queries where a rewrite, not a cost choice, removes work (design Risks). */
  private static final List<Integer> STRICT = List.of(3, 21, 26, 30);

  /** One query's counters: reference then optimized. */
  record Line(int query, long seed, long[] reference, long[] optimized) {

    boolean regression() {
      for (int i = 0; i < reference.length; i++) {
        if (optimized[i] > reference[i]) {
          return true;
        }
      }
      return false;
    }

    String render() {
      return "q%02d seed=%d reference %s optimized %s"
          .formatted(query, seed, counters(reference), counters(optimized));
    }

    private static String counters(long[] values) {
      return "rows=%d props=%d edges=%d flattened=%d"
          .formatted(values[0], values[1], values[2], values[3]);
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
    return new Line(
        query,
        seed,
        work(LogicalPlanInterpreter.run(reference, graph).counters()),
        work(LogicalPlanInterpreter.run(optimized, graph).counters()));
  }

  private static long[] work(WorkCounters counters) {
    long rows = 0;
    for (long value : counters.rowsPerOperator()) {
      rows += value;
    }
    return new long[] {
      rows, counters.propertyValuesRead(), counters.edgesExpanded(), counters.flattenedRows()
    };
  }

  /** Counter line per query, and the reason line recorded under it, if any. */
  static Map<String, String> parse(String golden) {
    Map<String, String> result = new LinkedHashMap<>();
    String last = null;
    for (String line : golden.split("\n")) {
      if (line.isBlank() || line.startsWith("#")) {
        continue;
      }
      if (line.startsWith("  regression: ")) {
        result.put(last, line.substring("  regression: ".length()));
      } else {
        last = line;
        result.put(line, null);
      }
    }
    return result;
  }

  /** Fails unless {@code golden} holds exactly {@code lines}, each regression with a reason. */
  static void compare(Map<String, String> golden, List<Line> lines) {
    List<String> expected = new ArrayList<>();
    for (Line line : lines) {
      expected.add(line.render());
    }
    assertEquals(expected, new ArrayList<>(golden.keySet()), "counters differ from the golden");
    for (Line line : lines) {
      String reason = golden.get(line.render());
      if (line.regression()) {
        assertTrue(
            reason != null && !reason.isBlank() && !reason.equals(UNREVIEWED),
            "q%02d does more work than its reference and needs a reviewed reason"
                .formatted(line.query()));
      } else {
        assertEquals(
            null, reason, "q%02d records a reason but does no extra work".formatted(line.query()));
      }
    }
  }

  private static List<Line> report() {
    List<Line> lines = new ArrayList<>();
    for (int query = 1; query <= 30; query++) {
      lines.add(measure(query));
    }
    return lines;
  }

  @Test
  void countersEqualTheReviewedGolden() throws IOException {
    List<Line> lines = report();
    if (Boolean.getBoolean("ladybug4j.updateGoldens")) {
      Map<String, String> previous =
          Files.isRegularFile(GOLDEN) ? parse(Files.readString(GOLDEN)) : Map.of();
      Map<Integer, String> reasons = new LinkedHashMap<>();
      for (Map.Entry<String, String> entry : previous.entrySet()) {
        if (entry.getValue() != null) {
          reasons.put(Integer.parseInt(entry.getKey().substring(1, 3)), entry.getValue());
        }
      }
      StringBuilder out =
          new StringBuilder(
              "# Interpreter work per benchmark query on its first matching seeded graph:\n"
                  + "# reference plan, then optimized plan with the graph's statistics.\n"
                  + "# Logical counts (rows summed over operators, property values read,\n"
                  + "# expanded edges, flattened rows), not physical claims. A query whose\n"
                  + "# optimized plan does more of any kind of work records a reviewed reason.\n");
      for (Line line : lines) {
        out.append(line.render()).append('\n');
        if (line.regression()) {
          out.append("  regression: ")
              .append(reasons.getOrDefault(line.query(), UNREVIEWED))
              .append('\n');
        }
      }
      Files.createDirectories(GOLDEN.getParent());
      Files.writeString(GOLDEN, out.toString());
    }
    compare(parse(Files.readString(GOLDEN)), lines);
  }

  @Test
  void rewritesSaveWorkStrictly() {
    for (int query : STRICT) {
      Line line = measure(query);
      assertTrue(
          line.optimized()[1] < line.reference()[1] || line.optimized()[2] < line.reference()[2],
          line.render());
    }
  }

  @Test
  void aPerturbedGoldenFails() throws IOException {
    List<Line> lines = report();
    String golden = Files.readString(GOLDEN);
    String original = lines.get(2).render();
    String perturbed =
        golden.replace(original, original.replaceFirst("props=(\\d+)", "props=999999"));
    assertNotEquals(golden, perturbed, "the perturbation must change the golden");
    assertThrows(AssertionError.class, () -> compare(parse(perturbed), lines));
    assertFalse(golden.contains(UNREVIEWED), "every regression reason is reviewed");
  }
}
