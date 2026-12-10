package io.github.semyonsinchenko.ladybug4j.main.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.main.architecture.DependencyScanner.Violation;
import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.constant.MethodHandleDesc;
import java.lang.constant.MethodTypeDesc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Proves every forbidden-edge and package-specific rule of the default-deny table is detected, then
 * runs the scanner over the whole stage-02 tree and requires it to be green. The same checked-in
 * edge table drives the root {@code checkDependencyEdges} task and this scanner.
 */
class DependencyScannerTest {

  private static final List<String> RUNTIME_MODULES =
      List.of(
          "common",
          "parser",
          "binder",
          "catalog",
          "function",
          "planner",
          "optimizer",
          "storage",
          "transaction",
          "expression",
          "processor",
          "graph",
          "codegen",
          "tools",
          "re2j",
          "main");

  static Map<String, Set<String>> allowedEdges() throws IOException {
    String json = Files.readString(Path.of("../main/src/test/resources/dependency-edges.json"));
    Map<String, Set<String>> edges = new TreeMap<>();
    Matcher section =
        Pattern.compile("\"allowed\":\\s*\\{(.*?)\\n\\s*\\}", Pattern.DOTALL).matcher(json);
    assertTrue(section.find());
    Matcher module =
        Pattern.compile("\"([a-z0-9]+)\":\\s*\\[([^\\]]*)\\]").matcher(section.group(1));
    while (module.find()) {
      Set<String> targets = new HashSet<>();
      Matcher target = Pattern.compile("\"([a-z0-9]+)\"").matcher(module.group(2));
      while (target.find()) {
        targets.add(target.group(1));
      }
      edges.put(module.group(1), targets);
    }
    assertEquals(16, edges.size());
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
    assertEquals(List.of(), new DependencyScanner(allowedEdges()).scan(dirs));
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
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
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
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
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
    List<Violation> rules = new DependencyScanner(allowedEdges()).scan(dirs);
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
        rules(new DependencyScanner(allowedEdges()).scan(leaking))
            .contains("parser-public-generated-type"));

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
    assertEquals(List.of(), new DependencyScanner(allowedEdges()).scan(internal));
  }

  @Test
  void detectsParserReferenceOutsideCommonAndTheAntlrRuntime() throws IOException {
    Map<String, Path> dirs = fixtureDirs("parser");
    String parserClass = "io/github/semyonsinchenko/ladybug4j/parser/stub/UsesArrow";
    write(dirs, parserClass, classReferencing(parserClass, "org/apache/arrow/memory/ArrowBuf"));
    String antlrUser = "io/github/semyonsinchenko/ladybug4j/parser/stub/UsesAntlr";
    write(dirs, antlrUser, classReferencing(antlrUser, "org/antlr/v4/runtime/Token"));
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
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
            generated2,
            "io/github/semyonsinchenko/ladybug4j/common/memory/internal/ArrowSegments"));
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
    long forbidden =
        violations.stream()
            .filter(v -> v.rule().equals("generated-code-forbidden-reference"))
            .count();
    assertEquals(2, forbidden);
    // The same fixtures also prove the codegen module edge table rejects storage targets outright.
    assertTrue(violations.stream().anyMatch(v -> v.rule().equals("undeclared-runtime-edge")));
  }

  @Test
  void detectsRuntimeModulesReferencingAdapterInternals() throws IOException {
    Map<String, Path> dirs = fixtureDirs("common", "processor", "storage");
    String sanctioned = "io/github/semyonsinchenko/ladybug4j/common/memory/internal/ArrowSegments";
    String owner = "io/github/semyonsinchenko/ladybug4j/common/memory/MemoryOwner";
    String processorView = "io/github/semyonsinchenko/ladybug4j/processor/ResultSet";
    String storageView = "io/github/semyonsinchenko/ladybug4j/storage/PageFile";
    write(dirs, owner, classReferencing(owner, sanctioned));
    write(dirs, processorView, classReferencing(processorView, sanctioned));
    write(dirs, storageView, classReferencing(storageView, sanctioned));
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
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
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
    assertEquals(2, violations.size());
    for (Violation violation : violations) {
      assertEquals("forbidden-address-extraction", violation.rule());
    }
  }

  @Test
  void allowsAdapterInternalsToExtractAddresses() throws IOException {
    Map<String, Path> dirs = fixtureDirs("common");
    String adapter = "io/github/semyonsinchenko/ladybug4j/common/memory/internal/ArrowSegments";
    write(
        dirs, adapter, classInvoking(adapter, "org/apache/arrow/memory/ArrowBuf", "memoryAddress"));
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
    assertTrue(violations.isEmpty(), "adapter internals may extract addresses: " + violations);
  }

  @Test
  void detectsUndeclaredEdgeAndCrossModulePackageCycle() throws IOException {
    Map<String, Path> dirs = fixtureDirs("common", "binder");
    String commonStub = "io/github/semyonsinchenko/ladybug4j/common/stub/CommonStub";
    String binderStub = "io/github/semyonsinchenko/ladybug4j/binder/stub/BinderStub";
    write(dirs, commonStub, classReferencing(commonStub, binderStub));
    write(dirs, binderStub, classReferencing(binderStub, commonStub));
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
    Set<String> found = new HashSet<>();
    for (Violation violation : violations) {
      found.add(violation.rule());
    }
    assertTrue(
        found.contains("undeclared-runtime-edge"),
        "common -> binder must be rejected: " + violations);
    assertTrue(
        found.contains("cross-module-package-cycle"),
        "common.stub <-> binder.stub is a cross-module package cycle: " + violations);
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
  void committedTableKeepsTheModuleDependencyInvariants() throws IOException {
    Map<String, Set<String>> edges = allowedEdges();
    assertEquals(Set.of(), edges.get("common"), "common depends on no module");
    assertEquals(Set.of(), edges.get("re2j"), "re2j depends on no module");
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
      if (!module.getKey().equals("function")) {
        assertFalse(module.getValue().contains("re2j"), module.getKey() + " -> re2j");
      }
      if (!module.getKey().equals("main")) {
        assertFalse(module.getValue().contains("tools"), module.getKey() + " -> tools");
        assertFalse(module.getValue().contains("codegen"), module.getKey() + " -> codegen");
      }
      assertFalse(module.getValue().contains("benchmark"), module.getKey() + " -> benchmark");
      assertFalse(module.getValue().contains("spike"), module.getKey() + " -> spike");
      assertFalse(
          reachable(edges, module.getKey()).contains(module.getKey()),
          "the edge table has a cycle through " + module.getKey());
    }
    assertFalse(edges.containsKey("benchmark"), "benchmark is not a runtime module");
    assertFalse(edges.containsKey("spike"), "spike is not a runtime module");
  }

  @Test
  void detectsTheNamedForbiddenEdges() throws IOException {
    String[][] forbidden = {{"processor", "codegen"}, {"tools", "main"}, {"planner", "storage"}};
    for (String[] edge : forbidden) {
      Map<String, Path> dirs = fixtureDirs(edge[0], edge[1]);
      String source = "io/github/semyonsinchenko/ladybug4j/" + edge[0] + "/stub/SourceStub";
      String target = "io/github/semyonsinchenko/ladybug4j/" + edge[1] + "/stub/TargetStub";
      write(dirs, source, classReferencing(source, target));
      write(
          dirs,
          target,
          classReferencing(target, "io/github/semyonsinchenko/ladybug4j/common/stub/CommonStub"));
      List<Violation> violations = new DependencyScanner(allowedEdges()).scan(dirs);
      String expected = "(module " + edge[0] + " -> " + edge[1] + ")";
      assertTrue(
          violations.stream()
              .anyMatch(
                  violation ->
                      violation.rule().equals("undeclared-runtime-edge")
                          && violation.detail().contains(expected)),
          edge[0] + " -> " + edge[1] + " must be rejected: " + violations);
    }
  }

  @Test
  void wholeTreeIsGreen() throws IOException {
    Map<String, Path> moduleClassDirs = new TreeMap<>();
    for (String module : RUNTIME_MODULES) {
      Path dir = Path.of("..", module, "build", "classes", "java", "main");
      assertTrue(Files.isDirectory(dir), "missing compiled output for :" + module + ": " + dir);
      moduleClassDirs.put(module, dir);
    }
    List<Violation> violations = new DependencyScanner(allowedEdges()).scan(moduleClassDirs);
    assertTrue(
        violations.isEmpty(),
        "dependency violations in the stage-02 tree: " + new ArrayList<>(violations));
  }
}
