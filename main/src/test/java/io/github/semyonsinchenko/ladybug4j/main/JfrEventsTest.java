package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jdk.jfr.Configuration;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Ladybug4j JFR events against the committed {@code benchmark-small-db} fixture, recorded in
 * process with the committed {@code benchmark/perf/ladybug4j.jfc} settings: prepare phases and
 * query events correlate, morsel and operator events agree with the execution profile, and every
 * processor event carries its execution's ID.
 */
@Timeout(120)
class JfrEventsTest {

  private static final String SCAN_EXTEND =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID";

  /**
   * A distinct capped at one group: each worker stops after its first batch, inside an unfinished
   * morsel, whose events must still be committed.
   */
  private static final String CAPPED_DISTINCT =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN DISTINCT a.gender LIMIT 1";

  /** A root pipeline that stops below a limit inside an unfinished morsel. */
  private static final String STREAMING_LIMIT =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID LIMIT 1";

  /** An aggregate below the root: a dependency pipeline and a streamed root pipeline. */
  private static final String TWO_PIPELINES =
      "MATCH (a:Person)-[:knows]->(b:Person) RETURN a.gender, count(*)";

  /** A scan over every node table: one morsel per table, so workers cross morsel boundaries. */
  private static final String ALL_NODES = "MATCH (n) RETURN n.ID";

  @TempDir Path scratch;

  private static Database open(int threads) {
    return open(threads, DatabaseOptions.DEFAULT_PLAN_CACHE_ENTRIES);
  }

  private static Database open(int threads, int planCacheEntries) {
    return Database.open(
        NativeFixtures.benchmarkDatabase(),
        DatabaseOptions.defaults()
            // One morsel per worker, so the small fixture's scans fan out to every thread.
            .withExecution(ExecutionOptions.withThreads(threads).withRowsPerWorker(1))
            .withCodegen(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
            .withPlanCacheEntries(planCacheEntries));
  }

  /** The ladybug4j events {@code body} emitted, in commit order per thread. */
  private List<RecordedEvent> record(Runnable body) throws IOException, ParseException {
    Path settings = BinderFixtures.repositoryRoot().resolve("benchmark/perf/ladybug4j.jfc");
    Path dump = Files.createTempFile(scratch, "events", ".jfr");
    try (Recording recording = new Recording(Configuration.create(settings))) {
      recording.start();
      body.run();
      recording.stop();
      recording.dump(dump);
    }
    List<RecordedEvent> events = new ArrayList<>();
    for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
      if (event.getEventType().getName().startsWith("ladybug4j.")) {
        events.add(event);
      }
    }
    events.sort((a, b) -> a.getStartTime().compareTo(b.getStartTime()));
    return events;
  }

  private static List<RecordedEvent> named(List<RecordedEvent> events, String name) {
    return events.stream().filter(e -> e.getEventType().getName().equals(name)).toList();
  }

  @Test
  void preparePhasesAndQueryCorrelate() throws Exception {
    long[] rows = new long[1];
    List<RecordedEvent> events;
    try (Database database = open(2);
        Connection connection = database.connect()) {
      events =
          record(
              () -> {
                try (QueryResults.Rows result =
                    QueryResults.materialize(connection.query(SCAN_EXTEND))) {
                  rows[0] = result.rowCount();
                }
              });
    }
    List<RecordedEvent> phases = named(events, "ladybug4j.PreparePhase");
    assertEquals(
        List.of("PARSE", "BIND", "STATISTICS", "PLAN", "OPTIMIZE", "MAP", "CODEGEN"),
        phases.stream().map(e -> e.getString("phase")).toList());
    long statementId = phases.getFirst().getLong("statementId");
    for (RecordedEvent phase : phases) {
      assertEquals(statementId, phase.getLong("statementId"));
      assertFalse(phase.getBoolean("failed"));
      assertFalse(phase.getDuration().isNegative());
    }
    RecordedEvent query = named(events, "ladybug4j.Query").getFirst();
    assertEquals(1, named(events, "ladybug4j.Query").size());
    assertEquals(statementId, query.getLong("statementId"));
    assertTrue(rows[0] > 0, "the fixture query returns rows");
    assertEquals(rows[0], query.getLong("rows"));
    assertFalse(query.getBoolean("failed"));
    assertTrue(query.getInt("pipelines") > 0);
    assertTrue(query.getInt("workers") > 0);
  }

  @Test
  void failedBindEmitsParseAndFailedBindOnly() throws Exception {
    List<RecordedEvent> events;
    try (Database database = open(1);
        Connection connection = database.connect()) {
      events =
          record(
              () ->
                  assertThrows(
                      RuntimeException.class,
                      () -> connection.prepare("MATCH (a:NoSuchLabel) RETURN a.ID")));
    }
    List<RecordedEvent> phases = named(events, "ladybug4j.PreparePhase");
    assertEquals(List.of("PARSE", "BIND"), phases.stream().map(e -> e.getString("phase")).toList());
    assertFalse(phases.get(0).getBoolean("failed"));
    assertTrue(phases.get(1).getBoolean("failed"));
    assertEquals(phases.get(0).getLong("statementId"), phases.get(1).getLong("statementId"));
    assertEquals(List.of(), named(events, "ladybug4j.Query"));
  }

  @Test
  void aCachedPreparationEmitsParseAndStatisticsOnly() throws Exception {
    List<RecordedEvent> events;
    long[] ids = new long[2];
    try (Database database = open(1);
        Connection connection = database.connect()) {
      events =
          record(
              () -> {
                ids[0] = connection.prepare(SCAN_EXTEND).statementId();
                ids[1] = connection.prepare(SCAN_EXTEND).statementId();
              });
    }
    List<RecordedEvent> phases = named(events, "ladybug4j.PreparePhase");
    assertEquals(
        List.of("PARSE", "BIND", "STATISTICS", "PLAN", "OPTIMIZE", "MAP", "CODEGEN"),
        phases.stream()
            .filter(e -> e.getLong("statementId") == ids[0])
            .map(e -> e.getString("phase"))
            .toList());
    assertEquals(
        List.of("PARSE", "STATISTICS"),
        phases.stream()
            .filter(e -> e.getLong("statementId") == ids[1])
            .map(e -> e.getString("phase"))
            .toList());
  }

  @Test
  void eagerRegionCompilationMissesThenHits() throws Exception {
    List<RecordedEvent> events;
    // With the plan cache on, the second preparation would reuse the first one's stages.
    try (Database database = open(1, 0);
        Connection connection = database.connect()) {
      events =
          record(
              () -> {
                connection.prepare(CodegenModesTest.FILTERS);
                connection.prepare(CodegenModesTest.FILTERS);
              });
    }
    List<RecordedEvent> compiles = named(events, "ladybug4j.RegionCompile");
    assertFalse(compiles.isEmpty(), "the filter query has an eligible region");
    assertEquals(0, compiles.size() % 2);
    int perPrepare = compiles.size() / 2;
    Set<String> missRegions = new HashSet<>();
    Set<String> hitRegions = new HashSet<>();
    for (int i = 0; i < compiles.size(); i++) {
      RecordedEvent compile = compiles.get(i);
      String region = compile.getInt("pipelineId") + "/" + compile.getInt("firstOperatorId");
      if (i < perPrepare) {
        assertEquals("MISS", compile.getString("cacheStatus"));
        assertTrue(compile.getLong("compileNanos") > 0, "a miss compiles");
        missRegions.add(region);
      } else {
        assertEquals("HIT", compile.getString("cacheStatus"));
        assertEquals(0, compile.getLong("compileNanos"), "a hit compiles nothing");
        assertEquals(0, compile.getLong("renderNanos"), "a hit renders nothing");
        hitRegions.add(region);
      }
      assertTrue(compile.getBoolean("generated"));
    }
    assertEquals(missRegions, hitRegions);
  }

  @Test
  void eachDefinedStageMethodIsRecordedWithItsBytecodeLength() throws Exception {
    List<RecordedEvent> events;
    try (Database database = open(1, 0);
        Connection connection = database.connect()) {
      events = record(() -> connection.prepare(CodegenModesTest.FILTERS));
    }
    List<RecordedEvent> methods = named(events, "ladybug4j.StageMethod");
    assertFalse(methods.isEmpty(), "the eager filter region defines a stage class");
    Set<String> names = new HashSet<>();
    for (RecordedEvent method : methods) {
      assertTrue(method.getString("stageClass").contains(".Stage_"), method.toString());
      assertTrue(method.getInt("bytecodeBytes") >= 0, method.toString());
      assertTrue(method.getInt("bytecodeBytes") <= 8000, method.toString());
      names.add(method.getString("method"));
    }
    assertTrue(names.contains("run0"), names.toString());
    assertTrue(methods.stream().anyMatch(m -> m.getInt("bytecodeBytes") > 0), "a method has code");
  }

  @Test
  void morselEventsMatchTheProfileWithOneWorker() throws Exception {
    assertMorselEventsMatchProfile(SCAN_EXTEND, 1);
    assertMorselEventsMatchProfile(ALL_NODES, 1);
    assertMorselEventsMatchProfile(CAPPED_DISTINCT, 1);
    assertMorselEventsMatchProfile(STREAMING_LIMIT, 1);
  }

  @Test
  void morselEventsMatchTheProfileWithFourWorkers() throws Exception {
    assertMorselEventsMatchProfile(SCAN_EXTEND, 4);
    assertMorselEventsMatchProfile(ALL_NODES, 4);
    assertMorselEventsMatchProfile(CAPPED_DISTINCT, 4);
    assertMorselEventsMatchProfile(STREAMING_LIMIT, 4);
  }

  private void assertMorselEventsMatchProfile(String query, int threads) throws Exception {
    QueryProfile[] profile = new QueryProfile[1];
    PhysicalPlan[] plan = new PhysicalPlan[1];
    List<RecordedEvent> events;
    try (Database database = open(threads);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(query);
      plan[0] = statement.plan();
      events =
          record(
              () -> {
                try (QueryResults.Rows result =
                    QueryResults.materialize(connection.execute(statement))) {
                  profile[0] = result.profile();
                }
              });
    }
    List<RecordedEvent> morsels = named(events, "ladybug4j.Morsel");
    List<RecordedEvent> operators = named(events, "ladybug4j.OperatorMorsel");
    long expectedOperatorEvents = 0;
    long expectedWorkers = 0;
    for (Pipeline pipeline : plan[0].pipelines()) {
      PhysicalOperator source = pipeline.operators().getFirst();
      long expected = profile[0].get(QueryProfile.Metric.MORSELS, source.id());
      assertTrue(expected > 0, "pipeline " + pipeline.id() + " claims morsels");
      long counted =
          morsels.stream().filter(e -> e.getInt("sourceOperatorId") == source.id()).count();
      assertEquals(expected, counted, "morsel events of source #" + source.id());
      long bytesDecoded =
          morsels.stream()
              .filter(e -> e.getInt("sourceOperatorId") == source.id())
              .mapToLong(e -> e.getLong("bytesDecoded"))
              .sum();
      assertEquals(profile[0].get(QueryProfile.Metric.BYTES_READ, source.id()), bytesDecoded);
      expectedOperatorEvents += expected * pipeline.operators().size();
      expectedWorkers += profile[0].pipelineWorkers(pipeline.id());
    }
    assertEquals(expectedOperatorEvents, operators.size(), "one event per morsel and operator");
    Map<Integer, Long> rowsOut = new HashMap<>();
    for (RecordedEvent operator : operators) {
      rowsOut.merge(operator.getInt("operatorId"), operator.getLong("rowsOut"), Long::sum);
    }
    for (Pipeline pipeline : plan[0].pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        assertEquals(
            profile[0].get(QueryProfile.Metric.OUTPUT_ROWS, operator.id()),
            rowsOut.getOrDefault(operator.id(), 0L),
            "output rows of #" + operator.id() + " " + operator.type());
      }
    }
    long sourceRows = morsels.stream().mapToLong(e -> e.getLong("sourceRows")).sum();
    long sourceTotal = 0;
    for (Pipeline pipeline : plan[0].pipelines()) {
      sourceTotal +=
          profile[0].get(QueryProfile.Metric.OUTPUT_ROWS, pipeline.operators().getFirst().id());
    }
    assertEquals(sourceTotal, sourceRows);
    assertEquals(plan[0].pipelines().size(), named(events, "ladybug4j.PipelineTask").size());
    assertEquals(expectedWorkers, named(events, "ladybug4j.TaskWorker").size());
    long workerMorsels =
        named(events, "ladybug4j.TaskWorker").stream().mapToLong(e -> e.getLong("morsels")).sum();
    assertEquals(morsels.size(), workerMorsels);
  }

  @Test
  void workerAndQueryTimingsBracketTheExecution() throws Exception {
    PhysicalPlan[] plan = new PhysicalPlan[1];
    List<RecordedEvent> events;
    try (Database database = open(4);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(TWO_PIPELINES);
      plan[0] = statement.plan();
      events =
          record(
              () -> {
                try (QueryResults.Rows result =
                    QueryResults.materialize(connection.execute(statement))) {
                  assertTrue(result.rowCount() > 0);
                }
              });
    }
    assertEquals(2, plan[0].pipelines().size(), "the query runs two pipelines");
    Map<Integer, java.time.Instant> taskStarts = new HashMap<>();
    for (RecordedEvent task : named(events, "ladybug4j.PipelineTask")) {
      taskStarts.put(task.getInt("pipelineId"), task.getStartTime());
    }
    assertEquals(2, taskStarts.size());
    List<RecordedEvent> workers = named(events, "ladybug4j.TaskWorker");
    assertTrue(workers.size() > 2, "several workers run: " + workers.size());
    for (RecordedEvent worker : workers) {
      String label =
          "pipeline " + worker.getInt("pipelineId") + " worker " + worker.getInt("workerIndex");
      long queued = worker.getLong("queuedNanos");
      assertTrue(queued >= 0, label + " queue wait " + queued);
      assertTrue(worker.getLong("setupNanos") >= 0, label + " setup");
      assertFalse(
          worker
              .getStartTime()
              .minusNanos(queued)
              .isBefore(taskStarts.get(worker.getInt("pipelineId"))),
          label + " was submitted before its task started");
    }
    RecordedEvent query = named(events, "ladybug4j.Query").getFirst();
    long resultWait = query.getLong("resultWaitNanos");
    long callerCpu = query.getLong("callerCpuNanos");
    assertTrue(resultWait >= 0, "result wait " + resultWait);
    assertTrue(
        resultWait <= query.getDuration().toNanos(),
        "result wait " + resultWait + " within the query's " + query.getDuration());
    assertTrue(callerCpu > 0, "the calling thread spends CPU on admission and the drain");
  }

  @Test
  void noCallerTimingWhileTheQueryEventIsDisabled() {
    assertEquals(null, StreamingExecution.CallerTiming.startIfEnabled(new QueryEvent()));
  }

  /**
   * Both executions of one prepared statement, each read to its end, carry their own execution ID
   * on every event. Only the pipeline tasks are counted per execution, because the plan fixes them;
   * how many morsels and worker run segments an execution records depends on scheduling (a streamed
   * root worker records one segment per resume), so those are only required in both.
   */
  @Test
  void consecutiveQueriesCarryTheirOwnExecutionIds() throws Exception {
    List<RecordedEvent> events;
    try (Database database = open(2);
        Connection connection = database.connect()) {
      PreparedStatement statement = connection.prepare(SCAN_EXTEND);
      events =
          record(
              () -> {
                drain(connection.execute(statement));
                drain(connection.execute(statement));
              });
    }
    List<RecordedEvent> queries = named(events, "ladybug4j.Query");
    assertEquals(2, queries.size());
    long first = queries.get(0).getLong("executionId");
    long second = queries.get(1).getLong("executionId");
    assertNotEquals(first, second);
    Map<Long, Map<String, Integer>> counts = new HashMap<>();
    for (RecordedEvent event : events) {
      String name = event.getEventType().getName();
      if (name.equals("ladybug4j.Query") || name.equals("ladybug4j.PreparePhase")) {
        continue;
      }
      long executionId = event.getLong("executionId");
      assertTrue(
          executionId == first || executionId == second,
          name + " carries execution ID " + executionId);
      counts.computeIfAbsent(executionId, id -> new HashMap<>()).merge(name, 1, Integer::sum);
    }
    assertEquals(
        counts.get(first).keySet(),
        counts.get(second).keySet(),
        "both executions emit the same event types");
    assertEquals(
        counts.get(first).get("ladybug4j.PipelineTask"),
        counts.get(second).get("ladybug4j.PipelineTask"),
        "both executions run the same pipeline tasks");
    for (long execution : new long[] {first, second}) {
      for (String name :
          List.of(
              "ladybug4j.PipelineTask",
              "ladybug4j.TaskWorker",
              "ladybug4j.Morsel",
              "ladybug4j.OperatorMorsel")) {
        assertTrue(
            counts.get(execution).getOrDefault(name, 0) > 0,
            "execution " + execution + " is missing " + name);
      }
    }
  }

  private static void drain(QueryResult result) {
    try (result) {
      for (var batch = result.next(); batch != null; batch = result.next()) {
        batch.close();
      }
    }
  }
}
