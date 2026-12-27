package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.architecture.DependencyScanner.Violation;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.module.ModuleDescriptor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Proves every package rule the module descriptors cannot express is detected, runs the scanner
 * over the whole tree, and checks the module edges, which are the {@code requires} lines of the
 * compiled {@code module-info} descriptors.
 */
class DependencyScannerTest {

  /** Every project of {@code settings.gradle.kts}, each a named module. */
  private static final List<String> PROJECT_MODULES =
      List.of(
          "common",
          "parser",
          "binder",
          "catalog",
          "function",
          "planner",
          "optimizer",
          "storage",
          "expression",
          "processor",
          "graph",
          "codegen",
          "tools",
          "regex",
          "main",
          "s3",
          "webhdfs",
          "arrow",
          "bolt",
          "benchmark");

  private static final String MODULE_PREFIX = "io.github.semyonsinchenko.ladybug4j.";

  /** The regex project builds the third-party SafeRE module, which keeps its upstream name. */
  private static final String REGEX_MODULE = "org.safere";

  private static String moduleName(String project) {
    return project.equals("regex") ? REGEX_MODULE : MODULE_PREFIX + project;
  }

  /** Each project's module, short name to the short names of the project modules it requires. */
  static Map<String, Set<String>> moduleRequires() throws IOException {
    Map<String, Set<String>> edges = new TreeMap<>();
    for (String project : PROJECT_MODULES) {
      Path descriptor =
          Path.of("..", project, "build", "classes", "java", "main", "module-info.class");
      assertTrue(Files.isRegularFile(descriptor), "missing module descriptor for :" + project);
      ModuleDescriptor module;
      try (InputStream in = Files.newInputStream(descriptor)) {
        module = ModuleDescriptor.read(in);
      }
      assertEquals(moduleName(project), module.name(), "module name of :" + project);
      Set<String> targets = new TreeSet<>();
      for (ModuleDescriptor.Requires requires : module.requires()) {
        if (requires.name().startsWith(MODULE_PREFIX)) {
          targets.add(requires.name().substring(MODULE_PREFIX.length()));
        } else if (requires.name().equals(REGEX_MODULE)) {
          targets.add("regex");
        }
      }
      edges.put(project, targets);
    }
    return edges;
  }

  private static byte[] classReferencing(String internalName, String referencedInternalName) {
    return ClassFile.of()
        .build(
            java.lang.constant.ClassDesc.ofInternalName(internalName),
            builder ->
                builder.withField(
                    "fixtureReference",
                    java.lang.constant.ClassDesc.ofInternalName(referencedInternalName),
                    0x0002));
  }

  /**
   * Builds a class whose static method invokes {@code ownerInternalName.methodName} on a null
   * receiver, so the reference lands in the constant pool without the owner on the test classpath.
   */
  private static byte[] classInvoking(
      String internalName, String ownerInternalName, String methodName) {
    return ClassFile.of()
        .build(
            ClassDesc.ofInternalName(internalName),
            builder ->
                builder.withMethodBody(
                    "fixtureCall",
                    MethodTypeDesc.of(ConstantDescs.CD_long),
                    0x0008,
                    code -> {
                      code.aconst_null();
                      code.invokevirtual(
                          ClassDesc.ofInternalName(ownerInternalName),
                          methodName,
                          MethodTypeDesc.of(ConstantDescs.CD_long));
                      code.lreturn();
                    }));
  }

  /** Builds a class whose static method loads a method handle to an interface static method. */
  private static byte[] classWithMethodHandle(
      String internalName, String ownerInternalName, String methodName) {
    return ClassFile.of()
        .build(
            ClassDesc.ofInternalName(internalName),
            builder ->
                builder.withMethodBody(
                    "fixtureCall",
                    MethodTypeDesc.of(ConstantDescs.CD_void),
                    0x0008,
                    code -> {
                      code.ldc(
                          MethodHandleDesc.ofMethod(
                              DirectMethodHandleDesc.Kind.INTERFACE_STATIC,
                              ClassDesc.ofInternalName(ownerInternalName),
                              methodName,
                              MethodTypeDesc.of(
                                  ClassDesc.ofInternalName("java/lang/foreign/MemorySegment"),
                                  ConstantDescs.CD_long)));
                      code.pop();
                      code.return_();
                    }));
  }

  private static Map<String, Path> fixtureDirs(String... modules) throws IOException {
    Map<String, Path> dirs = new TreeMap<>();
    for (String module : modules) {
      Path dir = Files.createTempDirectory("scanner-fixture-" + module);
      dirs.put(module, dir);
    }
    return dirs;
  }

  private static void write(Map<String, Path> dirs, String internalName, byte[] bytes)
      throws IOException {
    String module = DependencyScanner.moduleOf(internalName);
    Path file = dirs.get(module).resolve(internalName + ".class");
    Files.createDirectories(file.getParent());
    Files.write(file, bytes);
  }

  /** A class whose static method calls a method whose descriptor names {@code parameterType}. */
  private static byte[] classCallingWithParameter(
      String internalName, String ownerInternalName, String parameterType) {
    ClassDesc parameter = ClassDesc.ofInternalName(parameterType);
    return ClassFile.of()
        .build(
            ClassDesc.ofInternalName(internalName),
            builder ->
                builder.withMethodBody(
                    "fixtureCall",
                    MethodTypeDesc.of(ConstantDescs.CD_void),
                    0x0008,
                    code -> {
                      code.aconst_null();
                      code.invokestatic(
                          ClassDesc.ofInternalName(ownerInternalName),
                          "fixtureMethod",
                          MethodTypeDesc.of(ConstantDescs.CD_void, parameter));
                      code.return_();
                    }));
  }

  /** A record whose component-name list spells a sequence that a descriptor regex could misread. */
  private static byte[] recordWithComponentNames(String internalName, String... components) {
    List<java.lang.classfile.attribute.RecordComponentInfo> infos = new ArrayList<>();
    for (String component : components) {
      infos.add(
          java.lang.classfile.attribute.RecordComponentInfo.of(component, ConstantDescs.CD_Object));
    }
    return ClassFile.of()
        .build(
            ClassDesc.ofInternalName(internalName),
            builder ->
                builder
                    .withFlags(0x0001 | 0x0010 | 0x10000)
                    .withSuperclass(ClassDesc.of("java.lang.Record"))
                    .with(java.lang.classfile.attribute.RecordAttribute.of(infos)));
  }

  @Test
  void recordComponentNamesAreNotMistakenForDescriptors() throws IOException {
    Map<String, Path> dirs = fixtureDirs("parser");
    String internalName = "io/github/semyonsinchenko/ladybug4j/parser/query/FixtureRecursiveRel";
    write(
        dirs,
        internalName,
        recordWithComponentNames(
            internalName, "lowerBound", "hasProjectionLists", "comprehensionSpan", "span"));
    assertEquals(List.of(), new DependencyScanner().scan(dirs));
    assertTrue(
        !DependencyScanner.looksLikeDescriptor(
            "lowerBound;hasProjectionLists;comprehensionSpan;span"));
    assertTrue(DependencyScanner.looksLikeDescriptor("(Ljava/lang/String;)V"));
    assertTrue(DependencyScanner.looksLikeDescriptor("Ljava/util/List<Ljava/lang/String;>;"));
  }

  @Test
  void detectsAForbiddenTypeReachedOnlyThroughACalledMethodDescriptor() throws IOException {
    Map<String, Path> dirs = fixtureDirs("parser");
    String internalName = "io/github/semyonsinchenko/ladybug4j/parser/stub/CallsWithArrow";
    write(
        dirs,
        internalName,
        classCallingWithParameter(
            internalName, "java/util/Objects", "org/apache/arrow/memory/ArrowBuf"));
    List<Violation> violations = new DependencyScanner().scan(dirs);
    assertEquals(1, violations.size(), violations.toString());
    assertEquals("parser-forbidden-reference", violations.get(0).rule());
    assertTrue(violations.get(0).detail().contains("org/apache/arrow"), violations.toString());
  }

  @Test
  void detectsStorageFormatReferenceToArrow() throws IOException {
    Map<String, Path> dirs = fixtureDirs("storage");
    write(
        dirs,
        "io/github/semyonsinchenko/ladybug4j/storage/format/FakeFormatReader",
        classReferencing(
            "io/github/semyonsinchenko/ladybug4j/storage/format/FakeFormatReader",
            "org/apache/arrow/memory/BufferAllocator"));
    List<Violation> violations = new DependencyScanner().scan(dirs);
    assertEquals(1, violations.size());
    assertEquals("storage-arrow-reference", violations.get(0).rule());
  }

  @Test
  void detectsParserReferenceToProcessorAndCodegen() throws IOException {
    Map<String, Path> dirs = fixtureDirs("parser", "processor", "codegen");
    String parserClass = "io/github/semyonsinchenko/ladybug4j/parser/stub/ParserStub";
    write(
        dirs,
        parserClass,
        classReferencing(parserClass, "io/github/semyonsinchenko/ladybug4j/processor/ResultSet"));
    write(
        dirs,
        "io/github/semyonsinchenko/ladybug4j/processor/ResultSet",
        classReferencing(
            "io/github/semyonsinchenko/ladybug4j/processor/ResultSet",
            "io/github/semyonsinchenko/ladybug4j/common/vector/DataChunk"));
    write(
        dirs,
        "io/github/semyonsinchenko/ladybug4j/codegen/CompiledStage",
        classReferencing(
            "io/github/semyonsinchenko/ladybug4j/codegen/CompiledStage",
            "io/github/semyonsinchenko/ladybug4j/common/vector/DataChunk"));
    List<Violation> rules = new DependencyScanner().scan(dirs);
    Set<String> found = new HashSet<>();
    for (Violation violation : rules) {
      found.add(violation.rule());
    }
    assertTrue(found.contains("parser-forbidden-reference"));
  }

  /** A class with access {@code classFlags} declaring one method returning {@code returnType}. */
  private static byte[] classWithMethodReturning(
      String internalName, int classFlags, int methodFlags, String returnType) {
    return ClassFile.of()
        .build(
            ClassDesc.ofInternalName(internalName),
            builder ->
                builder
                    .withFlags(classFlags)
                    .withMethodBody(
                        "fixtureMethod",
                        MethodTypeDesc.of(ClassDesc.ofInternalName(returnType)),
                        methodFlags,
                        code -> {
                          code.aconst_null();
                          code.areturn();
                        }));
  }

  private static Set<String> rules(List<Violation> violations) {
    Set<String> found = new HashSet<>();
    for (Violation violation : violations) {
      found.add(violation.rule());
    }
    return found;
  }

  @Test
  void detectsPublicParserApiExposingAGeneratedType() throws IOException {
    String generated = "io/github/semyonsinchenko/ladybug4j/parser/antlr/CypherParser";
    Map<String, Path> leaking = fixtureDirs("parser");
    write(
        leaking,
        "io/github/semyonsinchenko/ladybug4j/parser/LeakingApi",
        classWithMethodReturning(
            "io/github/semyonsinchenko/ladybug4j/parser/LeakingApi", 0x0001, 0x0009, generated));
    assertTrue(
        rules(new DependencyScanner().scan(leaking)).contains("parser-public-generated-type"));

    // Package-private classes and private members may use generated types freely.
    Map<String, Path> internal = fixtureDirs("parser");
    write(
        internal,
        "io/github/semyonsinchenko/ladybug4j/parser/InternalUse",
        classWithMethodReturning(
            "io/github/semyonsinchenko/ladybug4j/parser/InternalUse", 0x0000, 0x0009, generated));
    write(
        internal,
        "io/github/semyonsinchenko/ladybug4j/parser/PrivateUse",
        classWithMethodReturning(
            "io/github/semyonsinchenko/ladybug4j/parser/PrivateUse", 0x0001, 0x000A, generated));
    assertEquals(List.of(), new DependencyScanner().scan(internal));
  }

  @Test
  void detectsParserReferenceOutsideCommonAndTheAntlrRuntime() throws IOException {
    Map<String, Path> dirs = fixtureDirs("parser");
    String parserClass = "io/github/semyonsinchenko/ladybug4j/parser/stub/UsesArrow";
    write(dirs, parserClass, classReferencing(parserClass, "org/apache/arrow/memory/ArrowBuf"));
    String antlrUser = "io/github/semyonsinchenko/ladybug4j/parser/stub/UsesAntlr";
    write(dirs, antlrUser, classReferencing(antlrUser, "org/antlr/v4/runtime/Token"));
    List<Violation> violations = new DependencyScanner().scan(dirs);
    assertEquals(1, violations.size(), violations.toString());
    assertEquals("parser-forbidden-reference", violations.get(0).rule());
    assertTrue(violations.get(0).detail().contains("org/apache/arrow"));
  }

  @Test
  void detectsGeneratedCodeReferencingStorageOrAdapterInternals() throws IOException {
    Map<String, Path> dirs = fixtureDirs("codegen");
    String generated = "io/github/semyonsinchenko/ladybug4j/codegen/generated/GeneratedStage1";
    write(
        dirs,
        generated,
        classReferencing(
            generated, "io/github/semyonsinchenko/ladybug4j/storage/internal/SecretPageReader"));
    String generated2 = "io/github/semyonsinchenko/ladybug4j/codegen/generated/GeneratedStage2";
    write(
        dirs,
        generated2,
        classReferencing(
            generated2, "io/github/semyonsinchenko/ladybug4j/common/memory/internal/NativeMemory"));
    List<Violation> violations = new DependencyScanner().scan(dirs);
    long forbidden =
        violations.stream()
            .filter(v -> v.rule().equals("generated-code-forbidden-reference"))
            .count();
    assertEquals(2, forbidden);
  }

  @Test
  void detectsRuntimeModulesReferencingAdapterInternals() throws IOException {
    Map<String, Path> dirs = fixtureDirs("common", "processor", "storage");
    String sanctioned = "io/github/semyonsinchenko/ladybug4j/common/memory/internal/NativeMemory";
    String owner = "io/github/semyonsinchenko/ladybug4j/common/memory/MemoryOwner";
    String processorView = "io/github/semyonsinchenko/ladybug4j/processor/ResultSet";
    String storageView = "io/github/semyonsinchenko/ladybug4j/storage/PageFile";
    write(dirs, owner, classReferencing(owner, sanctioned));
    write(dirs, processorView, classReferencing(processorView, sanctioned));
    write(dirs, storageView, classReferencing(storageView, sanctioned));
    List<Violation> violations = new DependencyScanner().scan(dirs);
    long leaking =
        violations.stream().filter(v -> v.rule().equals("adapter-internals-reference")).count();
    assertEquals(2, leaking, "only common may reference adapter internals: " + violations);
  }

  @Test
  void detectsForbiddenAddressExtractionOutsideAdapterInternals() throws IOException {
    Map<String, Path> dirs = fixtureDirs("processor", "main");
    String processorClass = "io/github/semyonsinchenko/ladybug4j/processor/ResultSet";
    write(
        dirs,
        processorClass,
        classInvoking(processorClass, "org/apache/arrow/memory/ArrowBuf", "memoryAddress"));
    String mainClass = "io/github/semyonsinchenko/ladybug4j/main/Ladybug";
    write(
        dirs,
        mainClass,
        classWithMethodHandle(mainClass, "java/lang/foreign/MemorySegment", "ofAddress"));
    List<Violation> violations = new DependencyScanner().scan(dirs);
    assertEquals(2, violations.size());
    for (Violation violation : violations) {
      assertEquals("forbidden-address-extraction", violation.rule());
    }
  }

  @Test
  void allowsAdapterInternalsToExtractAddresses() throws IOException {
    Map<String, Path> dirs = fixtureDirs("common");
    String adapter = "io/github/semyonsinchenko/ladybug4j/common/memory/internal/NativeMemory";
    write(
        dirs, adapter, classInvoking(adapter, "org/apache/arrow/memory/ArrowBuf", "memoryAddress"));
    List<Violation> violations = new DependencyScanner().scan(dirs);
    assertTrue(violations.isEmpty(), "adapter internals may extract addresses: " + violations);
  }

  /** The modules {@code module} reaches through allowed edges, itself excluded. */
  private static Set<String> reachable(Map<String, Set<String>> edges, String module) {
    Set<String> seen = new HashSet<>();
    ArrayDeque<String> pending = new ArrayDeque<>(edges.getOrDefault(module, Set.of()));
    while (!pending.isEmpty()) {
      String next = pending.poll();
      if (seen.add(next)) {
        pending.addAll(edges.getOrDefault(next, Set.of()));
      }
    }
    return seen;
  }

  @Test
  void settingsIncludeExactlyTheModuleProjects() throws IOException {
    Set<String> included = new TreeSet<>();
    Matcher include =
        Pattern.compile("include\\(\"([a-z0-9]+)\"\\)")
            .matcher(Files.readString(Path.of("../settings.gradle.kts")));
    while (include.find()) {
      included.add(include.group(1));
    }
    // bom is the published java-platform project: no sources, no module descriptor.
    included.remove("bom");
    // server is the Spring Boot distribution: a class-path application without a module descriptor.
    included.remove("server");
    assertEquals(new TreeSet<>(PROJECT_MODULES), included);
  }

  @Test
  void moduleDescriptorsKeepTheModuleDependencyInvariants() throws IOException {
    Map<String, Set<String>> edges = moduleRequires();
    assertEquals(Set.of(), edges.get("common"), "common depends on no module");
    assertEquals(Set.of(), edges.get("regex"), "regex depends on no module");
    assertTrue(
        Set.of("common", "function", "expression", "processor").containsAll(edges.get("codegen")),
        "codegen edges: " + edges.get("codegen"));
    assertTrue(
        Set.of("common", "function").containsAll(edges.get("expression")),
        "expression edges: " + edges.get("expression"));
    assertFalse(reachable(edges, "processor").contains("codegen"), "processor -> codegen");
    assertFalse(reachable(edges, "tools").contains("main"), "tools -> main");
    assertFalse(reachable(edges, "planner").contains("storage"), "planner -> storage");
    for (Map.Entry<String, Set<String>> module : edges.entrySet()) {
      // benchmark is a build/support module outside the runtime layering; nothing requires it.
      assertFalse(
          reachable(edges, module.getKey()).contains("benchmark"),
          module.getKey() + " -> benchmark");
      // The Arrow Java adapter is optional: no module requires it.
      assertFalse(module.getValue().contains("arrow"), module.getKey() + " -> arrow");
      // The Bolt plugin is optional too: no module requires it.
      assertFalse(module.getValue().contains("bolt"), module.getKey() + " -> bolt");
      // Byte-source plugins are leaves: only main reads one, statically, for its support catalog.
      if (!module.getKey().equals("main")) {
        assertFalse(module.getValue().contains("s3"), module.getKey() + " -> s3");
        assertFalse(module.getValue().contains("webhdfs"), module.getKey() + " -> webhdfs");
      }
      if (module.getKey().equals("benchmark")) {
        continue;
      }
      if (!module.getKey().equals("function")) {
        assertFalse(module.getValue().contains("regex"), module.getKey() + " -> regex");
      }
      if (!module.getKey().equals("main")) {
        assertFalse(module.getValue().contains("tools"), module.getKey() + " -> tools");
        assertFalse(module.getValue().contains("codegen"), module.getKey() + " -> codegen");
      }
    }
  }

  @Test
  void wholeTreeIsGreen() throws IOException {
    Map<String, Path> moduleClassDirs = new TreeMap<>();
    for (String module : PROJECT_MODULES) {
      Path dir = Path.of("..", module, "build", "classes", "java", "main");
      assertTrue(Files.isDirectory(dir), "missing compiled output for :" + module + ": " + dir);
      moduleClassDirs.put(module, dir);
    }
    List<Violation> violations = new DependencyScanner().scan(moduleClassDirs);
    assertTrue(
        violations.isEmpty(), "dependency violations in the tree: " + new ArrayList<>(violations));
  }
}
