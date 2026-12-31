package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.main.CodegenModesTest.FILTERS;
import static io.github.semyonsinchenko.ladybug4j.main.CodegenModesTest.interpretedNanos;
import static io.github.semyonsinchenko.ladybug4j.main.CodegenModesTest.run;
import static io.github.semyonsinchenko.ladybug4j.main.CodegenModesTest.scalarRows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A database's stage profile in its work directory: written when it closes, read as priors when the
 * next database opens over the same work directory, and never written without one.
 */
@Timeout(120)
class StageProfileDatabaseTest {

  @TempDir Path temp;

  /** A deterministic test clock: every read advances it by one microsecond. */
  private static LongSupplier tickClock() {
    AtomicLong now = new AtomicLong();
    return () -> now.addAndGet(1_000);
  }

  private static Database open(Path work, Duration budget) {
    return open(new WorkDirectory(work, 0, true), budget);
  }

  private static Database open(WorkDirectory work, Duration budget) {
    Database database =
        Database.open(
            NativeFixtures.benchmarkDatabase(),
            DatabaseOptions.defaults()
                .withCodegen(
                    CodegenOptions.defaults()
                        .withMode(CodegenOptions.Mode.ADAPTIVE)
                        .withAdaptiveTimeBudget(budget))
                .withPlanCacheEntries(0)
                .withWork(work));
    database.codegen().testClock(tickClock());
    return database;
  }

  private static List<Path> profiles(Path work) throws Exception {
    Path root = work.resolve("stage-profiles");
    if (!Files.isDirectory(root)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(root)) {
      return files.filter(file -> file.getFileName().toString().equals("profile")).toList();
    }
  }

  private static boolean requested(PreparedStatement statement) {
    return statement.codegenStatus().values().stream().anyMatch(s -> !s.equals("NOT_COMPILED"));
  }

  @Test
  void aKeyThatReachedTheBudgetInAnEarlierProcessRequestsAtItsFirstExecution() throws Exception {
    List<String> expected = scalarRows(FILTERS);
    Path work = temp.resolve("work");
    long perExecution;
    // An earlier process: three executions under a budget they never reach.
    try (Database database = open(work, Duration.ofDays(1));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      perExecution =
          interpretedNanos(run(connection, statement).profile(), statement.codegenStatus());
      run(connection, statement);
      assertEquals(expected, run(connection, statement).rows());
      assertFalse(requested(statement));
    }
    assertTrue(perExecution > 0);
    assertEquals(1, profiles(work).size(), "the profile was written at close");
    assertTrue(Files.isDirectory(work.resolve("spill")), "spill files live under spill/");

    // Two executions' worth of budget: the profile's three (or one and a half after midnight)
    // plus the first execution's own time reach it at the first execution.
    Duration budget = Duration.ofNanos(2 * perExecution);
    try (Database database = open(work, budget);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertEquals(expected, run(connection, statement).rows());
      assertTrue(requested(statement), statement.explainCodegen());
    }

    // The same first execution without the profile does not reach the budget.
    Path fresh = temp.resolve("fresh");
    try (Database database = open(fresh, budget);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertEquals(expected, run(connection, statement).rows());
      assertFalse(requested(statement), statement.explainCodegen());
    }
  }

  @Test
  void aWorkDirectoryKeepsNoProfileUnlessProfilesAreOn() throws Exception {
    Path work = temp.resolve("work");
    // An earlier process with profiles on leaves a profile under which the budget below is
    // reached at the first execution (see the test above).
    long perExecution;
    try (Database database = open(work, Duration.ofDays(1));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      perExecution =
          interpretedNanos(run(connection, statement).profile(), statement.codegenStatus());
      run(connection, statement);
      run(connection, statement);
    }
    assertEquals(1, profiles(work).size());
    long written = Files.getLastModifiedTime(profiles(work).getFirst()).toMillis();

    // The default work directory neither reads nor writes it.
    Duration budget = Duration.ofNanos(2 * perExecution);
    try (Database database = open(new WorkDirectory(work, 0), budget);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertEquals(scalarRows(FILTERS), run(connection, statement).rows());
      assertFalse(requested(statement), statement.explainCodegen());
    }
    assertEquals(written, Files.getLastModifiedTime(profiles(work).getFirst()).toMillis());

    Path other = temp.resolve("other");
    try (Database database = open(new WorkDirectory(other, 0), Duration.ofDays(1));
        Connection connection = database.connect()) {
      run(connection, connection.prepare(FILTERS));
    }
    assertEquals(List.of(), profiles(other));
  }

  @Test
  void stageProfilesNeedAWorkDirectory() {
    assertThrows(IllegalArgumentException.class, () -> new WorkDirectory(null, 0, true));
  }

  @Test
  void withoutAWorkDirectoryNoProfileIsWritten() throws Exception {
    Path cwd = Path.of("").toAbsolutePath();
    try (Database database =
            Database.open(
                NativeFixtures.benchmarkDatabase(),
                DatabaseOptions.defaults()
                    .withCodegen(
                        CodegenOptions.defaults()
                            .withMode(CodegenOptions.Mode.ADAPTIVE)
                            .withAdaptiveTimeBudget(Duration.ZERO)));
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(FILTERS);
      assertEquals(scalarRows(FILTERS), run(connection, statement).rows());
    }
    assertFalse(Files.exists(cwd.resolve("stage-profiles")));
    assertFalse(Files.exists(cwd.resolve("spill")));
  }
}
