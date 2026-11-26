package io.github.semyonsinchenko.ladybug4j.catalog.testing;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.Multiplicity;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.StoredDirections;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.StructField;
import java.util.List;

/**
 * The shared test schemas, built in code in the DDL order of the native schema-only catalog
 * fixtures that binder, planner and optimizer tests bound against before (change 146). The storage
 * in-memory conformance test checks each against its native catalog, so table, property and column
 * IDs, which bound expressions and unique names carry, match native.
 */
public final class TestSchemas {

  private TestSchemas() {}

  /**
   * The benchmark schema of {@code bench-schema-only-db} ({@code
   * tools/generate-catalog-fixtures.py}): eight node tables and 23 relationship tables stored in
   * both directions.
   */
  public static CatalogSnapshot benchmark() {
    TestCatalog schema = new TestCatalog();
    schema
        .node(
            "Comment",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("creationDate", LogicalTypeId.TIMESTAMP),
            property("locationIP", LogicalTypeId.STRING),
            property("browserUsed", LogicalTypeId.STRING),
            property("content", LogicalTypeId.STRING),
            property("length", LogicalTypeId.INT64))
        .node(
            "Forum",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("title", LogicalTypeId.STRING),
            property("creationDate", LogicalTypeId.TIMESTAMP))
        .node(
            "Organisation",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("type", LogicalTypeId.STRING),
            property("name", LogicalTypeId.STRING),
            property("url", LogicalTypeId.STRING))
        .node(
            "Person",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("firstName", LogicalTypeId.STRING),
            property("lastName", LogicalTypeId.STRING),
            property("gender", LogicalTypeId.STRING),
            property("birthday", LogicalTypeId.DATE),
            property("creationDate", LogicalTypeId.TIMESTAMP),
            property("locationIP", LogicalTypeId.STRING),
            property("browserUsed", LogicalTypeId.STRING))
        .node(
            "Place",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("name", LogicalTypeId.STRING),
            property("url", LogicalTypeId.STRING),
            property("type", LogicalTypeId.STRING))
        .node(
            "Post",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("imageFile", LogicalTypeId.STRING),
            property("creationDate", LogicalTypeId.TIMESTAMP),
            property("locationIP", LogicalTypeId.STRING),
            property("browserUsed", LogicalTypeId.STRING),
            property("language", LogicalTypeId.STRING),
            property("content", LogicalTypeId.STRING),
            property("length", LogicalTypeId.INT64))
        .node(
            "Tag",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("name", LogicalTypeId.STRING),
            property("url", LogicalTypeId.STRING))
        .node(
            "Tagclass",
            "ID",
            property("ID", LogicalTypeId.INT64),
            property("name", LogicalTypeId.STRING),
            property("url", LogicalTypeId.STRING));
    rel(schema, "containerOf", "Forum", "Post", Multiplicity.ONE, Multiplicity.MANY);
    rel(schema, "commentHasCreator", "Comment", "Person", Multiplicity.MANY, Multiplicity.ONE);
    rel(schema, "postHasCreator", "Post", "Person", Multiplicity.MANY, Multiplicity.ONE);
    schema.rel("hasInterest", "Person", "Tag");
    schema.rel("hasMember", "Forum", "Person", property("joinDate", LogicalTypeId.TIMESTAMP));
    rel(schema, "hasModerator", "Forum", "Person", Multiplicity.MANY, Multiplicity.ONE);
    schema.rel("commentHasTag", "Comment", "Tag");
    schema.rel("forumHasTag", "Forum", "Tag");
    schema.rel("postHasTag", "Post", "Tag");
    rel(schema, "hasType", "Tag", "Tagclass", Multiplicity.MANY, Multiplicity.ONE);
    rel(schema, "commentIsLocatedIn", "Comment", "Place", Multiplicity.MANY, Multiplicity.ONE);
    rel(
        schema,
        "organisationIsLocatedIn",
        "Organisation",
        "Place",
        Multiplicity.MANY,
        Multiplicity.ONE);
    rel(schema, "personIsLocatedIn", "Person", "Place", Multiplicity.MANY, Multiplicity.ONE);
    rel(schema, "postIsLocatedIn", "Post", "Place", Multiplicity.MANY, Multiplicity.ONE);
    rel(schema, "isPartOf", "Place", "Place", Multiplicity.MANY, Multiplicity.ONE);
    rel(schema, "isSubclassOf", "Tagclass", "Tagclass", Multiplicity.MANY, Multiplicity.ONE);
    schema.rel("knows", "Person", "Person", property("creationDate", LogicalTypeId.TIMESTAMP));
    schema.rel(
        "likeComment", "Person", "Comment", property("creationDate", LogicalTypeId.TIMESTAMP));
    schema.rel("likePost", "Person", "Post", property("creationDate", LogicalTypeId.TIMESTAMP));
    rel(schema, "replyOfComment", "Comment", "Comment", Multiplicity.MANY, Multiplicity.ONE);
    rel(schema, "replyOfPost", "Comment", "Post", Multiplicity.MANY, Multiplicity.ONE);
    schema.rel("studyAt", "Person", "Organisation", property("classYear", LogicalTypeId.INT64));
    schema.rel("workAt", "Person", "Organisation", property("workFrom", LogicalTypeId.INT64));
    // The table set order of the native catalog file.
    schema.entryOrder(
        "workAt",
        "studyAt",
        "hasInterest",
        "commentHasCreator",
        "Tagclass",
        "postIsLocatedIn",
        "Tag",
        "Place",
        "containerOf",
        "Person",
        "hasModerator",
        "personIsLocatedIn",
        "Comment",
        "knows",
        "hasMember",
        "hasType",
        "replyOfComment",
        "Forum",
        "commentHasTag",
        "forumHasTag",
        "postHasTag",
        "isSubclassOf",
        "postHasCreator",
        "likeComment",
        "Organisation",
        "commentIsLocatedIn",
        "Post",
        "organisationIsLocatedIn",
        "isPartOf",
        "likePost",
        "replyOfPost");
    return schema.build();
  }

  /**
   * The integer-width schema of {@code int-widths-schema-only-db} ({@code tools/lbug_oracle.py}):
   * table {@code T} with a SERIAL primary key {@code s} and a property of every integer type.
   */
  public static CatalogSnapshot intWidths() {
    return new TestCatalog()
        .node(
            "T",
            "s",
            property("s", LogicalTypeId.SERIAL),
            property("id", LogicalTypeId.INT64),
            property("i32", LogicalTypeId.INT32),
            property("i16", LogicalTypeId.INT16),
            property("i8", LogicalTypeId.INT8),
            property("u64", LogicalTypeId.UINT64),
            property("u32", LogicalTypeId.UINT32),
            property("u16", LogicalTypeId.UINT16),
            property("u8", LogicalTypeId.UINT8))
        .build();
  }

  /**
   * The floating-type schema of {@code float-types-schema-only-db}: table {@code T} with a SERIAL
   * primary key {@code id}, integer properties, {@code FLOAT f} and {@code DOUBLE d}.
   */
  public static CatalogSnapshot floatTypes() {
    return new TestCatalog()
        .node(
            "T",
            "id",
            property("id", LogicalTypeId.SERIAL),
            property("i64", LogicalTypeId.INT64),
            property("i32", LogicalTypeId.INT32),
            property("i8", LogicalTypeId.INT8),
            property("u64", LogicalTypeId.UINT64),
            property("f", LogicalTypeId.FLOAT),
            property("d", LogicalTypeId.DOUBLE))
        .build();
  }

  /**
   * The exact-numeric schema of {@code exact-types-schema-only-db}: table {@code T} with a SERIAL
   * primary key, integer, {@code DOUBLE}, {@code INT128}, {@code UINT128} and decimal properties.
   */
  public static CatalogSnapshot exactTypes() {
    return new TestCatalog()
        .node(
            "T",
            "id",
            property("id", LogicalTypeId.SERIAL),
            property("i64", LogicalTypeId.INT64),
            property("i32", LogicalTypeId.INT32),
            property("i8", LogicalTypeId.INT8),
            property("u64", LogicalTypeId.UINT64),
            property("dbl", LogicalTypeId.DOUBLE),
            property("h", LogicalTypeId.INT128),
            property("u", LogicalTypeId.UINT128),
            property("d", LogicalType.decimal(18, 3)),
            property("d4", LogicalType.decimal(4, 1)),
            property("d9", LogicalType.decimal(9, 2)),
            property("d38", LogicalType.decimal(38, 10)),
            property("a", LogicalType.decimal(10, 2)),
            property("b", LogicalType.decimal(6, 4)),
            property("c", LogicalType.decimal(12, 4)),
            property("e", LogicalType.decimal(20, 2)),
            property("g", LogicalType.decimal(38, 20)),
            property("s2", LogicalType.decimal(18, 2)))
        .build();
  }

  /**
   * The temporal schema of {@code temporal-types-schema-only-db}: table {@code T} with a SERIAL
   * primary key, a {@code DATE}, every timestamp type ({@code s} is declared natively with the
   * alias {@code TIMESTAMP_S}, stored as {@code TIMESTAMP_SEC}), and {@code INT64} and {@code
   * STRING}.
   */
  public static CatalogSnapshot temporalTypes() {
    return new TestCatalog()
        .node(
            "T",
            "id",
            property("id", LogicalTypeId.SERIAL),
            property("i64", LogicalTypeId.INT64),
            property("str", LogicalTypeId.STRING),
            property("d", LogicalTypeId.DATE),
            property("ts", LogicalTypeId.TIMESTAMP),
            property("sec", LogicalTypeId.TIMESTAMP_SEC),
            property("s", LogicalTypeId.TIMESTAMP_SEC),
            property("ms", LogicalTypeId.TIMESTAMP_MS),
            property("ns", LogicalTypeId.TIMESTAMP_NS),
            property("tz", LogicalTypeId.TIMESTAMP_TZ))
        .build();
  }

  /**
   * The interval schema of {@code interval-types-schema-only-db}: table {@code T} with a SERIAL
   * primary key, {@code INTERVAL} at the top level and in nested shapes, {@code DATE}, every
   * timestamp type, {@code INT64} and {@code STRING}.
   */
  public static CatalogSnapshot intervalTypes() {
    LogicalType interval = LogicalType.of(LogicalTypeId.INTERVAL);
    return new TestCatalog()
        .node(
            "T",
            "id",
            property("id", LogicalTypeId.SERIAL),
            property("i64", LogicalTypeId.INT64),
            property("s", LogicalTypeId.STRING),
            property("d", LogicalTypeId.DATE),
            property("ts", LogicalTypeId.TIMESTAMP),
            property("sec", LogicalTypeId.TIMESTAMP_SEC),
            property("ms", LogicalTypeId.TIMESTAMP_MS),
            property("ns", LogicalTypeId.TIMESTAMP_NS),
            property("tz", LogicalTypeId.TIMESTAMP_TZ),
            property("i", interval),
            property("j", interval),
            property("li", LogicalType.list(interval)),
            property("ai", LogicalType.array(interval, 2)),
            property("si", LogicalType.struct(List.of(new StructField("a", interval)))),
            property("mi", LogicalType.map(LogicalType.STRING, interval)),
            property(
                "ui",
                LogicalType.union(
                    List.of(
                        new StructField("x", LogicalType.INT64), new StructField("y", interval)))))
        .build();
  }

  /**
   * The parameterized-type schema of {@code typed-decl-db}: table {@code T} declaring a property of
   * every parameterized type, including a doubly nested one.
   */
  public static CatalogSnapshot typedDecl() {
    return new TestCatalog()
        .node(
            "T",
            "id",
            property("id", LogicalTypeId.INT64),
            property("d", LogicalType.decimal(18, 3)),
            property("d38", LogicalType.decimal(38, 10)),
            property("l", LogicalType.list(LogicalType.INT64)),
            property("a", LogicalType.array(LogicalType.STRING, 3)),
            property(
                "s",
                LogicalType.struct(
                    List.of(
                        new StructField("a", LogicalType.INT64),
                        new StructField("b", LogicalType.STRING)))),
            property("m", LogicalType.map(LogicalType.STRING, LogicalType.INT64)),
            property(
                "u",
                LogicalType.union(
                    List.of(
                        new StructField("x", LogicalType.INT64),
                        new StructField("y", LogicalType.STRING)))),
            property(
                "n",
                LogicalType.list(
                    LogicalType.struct(
                        List.of(new StructField("a", LogicalType.list(LogicalType.INT64)))))))
        .build();
  }

  private static void rel(
      TestCatalog schema,
      String name,
      String src,
      String dst,
      Multiplicity srcMultiplicity,
      Multiplicity dstMultiplicity) {
    schema.rel(name, src, dst, StoredDirections.BOTH, srcMultiplicity, dstMultiplicity);
  }
}
