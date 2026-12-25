package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * The calling convention of plugin definitions inside the engine: every value travels as {@code
 * long} bits (a narrower integer widened, a floating value as its raw bits), so an adapted handle
 * has one exact type per arity and its calls box nothing. The plugin scalar kernel and the plugin
 * aggregate state both use it, so a plugin type is read, called and written one way.
 */
public final class PluginHandles {

  private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

  private PluginHandles() {}

  /** The physical lane of a supported plugin type; {@link ScalarDefinition#carrier} is the gate. */
  public enum Lane {
    LONG,
    INT,
    DOUBLE,
    FLOAT;

    /**
     * The lane of {@code type}.
     *
     * @throws IllegalArgumentException naming {@code function} for an unsupported type
     */
    public static Lane of(String function, LogicalTypeId type) {
      Class<?> carrier = ScalarDefinition.carrier(function, type);
      if (carrier == long.class) {
        return LONG;
      }
      if (carrier == int.class) {
        return INT;
      }
      return carrier == double.class ? DOUBLE : FLOAT;
    }
  }

  /**
   * {@code handle}, whose parameters and result are the carriers of {@code parameters} and {@code
   * result}, adapted to take and return {@code long} bits.
   */
  public static MethodHandle asBits(MethodHandle handle, Lane[] parameters, Lane result) {
    MethodHandle adapted = handle;
    for (int i = 0; i < parameters.length; i++) {
      adapted = MethodHandles.filterArguments(adapted, i, fromBits(parameters[i]));
    }
    return MethodHandles.filterReturnValue(adapted, toBits(result));
  }

  /** The bits of value {@code index} of a little-endian array of {@code lane}. */
  public static long read(MemorySegment data, long index, Lane lane) {
    return switch (lane) {
      case LONG -> data.get(NativeLayouts.LE_LONG, index << 3);
      case INT -> data.get(NativeLayouts.LE_INT, index << 2);
      case DOUBLE -> Double.doubleToRawLongBits(data.get(NativeLayouts.LE_DOUBLE, index << 3));
      case FLOAT -> Float.floatToRawIntBits(data.get(NativeLayouts.LE_FLOAT, index << 2));
    };
  }

  /** Writes {@code bits} as value {@code index} of a little-endian array of {@code lane}. */
  public static void write(MemorySegment data, long index, Lane lane, long bits) {
    switch (lane) {
      case LONG -> data.set(NativeLayouts.LE_LONG, index << 3, bits);
      case INT -> data.set(NativeLayouts.LE_INT, index << 2, (int) bits);
      case DOUBLE -> data.set(NativeLayouts.LE_DOUBLE, index << 3, Double.longBitsToDouble(bits));
      case FLOAT -> data.set(NativeLayouts.LE_FLOAT, index << 2, Float.intBitsToFloat((int) bits));
    }
  }

  private static MethodHandle fromBits(Lane lane) {
    return switch (lane) {
      case LONG -> MethodHandles.identity(long.class);
      case INT ->
          MethodHandles.explicitCastArguments(
              MethodHandles.identity(int.class), MethodType.methodType(int.class, long.class));
      case DOUBLE -> find(Double.class, "longBitsToDouble", double.class, long.class);
      case FLOAT -> find(PluginHandles.class, "floatOfBits", float.class, long.class);
    };
  }

  private static MethodHandle toBits(Lane lane) {
    return switch (lane) {
      case LONG -> MethodHandles.identity(long.class);
      case INT ->
          MethodHandles.explicitCastArguments(
              MethodHandles.identity(long.class), MethodType.methodType(long.class, int.class));
      case DOUBLE -> find(Double.class, "doubleToRawLongBits", long.class, double.class);
      case FLOAT -> find(PluginHandles.class, "bitsOfFloat", long.class, float.class);
    };
  }

  private static float floatOfBits(long bits) {
    return Float.intBitsToFloat((int) bits);
  }

  private static long bitsOfFloat(float value) {
    return Float.floatToRawIntBits(value);
  }

  private static MethodHandle find(
      Class<?> owner, String name, Class<?> returnType, Class<?> parameter) {
    try {
      return LOOKUP.findStatic(owner, name, MethodType.methodType(returnType, parameter));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
