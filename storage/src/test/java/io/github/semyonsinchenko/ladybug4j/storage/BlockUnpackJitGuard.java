package io.github.semyonsinchenko.ladybug4j.storage;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordingFile;

/**
 * The child JVM of {@link BlockUnpackJitTest}: calls every generated unpack routine often enough
 * for the JIT to compile it, under a flight recording, and prints one {@code FAILED <method>
 * <message>} line per failed compilation of a {@code BlockUnpack} method. The test runs it with
 * C1's profiling tier as the top tier, the tier whose failure left a routine in slow code at
 * random.
 */
final class BlockUnpackJitGuard {

  static final int CALLS = 3000;

  private BlockUnpackJitGuard() {}

  public static void main(String[] args) throws Exception {
    Path dump = Files.createTempFile("block-unpack-jit-guard", ".jfr");
    try (Recording recording = new Recording();
        Arena arena = Arena.ofConfined()) {
      recording.enable("jdk.Compilation").withThreshold(Duration.ZERO);
      recording.enable("jdk.CompilationFailure");
      recording.start();
      MemorySegment page = arena.allocate(4 * 64);
      Random random = new Random(12411);
      for (long i = 0; i < page.byteSize(); i++) {
        page.set(ValueLayout.JAVA_BYTE, i, (byte) random.nextInt());
      }
      MemorySegment dst = arena.allocate(32 * 8);
      int[] words = new int[64];
      for (int i = 0; i < words.length; i++) {
        words[i] = random.nextInt();
      }
      long[] values = new long[32];
      long sum = 0;
      for (int width = 1; width <= 64; width++) {
        for (int call = 0; call < CALLS; call++) {
          BlockUnpack.unpack(width, page, 0, dst, 0, 8);
          if (width <= 32) {
            BlockUnpack.unpack(width, page, 0, dst, 0, 4);
          }
          if (BlockUnpack.hasWords(width)) {
            BlockUnpack.unpackWords(width, words, 0, values, 0);
          }
          sum += dst.get(ValueLayout.JAVA_LONG, 8L * (call & 31)) + values[call & 31];
        }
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
          if (method != null && method.contains("BlockUnpack::")) {
            System.out.println("FAILED " + method + " " + message);
          }
        });
    System.out.println("DONE");
  }
}
