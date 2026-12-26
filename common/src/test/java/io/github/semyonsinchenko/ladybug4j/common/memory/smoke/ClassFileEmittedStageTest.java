package io.github.semyonsinchenko.ladybug4j.common.memory.smoke;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPurpose;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.NativeAllocator;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.classfile.TypeKind;
import java.lang.classfile.constantpool.PoolEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.junit.jupiter.api.Test;

/**
 * Proves a stage emitted through the JDK ClassFile API and defined as a hidden class, running under
 * the production flag set, operates on Arrow-owned buffers through the production owner/lease
 * boundary's bounded segments (project/build "Arrow and FFM address-stability smoke"). The emitted
 * code uses only plain {@link MemorySegment} accessors, the shape of the engine's generated stages;
 * it names no raw address, {@code MemorySegment.ofAddress}, or Arrow class.
 */
class ClassFileEmittedStageTest {

  private static final ClassDesc SEGMENT = ClassDesc.of("java.lang.foreign.MemorySegment");
  private static final ClassDesc LAYOUT = ClassDesc.of("java.lang.foreign.ValueLayout");
  private static final ClassDesc FLOAT_LAYOUT =
      ClassDesc.of("java.lang.foreign.ValueLayout$OfFloat");
  private static final String STAGE =
      "io.github.semyonsinchenko.ladybug4j.common.memory.smoke.EmittedAddStage";

  /** {@code static void add(MemorySegment a, MemorySegment b, MemorySegment c, int rows)}. */
  private static byte[] emitAddStage() {
    MethodTypeDesc add =
        MethodTypeDesc.of(ConstantDescs.CD_void, SEGMENT, SEGMENT, SEGMENT, ConstantDescs.CD_int);
    return ClassFile.of()
        .build(
            ClassDesc.of(STAGE),
            clb -> {
              clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER);
              clb.withMethodBody(
                  "add",
                  add,
                  ClassFile.ACC_PUBLIC | ClassFile.ACC_STATIC,
                  ClassFileEmittedStageTest::loop);
            });
  }

  /** {@code for (i = 0; i < rows; i++) c[i] = a[i] + b[i];} over {@code float} elements. */
  private static void loop(CodeBuilder cob) {
    MethodTypeDesc get =
        MethodTypeDesc.of(ConstantDescs.CD_float, FLOAT_LAYOUT, ConstantDescs.CD_long);
    MethodTypeDesc set =
        MethodTypeDesc.of(
            ConstantDescs.CD_void, FLOAT_LAYOUT, ConstantDescs.CD_long, ConstantDescs.CD_float);
    int i = cob.allocateLocal(TypeKind.INT);
    Label head = cob.newLabel();
    Label exit = cob.newLabel();
    cob.iconst_0().istore(i);
    cob.labelBinding(head);
    cob.iload(i).iload(3).if_icmpge(exit);
    cob.aload(2).getstatic(LAYOUT, "JAVA_FLOAT", FLOAT_LAYOUT).iload(i).i2l();
    cob.aload(0).getstatic(LAYOUT, "JAVA_FLOAT", FLOAT_LAYOUT).iload(i).i2l();
    cob.invokeinterface(SEGMENT, "getAtIndex", get);
    cob.aload(1).getstatic(LAYOUT, "JAVA_FLOAT", FLOAT_LAYOUT).iload(i).i2l();
    cob.invokeinterface(SEGMENT, "getAtIndex", get);
    cob.fadd();
    cob.invokeinterface(SEGMENT, "setAtIndex", set);
    cob.iinc(i, 1).goto_(head);
    cob.labelBinding(exit);
    cob.return_();
  }

  @Test
  void emittedHiddenStageOperatesOnArrowSegments() throws Throwable {
    byte[] bytes = emitAddStage();
    for (PoolEntry entry : ClassFile.of().parse(bytes).constantPool()) {
      if (entry instanceof Utf8Entry text) {
        assertFalse(text.stringValue().contains("ofAddress"), text.stringValue());
        assertFalse(text.stringValue().contains("memoryAddress"), text.stringValue());
        assertFalse(text.stringValue().contains("org/apache/arrow"), text.stringValue());
      }
    }
    MethodHandles.Lookup lookup = MethodHandles.lookup().defineHiddenClass(bytes, true);
    assertTrue(lookup.lookupClass().isHidden());
    MethodHandle add =
        lookup.findStatic(
            lookup.lookupClass(),
            "add",
            MethodType.methodType(
                void.class,
                MemorySegment.class,
                MemorySegment.class,
                MemorySegment.class,
                int.class));

    int rows = 70; // not a multiple of any vector width
    try (NativeAllocator allocator = new NativeAllocator();
        MemoryScope scope = MemoryScope.create("smoke-classfile", ScopeRole.WORKER)) {
      MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
      MemoryOwner a = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      MemoryOwner b = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      MemoryOwner c = MemoryOwner.allocate(allocator, 512, MemoryPurpose.DATA, governor, scope);
      try (BufferLease aLease = a.lease();
          BufferLease bLease = b.lease();
          BufferLease cLease = c.lease()) {
        MemorySegment aSegment = aLease.segment();
        MemorySegment bSegment = bLease.segment();
        MemorySegment cSegment = cLease.segment();
        float[] expected = new float[rows];
        for (int i = 0; i < rows; i++) {
          float av = i + 0.25f;
          float bv = rows - i;
          aSegment.setAtIndex(ValueLayout.JAVA_FLOAT, i, av);
          bSegment.setAtIndex(ValueLayout.JAVA_FLOAT, i, bv);
          expected[i] = av + bv;
        }
        add.invokeExact(aSegment, bSegment, cSegment, rows);
        float[] result = new float[rows];
        for (int i = 0; i < rows; i++) {
          result[i] = cSegment.getAtIndex(ValueLayout.JAVA_FLOAT, i);
        }
        assertArrayEquals(expected, result);
      }
    }
  }
}
