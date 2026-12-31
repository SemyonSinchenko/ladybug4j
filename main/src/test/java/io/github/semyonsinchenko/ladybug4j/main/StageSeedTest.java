package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The committed stage seed is what the committed training workload prepares on this build, and a
 * seeded key compiles at its first execution when the seed is on.
 */
@Timeout(300)
class StageSeedTest {

  @Test
  void theCommittedSeedMatchesTheWorkload() throws Exception {
    Path seed = BinderFixtures.repositoryRoot().resolve(StageSeedGenerator.SEED);
    String expected = StageSeedGenerator.render();
    assertTrue(expected.lines().filter(line -> !line.startsWith("#")).count() > 0, expected);
    assertEquals(
        expected,
        Files.exists(seed) ? Files.readString(seed) : "",
        "the stage seed is stale: run `make stage-seed` and commit " + StageSeedGenerator.SEED);
  }

  private static boolean requested(PreparedStatement statement) {
    return statement.codegenStatus().values().stream()
        .anyMatch(s -> !s.equals("NOT_COMPILED") && !s.equals("EMPTY"));
  }

  /**
   * The LDBC benchmark queries a database runs once each under a budget none reaches; returns
   * whether any of them requested a compilation. Some match no row of the small fixture and
   * evaluate nothing, so the check is over the whole set.
   */
  private static boolean firstExecutionsRequest(boolean seed) throws Exception {
    List<Path> queries;
    try (Stream<Path> files =
        Files.list(BinderFixtures.repositoryRoot().resolve("benchmark/harness/workload/queries"))) {
      queries = files.filter(file -> file.toString().endsWith(".cypher")).sorted().toList();
    }
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                DatabaseOptions.defaults()
                    .withCodegen(
                        CodegenOptions.defaults()
                            .withMode(CodegenOptions.Mode.ADAPTIVE)
                            .withAdaptiveTimeBudget(Duration.ofDays(1))
                            .withStageSeed(seed))
                    .withPlanCacheEntries(0));
        Connection connection = database.connect()) {
      boolean any = false;
      for (Path query : queries) {
        PreparedStatement statement = connection.prepare(Files.readString(query));
        CodegenModesTest.run(connection, statement);
        any |= requested(statement);
      }
      return any;
    }
  }

  @Test
  void aSeededKeyRequestsItsCompilationAtItsFirstExecution() throws Exception {
    assertTrue(firstExecutionsRequest(true), "the seed marks the workload's keys");
    assertFalse(firstExecutionsRequest(false), "without the seed the budget decides");
  }
}
