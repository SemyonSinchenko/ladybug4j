package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction.Table;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.TableFunctions;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The rows of native {@code v0.22.1}'s catalog table functions: each function reads the catalog
 * snapshot and its constant arguments, so its whole table is computed at binding. Rows are in
 * catalog ID order. A table function this engine does not implement fails with {@code
 * LBJ-function-table-functions}. {@link CatalogTableFunction} calls it.
 *
 * <p>Lifetime: one call.
 */
final class TableFunctionBinder {

  /** The {@code database name} of every table and sequence: native's default graph. */
  private static final String DATABASE_NAME = "main(graph)";

  /** Native {@code show_official_extensions}' fixed list. */
  private static final String[][] OFFICIAL_EXTENSIONS = {
    {"ADBC", "Adds support for reading from ADBC data sources"},
    {"ALGO", "Adds support for graph algorithms"},
    {"AZURE", "Adds support for reading from azure blob storage"},
    {"DELTA", "Adds support for reading from delta tables"},
    {"DUCKDB", "Adds support for reading from duckdb tables"},
    {"FTS", "Adds support for full-text search indexes"},
    {"HTTPFS", "Adds support for reading and writing files over a HTTP(S)/S3 filesystem"},
    {"ICEBERG", "Adds support for reading from iceberg tables"},
    {"JSON", "Adds support for JSON operations"},
    {"LLM", "Adds support for LLM operations"},
    {"NEO4J", "Adds support for migrating nodes and rels from neo4j to lbug"},
    {"POSTGRES", "Adds support for reading from POSTGRES tables"},
    {"SQLITE", "Adds support for reading from SQLITE tables"},
    {"UNITY_CATALOG", "Adds support for scanning delta tables registered in unity catalog"},
    {"VECTOR", "Adds support for vector indexes"},
  };

  private static final LogicalType STRING = LogicalType.STRING;
  private static final LogicalType BOOL = LogicalType.BOOL;
  private static final LogicalType INT32 = LogicalType.of(LogicalTypeId.INT32);
  private static final LogicalType INT64 = LogicalType.of(LogicalTypeId.INT64);
  private static final LogicalType UINT64 = LogicalType.of(LogicalTypeId.UINT64);

  private final BindingState state;

  TableFunctionBinder(BindingState state) {
    this.state = state;
  }

  /**
   * The table of {@code name} (upper-cased) over the bound {@code arguments}; {@code typedName} is
   * the name as written, which native's messages repeat.
   */
  Table bind(String name, String typedName, List<BoundExpression> arguments, SourceSpan span) {
    return switch (name) {
      case "SHOW_TABLES" -> {
        arity(typedName, arguments, 0, span);
        yield showTables();
      }
      case "TABLE_INFO" -> {
        arity(typedName, arguments, 1, span);
        yield tableInfo(table(text(arguments.get(0)), span));
      }
      case "SHOW_CONNECTION" -> {
        arity(typedName, arguments, 1, span);
        yield showConnection(table(text(arguments.get(0)), span), span);
      }
      case "SHOW_SEQUENCES" -> {
        arity(typedName, arguments, 0, span);
        yield showSequences();
      }
      case "SHOW_MACROS" -> {
        arity(typedName, arguments, 0, span);
        yield showMacros();
      }
      case "SHOW_INDEXES" -> {
        arity(typedName, arguments, 0, span);
        yield showIndexes();
      }
      case "DB_VERSION" -> {
        arity(typedName, arguments, 0, span);
        yield table(List.of("version"), List.of(STRING), List.of(List.of(text("0.22.1"))));
      }
      case "STORAGE_VERSION" -> {
        arity(typedName, arguments, 0, span);
        yield table(
            List.of("version"),
            List.of(UINT64),
            List.of(List.of(new BoundValue.IntegerValue(LogicalTypeId.UINT64, 49))));
      }
      case "SHOW_OFFICIAL_EXTENSIONS" -> {
        arity(typedName, arguments, 0, span);
        List<List<BoundValue>> rows = new ArrayList<>();
        for (String[] extension : OFFICIAL_EXTENSIONS) {
          rows.add(List.of(text(extension[0]), text(extension[1])));
        }
        yield table(List.of("name", "description"), List.of(STRING, STRING), rows);
      }
      case "SHOW_ATTACHED_DATABASES" -> {
        arity(typedName, arguments, 0, span);
        yield table(List.of("name", "database type"), List.of(STRING, STRING), List.of());
      }
      case "SHOW_WARNINGS" -> {
        arity(typedName, arguments, 0, span);
        yield table(
            List.of("query_id", "message", "file_path", "line_number", "skipped_line_or_record"),
            List.of(UINT64, STRING, STRING, UINT64, STRING),
            List.of());
      }
      case "SHOW_LOADED_EXTENSIONS" -> {
        arity(typedName, arguments, 0, span);
        yield table(
            List.of("extension name", "extension source", "extension path"),
            List.of(STRING, STRING, STRING),
            List.of());
      }
      case "SHOW_PROJECTED_GRAPHS" -> {
        arity(typedName, arguments, 0, span);
        yield table(List.of("name", "type"), List.of(STRING, STRING), List.of());
      }
      default -> throw TableFunctions.reject(name);
    };
  }

  private static Table table(
      List<String> names, List<LogicalType> types, List<List<BoundValue>> rows) {
    return new Table(names, types, rows);
  }

  /**
   * Native's function match for the one-overload table functions: {@code TABLE_INFO} and {@code
   * SHOW_CONNECTION} take a {@code STRING}, the others nothing.
   */
  private static void arity(
      String typedName, List<BoundExpression> arguments, int expected, SourceSpan span) {
    if (arguments.size() == expected) {
      return;
    }
    StringBuilder actual = new StringBuilder();
    if (arguments.isEmpty()) {
      actual.append("()");
    } else {
      actual.append('(');
      for (int i = 0; i < arguments.size(); i++) {
        actual.append(i == 0 ? "" : ",").append(arguments.get(i).type());
      }
      actual.append(')');
    }
    String supported = expected == 0 ? "()" : "(STRING)\n";
    throw new BinderException(
        ExpressionBinder.BINDER
            + "Function "
            + typedName
            + " did not receive correct arguments:\nActual:   "
            + actual
            + "\nExpected: "
            + supported
            + "\n",
        span);
  }

  /**
   * A table-name argument: a string constant, an integer constant as its decimal text, and null as
   * the empty string, as native's implicit cast to {@code STRING} gives them. A parameter is not
   * supported, because the rows are computed at binding.
   */
  private static String text(BoundExpression argument) {
    return switch (constant(argument)) {
      case BoundValue.StringValue string ->
          new String(string.value().copyBytes(), java.nio.charset.StandardCharsets.UTF_8);
      case BoundValue.IntegerValue integer -> Long.toString(integer.value());
      case BoundValue.NullValue _ -> "";
      case BoundValue.BooleanValue _,
          BoundValue.Int128Value _,
          BoundValue.Uint128Value _,
          BoundValue.DecimalValue _,
          BoundValue.DoubleValue _,
          BoundValue.FloatValue _,
          BoundValue.DateValue _,
          BoundValue.TimestampValue _,
          BoundValue.IntervalValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          throw UnsupportedExpressions.reject(
              "table function argument of type " + argument.type() + ": " + argument.render());
    };
  }

  /**
   * The value of a constant argument. A parameter is not supported, because the rows are computed
   * at binding; any other expression fails as native's expression-type validation does.
   */
  static BoundValue constant(BoundExpression argument) {
    if (argument instanceof BoundExpression.ParameterExpression) {
      throw UnsupportedExpressions.reject("table function parameter argument " + argument.render());
    }
    if (!(argument instanceof LiteralExpression literal)) {
      // Native ExpressionUtil::validateExpressionType over LITERAL, PARAMETER and PATTERN.
      throw new BinderException(
          ExpressionBinder.BINDER
              + argument.render()
              + " has type "
              + argument.expressionType()
              + " but LITERAL,PARAMETER,PATTERN was expected.",
          argument.span());
    }
    return literal.value();
  }

  private BoundValue text(String value) {
    return new BoundValue.StringValue(state.constants.encode(value));
  }

  private Catalog catalog() {
    return state.catalog;
  }

  /** The node and rel-group entries of the tables set, in table ID order. */
  private List<CatalogEntry> tables() {
    List<CatalogEntry> tables = new ArrayList<>();
    for (CatalogEntry entry : catalog().tables().entries()) {
      if (entry.payload() instanceof CatalogEntry.NodeTablePayload
          || entry.payload() instanceof CatalogEntry.RelGroupPayload) {
        tables.add(entry);
      }
    }
    tables.sort(Comparator.comparing(CatalogEntry::oid));
    return tables;
  }

  /** Native {@code Catalog::getTableCatalogEntry}: a case-insensitive name lookup. */
  private CatalogEntry table(String name, SourceSpan span) {
    for (CatalogEntry entry : tables()) {
      if (entry.name().equalsIgnoreCase(name)) {
        return entry;
      }
    }
    throw new BinderException(
        ExpressionBinder.CATALOG + name + " does not exist in catalog.", span);
  }

  private CatalogEntry tableById(long id) {
    for (CatalogEntry entry : tables()) {
      if (entry.oid().value() == id) {
        return entry;
      }
    }
    throw new IllegalStateException("rel table references missing node table " + id);
  }

  private Table showTables() {
    List<List<BoundValue>> rows = new ArrayList<>();
    for (CatalogEntry entry : tables()) {
      boolean node = entry.payload() instanceof CatalogEntry.NodeTablePayload;
      String comment =
          node
              ? ((CatalogEntry.NodeTablePayload) entry.payload()).comment()
              : ((CatalogEntry.RelGroupPayload) entry.payload()).comment();
      rows.add(
          List.of(
              new BoundValue.IntegerValue(LogicalTypeId.UINT64, entry.oid().value()),
              text(entry.name()),
              text(node ? "NODE" : "REL"),
              text(DATABASE_NAME),
              text(comment)));
    }
    return table(
        List.of("id", "name", "type", "database name", "comment"),
        List.of(UINT64, STRING, STRING, STRING, STRING),
        rows);
  }

  private Table tableInfo(CatalogEntry entry) {
    boolean node = entry.payload() instanceof CatalogEntry.NodeTablePayload;
    List<List<BoundValue>> rows = new ArrayList<>();
    List<CatalogEntry.PropertyDefinition> definitions =
        new ArrayList<>(entry.payload().properties().definitions());
    definitions.sort(Comparator.comparingInt(CatalogEntry.PropertyDefinition::propertyId));
    for (CatalogEntry.PropertyDefinition definition : definitions) {
      if (!node && definition.name().equals("_ID")) {
        continue;
      }
      BoundValue last =
          node
              ? new BoundValue.BooleanValue(
                  definition
                      .name()
                      .equals(((CatalogEntry.NodeTablePayload) entry.payload()).primaryKeyName()))
              : text(
                  ((CatalogEntry.RelGroupPayload) entry.payload())
                      .storageDirectionName()
                      .toLowerCase(Locale.ROOT));
      rows.add(
          List.of(
              new BoundValue.IntegerValue(LogicalTypeId.INT32, definition.propertyId()),
              text(definition.name()),
              text(definition.type().type().toString()),
              text(
                  definition.defaultExpression() == null
                      ? "NULL"
                      : definition.defaultExpression().toString()),
              last));
    }
    return table(
        List.of(
            "property id",
            "name",
            "type",
            "default expression",
            node ? "primary key" : "storage_direction"),
        List.of(INT32, STRING, STRING, STRING, node ? BOOL : STRING),
        rows);
  }

  private Table showConnection(CatalogEntry entry, SourceSpan span) {
    if (!(entry.payload() instanceof CatalogEntry.RelGroupPayload group)) {
      throw new BinderException(
          ExpressionBinder.BINDER + "Show connection can only be called on a rel table!", span);
    }
    List<List<BoundValue>> rows = new ArrayList<>();
    for (CatalogEntry.RelTableInfo info : group.relTableInfos()) {
      CatalogEntry source = tableById(info.srcTableId());
      CatalogEntry destination = tableById(info.dstTableId());
      rows.add(
          List.of(
              text(source.name()),
              text(destination.name()),
              text(((CatalogEntry.NodeTablePayload) source.payload()).primaryKeyName()),
              text(((CatalogEntry.NodeTablePayload) destination.payload()).primaryKeyName())));
    }
    return table(
        List.of(
            "source table name",
            "destination table name",
            "source table primary key",
            "destination table primary key"),
        List.of(STRING, STRING, STRING, STRING),
        rows);
  }

  private Table showSequences() {
    List<CatalogEntry> sequences = new ArrayList<>(catalog().sequences().entries());
    sequences.sort(Comparator.comparing(CatalogEntry::oid));
    List<List<BoundValue>> rows = new ArrayList<>();
    for (CatalogEntry entry : sequences) {
      CatalogEntry.SequencePayload sequence = (CatalogEntry.SequencePayload) entry.payload();
      rows.add(
          List.of(
              text(entry.name()),
              text(DATABASE_NAME),
              new BoundValue.IntegerValue(LogicalTypeId.INT64, sequence.startValue()),
              new BoundValue.IntegerValue(LogicalTypeId.INT64, sequence.increment()),
              new BoundValue.IntegerValue(LogicalTypeId.INT64, sequence.minValue()),
              new BoundValue.IntegerValue(LogicalTypeId.INT64, sequence.maxValue()),
              new BoundValue.BooleanValue(sequence.cycle())));
    }
    return table(
        List.of(
            "name", "database name", "start value", "increment", "min value", "max value", "cycle"),
        List.of(STRING, STRING, INT64, INT64, INT64, INT64, BOOL),
        rows);
  }

  /** Native {@code ScalarMacroFunction::toCypher}. */
  private Table showMacros() {
    List<CatalogEntry> macros = new ArrayList<>(catalog().macros().entries());
    macros.sort(Comparator.comparing(CatalogEntry::oid));
    List<List<BoundValue>> rows = new ArrayList<>();
    for (CatalogEntry entry : macros) {
      CatalogEntry.MacroPayload macro = (CatalogEntry.MacroPayload) entry.payload();
      List<String> parameters = new ArrayList<>(macro.positionalArguments());
      for (CatalogEntry.MacroPayload.DefaultArgument argument : macro.defaultArguments()) {
        parameters.add(argument.name() + ":=" + argument.expression());
      }
      String definition =
          "CREATE MACRO "
              + quoteIdentifier(entry.name())
              + " ("
              + String.join(",", parameters)
              + ") AS "
              + macro.expression()
              + ";";
      rows.add(List.of(text(entry.name()), text(definition)));
    }
    return table(List.of("name", "definition"), List.of(STRING, STRING), rows);
  }

  /** Native {@code StringUtils::quoteIdentifier}: backquoted, inner backquotes doubled. */
  private static String quoteIdentifier(String name) {
    return "`" + name.replace("`", "``") + "`";
  }

  /**
   * Native {@code show_indexes}: the primary-key hash index of every node table. Other indexes are
   * extension indexes whose definitions are not decoded.
   */
  private Table showIndexes() {
    if (catalog().indexes().entryCount() > 0) {
      throw TableFunctions.reject("SHOW_INDEXES over a catalog with secondary indexes");
    }
    List<List<BoundValue>> rows = new ArrayList<>();
    for (CatalogEntry entry : tables()) {
      if (entry.payload() instanceof CatalogEntry.NodeTablePayload node) {
        rows.add(
            List.of(
                text(entry.name()),
                text("_PK"),
                text("HASH"),
                new BoundValue.StringListValue(
                    List.of(state.constants.encode(node.primaryKeyName()))),
                new BoundValue.BooleanValue(true),
                text("")));
      }
    }
    return table(
        List.of(
            "table_name",
            "index_name",
            "index_type",
            "property_names",
            "extension_loaded",
            "index_definition"),
        List.of(STRING, STRING, STRING, LogicalType.list(STRING), BOOL, STRING),
        rows);
  }
}
