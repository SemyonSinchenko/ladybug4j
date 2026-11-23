package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CapabilityLevel;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import io.github.semyonsinchenko.ladybug4j.main.client.ArrowExport;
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
 * the type rows of the contract logical type table and the codec rows of the compression table by
 * native code, and the index type rows in table order.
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
    json.append("  ],\n");
    json.append("  \"codecs\": [\n");
    List<CompressionType> codecs =
        Arrays.stream(CompressionType.values())
            .sorted(Comparator.comparingInt(CompressionType::nativeCode))
            .toList();
    for (int i = 0; i < codecs.size(); i++) {
      appendCodec(json, codecs.get(i), i == codecs.size() - 1);
    }
    json.append("  ],\n");
    json.append("  \"indexTypes\": [\n");
    IndexType[] indexTypes = IndexType.values();
    for (int i = 0; i < indexTypes.length; i++) {
      appendIndexType(json, indexTypes[i], i == indexTypes.length - 1);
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
    ArrowExport.Mapping export = ArrowExport.mapping(type);
    json.append("      \"arrowExport\": ");
    String nestedFormat = nestedFormat(type);
    if (nestedFormat != null) {
      // Query-admitted shapes export recursively; the format names the container, the children
      // map as their own types, with STRING children as utf8.
      json.append("{ \"level\": ")
          .append(quote(CapabilityLevel.A0.publishedName()))
          .append(", \"format\": ")
          .append(quote(nestedFormat))
          .append(", \"copy\": ")
          .append(quote(ArrowExport.Copy.ZERO_COPY.name()))
          .append(", \"children\": ")
          .append(quote(nestedChildren(type)))
          .append(" },\n");
    } else if (export == null) {
      json.append("null,\n");
    } else {
      json.append("{ \"level\": ")
          .append(quote(CapabilityLevel.A0.publishedName()))
          .append(", \"format\": ")
          .append(quote(export.format()))
          .append(", \"copy\": ")
          .append(quote(export.copy().name()))
          .append(" },\n");
    }
    json.append("      \"support\": ").append(quote(type.support().name())).append(",\n");
    json.append("      \"status\": ").append(quote(type.support().status().name())).append(",\n");
    json.append("      \"since\": ").append(quote(type.since())).append(",\n");
    json.append("      \"scope\": ").append(quote(type.support().scope())).append("\n");
    json.append("    }").append(last ? "\n" : ",\n");
  }

  /** The Arrow container format of a query-admitted nested type, or {@code null}. */
  private static String nestedFormat(LogicalTypeId type) {
    if (type == LogicalTypeId.LIST) {
      return "+l";
    }
    if (type == LogicalTypeId.ARRAY) {
      return "+w:<size>";
    }
    if (type == LogicalTypeId.STRUCT
        || type == LogicalTypeId.NODE
        || type == LogicalTypeId.REL
        || type == LogicalTypeId.RECURSIVE_REL) {
      return "+s";
    }
    if (type == LogicalTypeId.MAP) {
      return "+m";
    }
    if (type == LogicalTypeId.UNION) {
      return "+ud:0..n-1";
    }
    return null;
  }

  private static String nestedChildren(LogicalTypeId type) {
    String common =
        "query-admitted shapes only: recursive complete child mappings with zero-copy offsets,"
            + " validity, and child buffers; STRING children as utf8 (u), BOOL children bit-packed;"
            + " an INTERVAL leaf's value buffer as a counted month_day_nano (tin) conversion";
    if (type == LogicalTypeId.MAP) {
      return common
          + "; a non-nullable entries struct of a non-nullable KEY and a nullable VALUE over the"
          + " list storage; a null key fails its batch";
    }
    if (type == LogicalTypeId.UNION) {
      return common
          + "; members without the tag and without a validity buffer, each row's stored tag as"
          + " its type ID, a null union as type 0 over a null member value";
    }
    if (type == LogicalTypeId.NODE || type == LogicalTypeId.REL) {
      return common
          + "; a top-level value, the element of a top-level graph list (list of l), or the"
          + " element of a path's list, as a struct of its fields in type order (_ID, _LABEL,"
          + " properties for a node; _SRC, _DST, _LABEL, _ID, properties for a relationship),"
          + " with the field metadata entry "
          + ArrowExport.GRAPH_VALUE_METADATA
          + " = node or rel";
    }
    if (type == LogicalTypeId.RECURSIVE_REL) {
      return common
          + "; a top-level path value only, as a struct of the _NODES and _RELS lists (each a list"
          + " of l, whose element is a node or relationship value), with the field metadata entry "
          + ArrowExport.GRAPH_VALUE_METADATA
          + " = path";
    }
    return common;
  }

  private static void appendCodec(StringBuilder json, CompressionType codec, boolean last) {
    json.append("    {\n");
    json.append("      \"name\": ").append(quote(codec.name())).append(",\n");
    json.append("      \"nativeCode\": ").append(codec.nativeCode()).append(",\n");
    json.append("      \"support\": ").append(quote(codec.support().name())).append(",\n");
    json.append("      \"status\": ").append(quote(codec.support().status().name())).append(",\n");
    json.append("      \"since\": ").append(quote(codec.since())).append(",\n");
    json.append("      \"scope\": ").append(quote(codec.support().scope())).append("\n");
    json.append("    }").append(last ? "\n" : ",\n");
  }

  private static void appendIndexType(StringBuilder json, IndexType type, boolean last) {
    json.append("    {\n");
    json.append("      \"name\": ").append(quote(type.typeName())).append(",\n");
    json.append("      \"storageInfoBytes\": ").append(type.storageInfoBytes()).append(",\n");
    json.append("      \"capability\": ")
        .append(quote(type.capability().publishedName()))
        .append("\n");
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
