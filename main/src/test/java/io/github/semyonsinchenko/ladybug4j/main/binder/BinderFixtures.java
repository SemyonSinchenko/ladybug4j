package io.github.semyonsinchenko.ladybug4j.main.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatReader;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.storage.CatalogReader;
import io.github.semyonsinchenko.ladybug4j.storage.DatabaseHeader;
import io.github.semyonsinchenko.ladybug4j.storage.PageFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Test access to the binder oracle corpus ({@code fixtures/native-v49/binder/expected.json}) and to
 * the decoded {@code bench-schema-only-db} catalog fixture it binds against. The binder and planner
 * modules may not depend on storage, so their catalog-backed acceptance tests live in {@code
 * :main}.
 */
public final class BinderFixtures {

  /**
   * One native result column: its name, native type ID and, for a decimal, the type text read from
   * the Arrow schema ({@code null} otherwise).
   */
  record Column(String name, int typeId, String type) {
    Column(String name, int typeId) {
      this(name, typeId, null);
    }
  }

  /** One corpus entry with its native outcome. */
  record Entry(
      String id,
      String intent,
      String query,
      String feature,
      String nativeFailure,
      String spanText,
      int spanStart,
      String outcome,
      String phase,
      String message,
      List<Column> columns,
      List<List<String>> rows,
      ParameterValues parameters) {}

  private static final Utf8ConstantPool PARAMETER_STRINGS = new Utf8ConstantPool();

  /** The corpus form {@code {name: {type: value}}} as parameter values; ANY is an untyped null. */
  @SuppressWarnings("unchecked")
  private static ParameterValues parameters(Object recorded) {
    if (recorded == null) {
      return ParameterValues.empty();
    }
    Map<String, BoundValue> values = new LinkedHashMap<>();
    for (Map.Entry<String, Object> entry : ((Map<String, Object>) recorded).entrySet()) {
      Map.Entry<String, Object> typed =
          ((Map<String, Object>) entry.getValue()).entrySet().iterator().next();
      Object value = typed.getValue();
      values.put(
          entry.getKey(),
          switch (typed.getKey()) {
            case "ANY" -> new BoundValue.NullValue();
            case "BOOL" -> new BoundValue.BooleanValue((Boolean) value);
            case "INT64", "INT32", "INT16", "INT8", "UINT64", "UINT32", "UINT16", "UINT8" ->
                // A UINT64 value above the long range is read as a BigInteger; its low 64 bits
                // are the unsigned pattern IntegerValue holds.
                new BoundValue.IntegerValue(
                    LogicalTypeId.valueOf(typed.getKey()), ((Number) value).longValue());
            case "DOUBLE" -> new BoundValue.DoubleValue(((Number) value).doubleValue());
            // The corpus generator admits only values a FLOAT holds exactly.
            case "FLOAT" -> new BoundValue.FloatValue((float) ((Number) value).doubleValue());
            case "DATE" ->
                new BoundValue.DateValue(
                    Math.toIntExact(java.time.LocalDate.parse((String) value).toEpochDay()));
            case "STRING" -> new BoundValue.StringValue(PARAMETER_STRINGS.encode((String) value));
            // A timestamp is its raw count in the type's unit.
            case "TIMESTAMP", "TIMESTAMP_SEC", "TIMESTAMP_MS", "TIMESTAMP_NS", "TIMESTAMP_TZ" ->
                new BoundValue.TimestampValue(
                    LogicalTypeId.valueOf(typed.getKey()), ((Number) value).longValue());
            case "INTERVAL" -> {
              List<Number> fields = (List<Number>) value;
              yield new BoundValue.IntervalValue(
                  fields.get(0).intValue(), fields.get(1).intValue(), fields.get(2).longValue());
            }
            case "INT128" -> {
              java.math.BigInteger wide =
                  value instanceof java.math.BigInteger big
                      ? big
                      : java.math.BigInteger.valueOf(((Number) value).longValue());
              yield new BoundValue.Int128Value(wide.longValue(), wide.shiftRight(64).longValue());
            }
            default -> {
              java.util.regex.Matcher decimal =
                  java.util.regex.Pattern.compile("DECIMAL\\((\\d+), (\\d+)\\)")
                      .matcher(typed.getKey());
              if (!decimal.matches()) {
                throw new IllegalArgumentException("parameter type " + typed.getKey());
              }
              int precision = Integer.parseInt(decimal.group(1));
              int scale = Integer.parseInt(decimal.group(2));
              java.math.BigInteger unscaled =
                  new java.math.BigDecimal((String) value).setScale(scale).unscaledValue();
              yield new BoundValue.DecimalValue(
                  unscaled.longValue(),
                  unscaled.shiftRight(64).longValue(),
                  io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.decimal(
                      precision, scale));
            }
          });
    }
    return ParameterValues.of(values);
  }

  private static CatalogSnapshot benchmarkSnapshot;
  private static CatalogSnapshot intWidthsSnapshot;
  private static CatalogSnapshot floatTypesSnapshot;
  private static CatalogSnapshot exactTypesSnapshot;
  private static CatalogSnapshot temporalTypesSnapshot;
  private static CatalogSnapshot intervalTypesSnapshot;
  private static List<Entry> entries;

  /** The schema of each entry that names one; the others bind against the benchmark schema. */
  private static final Map<String, String> SCHEMAS = new java.util.HashMap<>();

  private BinderFixtures() {}

  public static Path repositoryRoot() {
    String root = System.getProperty("ladybug4j.rootDir");
    return root == null ? Path.of("..").toAbsolutePath().normalize() : Path.of(root);
  }

  /** Parses one query into its single statement. */
  public static Statement parse(String query) {
    List<Statement> statements = Parser.parseQuery(query);
    if (statements.size() != 1) {
      throw new AssertionError("expected one statement: " + query);
    }
    return statements.get(0);
  }

  /** The decoded benchmark schema catalog, rebuilt once from its committed sections. */
  public static synchronized CatalogSnapshot benchmarkSnapshot() {
    if (benchmarkSnapshot == null) {
      benchmarkSnapshot = snapshot("bench-schema-only-db");
    }
    return benchmarkSnapshot;
  }

  /**
   * The catalog an entry binds against: {@code int-widths-schema-only-db} for entries with {@code
   * schema: int-widths}, {@code float-types-schema-only-db} for {@code schema: float-types}, {@code
   * exact-types-schema-only-db} for {@code schema: exact-types}, {@code
   * temporal-types-schema-only-db} for {@code schema: temporal-types}, {@code
   * interval-types-schema-only-db} for {@code schema: interval-types}, else the benchmark schema.
   */
  public static synchronized CatalogSnapshot snapshotFor(Entry entry) {
    entries();
    String schema = SCHEMAS.get(entry.id());
    return switch (schema == null ? "" : schema) {
      case "int-widths" -> intWidthsSnapshot();
      case "float-types" -> floatTypesSnapshot();
      case "exact-types" -> exactTypesSnapshot();
      case "temporal-types" -> temporalTypesSnapshot();
      case "interval-types" -> intervalTypesSnapshot();
      default -> benchmarkSnapshot();
    };
  }

  /**
   * The decoded catalog of {@code int-widths-schema-only-db}: node table {@code T} with a SERIAL
   * primary key {@code s} and one property of every integer type.
   */
  public static synchronized CatalogSnapshot intWidthsSnapshot() {
    if (intWidthsSnapshot == null) {
      @SuppressWarnings("unchecked")
      Map<String, Object> record = (Map<String, Object>) catalogManifest().get("integerWidths");
      @SuppressWarnings("unchecked")
      Map<String, Object> header = (Map<String, Object>) record.get("header");
      intWidthsSnapshot = snapshot(String.valueOf(record.get("database")), header);
    }
    return intWidthsSnapshot;
  }

  /**
   * The decoded catalog of {@code float-types-schema-only-db}: node table {@code T} with a SERIAL
   * primary key {@code id}, {@code FLOAT} {@code f}, {@code DOUBLE} {@code d} and integer
   * properties.
   */
  public static synchronized CatalogSnapshot floatTypesSnapshot() {
    if (floatTypesSnapshot == null) {
      @SuppressWarnings("unchecked")
      Map<String, Object> record = (Map<String, Object>) catalogManifest().get("floatTypes");
      @SuppressWarnings("unchecked")
      Map<String, Object> header = (Map<String, Object>) record.get("header");
      floatTypesSnapshot = snapshot(String.valueOf(record.get("database")), header);
    }
    return floatTypesSnapshot;
  }

  /**
   * The decoded catalog of {@code exact-types-schema-only-db}: node table {@code T} with a SERIAL
   * primary key {@code id} and {@code INT128}, {@code UINT128} and decimal properties of every
   * physical width (change 123).
   */
  public static synchronized CatalogSnapshot exactTypesSnapshot() {
    if (exactTypesSnapshot == null) {
      @SuppressWarnings("unchecked")
      Map<String, Object> record = (Map<String, Object>) catalogManifest().get("exactTypes");
      @SuppressWarnings("unchecked")
      Map<String, Object> header = (Map<String, Object>) record.get("header");
      exactTypesSnapshot = snapshot(String.valueOf(record.get("database")), header);
    }
    return exactTypesSnapshot;
  }

  /**
   * The decoded catalog of {@code interval-types-schema-only-db}: node table {@code T} with a
   * SERIAL primary key {@code id}, {@code INTERVAL} properties at the top level and in nested
   * shapes, {@code DATE}, every timestamp type, {@code INT64} and {@code STRING} (change 144).
   */
  public static synchronized CatalogSnapshot intervalTypesSnapshot() {
    if (intervalTypesSnapshot == null) {
      @SuppressWarnings("unchecked")
      Map<String, Object> record = (Map<String, Object>) catalogManifest().get("intervalTypes");
      @SuppressWarnings("unchecked")
      Map<String, Object> header = (Map<String, Object>) record.get("header");
      intervalTypesSnapshot = snapshot(String.valueOf(record.get("database")), header);
    }
    return intervalTypesSnapshot;
  }

  /**
   * The decoded catalog of {@code temporal-types-schema-only-db}: node table {@code T} with a
   * SERIAL primary key {@code id}, a {@code DATE} property, a property of every timestamp type
   * ({@code s} declared as {@code TIMESTAMP_S}), and {@code INT64} and {@code STRING} properties
   * (change 124).
   */
  public static synchronized CatalogSnapshot temporalTypesSnapshot() {
    if (temporalTypesSnapshot == null) {
      @SuppressWarnings("unchecked")
      Map<String, Object> record = (Map<String, Object>) catalogManifest().get("temporalTypes");
      @SuppressWarnings("unchecked")
      Map<String, Object> header = (Map<String, Object>) record.get("header");
      temporalTypesSnapshot = snapshot(String.valueOf(record.get("database")), header);
    }
    return temporalTypesSnapshot;
  }

  /** A freshly decoded snapshot of one catalog fixture database. */
  @SuppressWarnings("unchecked")
  static CatalogSnapshot snapshot(String name) {
    Map<String, Object> database =
        (Map<String, Object>) ((Map<String, Object>) catalogManifest().get("databases")).get(name);
    return snapshot(name, (Map<String, Object>) database.get("header"));
  }

  /**
   * The decoded catalog of {@code typed-decl-db}: node table {@code T} declaring a property of
   * every parameterized type.
   */
  @SuppressWarnings("unchecked")
  static CatalogSnapshot typedDeclSnapshot() {
    Map<String, Object> record = (Map<String, Object>) catalogManifest().get("parameterizedTypes");
    return snapshot(
        String.valueOf(record.get("database")), (Map<String, Object>) record.get("header"));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> catalogManifest() {
    return (Map<String, Object>)
        MiniJson.parse(
            repositoryRoot().resolve("fixtures/native-v49/catalog/catalog-manifest.json"));
  }

  private static CatalogSnapshot snapshot(String name, Map<String, Object> header) {
    Path fixtures = repositoryRoot().resolve("fixtures/native-v49/catalog");
    try {
      Path file = Files.createTempFile("ladybug4j-binder-" + name, ".lbdb");
      file.toFile().deleteOnExit();
      Files.write(file, rebuild(header, fixtures.resolve(name)));
      try (PageFile pages = PageFile.open(file)) {
        byte[] pageZero;
        try (PageFile.Lease lease = pages.leaseHeaderPage()) {
          pageZero = lease.readPage(0);
        }
        DatabaseHeader decoded =
            DatabaseHeader.decode(FormatReader.over(pageZero, 0, DatabaseHeader.NATIVE_BYTE_WIDTH));
        return CatalogReader.readSnapshot(pages, decoded);
      } finally {
        Files.deleteIfExists(file);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The database file of the catalog manifest: header page plus committed sections. */
  private static byte[] rebuild(Map<String, Object> header, Path sections) throws IOException {
    int catalogStart = number(header, "catalogStart");
    int catalogPages = number(header, "catalogNumPages");
    int metadataStart = number(header, "metadataStart");
    int metadataPages = number(header, "metadataNumPages");
    int dataFilePages = number(header, "dataFileNumPages");
    byte[] file = new byte[dataFilePages * NativeFormat.PAGE_SIZE];
    ByteBuffer out = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN);
    out.put((byte) 'L').put((byte) 'B').put((byte) 'U').put((byte) 'G');
    out.putLong(((Number) header.get("storageVersion")).longValue());
    out.putInt(catalogStart).putInt(catalogPages);
    out.putInt(metadataStart).putInt(metadataPages);
    out.position(28);
    out.put(HexFormat.of().parseHex(String.valueOf(header.get("databaseId"))));
    out.position(44);
    out.put((byte) number(header, "headerFormatVersion"));
    out.putInt(dataFilePages);
    byte[] catalog = Files.readAllBytes(sections.resolve("catalog.bin"));
    byte[] metadata = Files.readAllBytes(sections.resolve("metadata.bin"));
    System.arraycopy(catalog, 0, file, catalogStart * NativeFormat.PAGE_SIZE, catalog.length);
    System.arraycopy(metadata, 0, file, metadataStart * NativeFormat.PAGE_SIZE, metadata.length);
    return file;
  }

  private static int number(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  /** Every corpus entry in corpus order. */
  static synchronized List<Entry> entries() {
    if (entries == null) {
      entries = List.copyOf(readEntries());
    }
    return entries;
  }

  static Entry entry(String id) {
    for (Entry entry : entries()) {
      if (entry.id().equals(id)) {
        return entry;
      }
    }
    throw new AssertionError("no binder corpus entry " + id);
  }

  @SuppressWarnings("unchecked")
  private static List<Entry> readEntries() {
    Map<String, Object> document =
        (Map<String, Object>)
            MiniJson.parse(repositoryRoot().resolve("fixtures/native-v49/binder/expected.json"));
    List<Entry> result = new ArrayList<>();
    for (Object item : (List<Object>) document.get("entries")) {
      Map<String, Object> entry = (Map<String, Object>) item;
      Map<String, Object> oracle = (Map<String, Object>) entry.get("oracle");
      Map<String, Object> span = (Map<String, Object>) entry.get("span");
      if (entry.get("schema") != null) {
        SCHEMAS.put((String) entry.get("id"), (String) entry.get("schema"));
      }
      List<Column> columns = null;
      if (oracle.get("columns") != null) {
        columns = new ArrayList<>();
        for (Object column : (List<Object>) oracle.get("columns")) {
          Map<String, Object> fields = (Map<String, Object>) column;
          columns.add(
              new Column(
                  (String) fields.get("name"),
                  ((Number) fields.get("typeId")).intValue(),
                  (String) fields.get("type")));
        }
      }
      List<List<String>> rows = null;
      if (oracle.get("rows") != null) {
        rows = new ArrayList<>();
        for (Object row : (List<Object>) oracle.get("rows")) {
          List<String> values = new ArrayList<>();
          for (Object value : (List<Object>) row) {
            values.add((String) value);
          }
          rows.add(values);
        }
      }
      result.add(
          new Entry(
              (String) entry.get("id"),
              (String) entry.get("intent"),
              (String) entry.get("query"),
              (String) entry.get("feature"),
              (String) entry.get("nativeFailure"),
              span == null ? null : (String) span.get("text"),
              span == null ? -1 : ((Number) span.get("startOffset")).intValue(),
              (String) oracle.get("outcome"),
              (String) oracle.get("phase"),
              (String) oracle.get("message"),
              columns,
              rows,
              parameters(entry.get("parameters"))));
    }
    return result;
  }

  /**
   * A minimal JSON reader (objects, arrays, strings, numbers, booleans, null) for the fixture
   * record; no JSON library is pinned.
   */
  public static final class MiniJson {

    private final String text;
    private int position;

    private MiniJson(String text) {
      this.text = text;
    }

    public static Object parse(Path path) {
      try {
        return parse(Files.readString(path));
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    static Object parse(String text) {
      MiniJson reader = new MiniJson(text);
      Object value = reader.value();
      reader.skipWhitespace();
      if (reader.position != reader.text.length()) {
        throw new IllegalArgumentException("trailing JSON content");
      }
      return value;
    }

    private Object value() {
      skipWhitespace();
      char c = text.charAt(position);
      return switch (c) {
        case '{' -> object();
        case '[' -> array();
        case '"' -> string();
        case 't' -> literal("true", Boolean.TRUE);
        case 'f' -> literal("false", Boolean.FALSE);
        case 'n' -> literal("null", null);
        default -> number();
      };
    }

    private Map<String, Object> object() {
      Map<String, Object> result = new LinkedHashMap<>();
      position++;
      skipWhitespace();
      if (text.charAt(position) == '}') {
        position++;
        return result;
      }
      while (true) {
        skipWhitespace();
        String key = string();
        skipWhitespace();
        expect(':');
        result.put(key, value());
        skipWhitespace();
        if (text.charAt(position++) == '}') {
          return result;
        }
      }
    }

    private List<Object> array() {
      List<Object> result = new ArrayList<>();
      position++;
      skipWhitespace();
      if (text.charAt(position) == ']') {
        position++;
        return result;
      }
      while (true) {
        result.add(value());
        skipWhitespace();
        if (text.charAt(position++) == ']') {
          return result;
        }
      }
    }

    private String string() {
      expect('"');
      StringBuilder result = new StringBuilder();
      while (true) {
        char c = text.charAt(position++);
        if (c == '"') {
          return result.toString();
        }
        if (c != '\\') {
          result.append(c);
          continue;
        }
        char escape = text.charAt(position++);
        switch (escape) {
          case '"', '\\', '/' -> result.append(escape);
          case 'b' -> result.append('\b');
          case 'f' -> result.append('\f');
          case 'n' -> result.append('\n');
          case 'r' -> result.append('\r');
          case 't' -> result.append('\t');
          case 'u' -> {
            result.append((char) Integer.parseInt(text.substring(position, position + 4), 16));
            position += 4;
          }
          default -> throw new IllegalArgumentException("bad JSON escape \\" + escape);
        }
      }
    }

    private Number number() {
      int start = position;
      while (position < text.length() && "+-0123456789.eE".indexOf(text.charAt(position)) >= 0) {
        position++;
      }
      String digits = text.substring(start, position);
      if (digits.contains(".") || digits.contains("e") || digits.contains("E")) {
        return Double.parseDouble(digits);
      }
      java.math.BigInteger value = new java.math.BigInteger(digits);
      return value.bitLength() < 64 ? (Number) value.longValue() : value;
    }

    private Object literal(String word, Object value) {
      if (!text.startsWith(word, position)) {
        throw new IllegalArgumentException("bad JSON literal at " + position);
      }
      position += word.length();
      return value;
    }

    private void expect(char c) {
      if (text.charAt(position++) != c) {
        throw new IllegalArgumentException("expected '" + c + "' at " + (position - 1));
      }
    }

    private void skipWhitespace() {
      while (position < text.length() && Character.isWhitespace(text.charAt(position))) {
        position++;
      }
    }
  }
}
