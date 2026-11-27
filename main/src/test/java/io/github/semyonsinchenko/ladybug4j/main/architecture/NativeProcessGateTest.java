package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.constantpool.MemberRefEntry;
import java.lang.classfile.constantpool.MethodHandleEntry;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * No code compiled into a subproject's main, test, or test-fixture output may start an OS process
 * or load a native library by name or path. The class directories come from {@code
 * main/build.gradle.kts} through {@code ladybug4j.scanClassDirs}. Direct {@code invoke*}
 * instructions and method references (bootstrap method-handle arguments) are both checked. {@code
 * Linker.nativeLinker().defaultLookup()} is allowed: it loads nothing beyond the JDK. The
 * sanctioned process starts are {@code ForkedJvm.run} in the client tests and in the common test
 * fixtures (the JIT guards of change 124.11), which fork the running JDK's own {@code java} under a
 * bounded wait, and the benchmark runner's worker launcher and pinning probe (change 102), which
 * start only the running JDK's {@code java}, optionally under {@code taskset}, and {@code taskset}
 * itself, and its page-cache drop (change 150-0), which starts only {@code sync} and {@code sudo -n
 * tee} under a bounded wait; every other call site still fails.
 */
class NativeProcessGateTest {

  /** Fails an empty or partial scan; the tree had 1591 such classes when the gate was added. */
  private static final int MIN_SCANNED_CLASSES = 1200;

  private static final Map<String, Set<String>> FORBIDDEN =
      Map.of(
          "java/lang/ProcessBuilder", Set.of("start", "startPipeline"),
          "java/lang/Runtime", Set.of("exec", "load", "loadLibrary"),
          "java/lang/System", Set.of("load", "loadLibrary"),
          "java/lang/foreign/SymbolLookup", Set.of("libraryLookup"));

  /** The only call sites allowed to start a process, as {@code class.method}. */
  private static final Set<String> SANCTIONED =
      Set.of(
          "io/github/semyonsinchenko/ladybug4j/main/client/ForkedJvm.run",
          "io/github/semyonsinchenko/ladybug4j/common/testing/ForkedJvm.run",
          "io/github/semyonsinchenko/ladybug4j/benchmark/ProcessWorkerLauncher.launch",
          "io/github/semyonsinchenko/ladybug4j/benchmark/ProcessWorkerLauncher.probePinning",
          "io/github/semyonsinchenko/ladybug4j/benchmark/ProcessWorkerLauncher.dropPageCache");

  record Hit(String className, String method, String call) {
    @Override
    public String toString() {
      return className + "." + method + " calls " + call;
    }
  }

  record ScanResult(int classCount, List<Hit> hits) {}

  @Test
  void noCompiledClassStartsAProcessOrLoadsANativeLibrary() throws IOException {
    String property = System.getProperty("ladybug4j.scanClassDirs");
    assertNotNull(property, "ladybug4j.scanClassDirs is not set by main/build.gradle.kts");
    List<Path> dirs = Arrays.stream(property.split(File.pathSeparator)).map(Path::of).toList();
    for (Path dir : dirs) {
      assertTrue(Files.isDirectory(dir), "missing compiled class directory: " + dir);
    }
    ScanResult result = scan(dirs);
    System.out.println(
        "native-process gate scanned "
            + result.classCount()
            + " classes in "
            + dirs.size()
            + " directories");
    assertTrue(
        result.classCount() >= MIN_SCANNED_CLASSES,
        "scanned only "
            + result.classCount()
            + " classes, expected at least "
            + MIN_SCANNED_CLASSES);
    assertEquals(List.of(), result.hits(), "forbidden process or native-library calls");
  }

  @Test
  void detectsForbiddenCallsAndAllowsJdkOnlyLookups(@TempDir Path scratch) throws IOException {
    Path sources = Files.createDirectories(scratch.resolve("src/probe"));
    Files.writeString(
        sources.resolve("Probe.java"),
        """
        package probe;

        import java.lang.foreign.Arena;
        import java.lang.foreign.Linker;
        import java.lang.foreign.SymbolLookup;
        import java.util.function.Supplier;

        class Probe {
          void startsProcess() throws Exception {
            new ProcessBuilder("true").start();
          }

          void execsRuntime() throws Exception {
            Runtime.getRuntime().exec(new String[] {"true"});
          }

          void loadsLibrary() {
            System.loadLibrary("lbug");
          }

          void looksUpLibrary() {
            SymbolLookup.libraryLookup("liblbug.so", Arena.global());
          }

          Object referencesStart(ProcessBuilder builder) {
            return (Supplier<Object>) () -> {
              try {
                return builder.start();
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            };
          }

          interface Starter {
            Process start(ProcessBuilder builder) throws Exception;
          }

          Starter methodReference() {
            return ProcessBuilder::start;
          }

          int countsProcessors() {
            return Runtime.getRuntime().availableProcessors();
          }

          SymbolLookup jdkLookup() {
            return Linker.nativeLinker().defaultLookup();
          }
        }
        """);
    Path classes = Files.createDirectories(scratch.resolve("classes"));
    var compiler = ToolProvider.getSystemJavaCompiler();
    assertNotNull(compiler, "the test JVM must be a full JDK with javac");
    int status =
        compiler.run(
            null, null, null, "-d", classes.toString(), sources.resolve("Probe.java").toString());
    assertEquals(0, status, "probe compilation failed");

    List<String> hits = scan(List.of(classes)).hits().stream().map(Hit::toString).toList();
    assertTrue(hits.contains("probe/Probe.startsProcess calls java/lang/ProcessBuilder.start"));
    assertTrue(hits.contains("probe/Probe.execsRuntime calls java/lang/Runtime.exec"));
    assertTrue(hits.contains("probe/Probe.loadsLibrary calls java/lang/System.loadLibrary"));
    assertTrue(
        hits.contains(
            "probe/Probe.looksUpLibrary calls java/lang/foreign/SymbolLookup.libraryLookup"));
    assertTrue(hits.contains("probe/Probe.methodReference calls java/lang/ProcessBuilder.start"));
    assertTrue(
        hits.stream()
            .anyMatch(
                hit ->
                    hit.startsWith("probe/Probe.lambda$referencesStart$")
                        && hit.endsWith(" calls java/lang/ProcessBuilder.start")));
    assertFalse(
        hits.stream()
            .anyMatch(hit -> hit.contains("countsProcessors") || hit.contains("jdkLookup")),
        "JDK-only calls must not be reported: " + hits);
    assertEquals(6, hits.size(), "unexpected hits: " + hits);
  }

  static ScanResult scan(List<Path> dirs) throws IOException {
    int classCount = 0;
    List<Hit> hits = new ArrayList<>();
    for (Path dir : dirs) {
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
          if (code == null) {
            continue;
          }
          String methodName = method.methodName().stringValue();
          for (var element : code) {
            if (element instanceof InvokeInstruction invoke) {
              check(invoke.method(), className, methodName, hits);
            } else if (element instanceof InvokeDynamicInstruction indy) {
              for (var argument : indy.invokedynamic().bootstrap().arguments()) {
                if (argument instanceof MethodHandleEntry handle) {
                  check(handle.reference(), className, methodName, hits);
                }
              }
            }
          }
        }
      }
    }
    return new ScanResult(classCount, hits);
  }

  private static void check(
      MemberRefEntry reference, String className, String methodName, List<Hit> hits) {
    String owner = reference.owner().asInternalName();
    String name = reference.name().stringValue();
    Set<String> forbidden = FORBIDDEN.get(owner);
    if (forbidden != null && forbidden.contains(name)) {
      boolean childJvm =
          owner.equals("java/lang/ProcessBuilder")
              && name.equals("start")
              && SANCTIONED.contains(className + "." + methodName);
      if (!childJvm) {
        hits.add(new Hit(className, methodName, owner + "." + name));
      }
    }
  }
}
