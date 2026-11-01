package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code common::StatementType} with its {@code v0.22.1} {@code uint8} codes. */
public enum StatementType implements StableCode {
  QUERY(0),
  CREATE_TABLE(1),
  DROP(2),
  ALTER(3),
  ANALYZE(4),
  COPY_TO(19),
  COPY_FROM(20),
  STANDALONE_CALL(21),
  STANDALONE_CALL_FUNCTION(22),
  EXPLAIN(23),
  CREATE_MACRO(24),
  TRANSACTION(30),
  EXTENSION(31),
  EXPORT_DATABASE(32),
  IMPORT_DATABASE(33),
  ATTACH_DATABASE(34),
  DETACH_DATABASE(35),
  USE_DATABASE(36),
  CREATE_SEQUENCE(37),
  CREATE_INDEX(38),
  CREATE_TYPE(39),
  EXTENSION_CLAUSE(40),
  CREATE_GRAPH(41),
  USE_GRAPH(42);

  private final int nativeCode;

  StatementType(int nativeCode) {
    this.nativeCode = nativeCode;
  }

  @Override
  public int stableCode() {
    return nativeCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
