package io.github.semyonsinchenko.ladybug4j.common.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.internal.StableCodes;
import org.junit.jupiter.api.Test;

class StableCodesTest {

  // Two enums with identical stable identities but different declaration order: lookups must
  // depend only on the explicit codes and names, never on ordinal positions.
  private enum OrderA implements StableCode {
    TABLE(10),
    FUNCTION(20),
    TYPE(30);

    private final int code;

    OrderA(int code) {
      this.code = code;
    }

    @Override
    public int stableCode() {
      return code;
    }

    @Override
    public String stableName() {
      return name();
    }
  }

  private enum OrderB implements StableCode {
    TYPE(30),
    FUNCTION(20),
    TABLE(10);

    private final int code;

    OrderB(int code) {
      this.code = code;
    }

    @Override
    public int stableCode() {
      return code;
    }

    @Override
    public String stableName() {
      return name();
    }
  }

  @Test
  void lookupIsIndependentOfDeclarationOrder() {
    for (StableCode constant : OrderA.values()) {
      assertEquals(
          constant.stableName(),
          StableCodes.byCode(OrderB.class, constant.stableCode()).stableName());
      assertEquals(
          constant.stableCode(),
          StableCodes.byName(OrderB.class, constant.stableName()).stableCode());
    }
  }

  @Test
  void stableCodesDifferFromOrdinals() {
    assertEquals(10, OrderA.TABLE.stableCode());
    assertEquals(0, OrderA.TABLE.ordinal());
    assertEquals(30, OrderA.TYPE.stableCode());
    assertEquals(2, OrderA.TYPE.ordinal());
  }

  @Test
  void unknownIdentitiesAreRejectedNotGuessed() {
    assertThrows(IllegalArgumentException.class, () -> StableCodes.byCode(OrderA.class, 99));
    assertThrows(IllegalArgumentException.class, () -> StableCodes.byName(OrderA.class, "NOPE"));
  }
}
