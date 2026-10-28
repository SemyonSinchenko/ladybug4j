package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import jdk.jfr.consumer.RecordedClass;
import jdk.jfr.consumer.RecordedEvent;

/**
 * The summary of one profiled execution, aggregated from its JFR recording: time per prepare phase;
 * per pipeline its wall time, CPU time, and workers; time, morsels, and output rows per operator
 * type; JVM allocation during the recorded run, the top sampled allocating types, and GC count and
 * pause; and the run's inputs.
 *
 * <p>Operator time is the operator's wall time inside {@code getNextTuple}, its pipeline inputs
 * included, summed over morsels; morsels count the operator's morsel events.
 */
record ProfileSummary(
    String database,
    String query,
    String codegenMode,
    int warmups,
    String jdk,
    long executionId,
    long statementId,
    long rows,
    long queryNanos,
    List<Phase> phases,
    List<PipelineTime> pipelines,
    List<OperatorTime> operators,
    long allocatedBytes,
    List<AllocatedType> topAllocatedTypes,
    long gcCount,
    long gcPauseNanos) {

  /** The number of allocating types reported. */
  static final int TOP_ALLOCATED_TYPES = 10;

  record Phase(String name, long nanos) {}

  record PipelineTime(int pipelineId, long wallNanos, long cpuNanos, int workers) {}

  record OperatorTime(String operatorType, long timeNanos, long morsels, long outputRows) {}

  record AllocatedType(String type, long sampledBytes) {}

  /** The inputs of one profiled run, recorded next to the aggregates. */
  record Inputs(
      String database,
      String query,
      String codegenMode,
      int warmups,
      String jdk,
      long allocatedBytes) {}

  /**
   * Aggregates the events of the single recorded execution in {@code events}.
   *
   * @throws IllegalStateException if the recording holds no query event or more than one
   */
  static ProfileSummary from(Inputs inputs, List<RecordedEvent> events) {
    RecordedEvent query = null;
    for (RecordedEvent event : events) {
      if (name(event).equals("ladybug4j.Query")) {
        if (query != null) {
          throw new IllegalStateException("the recording holds more than one query event");
        }
        query = event;
      }
    }
    if (query == null) {
      throw new IllegalStateException("the recording holds no ladybug4j.Query event");
    }
    long executionId = query.getLong("executionId");
    long statementId = query.getLong("statementId");
    List<Phase> phases = new ArrayList<>();
    Map<Integer, PipelineTime> pipelines = new TreeMap<>();
    Map<String, long[]> operators = new TreeMap<>();
    Map<String, Long> allocated = new LinkedHashMap<>();
    long gcCount = 0;
    long gcPauseNanos = 0;
    for (RecordedEvent event : events) {
      switch (name(event)) {
        case "ladybug4j.PreparePhase" -> {
          if (event.getLong("statementId") == statementId) {
            phases.add(new Phase(event.getString("phase"), event.getDuration().toNanos()));
          }
        }
        case "ladybug4j.PipelineTask" -> {
          if (event.getLong("executionId") == executionId) {
            int pipelineId = event.getInt("pipelineId");
            pipelines.put(
                pipelineId,
                new PipelineTime(
                    pipelineId,
                    event.getDuration().toNanos(),
                    event.getLong("cpuNanos"),
                    event.getInt("workers")));
          }
        }
        case "ladybug4j.OperatorMorsel" -> {
          if (event.getLong("executionId") == executionId) {
            long[] totals =
                operators.computeIfAbsent(event.getString("operatorType"), type -> new long[3]);
            totals[0] += event.getLong("timeNanos");
            totals[1]++;
            totals[2] += event.getLong("rowsOut");
          }
        }
        case "jdk.ObjectAllocationSample" -> {
          RecordedClass type = event.getClass("objectClass");
          allocated.merge(
              type == null ? "unknown" : type.getName(), event.getLong("weight"), Long::sum);
        }
        case "jdk.GarbageCollection" -> {
          gcCount++;
          Duration pauses = event.getDuration("sumOfPauses");
          gcPauseNanos += pauses == null ? 0 : pauses.toNanos();
        }
        default -> {}
      }
    }
    List<OperatorTime> operatorTimes = new ArrayList<>();
    for (Map.Entry<String, long[]> entry : operators.entrySet()) {
      long[] totals = entry.getValue();
      operatorTimes.add(new OperatorTime(entry.getKey(), totals[0], totals[1], totals[2]));
    }
    List<AllocatedType> topAllocated = new ArrayList<>();
    for (Map.Entry<String, Long> entry : allocated.entrySet()) {
      topAllocated.add(new AllocatedType(entry.getKey(), entry.getValue()));
    }
    topAllocated.sort(
        Comparator.comparingLong(AllocatedType::sampledBytes)
            .reversed()
            .thenComparing(AllocatedType::type));
    if (topAllocated.size() > TOP_ALLOCATED_TYPES) {
      topAllocated = new ArrayList<>(topAllocated.subList(0, TOP_ALLOCATED_TYPES));
    }
    return new ProfileSummary(
        inputs.database(),
        inputs.query(),
        inputs.codegenMode(),
        inputs.warmups(),
        inputs.jdk(),
        executionId,
        statementId,
        query.getLong("rows"),
        query.getDuration().toNanos(),
        List.copyOf(phases),
        List.copyOf(pipelines.values()),
        List.copyOf(operatorTimes),
        inputs.allocatedBytes(),
        List.copyOf(topAllocated),
        gcCount,
        gcPauseNanos);
  }

  private static String name(RecordedEvent event) {
    return event.getEventType().getName();
  }

  /** The summary as one JSON object. */
  String toJson() {
    StringBuilder json = new StringBuilder("{\n");
    field(json, "database", database).append(",\n");
    field(json, "query", query).append(",\n");
    field(json, "codegenMode", codegenMode).append(",\n");
    json.append("  \"warmups\": ").append(warmups).append(",\n");
    field(json, "jdk", jdk).append(",\n");
    json.append("  \"executionId\": ").append(executionId).append(",\n");
    json.append("  \"statementId\": ").append(statementId).append(",\n");
    json.append("  \"rows\": ").append(rows).append(",\n");
    json.append("  \"queryNanos\": ").append(queryNanos).append(",\n");
    json.append("  \"phases\": [");
    for (int i = 0; i < phases.size(); i++) {
      Phase phase = phases.get(i);
      json.append(i == 0 ? "\n" : ",\n").append("    {");
      json.append("\"name\": ").append(quote(phase.name()));
      json.append(", \"nanos\": ").append(phase.nanos()).append('}');
    }
    json.append(phases.isEmpty() ? "],\n" : "\n  ],\n");
    json.append("  \"pipelines\": [");
    for (int i = 0; i < pipelines.size(); i++) {
      PipelineTime pipeline = pipelines.get(i);
      json.append(i == 0 ? "\n" : ",\n").append("    {");
      json.append("\"pipelineId\": ").append(pipeline.pipelineId());
      json.append(", \"wallNanos\": ").append(pipeline.wallNanos());
      json.append(", \"cpuNanos\": ").append(pipeline.cpuNanos());
      json.append(", \"workers\": ").append(pipeline.workers()).append('}');
    }
    json.append(pipelines.isEmpty() ? "],\n" : "\n  ],\n");
    json.append("  \"operators\": [");
    for (int i = 0; i < operators.size(); i++) {
      OperatorTime operator = operators.get(i);
      json.append(i == 0 ? "\n" : ",\n").append("    {");
      json.append("\"operatorType\": ").append(quote(operator.operatorType()));
      json.append(", \"timeNanos\": ").append(operator.timeNanos());
      json.append(", \"morsels\": ").append(operator.morsels());
      json.append(", \"outputRows\": ").append(operator.outputRows()).append('}');
    }
    json.append(operators.isEmpty() ? "],\n" : "\n  ],\n");
    json.append("  \"allocatedBytes\": ").append(allocatedBytes).append(",\n");
    json.append("  \"topAllocatedTypes\": [");
    for (int i = 0; i < topAllocatedTypes.size(); i++) {
      AllocatedType type = topAllocatedTypes.get(i);
      json.append(i == 0 ? "\n" : ",\n").append("    {");
      json.append("\"type\": ").append(quote(type.type()));
      json.append(", \"sampledBytes\": ").append(type.sampledBytes()).append('}');
    }
    json.append(topAllocatedTypes.isEmpty() ? "],\n" : "\n  ],\n");
    json.append("  \"gcCount\": ").append(gcCount).append(",\n");
    json.append("  \"gcPauseNanos\": ").append(gcPauseNanos).append('\n');
    return json.append("}\n").toString();
  }

  /** The summary as aligned text for a terminal. */
  String toText() {
    StringBuilder text = new StringBuilder();
    text.append("database:   ").append(database).append('\n');
    text.append("query:      ").append(query).append('\n');
    text.append("codegen:    ").append(codegenMode).append('\n');
    text.append("warmups:    ").append(warmups).append('\n');
    text.append("jdk:        ").append(jdk).append('\n');
    text.append("rows:       ").append(rows).append('\n');
    text.append(String.format(Locale.ROOT, "execution:  %.3f ms%n", queryNanos / 1e6));
    text.append("\nprepare phases\n");
    for (Phase phase : phases) {
      text.append(
          String.format(Locale.ROOT, "  %-12s %10.3f ms%n", phase.name(), phase.nanos() / 1e6));
    }
    text.append("\npipelines\n");
    for (PipelineTime pipeline : pipelines) {
      text.append(
          String.format(
              Locale.ROOT,
              "  #%-3d wall %10.3f ms  cpu %10.3f ms  workers %d%n",
              pipeline.pipelineId(),
              pipeline.wallNanos() / 1e6,
              pipeline.cpuNanos() / 1e6,
              pipeline.workers()));
    }
    text.append("\noperators (time includes pipeline inputs)\n");
    for (OperatorTime operator : operators) {
      text.append(
          String.format(
              Locale.ROOT,
              "  %-22s %10.3f ms  morsels %6d  rows %12d%n",
              operator.operatorType(),
              operator.timeNanos() / 1e6,
              operator.morsels(),
              operator.outputRows()));
    }
    text.append("\nallocation\n");
    text.append("  JVM allocated bytes during the recorded run: ")
        .append(allocatedBytes)
        .append('\n');
    for (AllocatedType type : topAllocatedTypes) {
      text.append(String.format(Locale.ROOT, "  %14d  %s%n", type.sampledBytes(), type.type()));
    }
    text.append("\ngc\n");
    text.append(
        String.format(
            Locale.ROOT, "  count %d  total pause %.3f ms%n", gcCount, gcPauseNanos / 1e6));
    return text.toString();
  }

  private static StringBuilder field(StringBuilder json, String name, String value) {
    return json.append("  ").append(quote(name)).append(": ").append(quote(value));
  }

  private static String quote(String value) {
    if (value == null) {
      return "null";
    }
    StringBuilder quoted = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> quoted.append("\\\"");
        case '\\' -> quoted.append("\\\\");
        case '\n' -> quoted.append("\\n");
        case '\r' -> quoted.append("\\r");
        case '\t' -> quoted.append("\\t");
        default -> {
          if (c < 0x20) {
            quoted.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
          } else {
            quoted.append(c);
          }
        }
      }
    }
    return quoted.append('"').toString();
  }
}
