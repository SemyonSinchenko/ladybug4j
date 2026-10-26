package io.github.semyonsinchenko.ladybug4j.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Design D1: schema derivation never runs a scope or flatness check. Every call reachable from a
 * derivation method of {@link OperatorSchemas}, within the planner package, is inspected in the
 * bytecode; none may be a planner {@code require*} check.
 */
class SchemaDerivationArchitectureTest {

  private static final String PACKAGE = "io/github/semyonsinchenko/ladybug4j/planner/";

  private static final List<String> DERIVATIONS =
      List.of(
          "scan",
          "extend",
          "flatten",
          "filter",
          "projection",
          "aggregate",
          "distinct",
          "orderBy",
          "accumulate",
          "hashJoin",
          "intersect",
          "crossProduct",
          "dummyScan",
          "mergeSchema");

  private final Map<String, ClassModel> classes = new HashMap<>();

  @Test
  void derivationMethodsCallNoRequireCheck() {
    ClassModel schemas = load("OperatorSchemas");
    Deque<String> pending = new ArrayDeque<>();
    int found = 0;
    for (MethodModel method : schemas.methods()) {
      if (DERIVATIONS.contains(method.methodName().stringValue())) {
        pending.add(key("OperatorSchemas", method));
        found++;
      }
    }
    assertEquals(DERIVATIONS.size(), found, "every derivation method exists");
    Set<String> visited = new HashSet<>();
    List<String> violations = new ArrayList<>();
    while (!pending.isEmpty()) {
      String current = pending.poll();
      if (!visited.add(current)) {
        continue;
      }
      String[] parts = current.split("#", 2);
      MethodModel method = method(load(parts[0]), parts[1]);
      method
          .code()
          .ifPresent(
              code ->
                  code.forEach(
                      element -> {
                        if (!(element instanceof InvokeInstruction invoke)) {
                          return;
                        }
                        String owner = invoke.owner().asInternalName();
                        String name = invoke.name().stringValue();
                        if (owner.startsWith(PACKAGE) && name.startsWith("require")) {
                          violations.add(current + " calls " + owner + "." + name);
                        }
                        if (owner.startsWith(PACKAGE) && !owner.contains("$")) {
                          String simple = owner.substring(PACKAGE.length());
                          if (!simple.contains("/")) {
                            pending.add(simple + "#" + name + invoke.type().stringValue());
                          }
                        }
                      }));
    }
    assertTrue(visited.size() > DERIVATIONS.size(), "the call graph was followed");
    assertEquals(List.of(), violations);
  }

  private static String key(String owner, MethodModel method) {
    return owner + "#" + method.methodName().stringValue() + method.methodType().stringValue();
  }

  private static MethodModel method(ClassModel model, String nameAndType) {
    for (MethodModel method : model.methods()) {
      if ((method.methodName().stringValue() + method.methodType().stringValue())
          .equals(nameAndType)) {
        return method;
      }
    }
    throw new AssertionError("no method " + nameAndType + " in " + model.thisClass().name());
  }

  private ClassModel load(String simpleName) {
    return classes.computeIfAbsent(
        simpleName,
        name -> {
          try (InputStream in = getClass().getResourceAsStream(name + ".class")) {
            return ClassFile.of().parse(in.readAllBytes());
          } catch (IOException e) {
            throw new UncheckedIOException(e);
          }
        });
  }
}
