package io.github.semyonsinchenko.ladybug4j.benchmark;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A benchmark query file, schema {@value #SCHEMA} (design D9 of change 102): named queries in file
 * order, each with inline {@code cypher} or a {@code path} relative to the file, and optional
 * {@code parameters}.
 *
 * @param entries the queries in file order
 */
record QueryFile(List<Entry> entries) {

  static final String SCHEMA = "ladybug4j.benchmark-queries/1";

  /**
   * One query.
   *
   * @param name the unique, non-empty entry name
   * @param cypher the query text
   * @param parameters the parameter values as JSON; empty when the entry has none
   * @param unmappable the first parameter value that maps to no supported type, or {@code null}
   */
  record Entry(String name, String cypher, Map<String, Object> parameters, String unmappable) {}

  QueryFile {
    entries = List.copyOf(entries);
  }

  /**
   * Reads and validates {@code file} and every query path it names.
   *
   * @throws IllegalArgumentException for an unreadable or malformed file, naming the offending
   *     entry
   */
  @SuppressWarnings("unchecked")
  static QueryFile read(Path file) {
    String text;
    try {
      text = Files.readString(file, StandardCharsets.UTF_8);
    } catch (IOException failure) {
      throw new IllegalArgumentException("cannot read the query file " + file + ": " + failure);
    }
    Object parsed;
    try {
      parsed = MiniJson.parse(text);
    } catch (IllegalArgumentException malformed) {
      throw new IllegalArgumentException(
          "the query file " + file + " is not valid JSON: " + malformed.getMessage());
    }
    if (!(parsed instanceof Map<?, ?> document)) {
      throw new IllegalArgumentException("the query file " + file + " is not a JSON object");
    }
    if (!SCHEMA.equals(document.get("schema"))) {
      throw new IllegalArgumentException(
          "the query file " + file + " must have \"schema\": \"" + SCHEMA + "\"");
    }
    if (!(document.get("queries") instanceof List<?> queries) || queries.isEmpty()) {
      throw new IllegalArgumentException(
          "the query file " + file + " must list at least one entry under \"queries\"");
    }
    Path directory = file.toAbsolutePath().getParent();
    List<Entry> entries = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for (int index = 0; index < queries.size(); index++) {
      if (!(queries.get(index) instanceof Map<?, ?> entry)) {
        throw new IllegalArgumentException("query entry " + (index + 1) + " is not a JSON object");
      }
      if (!(entry.get("name") instanceof String name) || name.isBlank()) {
        throw new IllegalArgumentException("query entry " + (index + 1) + " has an empty name");
      }
      String label = "query entry " + (index + 1) + " '" + name + "'";
      if (!names.add(name)) {
        throw new IllegalArgumentException(label + " repeats the name '" + name + "'");
      }
      boolean inline = entry.containsKey("cypher");
      boolean fromPath = entry.containsKey("path");
      if (inline == fromPath) {
        throw new IllegalArgumentException(label + " must have exactly one of cypher and path");
      }
      String cypher;
      if (inline) {
        if (!(entry.get("cypher") instanceof String query) || query.isBlank()) {
          throw new IllegalArgumentException(label + " has an empty cypher text");
        }
        cypher = query;
      } else {
        if (!(entry.get("path") instanceof String relative) || relative.isBlank()) {
          throw new IllegalArgumentException(label + " has an empty path");
        }
        Path queryPath = directory.resolve(relative);
        try {
          cypher = Files.readString(queryPath, StandardCharsets.UTF_8).strip();
        } catch (IOException failure) {
          throw new IllegalArgumentException(
              label + " names the path " + queryPath + ", which cannot be read");
        }
        if (cypher.isEmpty()) {
          throw new IllegalArgumentException(label + " names the empty file " + queryPath);
        }
      }
      Map<String, Object> parameters = new LinkedHashMap<>();
      Object values = entry.get("parameters");
      if (values != null) {
        if (!(values instanceof Map<?, ?> map)) {
          throw new IllegalArgumentException(label + " has parameters that are not a JSON object");
        }
        parameters.putAll((Map<String, Object>) map);
      }
      for (Object key : entry.keySet()) {
        if (!Set.of("name", "cypher", "path", "parameters").contains(key)) {
          throw new IllegalArgumentException(label + " has the unknown field '" + key + "'");
        }
      }
      entries.add(
          new Entry(name, cypher, parameters, BenchmarkParameters.map(parameters).unmappable()));
    }
    return new QueryFile(entries);
  }
}
