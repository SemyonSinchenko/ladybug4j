package io.github.semyonsinchenko.ladybug4j.bolt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.api.Database;
import io.github.semyonsinchenko.ladybug4j.api.DatabaseOptions;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scripted Bolt sessions over in-memory streams against the {@code benchmark-small} fixture: the
 * whole client side is written up front, the server answers every message in order, and the test
 * reads the answers back.
 */
@Timeout(120)
class BoltConnectionTest {

  private static final int SUCCESS = 0x70;
  private static final int RECORD = 0x71;
  private static final int IGNORED = 0x7E;
  private static final int FAILURE = 0x7F;
  private static final Map<String, Object> BASIC =
      Map.of("scheme", "basic", "principal", "neo4j", "credentials", "secret");

  private static Database database;

  @BeforeAll
  static void open() {
    String root = System.getProperty("ladybug4j.rootDir");
    Path base = root == null ? Path.of("..").toAbsolutePath().normalize() : Path.of(root);
    database =
        Database.open(
            base.resolve("fixtures/native-v49/optimizer/benchmark-small-db"),
            DatabaseOptions.defaults()
                .withMemoryBudgetBytes(1L << 30)
                .withThreads(2)
                .withResultFormat(new BoltResultFormat()));
  }

  @AfterAll
  static void close() {
    database.close();
  }

  /** A response message: its tag and its single field, if any. */
  record Response(int tag, Object field) {
    @SuppressWarnings("unchecked")
    Map<String, Object> metadata() {
      return (Map<String, Object>) field;
    }

    @SuppressWarnings("unchecked")
    List<Object> values() {
      return (List<Object>) field;
    }
  }

  /** The client side of one session. */
  static final class Script {
    private final ByteArrayOutputStream requests = new ByteArrayOutputStream();

    Script(int... proposals) {
      write(0x60, 0x60, 0xB0, 0x17);
      int[] slots = Arrays.copyOf(proposals, 4);
      for (int proposal : slots) {
        write(proposal >>> 24, proposal >>> 16, proposal >>> 8, proposal);
      }
    }

    private void write(int... bytes) {
      for (int b : bytes) {
        requests.write(b & 0xFF);
      }
    }

    Script send(int tag, Object... fields) {
      PackStreamWriter out = new PackStreamWriter(64);
      out.value(new PackStreamReader.Structure(tag, List.of(fields)));
      try {
        BoltConnection.writeChunked(requests, out.buffer(), 0, out.length());
      } catch (java.io.IOException impossible) {
        throw new AssertionError(impossible);
      }
      return this;
    }

    Script hello() {
      return send(0x01, Map.of("user_agent", "test/1"));
    }

    Script logon() {
      return send(0x6A, BASIC);
    }

    Script run(String query) {
      return run(query, Map.of());
    }

    Script run(String query, Map<String, Object> parameters) {
      return send(0x10, query, parameters, Map.of());
    }

    Script pull(long n) {
      return send(0x3F, Map.of("n", n));
    }

    Script raw(int... bytes) {
      write(bytes);
      return this;
    }

    /** Runs the session to its end and returns the negotiated version word and the responses. */
    List<Response> serve(BoltAuthenticator authenticator) throws Exception {
      ByteArrayOutputStream answers = new ByteArrayOutputStream();
      try (BoltConnection connection = new BoltConnection(database, authenticator)) {
        connection.serve(new ByteArrayInputStream(requests.toByteArray()), answers);
      }
      byte[] bytes = answers.toByteArray();
      List<Response> responses = new ArrayList<>();
      int version = ((bytes[2] & 0xFF) << 8) | (bytes[3] & 0xFF);
      responses.add(new Response(-1, (long) version));
      int at = 4;
      while (at < bytes.length) {
        int start = at;
        int size;
        do {
          size = ((bytes[at] & 0xFF) << 8) | (bytes[at + 1] & 0xFF);
          at += 2 + size;
        } while (size != 0);
        byte[] message = BoltConnection.unchunk(bytes, start, at);
        PackStreamReader.Structure structure =
            (PackStreamReader.Structure) new PackStreamReader(message, message.length).value();
        responses.add(
            new Response(
                structure.tag(), structure.fields().isEmpty() ? null : structure.fields().get(0)));
      }
      return responses;
    }

    List<Response> serve() throws Exception {
      return serve(token -> "secret".equals(token.get("credentials")));
    }
  }

  /** Bolt 5.4, proposed as 5.8 with a range of 8 minors. */
  private static final int V5_RANGE = (8 << 16) | (8 << 8) | 5;

  private static void assertTags(List<Response> responses, int... tags) {
    int[] actual = new int[responses.size() - 1];
    for (int i = 1; i < responses.size(); i++) {
      actual[i - 1] = responses.get(i).tag();
    }
    assertEquals(Arrays.toString(tags), Arrays.toString(actual), responses.toString());
  }

  @Test
  void theHandshakePicksTheNewestCommonVersion() throws Exception {
    assertEquals((long) 0x0405, new Script(V5_RANGE).serve().get(0).field());
    assertEquals((long) 0x0205, new Script((2 << 8) | 5).serve().get(0).field());
    List<Response> refused = new Script((4 << 8) | 4, 3).serve();
    assertEquals(0L, refused.get(0).field());
    assertEquals(1, refused.size());
  }

  @Test
  void pullPagesRecordsAndReportsWhetherMoreFollow() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .logon()
            .run("MATCH (p:Person) RETURN p.ID AS id ORDER BY p.ID LIMIT 5")
            .pull(2)
            .pull(-1)
            .send(0x02)
            .serve();
    assertTags(
        responses, SUCCESS, SUCCESS, SUCCESS, RECORD, RECORD, SUCCESS, RECORD, RECORD, RECORD,
        SUCCESS);
    Map<String, Object> hello = responses.get(1).metadata();
    assertTrue(((String) hello.get("server")).startsWith("Neo4j/5.26.0 compatible"));
    assertTrue(((String) hello.get("server")).contains("Ladybug4j/"));
    assertTrue(((String) hello.get("connection_id")).startsWith("bolt-"));
    assertEquals(List.of("id"), responses.get(3).metadata().get("fields"));
    assertEquals(List.of(1_000_000L), responses.get(4).values());
    assertEquals(true, responses.get(6).metadata().get("has_more"));
    assertEquals(List.of(1_000_004L), responses.get(9).values());
    Map<String, Object> summary = responses.get(10).metadata();
    assertEquals("r", summary.get("type"));
    assertEquals("neo4j", summary.get("db"));
    assertFalse(summary.containsKey("has_more"));
  }

  @Test
  void bolt50AuthenticatesInHello() throws Exception {
    Map<String, Object> hello = new LinkedHashMap<>(BASIC);
    hello.put("user_agent", "test/1");
    List<Response> responses =
        new Script(5).send(0x01, hello).run("RETURN 1 AS one").pull(-1).serve();
    assertEquals((long) 0x0005, responses.get(0).field());
    assertTags(responses, SUCCESS, SUCCESS, RECORD, SUCCESS);
    assertEquals(List.of(1L), responses.get(3).values());
  }

  @Test
  void aFailedLogonEndsTheSession() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .send(0x6A, Map.of("scheme", "basic", "credentials", "wrong"))
            .run("RETURN 1")
            .serve();
    assertTags(responses, SUCCESS, FAILURE);
    assertEquals("Neo.ClientError.Security.Unauthorized", responses.get(2).metadata().get("code"));
  }

  @Test
  void aFailureIgnoresMessagesUntilReset() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .logon()
            .run("MATCH (p:Person RETURN p")
            .pull(-1)
            .send(0x0F)
            .run("MATCH (p:Nope) RETURN p")
            .send(0x0F)
            .run("RETURN 1 / 0 AS x, $missing AS y", Map.of("missing", Map.of("a", 1L)))
            .send(0x0F)
            .run("RETURN CAST(1.5 AS DECIMAL(4, 1)) AS d")
            .send(0x0F)
            .run("RETURN 2 AS two")
            .pull(-1)
            .serve();
    assertTags(
        responses, SUCCESS, SUCCESS, FAILURE, IGNORED, SUCCESS, FAILURE, SUCCESS, FAILURE, SUCCESS,
        FAILURE, SUCCESS, SUCCESS, RECORD, SUCCESS);
    assertEquals("Neo.ClientError.Statement.SyntaxError", responses.get(3).metadata().get("code"));
    assertEquals(
        "Neo.ClientError.Statement.SemanticError", responses.get(6).metadata().get("code"));
    assertEquals(
        "Neo.ClientError.Statement.UnsupportedOperationError",
        responses.get(8).metadata().get("code"));
    assertEquals(
        "Neo.ClientError.Statement.UnsupportedOperationError",
        responses.get(10).metadata().get("code"));
    assertEquals(List.of(2L), responses.get(13).values());
  }

  @Test
  void wideIntegersAreBoltIntegersWhileTheyFit() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .logon()
            .run(
                "UNWIND [1, 2, 3] AS x RETURN sum(x) AS s, CAST(7 AS UINT64) AS u,"
                    + " CAST(-5 AS INT128) AS i, CAST(9 AS UINT128) AS w")
            .pull(-1)
            .run("RETURN CAST(9223372036854775807 AS INT128) + 1 AS big")
            .pull(-1)
            .serve();
    assertTags(responses, SUCCESS, SUCCESS, SUCCESS, RECORD, SUCCESS, SUCCESS, FAILURE);
    assertEquals(List.of(6L, 7L, -5L, 9L), responses.get(4).values());
    assertEquals(
        "Neo.ClientError.Statement.UnsupportedOperationError",
        responses.get(7).metadata().get("code"));
    assertTrue(
        String.valueOf(responses.get(7).metadata().get("message"))
            .contains("column 'big' holds 9223372036854775808"),
        String.valueOf(responses.get(7).metadata()));
  }

  @Test
  void graphValuesBecomeBoltStructures() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .logon()
            .run(
                "MATCH p = (a:Person)-[k:knows]->(b:Person) RETURN a, k, p, a.birthday ORDER BY"
                    + " a.ID, b.ID LIMIT 1")
            .pull(-1)
            .serve();
    assertTags(responses, SUCCESS, SUCCESS, SUCCESS, RECORD, SUCCESS);
    List<Object> row = responses.get(4).values();
    PackStreamReader.Structure node =
        assertInstanceOf(PackStreamReader.Structure.class, row.get(0));
    assertEquals(0x4E, node.tag());
    assertEquals(List.of("Person"), node.fields().get(1));
    @SuppressWarnings("unchecked")
    Map<String, Object> properties = (Map<String, Object>) node.fields().get(2);
    assertInstanceOf(Long.class, properties.get("ID"));
    long legacy = (Long) node.fields().get(0);
    assertEquals((legacy >>> 48) + ":" + (legacy & ((1L << 48) - 1)), node.fields().get(3));

    PackStreamReader.Structure rel = assertInstanceOf(PackStreamReader.Structure.class, row.get(1));
    assertEquals(0x52, rel.tag());
    assertEquals(8, rel.fields().size());
    assertEquals(legacy, rel.fields().get(1));
    assertEquals("knows", rel.fields().get(3));

    PackStreamReader.Structure path =
        assertInstanceOf(PackStreamReader.Structure.class, row.get(2));
    assertEquals(0x50, path.tag());
    assertEquals(2, ((List<?>) path.fields().get(0)).size());
    assertEquals(1, ((List<?>) path.fields().get(1)).size());
    assertEquals(List.of(1L, 1L), path.fields().get(2));
    PackStreamReader.Structure unbound =
        (PackStreamReader.Structure) ((List<?>) path.fields().get(1)).get(0);
    assertEquals(0x72, unbound.tag());

    PackStreamReader.Structure date =
        assertInstanceOf(PackStreamReader.Structure.class, row.get(3));
    assertEquals(0x44, date.tag());
  }

  @Test
  void parametersAndTransactionsWork() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .logon()
            .send(0x11, Map.of())
            .run(
                "MATCH (p:Person) WHERE p.ID IN $ids RETURN p.ID ORDER BY p.ID",
                Map.of("ids", List.of(1_000_003L, 1_000_001L)))
            .pull(-1)
            .send(0x12)
            .send(0x02)
            .serve();
    assertTags(responses, SUCCESS, SUCCESS, SUCCESS, SUCCESS, RECORD, RECORD, SUCCESS, SUCCESS);
    assertEquals(0L, responses.get(4).metadata().get("qid"));
    assertEquals(List.of(1_000_001L), responses.get(5).values());
    assertEquals(List.of(1_000_003L), responses.get(6).values());
  }

  @Test
  void discardEndsAResultAndConnectStatementsAnswerFromTheCatalog() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .logon()
            .run("MATCH (p:Person) RETURN p.ID")
            .send(0x2F, Map.of("n", -1L))
            .run("CALL db.labels();")
            .pull(-1)
            .run("call  dbms.components()")
            .pull(-1)
            .send(0x66, Map.of("address", "example:7687"), List.of(), Map.of())
            .serve();
    List<String> labels = new ArrayList<>();
    for (Response response : responses) {
      if (response.tag() == RECORD && response.values().size() == 1) {
        labels.add((String) response.values().get(0));
      }
    }
    assertTrue(labels.containsAll(List.of("Person", "Comment", "Tagclass")), labels.toString());
    assertEquals("r", responses.get(4).metadata().get("type"));
    Response components = responses.get(responses.size() - 3);
    assertEquals("Ladybug4j", components.values().get(0));
    @SuppressWarnings("unchecked")
    Map<String, Object> table = (Map<String, Object>) responses.getLast().metadata().get("rt");
    assertEquals("neo4j", table.get("db"));
    assertEquals(3, ((List<?>) table.get("servers")).size());
  }

  @Test
  void aMalformedMessageFailsAndClosesTheSession() throws Exception {
    List<Response> responses =
        new Script(V5_RANGE)
            .hello()
            .logon()
            .raw(0x00, 0x01, 0xC7, 0x00, 0x00)
            .run("RETURN 1")
            .serve();
    assertTags(responses, SUCCESS, SUCCESS, FAILURE);
    assertEquals("Neo.ClientError.Request.Invalid", responses.get(3).metadata().get("code"));
  }

  @Test
  void aSessionThatEndsMidResultReleasesIt() throws Exception {
    for (int i = 0; i < 3; i++) {
      List<Response> responses =
          new Script(V5_RANGE)
              .hello()
              .logon()
              .run("MATCH (a:Person), (b:Person) RETURN a.ID, b.ID")
              .pull(1)
              .serve();
      assertTags(responses, SUCCESS, SUCCESS, SUCCESS, RECORD, SUCCESS);
    }
  }
}
