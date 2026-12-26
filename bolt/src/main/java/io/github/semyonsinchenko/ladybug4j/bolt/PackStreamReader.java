package io.github.semyonsinchenko.ladybug4j.bolt;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decodes one PackStream 1.0 value of a client message into Java objects: {@code null}, {@link
 * Boolean}, {@link Long}, {@link Double}, {@link String}, {@code byte[]}, {@link List}, {@link Map}
 * with string keys, and {@link Structure}. Control plane only: requests are small and their values
 * become parameters.
 *
 * <p>Client bytes are hostile: every declared size is checked against the bytes left before
 * anything is allocated, and malformed input fails with {@link BoltProtocolException}.
 */
final class PackStreamReader {

  /** Deeper nesting than this is refused, so a hostile message cannot exhaust the stack. */
  static final int MAX_DEPTH = 64;

  /** A PackStream structure: its tag byte and fields. */
  record Structure(int tag, List<Object> fields) {}

  private final byte[] bytes;
  private final int end;
  private int position;

  PackStreamReader(byte[] bytes, int length) {
    this.bytes = bytes;
    this.end = length;
  }

  /** Whether every byte was read. */
  boolean atEnd() {
    return position == end;
  }

  Object value() {
    return value(0);
  }

  private Object value(int depth) {
    if (depth > MAX_DEPTH) {
      throw new BoltProtocolException("PackStream nesting deeper than " + MAX_DEPTH);
    }
    int marker = unsigned8();
    if (marker < 0x80) {
      return (long) marker;
    }
    if (marker >= 0xF0) {
      return (long) (byte) marker;
    }
    int high = marker & 0xF0;
    int low = marker & 0x0F;
    return switch (high) {
      case 0x80 -> string(low);
      case 0x90 -> list(low, depth);
      case 0xA0 -> map(low, depth);
      case 0xB0 -> structure(low, depth);
      default ->
          switch (marker) {
            case 0xC0 -> null;
            case 0xC1 -> Double.longBitsToDouble(signed64());
            case 0xC2 -> false;
            case 0xC3 -> true;
            case 0xC8 -> (long) (byte) unsigned8();
            case 0xC9 -> (long) (short) unsigned16();
            case 0xCA -> (long) signed32();
            case 0xCB -> signed64();
            case 0xCC -> byteArray(unsigned8());
            case 0xCD -> byteArray(unsigned16());
            case 0xCE -> byteArray(size32());
            case 0xD0 -> string(unsigned8());
            case 0xD1 -> string(unsigned16());
            case 0xD2 -> string(size32());
            case 0xD4 -> list(unsigned8(), depth);
            case 0xD5 -> list(unsigned16(), depth);
            case 0xD6 -> list(size32(), depth);
            case 0xD8 -> map(unsigned8(), depth);
            case 0xD9 -> map(unsigned16(), depth);
            case 0xDA -> map(size32(), depth);
            default ->
                throw new BoltProtocolException(
                    "unknown PackStream marker 0x" + Integer.toHexString(marker));
          };
    };
  }

  private void require(long count) {
    if (count > end - position) {
      throw new BoltProtocolException(
          "PackStream value needs " + count + " bytes, " + (end - position) + " left");
    }
  }

  private int unsigned8() {
    require(1);
    return bytes[position++] & 0xFF;
  }

  private int unsigned16() {
    require(2);
    int value = ((bytes[position] & 0xFF) << 8) | (bytes[position + 1] & 0xFF);
    position += 2;
    return value;
  }

  private int signed32() {
    return (unsigned16() << 16) | unsigned16();
  }

  private long signed64() {
    return ((long) signed32() << 32) | (signed32() & 0xFFFF_FFFFL);
  }

  private int size32() {
    int size = signed32();
    if (size < 0) {
      throw new BoltProtocolException("negative PackStream size " + size);
    }
    return size;
  }

  private String string(int size) {
    require(size);
    try {
      String value =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(java.nio.ByteBuffer.wrap(bytes, position, size))
              .toString();
      position += size;
      return value;
    } catch (CharacterCodingException malformed) {
      throw new BoltProtocolException("a PackStream string is not valid UTF-8");
    }
  }

  private byte[] byteArray(int size) {
    require(size);
    byte[] value = java.util.Arrays.copyOfRange(bytes, position, position + size);
    position += size;
    return value;
  }

  private List<Object> list(int size, int depth) {
    // Every element takes at least one byte.
    require(size);
    List<Object> list = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      list.add(value(depth + 1));
    }
    return list;
  }

  private Map<String, Object> map(int size, int depth) {
    require(2L * size);
    Map<String, Object> map = new LinkedHashMap<>();
    for (int i = 0; i < size; i++) {
      if (!(value(depth + 1) instanceof String key)) {
        throw new BoltProtocolException("a PackStream map key is not a string");
      }
      map.put(key, value(depth + 1));
    }
    return map;
  }

  private Structure structure(int fields, int depth) {
    int tag = unsigned8();
    return new Structure(tag, list(fields, depth));
  }
}
