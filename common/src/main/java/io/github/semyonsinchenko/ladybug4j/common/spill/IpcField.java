package io.github.semyonsinchenko.ladybug4j.common.spill;

import java.util.List;
import java.util.Map;

/**
 * One field of a spill file's Arrow schema: its name, nullability, type, children in order, and
 * string metadata.
 *
 * <p>Lifetime: immutable; plan-sized.
 */
public record IpcField(
    String name,
    boolean nullable,
    IpcType type,
    List<IpcField> children,
    Map<String, String> metadata) {

  public IpcField {
    if (name == null || type == null) {
      throw new IllegalArgumentException("a field needs a name and a type");
    }
    children = List.copyOf(children);
    metadata = Map.copyOf(metadata);
  }

  /** A field without children and metadata. */
  static IpcField leaf(String name, boolean nullable, IpcType type) {
    return new IpcField(name, nullable, type, List.of(), Map.of());
  }

  /** This field with {@code metadata} replacing its own. */
  IpcField withMetadata(Map<String, String> replacement) {
    return new IpcField(name, nullable, type, children, replacement);
  }

  @Override
  public String toString() {
    StringBuilder text = new StringBuilder(name).append(": ").append(type);
    if (!nullable) {
      text.append(" not null");
    }
    if (!children.isEmpty()) {
      text.append(children);
    }
    return text.toString();
  }
}
