package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderContracts;
import io.github.semyonsinchenko.ladybug4j.common.CommonContracts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportRegistry;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class SupportMatrixTest {

  @Test
  void serializationIsByteIdenticalAcrossRuns() {
    SupportRegistry registry = LadybugSupportRegistry.build();
    assertEquals(SupportMatrix.toJson(registry), SupportMatrix.toJson(registry));
  }

  @Test
  void matrixListsEveryContractWithStatusScopeOwnershipAndDiagnosticId() {
    SupportRegistry registry = LadybugSupportRegistry.build();
    String json = SupportMatrix.toJson(registry);
    assertEquals(registry.size(), countOccurrences(json, "\"diagnosticId\":"));
    for (var entry : registry.entries()) {
      assertTrue(json.contains("\"area\": \"" + entry.area() + "\""), entry.diagnosticId());
      assertTrue(json.contains("\"contract\": \"" + entry.contract() + "\""), entry.diagnosticId());
      assertTrue(json.contains("\"status\": \"" + entry.status() + "\""), entry.diagnosticId());
      assertTrue(json.contains("\"diagnosticId\": \"" + entry.diagnosticId() + "\""));
      assertTrue(json.contains("\"supportedScope\": \"" + entry.supportedScope() + "\""));
      assertTrue(json.contains(entry.diagnosticId()));
    }
  }

  @Test
  void committedMatrixEqualsTheGeneratorOutput() throws IOException {
    String committed = Files.readString(Path.of("../support-matrix.json"), StandardCharsets.UTF_8);
    assertEquals(
        SupportMatrix.toJson(LadybugSupportRegistry.build()),
        committed,
        "support-matrix.json is stale; regenerate it with ./gradlew :main:writeSupportMatrix");
  }

  @Test
  void committedMatrixHasOneTypeRowPerLogicalTypeInNativeCodeOrder() throws IOException {
    String json = Files.readString(Path.of("../support-matrix.json"), StandardCharsets.UTF_8);
    String types = section(json, "types", "codecs");
    assertEquals(LogicalTypeId.values().length, countOccurrences(types, "\"nativeCode\":"));
    int previousIndex = -1;
    int previousCode = -1;
    for (LogicalTypeId type : LogicalTypeId.values()) {
      int index = types.indexOf("\"name\": \"" + type.name() + "\",");
      assertTrue(index > 0, type.name());
      if (type.nativeCode() > previousCode) {
        assertTrue(index > previousIndex, type.name() + " is ordered by native code");
      }
      previousIndex = index;
      previousCode = type.nativeCode();
    }
    assertTrue(
        types.contains(
            """
                  "name": "DATE",
                  "nativeCode": 34,
                  "physicalType": "INT32",
                  "width": 4,
                  "alignment": 1,
                  "arrowFormat": "DATE_DAY",
                  "arrowExport": { "level": "A0", "format": "tdD", "copy": "ZERO_COPY" },
                  "support": "QUERY",
                  "status": "IMPLEMENTED",
                  "since": "19",
                  "scope": "bound, evaluated, and returned within the Q1 subset"
            """),
        types);
    for (String graph :
        List.of(
            """
                  "name": "NODE",
                  "nativeCode": 10,
                  "physicalType": "STRUCT",
                  "width": "variable",
                  "alignment": 1,
                  "arrowFormat": "STRUCT",
                  "arrowExport": { "level": "A0", "format": "+s", "copy": "ZERO_COPY", "children": "query-admitted shapes only: recursive complete child mappings with zero-copy offsets, validity, and child buffers; STRING children as utf8 (u), BOOL children bit-packed; an INTERVAL leaf's value buffer as a counted month_day_nano (tin) conversion; a top-level value, the element of a top-level graph list (list of l), or the element of a path's list, as a struct of its fields in type order (_ID, _LABEL, properties for a node; _SRC, _DST, _LABEL, _ID, properties for a relationship), with the field metadata entry ladybug4j.graph_value = node or rel" },
                  "support": "QUERY",
                  "status": "IMPLEMENTED",
                  "since": "113",
                  "scope": "bound, evaluated, and returned within the Q1 subset"
            """,
            """
                  "name": "REL",
                  "nativeCode": 11,
                  "physicalType": "STRUCT",
                  "width": "variable",
                  "alignment": 1,
                  "arrowFormat": "STRUCT",
                  "arrowExport": { "level": "A0", "format": "+s", "copy": "ZERO_COPY", "children": "query-admitted shapes only: recursive complete child mappings with zero-copy offsets, validity, and child buffers; STRING children as utf8 (u), BOOL children bit-packed; an INTERVAL leaf's value buffer as a counted month_day_nano (tin) conversion; a top-level value, the element of a top-level graph list (list of l), or the element of a path's list, as a struct of its fields in type order (_ID, _LABEL, properties for a node; _SRC, _DST, _LABEL, _ID, properties for a relationship), with the field metadata entry ladybug4j.graph_value = node or rel" },
                  "support": "QUERY",
                  "status": "IMPLEMENTED",
                  "since": "113",
                  "scope": "bound, evaluated, and returned within the Q1 subset"
            """)) {
      assertTrue(types.contains(graph), graph);
    }
    assertTrue(
        types.contains(
            """
                  "name": "DECIMAL",
                  "nativeCode": 41,
                  "physicalType": null,
                  "width": null,
                  "alignment": null,
                  "arrowFormat": "DECIMAL",
                  "arrowExport": { "level": "A0", "format": "d:p,s", "copy": "DECIMAL_WIDENING" },
                  "support": "QUERY",
                  "status": "IMPLEMENTED",
                  "since": "123",
            """),
        types);
    assertTrue(
        types.contains(
            """
                  "name": "STRING",
                  "nativeCode": 50,
                  "physicalType": "STRING",
                  "width": "variable",
                  "alignment": 1,
            """),
        types);
  }

  @Test
  void committedMatrixClaimsA0ForExactlyTheExportedTypes() throws IOException {
    String json = Files.readString(Path.of("../support-matrix.json"), StandardCharsets.UTF_8);
    String types = section(json, "types", "codecs");
    // Change 123 adds DECIMAL; UINT128 stays without an export. Change 124 adds the timestamps,
    // and change 144 adds INTERVAL, change 158 BLOB, UUID and JSON.
    assertEquals(34, countOccurrences(types, "\"level\": \"A0\""));
    for (String exported :
        List.of(
            "\"name\": \"INT64\"",
            "\"name\": \"SERIAL\"",
            "\"name\": \"INT32\"",
            "\"name\": \"INT16\"",
            "\"name\": \"INT8\"",
            "\"name\": \"UINT64\"",
            "\"name\": \"UINT32\"",
            "\"name\": \"UINT16\"",
            "\"name\": \"UINT8\"",
            "\"name\": \"INT128\"",
            "\"name\": \"DECIMAL\"",
            "\"name\": \"DOUBLE\"",
            "\"name\": \"FLOAT\"",
            "\"name\": \"DATE\"",
            "\"name\": \"TIMESTAMP\"",
            "\"name\": \"TIMESTAMP_SEC\"",
            "\"name\": \"TIMESTAMP_MS\"",
            "\"name\": \"TIMESTAMP_NS\"",
            "\"name\": \"TIMESTAMP_TZ\"",
            "\"name\": \"INTERVAL\"",
            "\"name\": \"BOOL\"",
            "\"name\": \"STRING\"",
            "\"name\": \"BLOB\"",
            "\"name\": \"UUID\"",
            "\"name\": \"JSON\"",
            "\"name\": \"INTERNAL_ID\"",
            "\"name\": \"LIST\"",
            "\"name\": \"ARRAY\"",
            "\"name\": \"STRUCT\"",
            "\"name\": \"MAP\"",
            "\"name\": \"UNION\"",
            "\"name\": \"NODE\"",
            "\"name\": \"REL\"",
            "\"name\": \"RECURSIVE_REL\"")) {
      String row = types.substring(types.indexOf(exported));
      row = row.substring(0, row.indexOf("}"));
      assertTrue(row.contains("\"arrowExport\": { \"level\": \"A0\""), exported);
    }
    assertTrue(
        types.contains(
            "\"arrowExport\": { \"level\": \"A0\", \"format\": \"tin\", \"copy\":"
                + " \"INTERVAL_NANOS\" }"));
    assertTrue(
        types.contains(
            "\"arrowExport\": { \"level\": \"A0\", \"format\": \"b\", \"copy\": \"INTEROP\" }"));
    assertTrue(
        types.contains(
            "\"arrowExport\": { \"level\": \"A0\", \"format\": \"U\", \"copy\": \"ZERO_COPY\" }"));
    assertTrue(
        types.contains(
            "\"arrowExport\": { \"level\": \"A0\", \"format\": \"d:38,0\", \"copy\":"
                + " \"ZERO_COPY\" }"));
    String uint128 = types.substring(types.indexOf("\"name\": \"UINT128\""));
    assertTrue(
        uint128.substring(0, uint128.indexOf("}")).contains("\"arrowExport\": null"), uint128);
    assertTrue(types.contains("\"format\": \"+l\", \"copy\": \"ZERO_COPY\""));
    assertTrue(types.contains("\"format\": \"+w:<size>\", \"copy\": \"ZERO_COPY\""));
    assertTrue(types.contains("\"format\": \"+s\", \"copy\": \"ZERO_COPY\""));
    assertTrue(types.contains("\"format\": \"+m\", \"copy\": \"ZERO_COPY\""));
    assertTrue(types.contains("\"format\": \"+ud:0..n-1\", \"copy\": \"ZERO_COPY\""));
    assertTrue(types.contains("with the field metadata entry ladybug4j.graph_value = node or rel"));
    String recursive = types.substring(types.indexOf("\"name\": \"RECURSIVE_REL\""));
    assertTrue(
        recursive
            .substring(0, recursive.indexOf("}"))
            .contains("with the field metadata entry ladybug4j.graph_value = path"));
  }

  @Test
  void committedMatrixHasOneRowPerCodecAndIndexTypeTableRow() throws IOException {
    String json = Files.readString(Path.of("../support-matrix.json"), StandardCharsets.UTF_8);
    String codecs = section(json, "codecs", "indexTypes");
    assertEquals(CompressionType.values().length, countOccurrences(codecs, "\"nativeCode\":"));
    int previousIndex = -1;
    for (CompressionType codec : CompressionType.values()) {
      String row =
          "      \"name\": \""
              + codec.name()
              + "\",\n      \"nativeCode\": "
              + codec.nativeCode()
              + ",\n      \"support\": \""
              + codec.support().name()
              + "\",\n      \"status\": \""
              + codec.support().status().name()
              + "\",\n      \"since\": \""
              + codec.since()
              + "\",\n      \"scope\": \""
              + codec.support().scope()
              + "\"\n";
      int index = codecs.indexOf(row);
      assertTrue(index > previousIndex, codec.name() + " row in native-code order:\n" + codecs);
      previousIndex = index;
    }
    assertTrue(
        codecs.contains(
            "\"name\": \"ALP\",\n"
                + "      \"nativeCode\": 4,\n"
                + "      \"support\": \"DECODED\",\n"
                + "      \"status\": \"IMPLEMENTED\",\n"
                + "      \"since\": \"122\""),
        codecs);

    String indexTypes = section(json, "indexTypes", null);
    assertEquals(IndexType.values().length, countOccurrences(indexTypes, "\"storageInfoBytes\":"));
    previousIndex = -1;
    for (IndexType type : IndexType.values()) {
      String row =
          "      \"name\": \""
              + type.typeName()
              + "\",\n      \"storageInfoBytes\": "
              + type.storageInfoBytes()
              + ",\n      \"capability\": \""
              + type.capability().publishedName()
              + "\"\n";
      int index = indexTypes.indexOf(row);
      assertTrue(index > previousIndex, type.name() + " row in table order:\n" + indexTypes);
      previousIndex = index;
    }
    assertTrue(
        indexTypes.contains(
            "\"name\": \"ART\",\n"
                + "      \"storageInfoBytes\": 16,\n"
                + "      \"capability\": \"F2-ART\""),
        indexTypes);
  }

  /** The text of top-level array {@code name}, up to array {@code next} or the end. */
  private static String section(String json, String name, String next) {
    int start = json.indexOf("\"" + name + "\": [");
    assertTrue(start > 0, "support-matrix.json has no " + name + " array");
    int end = next == null ? json.length() : json.indexOf("\"" + next + "\": [", start);
    assertTrue(end > start, "support-matrix.json has no " + next + " array after " + name);
    return json.substring(start, end);
  }

  /**
   * Published scope sentences that name the query types are prose over the contract table; they
   * must list exactly its QUERY rows.
   */
  @Test
  void scopeSentencesNameExactlyTheQueryTypes() {
    Set<LogicalTypeId> query = EnumSet.noneOf(LogicalTypeId.class);
    for (LogicalTypeId type : LogicalTypeId.values()) {
      if (type.support() == TypeSupport.QUERY) {
        query.add(type);
      }
    }
    for (SupportEntry entry : List.of(BinderContracts.BINDER, CommonContracts.LOGICAL_TYPE)) {
      Set<LogicalTypeId> named = EnumSet.noneOf(LogicalTypeId.class);
      Matcher token = Pattern.compile("\\b[A-Z][A-Z0-9_]+\\b").matcher(entry.supportedScope());
      while (token.find()) {
        for (LogicalTypeId type : LogicalTypeId.values()) {
          if (type.name().equals(token.group())) {
            named.add(type);
          }
        }
      }
      assertEquals(query, named, entry.diagnosticId());
    }
  }

  private static int countOccurrences(String haystack, String needle) {
    int count = 0;
    int index = 0;
    while ((index = haystack.indexOf(needle, index)) != -1) {
      count++;
      index += needle.length();
    }
    return count;
  }
}
