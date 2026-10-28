package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Deterministic JSON serialization of the support registry.
 *
 * <p>The {@code :main:writeSupportMatrix} task writes the committed matrix; the launcher prints the
 * same document for {@code --version} and {@code --support-matrix}. Serialization is byte-identical
 * across runs: contracts are ordered by diagnostic identifier and ownership classes alphabetically,
 * and the type rows of the contract logical type table by native code.
 */
public final class SupportMatrix {

  private SupportMatrix() {}

  /** Entry point of the {@code :main:writeSupportMatrix} task: {@code <output-path>}. */
  public static void main(String[] args) throws IOException {
    if (args.length != 1) {
      throw new IllegalArgumentException("usage: SupportMatrix <output-path>");
    }
    Files.writeString(
        Path.of(args[0]), toJson(LadybugSupportRegistry.build()), StandardCharsets.UTF_8);
  }

  /** Serializes {@code registry} to the deterministic JSON document. */
  public static String toJson(SupportRegistry registry) {
    StringBuilder json = new StringBuilder();
    json.append("{\n");
    json.append("  \"generator\": \"ladybug4j support registry\",\n");
    json.append("  \"contracts\": [\n");
    List<SupportEntry> entries = registry.entries();
    for (int i = 0; i < entries.size(); i++) {
      appendEntry(json, entries.get(i), i == entries.size() - 1);
    }
    json.append("  ],\n");
    json.append("  \"types\": [\n");
    List<LogicalTypeId> types =
        Arrays.stream(LogicalTypeId.values())
            .sorted(Comparator.comparingInt(LogicalTypeId::nativeCode))
            .toList();
    for (int i = 0; i < types.size(); i++) {
      appendType(json, types.get(i), i == types.size() - 1);
    }
    json.append("  ]\n");
    json.append("}\n");
    return json.toString();
  }

  private static void appendType(StringBuilder json, LogicalTypeId type, boolean last) {
    PhysicalTypeId physical = type.physicalType();
    json.append("    {\n");
    json.append("      \"name\": ").append(quote(type.name())).append(",\n");
    json.append("      \"nativeCode\": ").append(type.nativeCode()).append(",\n");
    json.append("      \"physicalType\": ")
        .append(physical == null ? "null" : quote(physical.name()))
        .append(",\n");
    json.append("      \"width\": ")
        .append(physical == null ? "null" : bytes(physical.width()))
        .append(",\n");
    json.append("      \"alignment\": ")
        .append(physical == null ? "null" : bytes(physical.alignment()))
        .append(",\n");
    json.append("      \"arrowFormat\": ").append(quote(type.arrowFormat().name())).append(",\n");
    json.append("      \"support\": ").append(quote(type.support().name())).append(",\n");
    json.append("      \"status\": ").append(quote(type.support().status().name())).append(",\n");
    json.append("      \"since\": ").append(quote(type.since())).append(",\n");
    json.append("      \"scope\": ").append(quote(type.support().scope())).append("\n");
    json.append("    }").append(last ? "\n" : ",\n");
  }

  private static String bytes(int value) {
    return value == Types.VARIABLE ? quote("variable") : Integer.toString(value);
  }

  private static void appendEntry(StringBuilder json, SupportEntry entry, boolean last) {
    json.append("    {\n");
    json.append("      \"area\": ").append(quote(entry.area())).append(",\n");
    json.append("      \"contract\": ").append(quote(entry.contract())).append(",\n");
    json.append("      \"status\": ").append(quote(entry.status().name())).append(",\n");
    json.append("      \"diagnosticId\": ").append(quote(entry.diagnosticId())).append(",\n");
    // Set.copyOf iteration order is not stable across JVM runs; sort explicitly.
    List<String> ownership = new ArrayList<>();
    for (StateOwnership ownershipClass : entry.ownership()) {
      ownership.add(ownershipClass.name());
    }
    ownership.sort(String::compareTo);
    json.append("      \"ownership\": ").append(quoteList(ownership)).append(",\n");
    json.append("      \"supportedScope\": ").append(quote(entry.supportedScope())).append("\n");
    json.append("    }").append(last ? "\n" : ",\n");
  }

  private static String quoteList(List<String> values) {
    if (values.isEmpty()) {
      return "[]";
    }
    return "[" + String.join(", ", values.stream().map(SupportMatrix::quote).toList()) + "]";
  }

  private static String quote(String value) {
    StringBuilder escaped = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '"' -> escaped.append("\\\"");
        case '\\' -> escaped.append("\\\\");
        case '\n' -> escaped.append("\\n");
        case '\r' -> escaped.append("\\r");
        case '\t' -> escaped.append("\\t");
        default -> {
          if (c < 0x20) {
            escaped.append(String.format("\\u%04x", (int) c));
          } else {
            escaped.append(c);
          }
        }
      }
    }
    return escaped.append('"').toString();
  }
}
