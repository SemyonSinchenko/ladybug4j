package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.testplugins.InMemoryStorageProvider;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A query whose {@code WITH} yields one row of {@code collect} or {@code count} results runs that
 * prefix first and the rest planned again with the row's values as parameters. Each query returns
 * the same rows with adaptive plans on and off, interpreted and with eager code generation, at one
 * and three workers, and reports its plan versions.
 *
 * <p>Graph: persons 0..19 with {@code age = 3i mod 50} and {@code name = "n" + i mod 7}; forums
 * 100..105 with {@code score = id - 100}; forum {@code f} has member {@code p} when {@code (p + f)
 * mod 3 = 0}.
 */
@Timeout(300)
class AdaptivePlansQueryTest {

  private static final int PERSONS = 20;
  private static final int FORUMS = 6;

  @TempDir Path directory;

  private static int age(int person) {
    return 3 * person % 50;
  }

  private static boolean member(int forum, int person) {
    return (person + forum) % 3 == 0;
  }

  private static InMemoryTables graph() {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "Person",
                "id",
                property("id", LogicalTypeId.INT64),
                property("age", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .node(
                "Forum",
                "id",
                property("id", LogicalTypeId.INT64),
                property("score", LogicalTypeId.INT64))
            .rel(
                "HAS_MEMBER",
                "Forum",
                "Person",
                TestCatalog.StoredDirections.BOTH,
                TestCatalog.Multiplicity.MANY,
                TestCatalog.Multiplicity.MANY);
    Object[] ids = new Object[PERSONS];
    Object[] ages = new Object[PERSONS];
    Object[] names = new Object[PERSONS];
    for (int i = 0; i < PERSONS; i++) {
      ids[i] = (long) i;
      ages[i] = (long) age(i);
      names[i] = "n" + i % 7;
    }
    Object[] forumIds = new Object[FORUMS];
    Object[] scores = new Object[FORUMS];
    for (int j = 0; j < FORUMS; j++) {
      forumIds[j] = (long) (100 + j);
      scores[j] = (long) j;
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog)
            .column("Person", "id", ids)
            .column("Person", "age", ages)
            .column("Person", "name", names)
            .column("Forum", "id", forumIds)
            .column("Forum", "score", scores);
    for (int j = 0; j < FORUMS; j++) {
      for (int p = 0; p < PERSONS; p++) {
        if (member(100 + j, p)) {
          builder.edge("HAS_MEMBER", j, p);
        }
      }
    }
    return builder.build();
  }

  private Database open(CodegenOptions.Mode mode, int threads, boolean adaptive) {
    InMemoryStorageProvider provider = new InMemoryStorageProvider("memory", graph(), true);
    DatabaseOptions options =
        TestDatabases.options(threads, 1L << 30, Duration.ofSeconds(5))
            .withCodegen(
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO))
            .withStorageProviders(StorageProviders.builtIn().with(provider).select("memory"))
            .withAdaptivePlans(adaptive);
    return Database.open(directory.resolve(mode + "-" + threads + "-" + adaptive), options);
  }

  private record Run(List<String> rows, List<String> versions, String profile) {}

  private static Run run(Connection connection, String query, QueryParameters values) {
    List<String> rows = new ArrayList<>();
    try (QueryResult result = connection.execute(connection.prepare(query, values), values, true)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          for (int row = 0; row < batch.rowCount(); row++) {
            StringBuilder line = new StringBuilder();
            for (int column = 0; column < batch.columnCount(); column++) {
              line.append(column == 0 ? "" : "|");
              if (batch.isNull(row, column)) {
                line.append("null");
              } else if (batch.columnType(column) == LogicalTypeId.STRING) {
                line.append(batch.getString(row, column));
              } else {
                line.append(batch.getLong(row, column));
              }
            }
            rows.add(line.toString());
          }
        }
      }
      assertTrue(result.awaitProductionEnded(Duration.ofSeconds(30).toNanos()));
      List<String> versions = new ArrayList<>();
      for (QueryResult.PlanVersion version : result.planVersions()) {
        versions.add(version.why());
      }
      rows.sort(null);
      return new Run(rows, versions, result.renderProfile());
    }
  }

  /** Runs {@code query} in every mode with adaptive plans on and off and returns one run. */
  private Run everywhere(String query, QueryParameters values) {
    Run first = null;
    for (CodegenOptions.Mode mode :
        new CodegenOptions.Mode[] {CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER}) {
      for (int threads : new int[] {1, 3}) {
        Run off;
        Run on;
        try (Database database = open(mode, threads, false);
            Connection connection = database.connect()) {
          off = run(connection, query, values);
        }
        try (Database database = open(mode, threads, true);
            Connection connection = database.connect()) {
          on = run(connection, query, values);
          // A second execution reuses the derived statements and returns the same rows.
          assertEquals(on.rows(), run(connection, query, values).rows(), mode + " again");
        }
        String where = mode + " at " + threads + " workers";
        assertEquals(off.rows(), on.rows(), where);
        assertEquals(List.of(), off.versions(), where);
        if (first == null) {
          first = on;
        } else {
          assertEquals(first.versions(), on.versions(), where);
        }
      }
    }
    return first;
  }

  @Test
  void topForumMembersCountTheirTopForumsAfterTheListIsKnown() {
    // The SNB BI 4 shape: a keyless collect of the top forums, their members, and an optional
    // match filtered by membership in the list.
    Run run =
        everywhere(
            "MATCH (f:Forum) WHERE f.score > 1 WITH f ORDER BY f.score DESC, f.id LIMIT 3"
                + " WITH collect(f.id) AS top"
                + " UNWIND top AS tid MATCH (t:Forum {id: tid})-[:HAS_MEMBER]->(p:Person)"
                + " WITH DISTINCT top, p"
                + " OPTIONAL MATCH (g:Forum)-[:HAS_MEMBER]->(p) WHERE g.id IN top"
                + " RETURN p.id, count(g)",
            QueryParameters.empty());
    TreeMap<Integer, Integer> counts = new TreeMap<>();
    for (int forum = 103; forum <= 105; forum++) {
      for (int p = 0; p < PERSONS; p++) {
        if (member(forum, p)) {
          counts.merge(p, 1, Integer::sum);
        }
      }
    }
    List<String> expected = new ArrayList<>();
    counts.forEach((p, count) -> expected.add(p + "|" + count));
    expected.sort(null);
    assertEquals(expected, run.rows());
    assertEquals(3, run.versions().size(), run.versions().toString());
    assertEquals("initial plan, not run", run.versions().get(0));
    assertEquals("runs the one-row WITH of part 2 (top)", run.versions().get(1));
    assertEquals(
        "re-planned with the values of the one-row WITH of part 2 (top)", run.versions().get(2));
    assertTrue(run.profile().startsWith("Plan version 0: initial plan, not run\n"), run.profile());
    assertTrue(run.profile().contains("Plan version 2: re-planned"), run.profile());
  }

  @Test
  void countsAndStringListsBecomeConstants() {
    List<String> younger = new ArrayList<>();
    for (int p = 0; p < PERSONS; p++) {
      if (age(p) < PERSONS) {
        younger.add(p + "|" + PERSONS);
      }
    }
    younger.sort(null);
    Run count =
        everywhere(
            "MATCH (p:Person) WITH count(p) AS n MATCH (q:Person) WHERE q.age < n RETURN q.id, n",
            QueryParameters.empty());
    assertEquals(younger, count.rows());
    assertEquals(3, count.versions().size(), count.versions().toString());

    List<String> namesakes = new ArrayList<>();
    for (int q = 0; q < PERSONS; q++) {
      for (int p = 0; p < PERSONS; p++) {
        if (age(p) > 40 && q % 7 == p % 7) {
          namesakes.add(String.valueOf(q));
          break;
        }
      }
    }
    namesakes.sort(null);
    Run names =
        everywhere(
            "MATCH (p:Person) WHERE p.age > 40 WITH collect(p.name) AS names"
                + " MATCH (q:Person) WHERE q.name IN names RETURN q.id",
            QueryParameters.empty());
    assertEquals(namesakes, names.rows());
    assertEquals(3, names.versions().size(), names.versions().toString());
  }

  @Test
  void anAliasNamedLikeAParameterTakesAnotherParameterName() {
    List<String> expected = new ArrayList<>();
    for (int p = 0; p < PERSONS; p++) {
      if (age(p) > 30) {
        expected.add(String.valueOf(p));
      }
    }
    expected.sort(null);
    Run run =
        everywhere(
            "MATCH (p:Person) WHERE p.age > $top WITH collect(p.id) AS top"
                + " MATCH (q:Person) WHERE q.id IN top RETURN q.id",
            QueryParameters.empty().withInt64("top", 30));
    assertEquals(expected, run.rows());
    assertEquals(3, run.versions().size(), run.versions().toString());
  }

  @Test
  void consecutiveOneRowParts() {
    Run run =
        everywhere(
            "MATCH (p:Person) WITH count(p) AS n"
                + " MATCH (q:Person) WHERE q.age < n WITH collect(q.id) AS ids"
                + " MATCH (r:Person) WHERE r.id IN ids AND r.age > 5 RETURN r.id",
            QueryParameters.empty());
    List<String> expected = new ArrayList<>();
    for (int p = 0; p < PERSONS; p++) {
      if (age(p) < PERSONS && age(p) > 5) {
        expected.add(String.valueOf(p));
      }
    }
    expected.sort(null);
    assertEquals(expected, run.rows());
    assertEquals(
        List.of(
            "initial plan, not run",
            "runs the one-row WITH of part 1 (n)",
            "re-planned with the values of the one-row WITH of part 1 (n), not run",
            "runs the one-row WITH of part 2 (ids)",
            "re-planned with the values of the one-row WITH of part 2 (ids)"),
        run.versions());
  }

  @Test
  void anEmptyListOfNumbersRunsTheInitialPlan() {
    // An empty list parameter is typed as a list of strings, not of INT64.
    Run run =
        everywhere(
            "MATCH (f:Forum) WHERE f.score > 100 WITH collect(f.id) AS ids"
                + " MATCH (p:Person) WHERE p.id IN ids RETURN p.id",
            QueryParameters.empty());
    assertEquals(List.of(), run.rows());
    assertEquals(List.of(), run.versions());
  }

  @Test
  void partsThatMayNotYieldOneRowOrThatReadNothingAfterAreNotSplit() {
    for (String query :
        List.of(
            // A predicate may drop the row.
            "MATCH (p:Person) WITH count(p) AS n WHERE n > 100 MATCH (q:Person) RETURN q.id",
            // A grouping key yields a row per group.
            "MATCH (p:Person) WITH p.name AS name, count(p) AS n"
                + " MATCH (q:Person) WHERE q.name = name AND q.age < n RETURN q.id",
            // A limit may drop the row.
            "MATCH (p:Person) WITH count(p) AS n LIMIT 0 MATCH (q:Person) RETURN q.id",
            // Another aggregate than collect or count.
            "MATCH (p:Person) WITH max(p.age) AS m MATCH (q:Person) WHERE q.age = m RETURN q.id",
            // Nothing is read after the part.
            "MATCH (p:Person) WITH collect(p.id) AS ids RETURN size(ids)")) {
      Run run = everywhere(query, QueryParameters.empty());
      assertEquals(List.of(), run.versions(), query);
      assertFalse(run.profile().startsWith("Plan version"), query);
    }
  }
}
