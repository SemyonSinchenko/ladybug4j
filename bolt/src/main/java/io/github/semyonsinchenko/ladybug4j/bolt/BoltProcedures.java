package io.github.semyonsinchenko.ladybug4j.bolt;

import io.github.semyonsinchenko.ladybug4j.api.Connection;
import io.github.semyonsinchenko.ladybug4j.api.QueryResult;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Answers the statements Bolt drivers and tools send on connect, which the engine's Cypher does not
 * have, from the catalog: {@code CALL dbms.components()}, {@code SHOW DATABASES}, {@code CALL
 * db.labels()}, {@code CALL db.relationshipTypes()}, {@code CALL db.propertyKeys()} and {@code CALL
 * db.schema.visualization()}. A statement matches only exactly, ignoring case, surrounding and
 * repeated whitespace and a trailing semicolon; anything else goes to the engine.
 */
final class BoltProcedures {

  /** The single database a Bolt client sees. */
  static final String DATABASE = "neo4j";

  /** A precomputed result: its field names and rows of control-plane values. */
  record Answer(List<String> fields, List<List<Object>> rows) {}

  private BoltProcedures() {}

  /** The answer to {@code query}, or {@code null} when it is not a connect-time statement. */
  static Answer answer(String query, Connection connection, String version) {
    return switch (normalize(query)) {
      case "call dbms.components()",
          "call dbms.components() yield name, versions, edition",
          "call dbms.components() yield name, versions, edition return name, versions, edition" ->
          new Answer(
              List.of("name", "versions", "edition"),
              List.of(List.of("Ladybug4j", List.of(version), "community")));
      case "show databases", "show database neo4j", "show default database", "show home database" ->
          databases();
      case "call db.labels()" -> new Answer(List.of("label"), single(tables(connection, "NODE")));
      case "call db.relationshiptypes()" ->
          new Answer(List.of("relationshipType"), single(tables(connection, "REL")));
      case "call db.propertykeys()" -> new Answer(List.of("propertyKey"), single(keys(connection)));
      case "call db.schema.visualization()" -> schema(connection);
      default -> null;
    };
  }

  static String normalize(String query) {
    String text = query.strip();
    while (text.endsWith(";")) {
      text = text.substring(0, text.length() - 1).strip();
    }
    return text.replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
  }

  private static Answer databases() {
    List<String> fields =
        List.of(
            "name",
            "type",
            "aliases",
            "access",
            "address",
            "role",
            "writer",
            "requestedStatus",
            "currentStatus",
            "statusMessage",
            "default",
            "home",
            "constituents");
    List<Object> values = new ArrayList<>();
    values.add(DATABASE);
    values.add("standard");
    values.add(List.of());
    values.add("read-only");
    values.add("localhost:7687");
    values.add("primary");
    values.add(false);
    values.add("online");
    values.add("online");
    values.add("");
    values.add(true);
    values.add(true);
    values.add(List.of());
    return new Answer(fields, List.of(values));
  }

  private static List<List<Object>> single(List<String> values) {
    List<List<Object>> rows = new ArrayList<>(values.size());
    for (String value : values) {
      rows.add(List.of(value));
    }
    return rows;
  }

  /** The names of the catalog's tables of {@code type}, {@code NODE} or {@code REL}. */
  private static List<String> tables(Connection connection, String type) {
    List<String> names = new ArrayList<>();
    for (List<Object> row : rows(connection, "CALL show_tables() RETURN name, type")) {
      if (type.equals(row.get(1))) {
        names.add((String) row.get(0));
      }
    }
    return names;
  }

  /** Every property name of every table, once each, in catalog order. */
  private static List<String> keys(Connection connection) {
    List<String> keys = new ArrayList<>();
    for (List<Object> table : rows(connection, "CALL show_tables() RETURN name")) {
      for (String key : properties(connection, (String) table.get(0))) {
        if (!keys.contains(key)) {
          keys.add(key);
        }
      }
    }
    return keys;
  }

  private static List<String> properties(Connection connection, String table) {
    if (!quotable(table)) {
      return List.of();
    }
    List<String> names = new ArrayList<>();
    for (List<Object> row : rows(connection, "CALL table_info('" + table + "') RETURN name")) {
      names.add((String) row.get(0));
    }
    return names;
  }

  /**
   * One virtual node per node table and one virtual relationship per relationship table and
   * endpoint pair, as {@code db.schema.visualization} returns them; ids are negative.
   */
  private static Answer schema(Connection connection) {
    List<String> labels = tables(connection, "NODE");
    List<Object> nodes = new ArrayList<>();
    for (int i = 0; i < labels.size(); i++) {
      nodes.add(virtualNode(i, labels.get(i)));
    }
    List<Object> relationships = new ArrayList<>();
    long next = -1;
    for (String type : tables(connection, "REL")) {
      if (!quotable(type)) {
        continue;
      }
      for (List<Object> pair : rows(connection, "CALL show_connection('" + type + "') RETURN *")) {
        int from = labels.indexOf((String) pair.get(0));
        int to = labels.indexOf((String) pair.get(1));
        if (from < 0 || to < 0) {
          continue;
        }
        long id = next--;
        relationships.add(
            new PackStreamReader.Structure(
                0x52,
                List.of(
                    id,
                    nodeId(from),
                    nodeId(to),
                    type,
                    Map.of("name", type),
                    Long.toString(id),
                    Long.toString(nodeId(from)),
                    Long.toString(nodeId(to)))));
      }
    }
    return new Answer(List.of("nodes", "relationships"), List.of(List.of(nodes, relationships)));
  }

  private static PackStreamReader.Structure virtualNode(int index, String label) {
    long id = nodeId(index);
    return new PackStreamReader.Structure(
        0x4E,
        List.of(
            id,
            List.of(label),
            Map.of("name", label, "indexes", List.of(), "constraints", List.of()),
            Long.toString(id)));
  }

  private static long nodeId(int index) {
    return -1_000_000L - index;
  }

  /** Whether {@code name} can go inside a single-quoted string literal unchanged. */
  private static boolean quotable(String name) {
    return name.indexOf('\'') < 0 && name.indexOf('\\') < 0;
  }

  /**
   * The rows of {@code query}, run on {@code connection} in the {@code bolt} format and decoded
   * back into control-plane values: small catalog results only.
   */
  static List<List<Object>> rows(Connection connection, String query) {
    List<List<Object>> rows = new ArrayList<>();
    try (QueryResult result = connection.query(query)) {
      for (ResultUnit unit = result.nextUnit(); unit != null; unit = result.nextUnit()) {
        try (BoltRecordUnit records = (BoltRecordUnit) unit) {
          for (int r = 0; r < records.rowCount(); r++) {
            rows.add(record(records.bytes(), records.start(r), records.end(r)));
          }
        }
      }
    }
    return rows;
  }

  /** The values of one framed {@code RECORD} message. */
  @SuppressWarnings("unchecked")
  static List<Object> record(byte[] framed, int start, int end) {
    byte[] message = BoltConnection.unchunk(framed, start, end);
    Object value = new PackStreamReader(message, message.length).value();
    if (!(value instanceof PackStreamReader.Structure structure)
        || structure.tag() != 0x71
        || structure.fields().size() != 1) {
      throw new IllegalStateException("not a RECORD message");
    }
    return (List<Object>) structure.fields().get(0);
  }
}
