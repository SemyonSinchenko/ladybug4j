package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.InvokeInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Cancellation is cooperative: no compiled main class interrupts a thread other than the current
 * one, cancels a future with {@code mayInterruptIfRunning = true}, or calls {@code shutdownNow}. An
 * interrupt reaching a storage read must never be the way a query stops. Restoring the caller's own
 * flag with {@code Thread.currentThread().interrupt()} stays legal. Test sources are not scanned.
 */
class CooperativeCancellationArchitectureTest {

  /** Fails an empty or partial scan of the main class directories. */
  private static final int MIN_SCANNED_CLASSES = 600;

  @Test
  void mainClassesNeverInterruptOtherThreads() throws IOException {
    String property = System.getProperty("ladybug4j.scanClassDirs");
    assertNotNull(property, "ladybug4j.scanClassDirs is not set by main/build.gradle.kts");
    List<Path> mainDirs =
        Arrays.stream(property.split(File.pathSeparator))
            .map(Path::of)
            .filter(dir -> dir.getFileName().toString().equals("main"))
            .toList();
    List<String> hits = new ArrayList<>();
    int classes = scan(mainDirs, hits);
    assertTrue(
        classes >= MIN_SCANNED_CLASSES,
        "scanned only " + classes + " main classes, expected " + MIN_SCANNED_CLASSES);
    assertEquals(List.of(), hits, "interrupting cancellation in main classes");
  }

  @Test
  void gateDetectsItsOwnCanaries(@TempDir Path scratch) throws IOException {
    Path sources = Files.createDirectories(scratch.resolve("src/canary"));
    Files.writeString(
        sources.resolve("Canary.java"),
        """
        package canary;

        import java.util.concurrent.ExecutorService;
        import java.util.concurrent.Future;

        class Canary {
          void cancelsWithInterrupt(Future<?> future) {
            future.cancel(true);
          }

          void cancelsCooperatively(Future<?> future) {
            future.cancel(false);
          }

          void shutsDownNow(ExecutorService executor) {
            executor.shutdownNow();
          }

          void interruptsAnother(Thread worker) {
            worker.interrupt();
          }

          void restoresItsOwnFlag() {
            Thread.currentThread().interrupt();
          }
        }
        """);
    Path classes = Files.createDirectories(scratch.resolve("classes"));
    int status =
        ToolProvider.getSystemJavaCompiler()
            .run(
                null,
                null,
                null,
                "-d",
                classes.toString(),
                sources.resolve("Canary.java").toString());
    assertEquals(0, status, "canary compilation failed");
    List<String> hits = new ArrayList<>();
    scan(List.of(classes), hits);
    assertEquals(
        List.of(
            "canary/Canary.cancelsWithInterrupt calls Future.cancel(true)",
            "canary/Canary.shutsDownNow calls shutdownNow",
            "canary/Canary.interruptsAnother interrupts a thread other than the current one"),
        hits);
  }

  private static int scan(List<Path> dirs, List<String> hits) throws IOException {
    int classCount = 0;
    for (Path dir : dirs) {
      assertTrue(Files.isDirectory(dir), "missing compiled class directory: " + dir);
      List<Path> files;
      try (Stream<Path> walk = Files.walk(dir)) {
        files = walk.filter(file -> file.toString().endsWith(".class")).sorted().toList();
      }
      for (Path file : files) {
        ClassModel model = ClassFile.of().parse(Files.readAllBytes(file));
        classCount++;
        String className = model.thisClass().asInternalName();
        for (MethodModel method : model.methods()) {
          CodeModel code = method.code().orElse(null);
          if (code != null) {
            scanMethod(className + "." + method.methodName().stringValue(), code, hits);
          }
        }
      }
    }
    return classCount;
  }

  private static void scanMethod(String where, CodeModel code, List<String> hits) {
    Instruction previous = null;
    for (CodeElement element : code) {
      if (!(element instanceof Instruction instruction)) {
        continue;
      }
      if (instruction instanceof InvokeInstruction invoke) {
        String owner = invoke.owner().asInternalName();
        String name = invoke.name().stringValue();
        if (name.equals("shutdownNow")) {
          hits.add(where + " calls shutdownNow");
        } else if (name.equals("cancel")
            && invoke.typeSymbol().descriptorString().equals("(Z)Z")
            && previous != null
            && previous.opcode() == Opcode.ICONST_1) {
          hits.add(where + " calls Future.cancel(true)");
        } else if (owner.equals("java/lang/Thread")
            && name.equals("interrupt")
            && !isCurrentThreadCall(previous)) {
          hits.add(where + " interrupts a thread other than the current one");
        }
      }
      previous = instruction;
    }
  }

  private static boolean isCurrentThreadCall(Instruction instruction) {
    return instruction instanceof InvokeInstruction invoke
        && invoke.owner().asInternalName().equals("java/lang/Thread")
        && invoke.name().stringValue().equals("currentThread");
  }
}
