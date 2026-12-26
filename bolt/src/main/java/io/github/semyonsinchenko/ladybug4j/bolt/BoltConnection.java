package io.github.semyonsinchenko.ladybug4j.bolt;

import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.api.Connection;
import io.github.semyonsinchenko.ladybug4j.api.Database;
import io.github.semyonsinchenko.ladybug4j.api.PreparedStatement;
import io.github.semyonsinchenko.ladybug4j.api.QueryParameters;
import io.github.semyonsinchenko.ladybug4j.api.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.Launcher;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One client's Bolt 5.0-5.4 session over streams the host provides (a socket, a TLS socket, or a
 * test pipe): the version handshake, authentication through a {@link BoltAuthenticator}, and the
 * messages {@code HELLO}, {@code LOGON}, {@code LOGOFF}, {@code TELEMETRY}, {@code RUN}, {@code
 * PULL}, {@code DISCARD}, {@code BEGIN}, {@code COMMIT}, {@code ROLLBACK}, {@code RESET}, {@code
 * ROUTE} and {@code GOODBYE}. Queries are read-only; transactions only group statements.
 *
 * <p>{@code RUN} answers once the statement is prepared and started, before its first record;
 * {@code PULL} sends whole records from the {@code bolt} format's units and answers {@code
 * has_more: false} only when the end is known without waiting, so a later {@code PULL} may answer
 * with no records. Failures map to Neo4j status codes ({@link BoltErrors}); after one, every
 * message but {@code RESET} and {@code GOODBYE} is {@code IGNORED}.
 *
 * <p>The database must have {@link BoltResultFormat} registered. Threading: {@link #serve} runs on
 * one thread; {@link #interrupt()} and {@link #close()} may come from any other, for example when
 * the host sees the client disconnect or a {@code RESET} arrive while a {@code PULL} waits.
 * Ownership: the session's connection, open result and unit in hand are closed when {@link #serve}
 * returns or throws, and by {@link #close()}.
 */
public final class BoltConnection implements AutoCloseable {

  /** The four bytes a Bolt client sends first. */
  static final int MAGIC = 0x6060_B017;

  /** The newest minor version of Bolt 5 this session speaks. */
  static final int MAX_MINOR = 4;

  /** The largest client message accepted, so a hostile length cannot exhaust memory. */
  static final int MAX_MESSAGE_BYTES = 16 * 1024 * 1024;

  /**
   * The {@code HELLO} server agent before the build version. The official Java driver refuses a
   * server whose agent does not start with {@code Neo4j/}; other Bolt servers (Memgraph) announce
   * themselves the same way. 5.26 is the Neo4j release line whose drivers speak Bolt 5.4.
   */
  static final String SERVER_AGENT_PREFIX =
      "Neo4j/5.26.0 compatible graph database server - Ladybug4j/";

  private static final AtomicLong CONNECTION_IDS = new AtomicLong();

  private static final int HELLO = 0x01;
  private static final int GOODBYE = 0x02;
  private static final int RESET = 0x0F;
  private static final int RUN = 0x10;
  private static final int BEGIN = 0x11;
  private static final int COMMIT = 0x12;
  private static final int ROLLBACK = 0x13;
  private static final int DISCARD = 0x2F;
  private static final int PULL = 0x3F;
  private static final int TELEMETRY = 0x54;
  private static final int ROUTE = 0x66;
  private static final int LOGON = 0x6A;
  private static final int LOGOFF = 0x6B;
  private static final int SUCCESS = 0x70;
  private static final int IGNORED = 0x7E;
  private static final int FAILURE = 0x7F;

  private enum State {
    NEGOTIATION,
    AUTHENTICATION,
    READY,
    STREAMING,
    TX_READY,
    TX_STREAMING,
    FAILED,
    DEFUNCT
  }

  private final Connection connection;
  private final BoltAuthenticator authenticator;
  private final String connectionId = "bolt-" + CONNECTION_IDS.incrementAndGet();
  private final PackStreamWriter out = new PackStreamWriter(4096);
  private State state = State.NEGOTIATION;
  private int minor;
  private boolean inTransaction;
  private long nextQueryId;
  private volatile Open open;
  private volatile boolean closed;

  /** The rows of the last {@code RUN}: an engine result or a precomputed answer. */
  private static final class Open {
    final QueryResult result;
    final List<List<Object>> answer;
    final long queryId;
    final long started = System.nanoTime();
    BoltRecordUnit unit;
    int nextRecord;
    int nextAnswer;

    Open(QueryResult result, List<List<Object>> answer, long queryId) {
      this.result = result;
      this.answer = answer;
      this.queryId = queryId;
    }

    void close() {
      if (unit != null) {
        unit.close();
        unit = null;
      }
      if (result != null) {
        result.close();
      }
    }
  }

  /**
   * A session on {@code database}, whose options must register {@link BoltResultFormat}.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.api.ClientException {@code
   *     LBJ-client-invalid-argument} when the database has no {@code bolt} format
   */
  public BoltConnection(Database database, BoltAuthenticator authenticator) {
    this.authenticator = authenticator;
    this.connection = database.connect();
    try {
      connection.setResultFormat(BoltResultFormat.NAME);
    } catch (RuntimeException failure) {
      connection.close();
      throw failure;
    }
  }

  /**
   * Runs the session until the client says {@code GOODBYE}, closes its side, or breaks the
   * protocol, then closes everything the session holds. Neither stream is closed: they are the
   * host's.
   *
   * @throws IOException when reading or writing fails; the session is closed first
   */
  public void serve(InputStream in, OutputStream output) throws IOException {
    try {
      if (!handshake(in, output)) {
        return;
      }
      while (state != State.DEFUNCT && !closed) {
        byte[] message;
        try {
          message = readMessage(in);
        } catch (EOFException clientGone) {
          return;
        } catch (BoltProtocolException oversized) {
          protocolViolation(output, oversized.getMessage());
          output.flush();
          return;
        }
        if (message == null) {
          return;
        }
        handle(message, output);
        output.flush();
      }
    } finally {
      close();
    }
  }

  /**
   * Cancels the running statement, if any, without waiting: a {@code PULL} waiting for records ends
   * with a {@code Neo.ClientError.Transaction.Terminated} failure. Callable from any thread.
   */
  public void interrupt() {
    connection.interrupt();
    Open current = open;
    if (current != null && current.result != null) {
      current.result.cancel();
    }
  }

  /** Cancels and releases the open result, its unit in hand and the connection; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    interrupt();
    Open current = open;
    open = null;
    try {
      if (current != null) {
        current.close();
      }
    } finally {
      connection.close();
    }
  }

  private boolean handshake(InputStream in, OutputStream output) throws IOException {
    byte[] header = in.readNBytes(20);
    if (header.length < 20 || readInt(header, 0) != MAGIC) {
      state = State.DEFUNCT;
      return false;
    }
    int chosen = 0;
    for (int slot = 0; slot < 4 && chosen == 0; slot++) {
      int proposal = readInt(header, 4 + 4 * slot);
      int major = proposal & 0xFF;
      int proposedMinor = (proposal >>> 8) & 0xFF;
      int range = (proposal >>> 16) & 0xFF;
      if (major == 5) {
        int pick = Math.min(proposedMinor, MAX_MINOR);
        if (pick >= proposedMinor - range) {
          chosen = (pick << 8) | 5;
          minor = pick;
        }
      }
    }
    output.write(new byte[] {0, 0, (byte) (chosen >>> 8), (byte) chosen});
    output.flush();
    if (chosen == 0) {
      state = State.DEFUNCT;
      return false;
    }
    return true;
  }

  private void handle(byte[] message, OutputStream output) throws IOException {
    PackStreamReader reader = new PackStreamReader(message, message.length);
    PackStreamReader.Structure request;
    try {
      if (!(reader.value() instanceof PackStreamReader.Structure structure) || !reader.atEnd()) {
        throw new BoltProtocolException("a Bolt message is not one structure");
      }
      request = structure;
    } catch (BoltProtocolException malformed) {
      protocolViolation(output, malformed.getMessage());
      return;
    }
    int tag = request.tag();
    if (tag == GOODBYE) {
      state = State.DEFUNCT;
      return;
    }
    if (tag == RESET) {
      closeOpen(true);
      inTransaction = false;
      if (state != State.NEGOTIATION && state != State.AUTHENTICATION) {
        state = State.READY;
      }
      success(output, Map.of());
      return;
    }
    if (state == State.FAILED) {
      ignored(output);
      return;
    }
    try {
      dispatch(tag, request.fields(), output);
    } catch (BoltProtocolException violation) {
      protocolViolation(output, violation.getMessage());
    } catch (BoltFailure refused) {
      fail(output, refused.code(), refused.getMessage());
    } catch (ClientException engine) {
      fail(output, BoltErrors.code(engine), engine.getMessage());
    }
  }

  private void dispatch(int tag, List<Object> fields, OutputStream output) throws IOException {
    switch (tag) {
      case HELLO -> hello(fields, output);
      case LOGON -> logon(fields, output);
      case LOGOFF -> {
        requireState(State.READY);
        state = State.AUTHENTICATION;
        success(output, Map.of());
      }
      case TELEMETRY -> {
        requireReady();
        success(output, Map.of());
      }
      case RUN -> run(fields, output);
      case PULL -> pull(fields, output);
      case DISCARD -> discard(fields, output);
      case BEGIN -> {
        requireState(State.READY);
        inTransaction = true;
        state = State.TX_READY;
        success(output, Map.of());
      }
      case COMMIT, ROLLBACK -> {
        requireState(State.TX_READY);
        inTransaction = false;
        state = State.READY;
        success(output, Map.of());
      }
      case ROUTE -> route(fields, output);
      default -> throw new BoltProtocolException("unknown message 0x" + Integer.toHexString(tag));
    }
  }

  private void hello(List<Object> fields, OutputStream output) throws IOException {
    if (state != State.NEGOTIATION) {
      throw new BoltProtocolException("HELLO after the session started");
    }
    Map<String, Object> extra = map(fields, 0);
    if (minor == 0) {
      // Bolt 5.0 carries the credentials in HELLO.
      authenticate(extra);
      state = State.READY;
    } else {
      state = State.AUTHENTICATION;
    }
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("server", SERVER_AGENT_PREFIX + Launcher.version());
    metadata.put("connection_id", connectionId);
    metadata.put("hints", Map.of());
    success(output, metadata);
  }

  private void logon(List<Object> fields, OutputStream output) throws IOException {
    if (minor == 0) {
      throw new BoltProtocolException("LOGON needs Bolt 5.1");
    }
    requireState(State.AUTHENTICATION);
    authenticate(map(fields, 0));
    state = State.READY;
    success(output, Map.of());
  }

  private void authenticate(Map<String, Object> token) {
    if (!authenticator.authenticate(token)) {
      state = State.DEFUNCT;
      throw new BoltFailure(BoltErrors.UNAUTHORIZED, "authentication failed");
    }
  }

  private void run(List<Object> fields, OutputStream output) throws IOException {
    requireReady();
    if (fields.size() < 2 || !(fields.get(0) instanceof String query)) {
      throw new BoltProtocolException("RUN needs a query and parameters");
    }
    Map<String, Object> parameters = map(fields, 1);
    closeOpen(true);
    long started = System.nanoTime();
    long queryId = inTransaction ? nextQueryId++ : -1;
    List<String> names = new ArrayList<>();
    BoltProcedures.Answer answer = BoltProcedures.answer(query, connection, Launcher.version());
    if (answer != null) {
      names.addAll(answer.fields());
      open = new Open(null, answer.rows(), queryId);
    } else {
      QueryParameters values = BoltParameters.of(parameters);
      PreparedStatement statement = connection.prepare(query, values);
      QueryResult result = connection.start(statement, values);
      for (int c = 0; c < result.columnCount(); c++) {
        names.add(result.columnName(c));
      }
      open = new Open(result, null, queryId);
    }
    state = inTransaction ? State.TX_STREAMING : State.STREAMING;
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("fields", names);
    metadata.put("t_first", (System.nanoTime() - started) / 1_000_000);
    if (inTransaction) {
      metadata.put("qid", queryId);
    }
    success(output, metadata);
  }

  private void pull(List<Object> fields, OutputStream output) throws IOException {
    Open current = requireOpen(fields);
    long limit = count(fields);
    long sent = 0;
    try {
      while (limit < 0 || sent < limit) {
        if (!nextRecord(current, output)) {
          finish(current, output);
          return;
        }
        sent++;
      }
      if (hasMore(current)) {
        success(output, Map.of("has_more", true));
      } else {
        finish(current, output);
      }
    } catch (ClientException failure) {
      closeOpen(false);
      throw failure;
    }
  }

  private void discard(List<Object> fields, OutputStream output) throws IOException {
    Open current = requireOpen(fields);
    long limit = count(fields);
    if (limit < 0) {
      finish(current, output);
      return;
    }
    try {
      for (long skipped = 0; skipped < limit; skipped++) {
        if (!skipRecord(current)) {
          finish(current, output);
          return;
        }
      }
      if (hasMore(current)) {
        success(output, Map.of("has_more", true));
      } else {
        finish(current, output);
      }
    } catch (ClientException failure) {
      closeOpen(false);
      throw failure;
    }
  }

  /** Sends the next record; {@code false} at the end of the rows. */
  private boolean nextRecord(Open current, OutputStream output) throws IOException {
    if (current.answer != null) {
      if (current.nextAnswer == current.answer.size()) {
        return false;
      }
      out.reset();
      out.structHeader(1, 0x71);
      out.value(current.answer.get(current.nextAnswer++));
      writeChunked(output, out.buffer(), 0, out.length());
      return true;
    }
    if (!unitInHand(current)) {
      return false;
    }
    BoltRecordUnit unit = current.unit;
    // The unit's records are framed already: send every record this pull still wants at once.
    int record = current.nextRecord++;
    output.write(unit.bytes(), unit.start(record), unit.end(record) - unit.start(record));
    return true;
  }

  private boolean skipRecord(Open current) {
    if (current.answer != null) {
      if (current.nextAnswer == current.answer.size()) {
        return false;
      }
      current.nextAnswer++;
      return true;
    }
    if (!unitInHand(current)) {
      return false;
    }
    current.nextRecord++;
    return true;
  }

  /** Whether a unit with an unsent record is in hand, taking the next unit when needed. */
  private boolean unitInHand(Open current) {
    while (current.unit == null || current.nextRecord == current.unit.rowCount()) {
      if (current.unit != null) {
        current.unit.close();
        current.unit = null;
      }
      BoltRecordUnit next = (BoltRecordUnit) current.result.nextUnit();
      if (next == null) {
        return false;
      }
      current.unit = next;
      current.nextRecord = 0;
    }
    return true;
  }

  /** Whether more records may follow, answered without waiting for production. */
  private static boolean hasMore(Open current) {
    if (current.answer != null) {
      return current.nextAnswer < current.answer.size();
    }
    if (current.unit != null && current.nextRecord < current.unit.rowCount()) {
      return true;
    }
    return !current.result.isExhausted();
  }

  private void finish(Open current, OutputStream output) throws IOException {
    long elapsed = (System.nanoTime() - current.started) / 1_000_000;
    closeOpen(false);
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("type", "r");
    metadata.put("t_last", elapsed);
    metadata.put("db", BoltProcedures.DATABASE);
    success(output, metadata);
  }

  private void route(List<Object> fields, OutputStream output) throws IOException {
    requireState(State.READY);
    Map<String, Object> routing = map(fields, 0);
    String address = routing.get("address") instanceof String given ? given : "localhost:7687";
    List<Object> servers = new ArrayList<>();
    for (String role : List.of("ROUTE", "READ", "WRITE")) {
      servers.add(Map.of("addresses", List.of(address), "role", role));
    }
    Map<String, Object> table = new LinkedHashMap<>();
    table.put("ttl", 300L);
    table.put("db", BoltProcedures.DATABASE);
    table.put("servers", servers);
    success(output, Map.of("rt", table));
  }

  private Open requireOpen(List<Object> fields) {
    if (state != State.STREAMING && state != State.TX_STREAMING) {
      throw new BoltProtocolException("no open result to pull from");
    }
    map(fields, 0);
    Open current = open;
    if (current == null) {
      throw new BoltProtocolException("no open result to pull from");
    }
    return current;
  }

  private static long count(List<Object> fields) {
    Object n = map(fields, 0).get("n");
    if (!(n instanceof Long value) || value == 0 || value < -1) {
      throw new BoltProtocolException("PULL and DISCARD need n > 0 or n = -1");
    }
    return value;
  }

  private void requireReady() {
    if (state != State.READY && state != State.TX_READY) {
      throw new BoltProtocolException("the session is not ready for a query (" + state + ")");
    }
  }

  private void requireState(State required) {
    if (state != required) {
      throw new BoltProtocolException("the message needs state " + required + ", not " + state);
    }
  }

  /** Closes the open result; {@code cancel} stops a running query first. */
  private void closeOpen(boolean cancel) {
    Open current = open;
    open = null;
    if (current != null) {
      if (cancel && current.result != null) {
        current.result.cancel();
      }
      current.close();
    }
    if (state == State.STREAMING) {
      state = State.READY;
    } else if (state == State.TX_STREAMING) {
      state = State.TX_READY;
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(List<Object> fields, int index) {
    if (fields.size() <= index || !(fields.get(index) instanceof Map<?, ?> value)) {
      throw new BoltProtocolException("message field " + index + " is not a dictionary");
    }
    return (Map<String, Object>) value;
  }

  private void success(OutputStream output, Map<String, Object> metadata) throws IOException {
    out.reset();
    out.structHeader(1, SUCCESS);
    out.value(metadata);
    writeChunked(output, out.buffer(), 0, out.length());
  }

  private void ignored(OutputStream output) throws IOException {
    out.reset();
    out.structHeader(0, IGNORED);
    writeChunked(output, out.buffer(), 0, out.length());
  }

  private void fail(OutputStream output, String code, String message) throws IOException {
    closeOpen(true);
    inTransaction = false;
    if (state != State.DEFUNCT) {
      state = State.FAILED;
    }
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("code", code);
    metadata.put("message", message == null ? "" : message);
    out.reset();
    out.structHeader(1, FAILURE);
    out.value(metadata);
    writeChunked(output, out.buffer(), 0, out.length());
  }

  private void protocolViolation(OutputStream output, String message) throws IOException {
    fail(output, BoltErrors.INVALID_REQUEST, message);
    state = State.DEFUNCT;
  }

  /** One message, its chunks joined; {@code null} when the client closed between messages. */
  private static byte[] readMessage(InputStream in) throws IOException {
    PackStreamWriter message = new PackStreamWriter(256);
    while (true) {
      int high = in.read();
      if (high < 0 && message.length() == 0) {
        return null;
      }
      int low = in.read();
      if (high < 0 || low < 0) {
        throw new EOFException("the client closed inside a message");
      }
      int size = (high << 8) | low;
      if (size == 0) {
        if (message.length() == 0) {
          continue; // a NOOP keep-alive between messages
        }
        return java.util.Arrays.copyOf(message.buffer(), message.length());
      }
      if (message.length() + size > MAX_MESSAGE_BYTES) {
        throw new BoltProtocolException("a message beyond " + MAX_MESSAGE_BYTES + " bytes");
      }
      byte[] chunk = in.readNBytes(size);
      if (chunk.length < size) {
        throw new EOFException("the client closed inside a chunk");
      }
      message.rawBytes(chunk, 0, size);
    }
  }

  /** Writes {@code bytes[from, to)} as one message: chunks of at most 65,535 bytes and an end. */
  static void writeChunked(OutputStream output, byte[] bytes, int from, int to) throws IOException {
    for (int at = from; at < to; ) {
      int size = Math.min(0xFFFF, to - at);
      output.write(size >>> 8);
      output.write(size);
      output.write(bytes, at, size);
      at += size;
    }
    output.write(0);
    output.write(0);
  }

  /** The message bytes of one framed message {@code framed[start, end)}, its chunks joined. */
  static byte[] unchunk(byte[] framed, int start, int end) {
    PackStreamWriter message = new PackStreamWriter(end - start);
    int at = start;
    while (at < end) {
      int size = ((framed[at] & 0xFF) << 8) | (framed[at + 1] & 0xFF);
      at += 2;
      if (size == 0) {
        break;
      }
      message.rawBytes(framed, at, at + size);
      at += size;
    }
    return java.util.Arrays.copyOf(message.buffer(), message.length());
  }

  private static int readInt(byte[] bytes, int at) {
    return ((bytes[at] & 0xFF) << 24)
        | ((bytes[at + 1] & 0xFF) << 16)
        | ((bytes[at + 2] & 0xFF) << 8)
        | (bytes[at + 3] & 0xFF);
  }
}
