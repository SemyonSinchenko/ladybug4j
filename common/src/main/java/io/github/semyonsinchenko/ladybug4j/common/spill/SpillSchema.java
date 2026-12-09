package io.github.semyonsinchenko.ladybug4j.common.spill;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The schema of a spill file, built column by column in the physical forms of {@link SpillVectors}
 * so operators describe their state without Arrow types (change 138). Each field may carry
 * metadata, such as its execution layout and logical type.
 *
 * <p>Lifetime: immutable once built; plan-sized.
 */
public final class SpillSchema {

  private final Schema schema;

  private SpillSchema(Schema schema) {
    this.schema = schema;
  }

  /** The Arrow schema written as the file's schema message. */
  Schema arrow() {
    return schema;
  }

  /** The number of top-level fields. */
  public int fieldCount() {
    return schema.getFields().size();
  }

  @Override
  public String toString() {
    return schema.toString();
  }

  public static Builder builder() {
    return new Builder();
  }

  /** Adds fields in order; every method returns the builder. */
  public static final class Builder {

    private final List<Field> fields = new ArrayList<>();

    private Builder() {}

    /** A fixed-width column: a signed integer of 1, 2, 4 or 8 bytes, else a fixed-size binary. */
    public Builder fixed(String name, int width, boolean nullable) {
      return add(
          new Field(name, new FieldType(nullable, SpillVectors.fixedType(width), null), List.of()));
    }

    /** A non-null {@code uint8} column. */
    public Builder unsignedBytes(String name) {
      return add(new Field(name, FieldType.notNullable(new ArrowType.Int(8, false)), List.of()));
    }

    /** A nullable bit-packed Boolean column. */
    public Builder bool(String name) {
      return add(new Field(name, FieldType.nullable(ArrowType.Bool.INSTANCE), List.of()));
    }

    /** A nullable string column with {@code int64} offsets. */
    public Builder largeUtf8(String name) {
      return add(new Field(name, FieldType.nullable(ArrowType.LargeUtf8.INSTANCE), List.of()));
    }

    /**
     * A nullable internal-ID column: a struct of {@code int64} {@code table} and {@code offset}.
     */
    public Builder internalId(String name) {
      return add(SpillVectors.internalIdField(name, true));
    }

    /**
     * A nullable column holding its own validity whose one child, {@code store}, is a tree of
     * {@code layout} written by {@link SpillVectors#describe}.
     */
    public Builder nested(String name, VectorLayout layout) {
      return add(
          new Field(
              name,
              FieldType.nullable(ArrowType.Struct.INSTANCE),
              List.of(SpillVectors.field("store", layout))));
    }

    /**
     * A non-null {@code large_list} column over {@code int64} offsets whose item is a non-null
     * struct of {@code children}'s fields (change 139: an unflat payload group of a sort block).
     */
    public Builder largeListOfStruct(String name, SpillSchema children) {
      Field item =
          new Field(
              "item",
              FieldType.notNullable(ArrowType.Struct.INSTANCE),
              children.schema.getFields());
      return add(
          new Field(name, FieldType.notNullable(ArrowType.LargeList.INSTANCE), List.of(item)));
    }

    /** Adds {@code key} with {@code value} to the last field's metadata. */
    public Builder metadata(String key, String value) {
      if (fields.isEmpty()) {
        throw new IllegalStateException("metadata needs a field");
      }
      Field last = fields.removeLast();
      Map<String, String> metadata = new HashMap<>();
      if (last.getMetadata() != null) {
        metadata.putAll(last.getMetadata());
      }
      metadata.put(key, value);
      fields.add(
          new Field(
              last.getName(),
              new FieldType(last.isNullable(), last.getType(), null, Map.copyOf(metadata)),
              last.getChildren()));
      return this;
    }

    private Builder add(Field field) {
      fields.add(field);
      return this;
    }

    public SpillSchema build() {
      return new SpillSchema(new Schema(fields));
    }
  }
}
