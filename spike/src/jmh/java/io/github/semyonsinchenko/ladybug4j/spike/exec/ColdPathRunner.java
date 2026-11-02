package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.management.ClassLoadingMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/**
 * Cold path, part 2, one measurement per fresh JVM (JIT state is per process):
 *
 * <ol>
 *   <li>warm the interpreter on the cell, as a shared build-time interpreter is warm in a running
 *       database, and take its median time per batch;
 *   <li>generate and compile the fused stage, timing it, under a JFR recording of {@code
 *       jdk.Compilation} with no threshold;
 *   <li>run batches back to back, timing each;
 *   <li>find the first successful C2 (level 4) compilation of a method of the generated class and
 *       map its end to a batch index; report the mean time per batch before it, the steady median
 *       after it, and the break-even batch count: the first batch count from which the fused
 *       stage's cumulative time, compile cost included, stays at or below the warm interpreter's.
 * </ol>
 *
 * <p>{@code --unload <n>} instead defines {@code n} stage classes, drops them, collects, and
 * reports unloaded classes and metaspace, to compare class unloading across backends.
 *
 * <p>Usage: {@code ColdPathRunner --cell <cell> --variant FUSED|FUSED_VECTOR|FUSED_CLASSFILE --out
 * <file> [--batches 50000] [--warmup 30000] [--unload <n>]}. Writes one JSON document.
 */
public final class ColdPathRunner {
  private ColdPathRunner() {}

  public static void main(String[] argv) throws IOException {
    String cell = null;
    Variant variant = null;
    Path out = null;
    int batches = 50_000;
    int warmup = 30_000;
    int unload = 0;
    for (int i = 0; i < argv.length; i += 2) {
      if (i + 1 >= argv.length) {
        throw new IllegalArgumentException("missing value for " + argv[i]);
      }
      String value = argv[i + 1];
      switch (argv[i]) {
        case "--cell" -> cell = value;
        case "--variant" -> variant = Variant.valueOf(value);
        case "--out" -> out = Path.of(value);
        case "--batches" -> batches = Integer.parseInt(value);
        case "--warmup" -> warmup = Integer.parseInt(value);
        case "--unload" -> unload = Integer.parseInt(value);
        default -> throw new IllegalArgumentException("unknown option " + argv[i]);
      }
    }
    if (cell == null || variant == null || out == null || variant == Variant.INTERPRETER) {
      throw new IllegalArgumentException(
          "usage: --cell <cell> --variant FUSED|FUSED_VECTOR|FUSED_CLASSFILE --out <file>");
    }
    String json =
        unload > 0 ? unloading(cell, variant, unload) : coldPath(cell, variant, batches, warmup);
    Files.writeString(out, json);
  }

  private static String coldPath(String cell, Variant variant, int batches, int warmup)
      throws IOException {
    try (Arena arena = Arena.ofShared()) {
      Grid.Dataset data = Grid.build(cell, arena);
      Stage stage = data.stage();
      if (!variant.supports(stage)) {
        throw new IllegalArgumentException(variant + " has no form for " + cell);
      }
      Batch batch = data.batches()[0];
      Column column =
          stage.kind() == Stage.Kind.PROJECT
              ? Column.allocate(arena, stage.expr().type(), stage.expr().scale(), 0, 2048)
              : null;
      Output output = new Output(Grid.BATCH_ROWS, column);
      Evaluator interpreter =
          Variant.INTERPRETER.compile(stage, KernelForm.CALL, arena, Grid.BATCH_ROWS);
      ReferenceCheck.check(stage, interpreter, data.batches(), output, 1);
      long sink = 0;
      for (int i = 0; i < warmup; i++) {
        sink += interpreter.run(batch, output);
      }
      long[] interpreterTimes = new long[5_000];
      for (int i = 0; i < interpreterTimes.length; i++) {
        long start = System.nanoTime();
        sink += interpreter.run(batch, output);
        interpreterTimes[i] = System.nanoTime() - start;
      }
      long interpreterMedian = median(interpreterTimes, 0, interpreterTimes.length);

      Path recordingFile = Files.createTempFile("cold-path", ".jfr");
      long compileNanos;
      long[] ends = new long[batches + 1];
      Instant anchor;
      long anchorNanos;
      String className;
      try (Recording recording = new Recording()) {
        recording.enable("jdk.Compilation").withThreshold(Duration.ZERO);
        recording.start();
        anchor = Instant.now();
        anchorNanos = System.nanoTime();
        long compileStart = System.nanoTime();
        Evaluator fused = variant.compile(stage, KernelForm.CALL, arena, Grid.BATCH_ROWS);
        compileNanos = System.nanoTime() - compileStart;
        className = ((FusedEvaluator) fused).stageClassName();
        ends[0] = System.nanoTime();
        for (int i = 0; i < batches; i++) {
          sink += fused.run(batch, output);
          ends[i + 1] = System.nanoTime();
        }
        recording.stop();
        recording.dump(recordingFile);
      }
      List<String> compilations = new ArrayList<>();
      long firstC2End = Long.MAX_VALUE;
      for (RecordedEvent event : RecordingFile.readAllEvents(recordingFile)) {
        RecordedMethod method = event.getValue("method");
        if (method == null || !isGenerated(method.getType().getName(), className)) {
          continue;
        }
        int level = event.getInt("compileLevel");
        boolean osr = event.getBoolean("isOsr");
        boolean succeeded = event.getBoolean("succeded");
        long end =
            anchorNanos
                + Duration.between(anchor, event.getStartTime().plus(event.getDuration()))
                    .toNanos();
        compilations.add(
            "{\"method\": \""
                + method.getName()
                + "\", \"level\": "
                + level
                + ", \"osr\": "
                + osr
                + ", \"succeeded\": "
                + succeeded
                + ", \"endNanosAfterCompile\": "
                + (end - ends[0])
                + ", \"durationNanos\": "
                + event.getDuration().toNanos()
                + "}");
        if (level == 4 && succeeded) {
          firstC2End = Math.min(firstC2End, end);
        }
      }
      Files.deleteIfExists(recordingFile);

      long[] times = new long[batches];
      for (int i = 0; i < batches; i++) {
        times[i] = ends[i + 1] - ends[i];
      }
      int c2Batch = -1;
      if (firstC2End != Long.MAX_VALUE) {
        int index = Arrays.binarySearch(ends, firstC2End);
        c2Batch = Math.min(batches, index >= 0 ? index : -index - 1);
      }
      double preC2Mean = -1;
      if (c2Batch > 0) {
        long total = 0;
        for (int i = 0; i < c2Batch; i++) {
          total += times[i];
        }
        preC2Mean = (double) total / c2Batch;
      }
      int tail = Math.min(2_000, batches);
      long steadyMedian = median(times, batches - tail, batches);
      long breakEven = breakEven(compileNanos, times, interpreterMedian);

      StringBuilder json = new StringBuilder();
      json.append("{\n  \"cell\": \"").append(cell).append("\",\n");
      json.append("  \"variant\": \"").append(variant).append("\",\n");
      json.append("  \"batchRows\": ").append(Grid.BATCH_ROWS).append(",\n");
      json.append("  \"compileNanos\": ").append(compileNanos).append(",\n");
      json.append("  \"interpreterMedianNanos\": ").append(interpreterMedian).append(",\n");
      json.append("  \"firstBatchNanos\": ").append(times[0]).append(",\n");
      json.append("  \"c2Batch\": ").append(c2Batch).append(",\n");
      json.append("  \"c2NanosAfterCompile\": ")
          .append(firstC2End == Long.MAX_VALUE ? -1 : firstC2End - ends[0])
          .append(",\n");
      json.append("  \"preC2MeanNanos\": ").append(preC2Mean).append(",\n");
      json.append("  \"steadyMedianNanos\": ").append(steadyMedian).append(",\n");
      json.append("  \"breakEvenBatches\": ").append(breakEven).append(",\n");
      json.append("  \"compilations\": [")
          .append(String.join(",\n    ", compilations))
          .append("],\n");
      json.append("  \"batchNanos\": ").append(Arrays.toString(times)).append(",\n");
      json.append("  \"sink\": ").append(sink).append("\n}\n");
      return json.toString();
    }
  }

  /**
   * Whether a JFR class name is the generated class. A hidden class's name carries a {@code /0x...}
   * suffix whose spelling JFR may not share; only one hidden stage exists per run.
   */
  private static boolean isGenerated(String recorded, String className) {
    int slash = className.indexOf('/');
    if (slash < 0) {
      return recorded.equals(className);
    }
    return recorded.startsWith(className.substring(0, slash));
  }

  /**
   * The first batch count from which the fused stage's cumulative cost (compile included) stays at
   * or below the warm interpreter's; -1 when it never does within the run.
   */
  static long breakEven(long compileNanos, long[] times, long interpreterNanos) {
    long fused = compileNanos;
    long last = -1;
    for (int k = 1; k <= times.length; k++) {
      fused += times[k - 1];
      boolean repaid = fused <= (long) k * interpreterNanos;
      if (repaid && last < 0) {
        last = k;
      } else if (!repaid) {
        last = -1;
      }
    }
    return last;
  }

  private static long median(long[] values, int from, int to) {
    long[] copy = Arrays.copyOfRange(values, from, to);
    Arrays.sort(copy);
    return copy[copy.length / 2];
  }

  private static String unloading(String cell, Variant variant, int count) {
    ClassLoadingMXBean classes = ManagementFactory.getClassLoadingMXBean();
    try (Arena arena = Arena.ofShared()) {
      Stage stage = Grid.build(cell, arena, 1L << 20, 0, Grid.BATCH_ROWS).stage();
      collect();
      long unloadedBefore = classes.getUnloadedClassCount();
      long metaspaceBefore = metaspaceUsed();
      long start = System.nanoTime();
      for (int i = 0; i < count; i++) {
        variant.compile(stage, KernelForm.CALL, arena, Grid.BATCH_ROWS);
      }
      long definedNanos = System.nanoTime() - start;
      long metaspacePeak = metaspaceUsed();
      collect();
      return "{\n  \"cell\": \""
          + cell
          + "\",\n  \"variant\": \""
          + variant
          + "\",\n  \"defined\": "
          + count
          + ",\n  \"definedNanos\": "
          + definedNanos
          + ",\n  \"unloaded\": "
          + (classes.getUnloadedClassCount() - unloadedBefore)
          + ",\n  \"metaspaceBeforeBytes\": "
          + metaspaceBefore
          + ",\n  \"metaspacePeakBytes\": "
          + metaspacePeak
          + ",\n  \"metaspaceAfterBytes\": "
          + metaspaceUsed()
          + "\n}\n";
    }
  }

  private static void collect() {
    for (int i = 0; i < 3; i++) {
      System.gc();
    }
  }

  private static long metaspaceUsed() {
    for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
      if (pool.getName().equals("Metaspace")) {
        return pool.getUsage().getUsed();
      }
    }
    return -1;
  }
}
