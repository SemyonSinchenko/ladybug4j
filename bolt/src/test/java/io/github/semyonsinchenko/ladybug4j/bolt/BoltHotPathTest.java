package io.github.semyonsinchenko.ladybug4j.bolt;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.io.IOException;
import java.io.InputStream;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.MethodModel;
import java.lang.constant.ConstantDescs;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The Bolt record encoder is a per-row hot path: it allocates nothing per row, and its methods stay
 * within the project's hot-method bytecode budget (the main module's architecture test cannot load
 * this plugin's classes, so the plugin checks its own).
 */
class BoltHotPathTest {

  private static final int ROWS = 64;
  private static final int BUDGET = 1_000;

  @Test
  @Tag(AllocationBudget.TAG)
  void encodingRowsAllocatesNothingPerRow() {
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("bolt encode", ScopeRole.WORKER)) {
      DataChunkState state = DataChunkState.create(ROWS, governor, scope);
      try {
        encodeRows(governor, scope, state);
      } finally {
        state.close();
      }
    }
  }

  private static void encodeRows(MemoryGovernor governor, MemoryScope scope, DataChunkState state) {
    try (ValueVector numbers =
            ValueVector.allocate(
                VectorLayout.forPhysicalType(PhysicalTypeId.INT64), ROWS, state, governor, scope);
        ValueVector names =
            ValueVector.allocate(VectorLayout.utf8(), ROWS, state, governor, scope);
        ValueVector ids =
            ValueVector.allocate(VectorLayout.internalId(), ROWS, state, governor, scope);
        ValueVector dates =
            ValueVector.allocate(
                VectorLayout.forPhysicalType(PhysicalTypeId.INT32), ROWS, state, governor, scope)) {
      for (int row = 0; row < ROWS; row++) {
        numbers.setLong(row, row * 1_000_003L);
        names.appendUtf8(row, ("name-" + row + "-ü").getBytes(StandardCharsets.UTF_8));
        ids.setId(row, 3, row * 7L);
        dates.setInt(row, row * 31);
      }
      for (ValueVector vector : List.of(numbers, names, ids, dates)) {
        vector.setBaseAndCount(0, ROWS);
      }
      VectorView[] views = {numbers.view(), names.view(), ids.view(), dates.view()};
      BoltValues.Shape[] shapes = {
        BoltValues.shape(LogicalType.of(LogicalTypeId.INT64)),
        BoltValues.shape(LogicalType.of(LogicalTypeId.STRING)),
        BoltValues.shape(LogicalType.of(LogicalTypeId.INTERNAL_ID)),
        BoltValues.shape(LogicalType.of(LogicalTypeId.DATE))
      };
      PackStreamWriter out = new PackStreamWriter(64 * 1024);
      byte[] scratch = new byte[64];
      long perRound =
          AllocationBudget.assertAtMost(
              "Bolt record encoding of " + ROWS + " rows",
              0,
              () -> {
                out.reset();
                for (int row = 0; row < ROWS; row++) {
                  out.structHeader(1, 0x71);
                  out.listHeader(shapes.length);
                  for (int c = 0; c < shapes.length; c++) {
                    BoltValues.encode(out, views[c], shapes[c], row, scratch);
                  }
                }
              });
      assertEquals(0, perRound);
    }
  }

  @Test
  void encoderMethodsStayWithinTheHotMethodBudget() throws IOException {
    List<String> violations = new ArrayList<>();
    for (String name :
        List.of("BoltValues", "PackStreamWriter", "BoltResultFormat$Writer", "BoltConnection")) {
      ClassModel model = read(name);
      for (MethodModel method : model.methods()) {
        String methodName = method.methodName().stringValue();
        if (methodName.equals(ConstantDescs.INIT_NAME)
            || methodName.equals(ConstantDescs.CLASS_INIT_NAME)) {
          continue;
        }
        var code = method.findAttribute(Attributes.code());
        if (code.isPresent() && code.get().codeLength() > BUDGET) {
          violations.add(name + "." + methodName + ": " + code.get().codeLength() + " bytes");
        }
      }
    }
    assertEquals(List.of(), violations);
  }

  private static ClassModel read(String simpleName) throws IOException {
    try (InputStream in = BoltHotPathTest.class.getResourceAsStream(simpleName + ".class")) {
      return ClassFile.of().parse(in.readAllBytes());
    }
  }
}
