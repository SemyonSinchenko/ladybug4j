package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.testing.BenchmarkData;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.planner.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.FactorizationGroup;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.Schema;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Benchmark fragment equivalence: every maximal subtree of the 30 optimized benchmark plans whose
 * operators are all implemented, ID-keyed hash joins and semi maskers included, rooted at a result
 * collector over the subtree root's in-scope expressions, executes through mapped pipelines with
 * scalar evaluators with 1 and 4 workers and with the direct-address join table allowed and
 * disabled, and its result multiset equals the row reference interpreter over the same data, loaded
 * through the table-source scans. The data is the in-memory {@link BenchmarkData}, and the plans
 * are optimized with its exact statistics. A semi masker chain at the top of a subtree belongs to a
 * join outside it, so such a subtree is not a fragment; its children are. The fragment list and
 * each fragment's physical explanation are goldens, so optimizer changes to the fragments stay
 * visible. Run with {@code -Dladybug4j.updateGoldens=true} to rewrite them.
 */
public class BenchmarkFragmentEquivalenceTest {

  static final Path GOLDENS = Path.of("src/test/resources/golden/pipeline");

  /** The logical operators whose physical contracts are deferred to later stages. */
  static final Set<LogicalOperatorType> DEFERRED =
      Set.of(
          LogicalOperatorType.INTERSECT,
          LogicalOperatorType.CROSS_PRODUCT,
          LogicalOperatorType.AGGREGATE,
          LogicalOperatorType.DISTINCT,
          LogicalOperatorType.COUNT_REL_TABLE);

  private static PipelineFixture fixture;
  private static InMemoryGraph graph;

  @BeforeAll
  static void open() {
    fixture = PipelineFixture.inMemory(BenchmarkData.standard());
    graph = StorageGraphLoader.load(fixture.memory, fixture.governor);
  }

  @AfterAll
  static void close() {
    fixture.close();
  }

  /** One fragment: its query, its logical root, and its stable rendering. */
  public record Fragment(int query, LogicalOperator root, String label) {}

  /** The fragments of the 30 optimized benchmark plans, in query and pre-order. */
  public static List<Fragment> fragments(PipelineFixture fixture) {
    List<Fragment> fragments = new ArrayList<>();
    for (int query = 1; query <= 30; query++) {
      fragments.addAll(
          fragments(
              fixture, query, "q%02d".formatted(query), PipelineFixture.benchmarkQuery(query)));
    }
    return fragments;
  }

  /** The fragments of {@code text}'s optimized plan, labelled with {@code name}, in pre-order. */
  public static List<Fragment> fragments(
      PipelineFixture fixture, int query, String name, String text) {
    return fragments(fixture, query, name, text, PassSequence.nativeOrder());
  }

  private static List<Fragment> fragments(
      PipelineFixture fixture, int query, String name, String text, PassSequence sequence) {
    List<Fragment> fragments = new ArrayList<>();
    LogicalPlan plan = fixture.optimize(text, sequence);
    collect(query, name, plan, plan.root(), fragments);
    return fragments;
  }

  private static void collect(
      int query,
      String name,
      LogicalPlan plan,
      LogicalOperator operator,
      List<Fragment> fragments) {
    if (implemented(operator) && !danglingMasker(operator)) {
      fragments.add(
          new Fragment(
              query,
              operator,
              "%s #%d %s ops=%d scope=%s"
                  .formatted(
                      name,
                      plan.operatorId(operator),
                      operator.type(),
                      size(operator),
                      names(operator.schema().expressionsInScope()))));
      return;
    }
    for (LogicalOperator child : operator.children()) {
      collect(query, name, plan, child, fragments);
    }
  }

  /** Whether the subtree starts with a semi masker chain whose join is above it. */
  static boolean danglingMasker(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof LogicalOperator.Flatten
        || current instanceof LogicalOperator.Accumulate) {
      current = current.children().getFirst();
    }
    return current instanceof LogicalOperator.SemiMasker;
  }

  /** Whether every operator of the subtree has an implemented physical contract. */
  static boolean implemented(LogicalOperator operator) {
    if (DEFERRED.contains(operator.type())) {
      return false;
    }
    if (operator instanceof LogicalOperator.ScanNodeTable scan
        && scan.scanType() == ScanNodeTableType.SECONDARY_INDEX_SCAN) {
      return false;
    }
    if (operator instanceof LogicalOperator.Accumulate accumulate
        && (accumulate.accumulateType() != AccumulateType.REGULAR
            || hasUnflatPayload(accumulate.child().schema()))) {
      return false;
    }
    for (LogicalOperator child : operator.children()) {
      if (!implemented(child)) {
        return false;
      }
    }
    return true;
  }

  private static boolean hasUnflatPayload(Schema schema) {
    for (BoundExpression payload : schema.expressionsInScope()) {
      FactorizationGroup group = schema.group(schema.groupPos(payload));
      if (!group.flat() && !group.singleState()) {
        return true;
      }
    }
    return false;
  }

  private static int size(LogicalOperator operator) {
    int size = 1;
    for (LogicalOperator child : operator.children()) {
      size += size(child);
    }
    return size;
  }

  private static List<String> names(List<BoundExpression> expressions) {
    List<String> names = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      names.add(expression.render());
    }
    return names;
  }

  @Test
  void everyFragmentEqualsTheReferenceInterpreter() throws IOException {
    List<Fragment> fragments = fragments(fixture);
    assertTrue(fragments.size() >= 30, "every benchmark query has at least one fragment");
    StringBuilder list = new StringBuilder();
    StringBuilder explanations = new StringBuilder();
    for (Fragment fragment : fragments) {
      list.append(fragment.label()).append('\n');
      PhysicalPlan plan = fixture.mapFragment(fragment.root());
      explanations.append("== ").append(fragment.label()).append('\n').append(plan.explain());
      List<String> expected = reference(fragment.root());
      for (int threads : new int[] {1, 4}) {
        for (boolean direct : new boolean[] {true, false}) {
          PipelineFixture.Run run =
              fixture.executeInAllModes(
                  plan, ExecutionOptions.withThreads(threads).withDirectJoin(direct));
          assertEquals(
              expected,
              rendered(run),
              fragment.label() + " with " + threads + " workers, direct join " + direct);
        }
      }
    }
    golden("benchmark-fragments.txt", list.toString());
    golden("benchmark-fragment-explain.txt", explanations.toString());
    // Every region of every fragment is generated or reports why it is not.
    StringBuilder status = new StringBuilder();
    int generated = 0;
    for (Fragment fragment : fragments) {
      PhysicalPlan plan = fixture.mapFragment(fragment.root());
      for (var region : fixture.codegenStatus.get(plan.explain()).entrySet()) {
        status
            .append(fragment.label(), 0, fragment.label().indexOf(" ops="))
            .append(" region #")
            .append(region.getKey())
            .append(' ')
            .append(region.getValue())
            .append('\n');
        generated += region.getValue().equals("GENERATED") ? 1 : 0;
      }
    }
    assertTrue(generated > 0, status.toString());
    golden("benchmark-codegen-status.txt", status.toString());
  }

  /**
   * With the opt-in rule {@code BatchFlatMatches} (optimizer rules spec "Batch flat matches rule"),
   * every fragment still equals the reference interpreter, and some flat probe batches its matches.
   */
  @Test
  void batchedFlatMatchesKeepEveryFragmentEqualToTheReferenceInterpreter() {
    PassSequence rule = OptimizerRules.of(List.of("BatchFlatMatches"), List.of()).sequence();
    int batched = 0;
    for (int query = 1; query <= 30; query++) {
      for (Fragment fragment :
          fragments(
              fixture,
              query,
              "q%02d".formatted(query),
              PipelineFixture.benchmarkQuery(query),
              rule)) {
        PhysicalPlan plan = fixture.mapFragment(fragment.root());
        if (plan.explain().contains(" batched")) {
          batched++;
        }
        List<String> expected = reference(fragment.root());
        for (int threads : new int[] {1, 4}) {
          PipelineFixture.Run run =
              fixture.executeInAllModes(plan, ExecutionOptions.withThreads(threads));
          assertEquals(expected, rendered(run), fragment.label() + " with " + threads + " workers");
        }
      }
    }
    assertTrue(batched > 0, "no fragment batches flat matches");
  }

  /**
   * With the opt-in rules {@code UniqueKeysByMultiplicity} and {@code BatchFlatMatches} (optimizer
   * rules spec "Unique keys by multiplicity rule"), every fragment still equals the reference
   * interpreter, and some hash join's build key is unique by declared multiplicity.
   */
  @Test
  void uniqueKeysByMultiplicityKeepEveryFragmentEqualToTheReferenceInterpreter() {
    PassSequence rules =
        OptimizerRules.of(List.of("UniqueKeysByMultiplicity", "BatchFlatMatches"), List.of())
            .sequence();
    int unique = 0;
    for (int query = 1; query <= 30; query++) {
      for (Fragment fragment :
          fragments(
              fixture,
              query,
              "q%02d".formatted(query),
              PipelineFixture.benchmarkQuery(query),
              rules)) {
        if (uniqueByMultiplicity(fragment.root())) {
          unique++;
        }
        PhysicalPlan plan = fixture.mapFragment(fragment.root());
        List<String> expected = reference(fragment.root());
        for (int threads : new int[] {1, 4}) {
          PipelineFixture.Run run =
              fixture.executeInAllModes(plan, ExecutionOptions.withThreads(threads));
          assertEquals(expected, rendered(run), fragment.label() + " with " + threads + " workers");
        }
      }
    }
    assertTrue(unique > 0, "no fragment has a build key unique by multiplicity");
  }

  private static boolean uniqueByMultiplicity(LogicalOperator operator) {
    if (operator instanceof LogicalOperator.HashJoin join && join.uniqueByMultiplicity()) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (uniqueByMultiplicity(child)) {
        return true;
      }
    }
    return false;
  }

  @Test
  void theFragmentGoldensDetectAChangedFragment() throws IOException {
    String golden = Files.readString(GOLDENS.resolve("benchmark-fragments.txt"));
    String perturbed = golden.replaceFirst("ops=\\d+", "ops=999");
    assertTrue(!golden.equals(perturbed), "the perturbation must change the golden");
  }

  private static void golden(String name, String rendering) throws IOException {
    Path golden = GOLDENS.resolve(name);
    if (Boolean.getBoolean("ladybug4j.updateGoldens")) {
      Files.createDirectories(GOLDENS);
      Files.writeString(golden, rendering);
    }
    assertTrue(Files.isRegularFile(golden), "missing golden " + golden);
    assertEquals(Files.readString(golden), rendering, name);
  }

  /** The reference rows of a fragment, projected to its scope, rendered and sorted. */
  private static List<String> reference(LogicalOperator root) {
    List<BoundExpression> scope = root.schema().expressionsInScope();
    List<String> rows = new ArrayList<>();
    for (Map<String, Object> row : LogicalPlanInterpreter.rows(root, graph)) {
      List<String> values = new ArrayList<>();
      for (BoundExpression expression : scope) {
        values.add(render(row.get(expression.uniqueName())));
      }
      rows.add(String.join("|", values));
    }
    rows.sort(null);
    return rows;
  }

  private static List<String> rendered(PipelineFixture.Run run) {
    List<String> rows = new ArrayList<>();
    for (List<Object> row : run.rows()) {
      List<String> values = new ArrayList<>();
      for (int column = 0; column < row.size(); column++) {
        Object value = row.get(column);
        LogicalTypeId type = run.types().get(column);
        values.add(value != null && type == LogicalTypeId.DATE ? "date:" + value : render(value));
      }
      rows.add(String.join("|", values));
    }
    rows.sort(null);
    return rows;
  }

  private static String render(Object value) {
    return switch (value) {
      case null -> "null";
      case RowReferenceEvaluator.Str string -> new String(string.bytes(), StandardCharsets.UTF_8);
      case RowReferenceEvaluator.Date date -> "date:" + date.days();
      case InternalId id -> id.tableId() + ":" + id.offset();
      default -> value.toString();
    };
  }
}
