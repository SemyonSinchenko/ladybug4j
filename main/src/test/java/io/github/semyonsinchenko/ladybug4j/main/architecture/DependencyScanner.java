package io.github.semyonsinchenko.ladybug4j.main.architecture;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Default-deny dependency scanner over compiled module outputs (design D5). Uses the JDK Class-File
 * API so the checked-in edge table governs bytecode reality, not just build files.
 *
 * <p>Rules: every runtime-module reference must follow the allowed edge table; storage code does
 * not reference Arrow; parser does not reference processor or codegen; generated-code packages do
 * not reference storage internals or the sanctioned buffer-adapter internals; only the sanctioned
 * adapter internals may extract raw addresses (ArrowBuf.memoryAddress, MemorySegment.ofAddress); no
 * package cycle crosses runtime modules.
 */
final class DependencyScanner {

  static final String ROOT = "io/github/semyonsinchenko/ladybug4j/";
  static final String ARROW_PREFIX = "org/apache/arrow/";
  static final String STORAGE_INTERNALS = ROOT + "storage/internal/";
  static final String ADAPTER_INTERNALS = ROOT + "common/memory/internal/";

  /** The only packages allowed to reference the audited adapter internals. */
  static final String ADAPTER_INTERNALS_ALLOWED_PREFIX = ROOT + "common/memory";

  /** Member-level uses reserved for the sanctioned adapter internals. */
  static final Set<String> FORBIDDEN_ADDRESS_EXTRACTION_METHODS =
      Set.of(
          "org/apache/arrow/memory/ArrowBuf.memoryAddress",
          "java/lang/foreign/MemorySegment.ofAddress");

  record Violation(String rule, String detail) {}

  private final Map<String, Set<String>> allowedEdges;

  DependencyScanner(Map<String, Set<String>> allowedEdges) {
    this.allowedEdges = allowedEdges;
  }

  /** The runtime module of an internal name, or {@code null} for non-Ladybug4j types. */
  static String moduleOf(String internalName) {
    if (!internalName.startsWith(ROOT)) {
      return null;
    }
    String rest = internalName.substring(ROOT.length());
    int slash = rest.indexOf('/');
    return slash < 0 ? rest : rest.substring(0, slash);
  }

  /** Scans every class file below {@code moduleClassDirs} and returns all violations. */
  List<Violation> scan(Map<String, Path> moduleClassDirs) {
    List<Violation> violations = new ArrayList<>();
    // package -> packages it references across module boundaries
    Map<String, Set<String>> crossModulePackageRefs = new HashMap<>();
    Map<String, String> packageModule = new HashMap<>();
    for (var moduleDirs : new TreeMap<>(moduleClassDirs).entrySet()) {
      String module = moduleDirs.getKey();
      for (ClassFileRef ref : classesOf(moduleDirs.getValue())) {
        String self = ref.internalName();
        String selfPackage = packageName(self);
        packageModule.putIfAbsent(selfPackage, module);
        for (String target : ref.references()) {
          if (module.equals("storage") && target.startsWith(ARROW_PREFIX)) {
            violations.add(
                new Violation("storage-arrow-reference", self + " references " + target));
          }
          if (self.startsWith(ROOT + "codegen/generated/")
              && (target.startsWith(STORAGE_INTERNALS) || target.startsWith(ADAPTER_INTERNALS))) {
            violations.add(
                new Violation(
                    "generated-code-forbidden-reference", self + " references " + target));
          }
          if (target.startsWith(ADAPTER_INTERNALS)
              && !selfPackage.startsWith(ADAPTER_INTERNALS_ALLOWED_PREFIX)) {
            violations.add(
                new Violation("adapter-internals-reference", self + " references " + target));
          }
          String targetModule = moduleOf(target);
          if (targetModule == null || targetModule.equals(module)) {
            continue;
          }
          String targetPackage = packageName(target);
          packageModule.putIfAbsent(targetPackage, targetModule);
          crossModulePackageRefs
              .computeIfAbsent(selfPackage, k -> new TreeSet<>())
              .add(targetPackage);
          if (!allowedEdges.getOrDefault(module, Set.of()).contains(targetModule)) {
            violations.add(
                new Violation(
                    "undeclared-runtime-edge",
                    self
                        + " references "
                        + target
                        + " (module "
                        + module
                        + " -> "
                        + targetModule
                        + ")"));
          }
          if (module.equals("parser")
              && (targetModule.equals("processor") || targetModule.equals("codegen"))) {
            violations.add(
                new Violation("parser-forbidden-reference", self + " references " + target));
          }
        }
        for (String method : ref.methodReferences()) {
          if (FORBIDDEN_ADDRESS_EXTRACTION_METHODS.contains(method)
              && !selfPackage.startsWith(ADAPTER_INTERNALS_ALLOWED_PREFIX)) {
            violations.add(
                new Violation("forbidden-address-extraction", self + " references " + method));
          }
        }
      }
    }
    for (String cycle : crossModulePackageCycles(crossModulePackageRefs, packageModule)) {
      violations.add(new Violation("cross-module-package-cycle", cycle));
    }
    return violations;
  }

  private static String packageName(String internalName) {
    int slash = internalName.lastIndexOf('/');
    return slash < 0 ? "" : internalName.substring(0, slash);
  }

  /**
   * One parsed class file: its internal name, every class it mentions, and every referenced method
   * encoded as {@code ownerInternalName.methodName}.
   */
  record ClassFileRef(String internalName, Set<String> references, Set<String> methodReferences) {}

  /** Class names inside type descriptors, e.g. {@code Ljava/lang/String;}. */
  private static final java.util.regex.Pattern DESCRIPTOR_CLASS =
      java.util.regex.Pattern.compile("L([a-zA-Z0-9_$/]+);");

  static List<ClassFileRef> classesOf(Path classDir) {
    List<ClassFileRef> refs = new ArrayList<>();
    try (Stream<Path> files = Files.walk(classDir)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
        var model = java.lang.classfile.ClassFile.of().parse(Files.readAllBytes(file));
        String self = model.thisClass().asInternalName();
        Set<String> targets = new TreeSet<>();
        Set<String> methodTargets = new TreeSet<>();
        for (var entry : model.constantPool()) {
          if (entry instanceof java.lang.classfile.constantpool.ClassEntry classEntry) {
            String target = classEntry.asInternalName();
            if (!target.equals(self)) {
              targets.add(target);
            }
          } else if (entry instanceof java.lang.classfile.constantpool.MemberRefEntry memberRef) {
            addMethodReference(methodTargets, memberRef);
          } else if (entry instanceof java.lang.classfile.constantpool.MethodHandleEntry handle) {
            addMethodReference(methodTargets, handle.reference());
          } else if (entry instanceof java.lang.classfile.constantpool.Utf8Entry utf8) {
            // Signature-only references (method/field descriptors, generics) carry no ClassEntry;
            // scanning descriptor strings keeps declaration-only edges visible too.
            var names = DESCRIPTOR_CLASS.matcher(utf8.stringValue());
            while (names.find()) {
              String target = names.group(1);
              if (!target.equals(self)) {
                targets.add(target);
              }
            }
          }
        }
        refs.add(new ClassFileRef(self, targets, methodTargets));
      }
    } catch (IOException e) {
      throw new IllegalStateException("cannot scan " + classDir, e);
    }
    return refs;
  }

  /**
   * Records {@code owner.name} for method references; field references share the same constant-pool
   * shape and are not member-level method uses.
   */
  private static void addMethodReference(
      Set<String> methodTargets, java.lang.classfile.constantpool.MemberRefEntry ref) {
    if (ref instanceof java.lang.classfile.constantpool.MethodRefEntry
        || ref instanceof java.lang.classfile.constantpool.InterfaceMethodRefEntry) {
      methodTargets.add(ref.owner().asInternalName() + "." + ref.name().stringValue());
    }
  }

  /** Strongly connected components that span two or more runtime modules. */
  static List<String> crossModulePackageCycles(
      Map<String, Set<String>> refs, Map<String, String> packageModule) {
    Tarjan tarjan = new Tarjan(refs);
    List<String> cycles = new ArrayList<>();
    for (Set<String> component : tarjan.stronglyConnectedComponents()) {
      Set<String> modules = new TreeSet<>();
      for (String pkg : component) {
        modules.add(packageModule.get(pkg));
      }
      if (modules.size() >= 2) {
        cycles.add("packages " + component + " span modules " + modules);
      }
    }
    return cycles;
  }

  /** Tarjan's algorithm over the package reference graph. */
  private static final class Tarjan {
    private final Map<String, Set<String>> graph;
    private final Map<String, Integer> index = new HashMap<>();
    private final Map<String, Integer> low = new HashMap<>();
    private final ArrayDeque<String> stack = new ArrayDeque<>();
    private final Set<String> onStack = new HashSet<>();
    private final List<Set<String>> components = new ArrayList<>();
    private int counter;

    Tarjan(Map<String, Set<String>> graph) {
      this.graph = graph;
      for (String node : new TreeSet<>(graph.keySet())) {
        if (!index.containsKey(node)) {
          strongConnect(node);
        }
      }
    }

    List<Set<String>> stronglyConnectedComponents() {
      return components;
    }

    private void strongConnect(String node) {
      index.put(node, counter);
      low.put(node, counter);
      counter++;
      stack.push(node);
      onStack.add(node);
      for (String successor : graph.getOrDefault(node, Set.of())) {
        if (!index.containsKey(successor)) {
          strongConnect(successor);
          low.put(node, Math.min(low.get(node), low.get(successor)));
        } else if (onStack.contains(successor)) {
          low.put(node, Math.min(low.get(node), index.get(successor)));
        }
      }
      if (low.get(node).equals(index.get(node))) {
        Set<String> component = new TreeSet<>();
        String member;
        do {
          member = stack.pop();
          onStack.remove(member);
          component.add(member);
        } while (!member.equals(node));
        components.add(component);
      }
    }
  }
}
