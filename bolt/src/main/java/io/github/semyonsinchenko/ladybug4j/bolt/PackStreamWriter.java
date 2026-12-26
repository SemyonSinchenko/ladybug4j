package io.github.semyonsinchenko.ladybug4j.bolt;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * A growable big-endian PackStream 1.0 buffer: markers and values written in place, no object per
 * value. The data plane (result values) writes through the typed methods; the control plane (Bolt
 * metadata) may also write maps, lists and strings of Java objects through {@link #value}.
 *
 * <p>Ownership: one writer per thread; its buffer grows geometrically and is reused after {@link
 * #reset()}.
 */
final class PackStreamWriter {

  private byte[] buffer;
  private int length;

  PackStreamWriter(int initialCapacity) {
    buffer = new byte[initialCapacity];
  }

  /** The written bytes; valid until the next write. */
  byte[] buffer() {
    return buffer;
  }

  int length() {
    return length;
  }

  /** Forgets the written bytes and keeps the buffer. */
  void reset() {
    length = 0;
  }

  /** Drops written bytes after {@code newLength}. */
  void truncate(int newLength) {
    length = newLength;
  }

  void ensure(int more) {
    if (more > buffer.length - length) {
      long needed = (long) length + more;
      if (needed > Integer.MAX_VALUE - 8) {
        throw new IllegalStateException("a Bolt message beyond 2 GiB");
      }
      buffer =
          Arrays.copyOf(
              buffer, (int) Math.max(needed, Math.min(2L * buffer.length, Integer.MAX_VALUE - 8)));
    }
  }

  void rawByte(int value) {
    ensure(1);
    buffer[length++] = (byte) value;
  }

  void rawShort(int value) {
    ensure(2);
    buffer[length++] = (byte) (value >>> 8);
    buffer[length++] = (byte) value;
  }

  void rawInt(int value) {
    ensure(4);
    buffer[length++] = (byte) (value >>> 24);
    buffer[length++] = (byte) (value >>> 16);
    buffer[length++] = (byte) (value >>> 8);
    buffer[length++] = (byte) value;
  }

  void rawLong(long value) {
    rawInt((int) (value >>> 32));
    rawInt((int) value);
  }

  /** Writes a big-endian 16-bit value at {@code position}, inside the written bytes. */
  void putShort(int position, int value) {
    buffer[position] = (byte) (value >>> 8);
    buffer[position + 1] = (byte) value;
  }

  void rawBytes(byte[] bytes, int from, int to) {
    ensure(to - from);
    System.arraycopy(bytes, from, buffer, length, to - from);
    length += to - from;
  }

  void nil() {
    rawByte(0xC0);
  }

  void bool(boolean value) {
    rawByte(value ? 0xC3 : 0xC2);
  }

  /** The smallest PackStream integer form of {@code value}. */
  void integer(long value) {
    if (value >= -16 && value <= 127) {
      rawByte((int) value);
    } else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
      rawByte(0xC8);
      rawByte((int) value);
    } else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
      rawByte(0xC9);
      rawShort((int) value);
    } else if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
      rawByte(0xCA);
      rawInt((int) value);
    } else {
      rawByte(0xCB);
      rawLong(value);
    }
  }

  void floating(double value) {
    rawByte(0xC1);
    rawLong(Double.doubleToRawLongBits(value));
  }

  private void sizedHeader(int tiny, int marker8, int size) {
    if (tiny >= 0 && size < 16) {
      rawByte(tiny + size);
    } else if (size <= 0xFF) {
      rawByte(marker8);
      rawByte(size);
    } else if (size <= 0xFFFF) {
      rawByte(marker8 + 1);
      rawShort(size);
    } else {
      rawByte(marker8 + 2);
      rawInt(size);
    }
  }

  void stringHeader(int bytes) {
    sizedHeader(0x80, 0xD0, bytes);
  }

  void bytesHeader(int bytes) {
    sizedHeader(-1, 0xCC, bytes);
  }

  void listHeader(int size) {
    sizedHeader(0x90, 0xD4, size);
  }

  void mapHeader(int size) {
    sizedHeader(0xA0, 0xD8, size);
  }

  /** A structure of {@code fields} fields (at most 15) and its tag byte. */
  void structHeader(int fields, int tag) {
    rawByte(0xB0 + fields);
    rawByte(tag);
  }

  /** The UTF-8 bytes {@code [start, end)} of {@code data} as a string. */
  void utf8(MemorySegment data, long start, long end) {
    int size = Math.toIntExact(end - start);
    stringHeader(size);
    ensure(size);
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, buffer, length, size);
    length += size;
  }

  /** The bytes {@code [start, end)} of {@code data} as a byte array value. */
  void bytes(MemorySegment data, long start, long end) {
    int size = Math.toIntExact(end - start);
    bytesHeader(size);
    ensure(size);
    MemorySegment.copy(data, ValueLayout.JAVA_BYTE, start, buffer, length, size);
    length += size;
  }

  /** An ASCII string without allocating, such as an element id written digit by digit. */
  void asciiFromScratch(byte[] scratch, int size) {
    stringHeader(size);
    rawBytes(scratch, 0, size);
  }

  /** A Java string: control plane only. */
  void string(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    stringHeader(bytes.length);
    rawBytes(bytes, 0, bytes.length);
  }

  /**
   * A control-plane value: {@code null}, {@link Boolean}, {@link Long}, {@link Integer}, {@link
   * Double}, {@link String}, {@code byte[]}, {@link List}, {@link Map} with string keys, or a
   * {@link PackStreamReader.Structure} of at most 15 fields.
   */
  void value(Object value) {
    switch (value) {
      case null -> nil();
      case Boolean b -> bool(b);
      case Long l -> integer(l);
      case Integer i -> integer(i);
      case Double d -> floating(d);
      case String s -> string(s);
      case byte[] bytes -> {
        bytesHeader(bytes.length);
        rawBytes(bytes, 0, bytes.length);
      }
      case PackStreamReader.Structure structure -> {
        structHeader(structure.fields().size(), structure.tag());
        for (Object field : structure.fields()) {
          value(field);
        }
      }
      case List<?> list -> {
        listHeader(list.size());
        for (Object element : list) {
          value(element);
        }
      }
      case Map<?, ?> map -> {
        mapHeader(map.size());
        for (Map.Entry<?, ?> entry : map.entrySet()) {
          string((String) entry.getKey());
          value(entry.getValue());
        }
      }
      default ->
          throw new IllegalArgumentException(
              "no PackStream form for " + value.getClass().getName());
    }
  }
}
