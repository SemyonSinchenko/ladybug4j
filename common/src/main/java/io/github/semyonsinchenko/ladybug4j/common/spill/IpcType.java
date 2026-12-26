package io.github.semyonsinchenko.ladybug4j.common.spill;

/**
 * The Arrow types a spill file's schema uses, with their Arrow IPC {@code Type} union tags. A
 * closed domain: spill files are written and read only by the engine.
 */
public sealed interface IpcType {

  /** The {@code Type} union tag of {@code Schema.fbs}. */
  byte tag();

  /** {@code Int}: a signed or unsigned integer of 8, 16, 32 or 64 bits. */
  record Int(int bitWidth, boolean signed) implements IpcType {
    public byte tag() {
      return 2;
    }

    @Override
    public String toString() {
      return (signed ? "Int(" : "UInt(") + bitWidth + ")";
    }
  }

  /** {@code FixedSizeBinary} of {@code byteWidth} bytes per value. */
  record FixedSizeBinary(int byteWidth) implements IpcType {
    public byte tag() {
      return 15;
    }
  }

  /** {@code Bool}: bit-packed values. */
  record Bool() implements IpcType {
    public byte tag() {
      return 6;
    }
  }

  /** {@code Utf8}: strings over {@code int32} offsets. */
  record Utf8() implements IpcType {
    public byte tag() {
      return 5;
    }
  }

  /** {@code LargeUtf8}: strings over {@code int64} offsets. */
  record LargeUtf8() implements IpcType {
    public byte tag() {
      return 20;
    }
  }

  /** {@code List} over {@code int32} offsets. */
  record ListType() implements IpcType {
    public byte tag() {
      return 12;
    }

    @Override
    public String toString() {
      return "List";
    }
  }

  /** {@code LargeList} over {@code int64} offsets. */
  record LargeList() implements IpcType {
    public byte tag() {
      return 21;
    }
  }

  /** {@code FixedSizeList} of {@code listSize} items per value. */
  record FixedSizeList(int listSize) implements IpcType {
    public byte tag() {
      return 16;
    }
  }

  /** {@code Struct_}. */
  record Struct() implements IpcType {
    public byte tag() {
      return 13;
    }
  }

  /** A dense {@code Union} whose child {@code c} has type ID {@code typeIds[c]}. */
  record DenseUnion(int[] typeIds) implements IpcType {
    public DenseUnion {
      typeIds = typeIds.clone();
    }

    public byte tag() {
      return 14;
    }

    @Override
    public int[] typeIds() {
      return typeIds.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof DenseUnion union && java.util.Arrays.equals(typeIds, union.typeIds);
    }

    @Override
    public int hashCode() {
      return java.util.Arrays.hashCode(typeIds);
    }

    @Override
    public String toString() {
      return "DenseUnion" + java.util.Arrays.toString(typeIds);
    }
  }
}
