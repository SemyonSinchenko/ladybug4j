package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/**
 * The child JVM of {@link OrderKeyJitTest} (change 132.2): encodes order keys of every fixed width,
 * signedness and direction often enough for the JIT to compile the encoders, under a flight
 * recording, and prints one {@code FAILED <method> <message>} line per failed compilation of a
 * {@code FixedWidthValues} method. The test runs it with C1's profiling tier as the top tier, the
 * tier whose failure left the sorting queries in slow code at random.
 */
final class OrderKeyJitGuard {

  static final int CALLS = 3000;
  private static final int ROWS = 64;

  private OrderKeyJitGuard() {}

  public static void main(String[] args) throws Exception {
    Path dump = Files.createTempFile("order-key-jit-guard", ".jfr");
    MemoryGovernor governor = new MemoryGovernor(1L << 28, new MemoryMetrics());
    try (Recording recording = new Recording();
        Arena arena = Arena.ofConfined();
        MemoryScope scope = MemoryScope.create("order-key-guard", ScopeRole.QUERY)) {
      recording.enable("jdk.Compilation").withThreshold(Duration.ZERO);
      recording.enable("jdk.CompilationFailure");
      recording.start();
      int[] positions = new int[ROWS];
      for (int i = 0; i < ROWS; i++) {
        positions[i] = i;
      }
      MemorySegment records = arena.allocate(ROWS * 32L);
      long sum = 0;
      for (int width : new int[] {1, 2, 4, 8, 16}) {
        DataChunk chunk = DataChunk.create(ROWS, governor, scope);
        ValueVector vector =
            ValueVector.allocate(
                VectorLayout.fixedWidth(width, true), ROWS, chunk.state(), governor, scope);
        chunk.setVector(0, vector);
        chunk.reset(ROWS);
        VectorView view = vector.view();
        ValueForm form = ValueForm.of(vector.layout());
        for (int call = 0; call < CALLS; call++) {
          FixedWidthValues.encodeOrderKeys(
              form, (call & 1) == 0, view, positions, ROWS, records, 0, 32, (call & 2) == 0);
          sum += records.get(java.lang.foreign.ValueLayout.JAVA_BYTE, call & 31);
        }
        chunk.close();
      }
      recording.stop();
      recording.dump(dump);
      System.out.println("SUM " + sum);
    }
    Map<Long, String> methods = new HashMap<>();
    Map<Long, String> failures = new HashMap<>();
    for (RecordedEvent event : RecordingFile.readAllEvents(dump)) {
      switch (event.getEventType().getName()) {
        case "jdk.Compilation" -> {
          RecordedMethod method = event.getValue("method");
          if (method != null) {
            methods.put(
                event.getLong("compileId"), method.getType().getName() + "::" + method.getName());
          }
        }
        case "jdk.CompilationFailure" ->
            failures.put(event.getLong("compileId"), event.getString("failureMessage"));
        default -> {}
      }
    }
    Files.deleteIfExists(dump);
    failures.forEach(
        (id, message) -> {
          String method = methods.get(id);
          if (method != null && method.contains("FixedWidthValues::")) {
            System.out.println("FAILED " + method + " " + message);
          }
        });
    System.out.println("DONE");
  }
}
