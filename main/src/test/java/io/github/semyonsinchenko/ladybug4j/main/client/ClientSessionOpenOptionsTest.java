package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryStatus;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.main.QueryResults;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/** {@link ClientSession#open} with a memory budget, a worker count, and a code generation mode. */
class ClientSessionOpenOptionsTest {

  private static final long MIB = 1L << 20;

  /** A filter with compilable regions on the benchmark fixture. */
  private static final String FILTERS =
      "MATCH (c:Comment) WHERE c.content CONTAINS \"a\" AND c.length > 100 RETURN c.ID, c.length";

  private static String benchmark() {
    return NativeFixtures.benchmarkDatabase().toString();
  }

  private static ClientException fails(Executable call) {
    ClientException failure = assertThrows(ClientException.class, call);
    assertEquals(ClientErrorCodes.INVALID_ARGUMENT, failure.code(), failure.getMessage());
    return failure;
  }

  @Test
  void optionsAreApplied() {
    try (ClientSession session =
        ClientSession.open(
            benchmark(),
            256 * MIB,
            2,
            "INTERPRETED",
            new String[0],
            new String[0],
            "",
            0L,
            false)) {
      Database database = session.database();
      assertEquals(268_435_456L, database.memoryStatus().budgetBytes());
      assertEquals(2, database.options().execution().maxThreads());
      try (Connection connection = database.connect()) {
        PreparedStatement statement = connection.prepare(FILTERS);
        assertFalse(statement.codegenStatus().isEmpty());
        for (String status : statement.codegenStatus().values()) {
          assertEquals("NOT_COMPILED", status);
        }
        try (QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement))) {
          assertTrue(rows.rowCount() > 0);
          QueryProfile profile = rows.profile();
          assertEquals(0, profile.total(QueryProfile.Metric.GENERATED_BATCHES));
          for (Pipeline pipeline : statement.plan().pipelines()) {
            int workers = profile.pipelineWorkers(pipeline.id());
            assertTrue(workers <= 2, "pipeline " + pipeline.id() + " ran " + workers + " workers");
          }
        }
      }
    }
  }

  @Test
  void sessionsSharingTheProcessBudgetShareOneBudget() {
    long processBudget = 512 * MIB;
    try (ClientSession first =
            ClientSession.open(
                benchmark(),
                processBudget,
                1,
                "INTERPRETED",
                new String[0],
                new String[0],
                "",
                0L,
                true);
        ClientSession second =
            ClientSession.open(
                benchmark(),
                processBudget,
                1,
                "INTERPRETED",
                new String[0],
                new String[0],
                "",
                0L,
                true)) {
      MemoryStatus.SharedBudgetStatus shared = second.database().memoryStatus().shared();
      assertEquals(processBudget, shared.budgetBytes());
      assertTrue(shared.databases() >= 2, "both sessions are members: " + shared);
      ClientException other =
          fails(
              () ->
                  ClientSession.open(
                      benchmark(),
                      256 * MIB,
                      1,
                      "INTERPRETED",
                      new String[0],
                      new String[0],
                      "",
                      0L,
                      true));
      assertEquals(ClientErrorCodes.INVALID_ARGUMENT, other.code());
      assertTrue(other.getMessage().contains("process memory budget is 536870912 bytes"));
    }
    try (ClientSession alone =
        ClientSession.open(
            benchmark(),
            256 * MIB,
            1,
            "INTERPRETED",
            new String[0],
            new String[0],
            "",
            0L,
            false)) {
      assertEquals(MemoryStatus.SharedBudgetStatus.NONE, alone.database().memoryStatus().shared());
    }
  }

  @Test
  void zeroWorkersIsTheEngineDefault() {
    try (ClientSession session =
        ClientSession.open(
            benchmark(), 256 * MIB, 0, "ADAPTIVE", new String[0], new String[0], "", 0L, false)) {
      assertEquals(
          Runtime.getRuntime().availableProcessors(),
          session.database().options().execution().maxThreads());
    }
  }

  @Test
  void adaptiveModeOpensAdaptive() {
    try (ClientSession session =
        ClientSession.open(
            benchmark(), 256 * MIB, 1, "ADAPTIVE", new String[0], new String[0], "", 0L, false)) {
      CodegenOptions codegen = session.database().options().codegen();
      assertEquals(CodegenOptions.Mode.ADAPTIVE, codegen.mode());
      assertFalse(codegen.verify());
      try (Connection connection = session.database().connect()) {
        PreparedStatement statement = connection.prepare(FILTERS);
        assertEquals("NOT_COMPILED", statement.codegenStatus().values().iterator().next());
        assertTrue(statement.explainCodegen().startsWith("CODEGEN mode=adaptive "));
      }
    }
  }

  @Test
  void theDefaultModeNameIsTheEngineDefaultAndOpens() {
    String mode = ClientSession.defaultCodegenMode();
    assertEquals(CodegenOptions.defaults().mode().name(), mode);
    try (ClientSession session =
        ClientSession.open(
            benchmark(), 256 * MIB, 1, mode, new String[0], new String[0], "", 0L, false)) {
      assertEquals(CodegenOptions.defaults().mode(), session.database().options().codegen().mode());
    }
  }

  @Test
  void theMinimumBudgetIsAccepted() {
    try (ClientSession session =
        ClientSession.open(
            benchmark(),
            Limits.MIN_MEMORY_BUDGET_BYTES,
            1,
            "ADAPTIVE",
            new String[0],
            new String[0],
            "",
            0L,
            false)) {
      assertEquals(Limits.MIN_MEMORY_BUDGET_BYTES, session.database().memoryStatus().budgetBytes());
    }
  }

  @Test
  void aBudgetBelowTheMinimumFails() {
    ClientException failure =
        fails(
            () ->
                ClientSession.open(
                    benchmark(),
                    Limits.MIN_MEMORY_BUDGET_BYTES - 1,
                    1,
                    "ADAPTIVE",
                    new String[0],
                    new String[0],
                    "",
                    0L,
                    false));
    assertTrue(failure.getMessage().contains("67108864"), failure.getMessage());
  }

  @Test
  void aNegativeWorkerCountFails() {
    ClientException failure =
        fails(
            () ->
                ClientSession.open(
                    benchmark(),
                    256 * MIB,
                    -1,
                    "ADAPTIVE",
                    new String[0],
                    new String[0],
                    "",
                    0L,
                    false));
    assertTrue(failure.getMessage().contains("-1"), failure.getMessage());
  }

  @Test
  void unknownLowerCaseAndInternalModesFail() {
    for (String mode : new String[] {"eager", "EAGER", "TIERED", "VERIFY", "FAST", "", null}) {
      ClientException failure =
          fails(
              () ->
                  ClientSession.open(
                      benchmark(),
                      256 * MIB,
                      1,
                      mode,
                      new String[0],
                      new String[0],
                      "",
                      0L,
                      false));
      assertTrue(failure.getMessage().contains("INTERPRETED, ADAPTIVE"), failure.getMessage());
    }
  }

  @Test
  void optInOptimizerRulesAreSwitchedOnByName() {
    assertArrayEquals(
        new String[] {
          "TimeRespectingOrderedSteps",
          "GeneratedTopK",
          "AggregateKeysByNodeId",
          "AggregateOptionalMatches",
          "CountExtendTrees",
          "AdaptiveConjunctOrder",
          "BatchFlatMatches",
          "DistinctRecursiveWalks",
          "WeightedRecursiveWalks",
          "DegreeCounts",
          "TopKBoundaryFlatten",
          "SpreadFanOut",
          "BatchAndByteJoinCost",
          "SemiMaskedJoinCost",
          "NotNullAndInequalityShares",
          "SeedDegreeEstimates",
          "DegreeMomentEstimates",
          "ClosureSampleEstimates",
          "NegatedEdgeDensity",
          "EmptyListCosts",
          "CanonicalJoinOrderTies",
          "GreedyJoinOrderBound",
          "UncappedCorrelatedDomains",
          "MaskedCorrelatedDomains",
          "MaskedClosingBuilds",
          "ToOneExtensions",
          "ToOneExtensionCosts",
          "MergePassThroughMatches",
          "UnrollShortWalks",
          "CorrelatedKeyMasks",
          "MultiTableRelCounts"
        },
        ClientSession.optInOptimizerRules());
    try (ClientSession session =
        ClientSession.open(
            benchmark(),
            256 * MIB,
            1,
            "INTERPRETED",
            new String[] {"TimeRespectingOrderedSteps"},
            new String[0],
            "",
            0L,
            false)) {
      assertEquals(
          "TimeRespectingOrderedSteps;AggregateOptionalMatches;WeightedRecursiveWalks;"
              + "TopKBoundaryFlatten;DegreeMomentEstimates;ClosureSampleEstimates;NegatedEdgeDensity;"
              + "MaskedCorrelatedDomains;MaskedClosingBuilds;MergePassThroughMatches;UnrollShortWalks;"
              + "CorrelatedKeyMasks;MultiTableRelCounts",
          session.database().options().optimizerRules().identity());
    }
    assertArrayEquals(
        new String[] {
          "AggregateOptionalMatches",
          "WeightedRecursiveWalks",
          "TopKBoundaryFlatten",
          "DegreeMomentEstimates",
          "ClosureSampleEstimates",
          "NegatedEdgeDensity",
          "MaskedCorrelatedDomains",
          "MaskedClosingBuilds",
          "MergePassThroughMatches",
          "UnrollShortWalks",
          "CorrelatedKeyMasks",
          "MultiTableRelCounts"
        },
        ClientSession.defaultOptimizerRules());
    try (ClientSession session =
        ClientSession.open(
            benchmark(),
            256 * MIB,
            1,
            "INTERPRETED",
            new String[0],
            new String[0],
            "",
            0L,
            false)) {
      assertEquals(
          "AggregateOptionalMatches;WeightedRecursiveWalks;TopKBoundaryFlatten;DegreeMomentEstimates;"
              + "ClosureSampleEstimates;NegatedEdgeDensity;MaskedCorrelatedDomains;MaskedClosingBuilds;"
              + "MergePassThroughMatches;UnrollShortWalks;CorrelatedKeyMasks;MultiTableRelCounts",
          session.database().options().optimizerRules().identity());
    }
    try (ClientSession session =
        ClientSession.open(
            benchmark(),
            256 * MIB,
            1,
            "INTERPRETED",
            new String[0],
            new String[] {
              "AggregateOptionalMatches",
              "WeightedRecursiveWalks",
              "TopKBoundaryFlatten",
              "DegreeMomentEstimates",
              "ClosureSampleEstimates",
              "NegatedEdgeDensity",
              "MaskedCorrelatedDomains",
              "MaskedClosingBuilds",
              "MergePassThroughMatches",
              "UnrollShortWalks",
              "CorrelatedKeyMasks",
              "MultiTableRelCounts"
            },
            "",
            0L,
            false)) {
      assertEquals("", session.database().options().optimizerRules().identity());
    }
  }

  @Test
  void unknownRepeatedOrNullRuleNamesFail() {
    ClientException unknown =
        fails(
            () ->
                ClientSession.open(
                    benchmark(),
                    256 * MIB,
                    1,
                    "ADAPTIVE",
                    new String[] {"NoSuchRule"},
                    new String[0],
                    "",
                    0L,
                    false));
    assertTrue(
        unknown.getMessage().contains("'NoSuchRule'")
            && unknown.getMessage().contains("TimeRespectingOrderedSteps"),
        unknown.getMessage());
    fails(
        () ->
            ClientSession.open(
                benchmark(),
                256 * MIB,
                1,
                "ADAPTIVE",
                new String[] {"TimeRespectingOrderedSteps", "TimeRespectingOrderedSteps"},
                new String[0],
                "",
                0L,
                false));
    fails(
        () ->
            ClientSession.open(
                benchmark(),
                256 * MIB,
                1,
                "ADAPTIVE",
                new String[] {null},
                new String[0],
                "",
                0L,
                false));
    fails(
        () ->
            ClientSession.open(
                benchmark(), 256 * MIB, 1, "ADAPTIVE", null, new String[0], "", 0L, false));
    fails(
        () ->
            ClientSession.open(
                benchmark(), 256 * MIB, 1, "ADAPTIVE", new String[0], null, "", 0L, false));
    fails(
        () ->
            ClientSession.open(
                benchmark(),
                256 * MIB,
                1,
                "ADAPTIVE",
                new String[0],
                new String[] {"NoSuchRule"},
                "",
                0L,
                false));
    fails(
        () ->
            ClientSession.open(
                benchmark(),
                256 * MIB,
                1,
                "ADAPTIVE",
                new String[] {"TopKBoundaryFlatten"},
                new String[] {"TopKBoundaryFlatten"},
                "",
                0L,
                false));
  }

  @Test
  void badArgumentsOpenNoDatabaseFile(@TempDir Path directory) throws IOException {
    // A pending WAL makes every open of this copy fail with OPEN; an argument error comes first.
    Path copy = directory.resolve("benchmark-small-db");
    Files.copy(NativeFixtures.benchmarkDatabase(), copy);
    Files.write(copy.resolveSibling("benchmark-small-db.wal"), new byte[] {7});
    String path = copy.toString();
    ClientException open =
        assertThrows(
            ClientException.class,
            () ->
                ClientSession.open(
                    path, 256 * MIB, 1, "ADAPTIVE", new String[0], new String[0], "", 0L, false));
    assertEquals(ClientErrorCodes.OPEN, open.code());
    fails(
        () ->
            ClientSession.open(
                path,
                Limits.MIN_MEMORY_BUDGET_BYTES - 1,
                1,
                "ADAPTIVE",
                new String[0],
                new String[0],
                "",
                0L,
                false));
    fails(
        () ->
            ClientSession.open(
                path, 256 * MIB, -1, "ADAPTIVE", new String[0], new String[0], "", 0L, false));
    fails(
        () ->
            ClientSession.open(
                path, 256 * MIB, 1, "FAST", new String[0], new String[0], "", 0L, false));
    fails(
        () ->
            ClientSession.open(
                path,
                256 * MIB,
                1,
                "ADAPTIVE",
                new String[] {"NoSuchRule"},
                new String[0],
                "",
                0L,
                false));
    Path missing = directory.resolve("missing");
    fails(
        () ->
            ClientSession.open(
                missing.toString(),
                256 * MIB,
                1,
                "fast",
                new String[0],
                new String[0],
                "",
                0L,
                false));
    assertFalse(Files.exists(missing));
  }

  /** Client-session "Work directory options are applied" and "Invalid work directory options". */
  @Test
  void workDirectoryOptionsAreApplied(@TempDir Path temp) {
    Path work = temp.resolve("work");
    Path spill = work.resolve("spill");
    try (ClientSession session =
        ClientSession.open(
            benchmark(),
            256 * MIB,
            2,
            "INTERPRETED",
            new String[0],
            new String[0],
            work.toString(),
            1L << 30,
            false)) {
      MemoryStatus.SpillStatus status = session.database().memoryStatus().spill();
      assertEquals(spill.toAbsolutePath().normalize().toString(), status.directory());
      assertEquals(1_073_741_824L, status.quotaBytes());
      assertTrue(Files.isDirectory(spill));
    }
    try (ClientSession session =
        ClientSession.open(
            benchmark(),
            256 * MIB,
            2,
            "INTERPRETED",
            new String[0],
            new String[0],
            "",
            0L,
            false)) {
      assertEquals(MemoryStatus.SpillStatus.OFF, session.database().memoryStatus().spill());
    }
  }

  @Test
  void invalidWorkDirectoryOptionsOpenNothing(@TempDir Path temp) throws IOException {
    Path file = Files.writeString(temp.resolve("file"), "x");
    assertTrue(
        fails(
                () ->
                    ClientSession.open(
                        benchmark(),
                        256 * MIB,
                        2,
                        "INTERPRETED",
                        new String[0],
                        new String[0],
                        file.toString(),
                        0L,
                        false))
            .getMessage()
            .contains("work directory"));
    assertTrue(
        fails(
                () ->
                    ClientSession.open(
                        benchmark(),
                        256 * MIB,
                        2,
                        "INTERPRETED",
                        new String[0],
                        new String[0],
                        temp.toString(),
                        -1L,
                        false))
            .getMessage()
            .contains("spill quota"));
    assertTrue(
        fails(
                () ->
                    ClientSession.open(
                        benchmark(),
                        256 * MIB,
                        2,
                        "INTERPRETED",
                        new String[0],
                        new String[0],
                        "",
                        7L,
                        false))
            .getMessage()
            .contains("spill"));
  }
}
