package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.vector.types.UnionMode;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.apache.arrow.vector.types.pojo.Schema;

/** The Arrow Java schema an IPC field list describes, for cross-checks against Arrow Java. */
final class ArrowSchemas {

  private ArrowSchemas() {}

  static Schema of(List<IpcField> fields) {
    List<Field> converted = new ArrayList<>();
    for (IpcField field : fields) {
      converted.add(field(field));
    }
    return new Schema(converted);
  }

  static Field field(IpcField field) {
    List<Field> children = new ArrayList<>();
    for (IpcField child : field.children()) {
      children.add(field(child));
    }
    FieldType type =
        new FieldType(
            field.nullable(),
            type(field.type()),
            null,
            field.metadata().isEmpty() ? null : field.metadata());
    return new Field(field.name(), type, children);
  }

  private static ArrowType type(IpcType type) {
    return switch (type) {
      case IpcType.Int integer -> new ArrowType.Int(integer.bitWidth(), integer.signed());
      case IpcType.FixedSizeBinary binary -> new ArrowType.FixedSizeBinary(binary.byteWidth());
      case IpcType.Bool ignored -> ArrowType.Bool.INSTANCE;
      case IpcType.Utf8 ignored -> ArrowType.Utf8.INSTANCE;
      case IpcType.LargeUtf8 ignored -> ArrowType.LargeUtf8.INSTANCE;
      case IpcType.ListType ignored -> ArrowType.List.INSTANCE;
      case IpcType.LargeList ignored -> ArrowType.LargeList.INSTANCE;
      case IpcType.FixedSizeList list -> new ArrowType.FixedSizeList(list.listSize());
      case IpcType.Struct ignored -> ArrowType.Struct.INSTANCE;
      case IpcType.DenseUnion union -> new ArrowType.Union(UnionMode.Dense, union.typeIds());
    };
  }
}
