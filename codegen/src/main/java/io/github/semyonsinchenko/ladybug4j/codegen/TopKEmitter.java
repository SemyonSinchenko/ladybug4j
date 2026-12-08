package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OrderKeyOps;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.OrderKeyDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.OrderKeySchema;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.MemorySegment;

/**
 * The part of the stage emitter that emits top-k stages (change 136): one class per {@link TopKIR},
 * implementing {@link CompiledOperatorStage}.
 *
 * <ul>
 *   <li>{@code encodeKeys}: one counted loop over the batch's kept rows that calls, per key, its
 *       private static {@code key<k>} method with the record offset of the row's key; so every key
 *       of a row is written in one pass. A key method is the null pattern of its form, or the
 *       value's load, one {@link OrderKeyDefinitions} (or {@link IntervalDefinitions})
 *       normalization and the big-endian stores of {@link OrderKeyOps}; a string key's prefix goes
 *       through its value-form owner.
 *   <li>{@code keepFirstKeysAtMost}, for a schema that pre-filters: the first key's normalized word
 *       of each row against the boundary record's, behind the null byte, compacting the positions
 *       in place, as {@code FixedWidthValues.keepOrderKeysAtMost} does.
 * </ul>
 *
 * The direction of each key is a constant of the class: the flag byte and the inversion mask.
 *
 * <p>Lifetime: one emission; not shared.
 */
final class TopKEmitter {

  private static final ClassDesc CD_SEGMENT = desc(MemorySegment.class);
  private static final ClassDesc CD_FRAME = desc(OperatorFrame.class);
  private static final ClassDesc CD_CONSTANTS = desc(StageConstants.class);
  private static final ClassDesc CD_STAGE = desc(CompiledOperatorStage.class);
  private static final ClassDesc CD_OPS = desc(VectorOps.class);
  private static final ClassDesc CD_KEYS = desc(OrderKeyOps.class);
  private static final ClassDesc CD_ORDER = desc(OrderKeyDefinitions.class);
  private static final ClassDesc CD_INTERVAL = desc(IntervalDefinitions.class);
  private static final ClassDesc CD_INTS = ConstantDescs.CD_int.arrayType();
  private static final ClassDesc CD_BOOLS = ConstantDescs.CD_boolean.arrayType();
  private static final ClassDesc CD_SEGMENTS = CD_SEGMENT.arrayType();
  private static final ClassDesc J = ConstantDescs.CD_long;
  private static final ClassDesc I = ConstantDescs.CD_int;
  private static final ClassDesc Z = ConstantDescs.CD_boolean;
  private static final ClassDesc S = ConstantDescs.CD_short;
  private static final ClassDesc B = ConstantDescs.CD_byte;
  private static final ClassDesc D = ConstantDescs.CD_double;
  private static final ClassDesc F = ConstantDescs.CD_float;
  private static final ClassDesc V = ConstantDescs.CD_void;

  /** {@code key<k>(records, at, data, validity, offsets, base, nullable, position)}. */
  private static final MethodTypeDesc KEY =
      MethodTypeDesc.of(V, CD_SEGMENT, J, CD_SEGMENT, CD_SEGMENT, CD_SEGMENT, I, Z, I);

  // Locals of key<k>.
  private static final int K_RECORDS = 0;
  private static final int K_AT = 1;
  private static final int K_DATA = 3;
  private static final int K_VALIDITY = 4;
  private static final int K_OFFSETS = 5;
  private static final int K_BASE = 6;
  private static final int K_NULLABLE = 7;
  private static final int K_POSITION = 8;
  private static final int K_LOW = 9;
  private static final int K_HIGH = 11;

  // Locals of encodeKeys(frame).
  private static final int FRAME = 1;
  private static final int E_COUNT = 2;
  private static final int E_RECORDS = 3;
  private static final int E_AT = 4;
  private static final int E_I = 6;
  private static final int E_FIRST_KEY = 7;
  private static final int E_PER_KEY = 6;

  // Locals of keepFirstKeysAtMost(frame).
  private static final int P_COUNT = 2;
  private static final int P_POSITIONS = 3;
  private static final int P_RECORDS = 4;
  private static final int P_BOUNDARY_AT = 5;
  private static final int P_BOUNDARY_NULL = 7;
  private static final int P_BOUNDARY_WORD = 8;
  private static final int P_DATA = 10;
  private static final int P_VALIDITY = 11;
  private static final int P_BASE = 12;
  private static final int P_NULLABLE = 13;
  private static final int P_KEPT = 14;
  private static final int P_I = 15;
  private static final int P_POSITION = 16;
  private static final int P_NULL_BYTE = 17;
  private static final int P_WORD = 18;

  private final TopKIR ir;
  private final ClassDesc self;

  private TopKEmitter(TopKIR ir, String simpleName) {
    this.ir = ir;
    this.self = ClassDesc.of(StageBytecodeEmitter.PACKAGE, simpleName);
  }

  /** The class bytes of {@code ir}'s stage, named {@code simpleName}. */
  static byte[] emit(TopKIR ir, String simpleName) {
    return new TopKEmitter(ir, simpleName).build();
  }

  private static ClassDesc desc(Class<?> type) {
    return ClassDesc.of(type.getName());
  }

  private byte[] build() {
    return ClassFile.of()
        .build(
            self,
            clb -> {
              clb.withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_FINAL | ClassFile.ACC_SUPER);
              clb.withSuperclass(ConstantDescs.CD_Object);
              clb.withInterfaceSymbols(CD_STAGE);
              clb.withMethodBody(
                  ConstantDescs.INIT_NAME,
                  MethodTypeDesc.of(V, CD_CONSTANTS),
                  ClassFile.ACC_PUBLIC,
                  cob ->
                      cob.aload(0)
                          .invokespecial(
                              ConstantDescs.CD_Object,
                              ConstantDescs.INIT_NAME,
                              ConstantDescs.MTD_void)
                          .return_());
              clb.withMethodBody(
                  "encodeKeys", MethodTypeDesc.of(V, CD_FRAME), ClassFile.ACC_PUBLIC, this::encode);
              if (ir.prefilter()) {
                clb.withMethodBody(
                    "keepFirstKeysAtMost",
                    MethodTypeDesc.of(I, CD_FRAME),
                    ClassFile.ACC_PUBLIC,
                    this::prefilter);
              }
              for (int k = 0; k < ir.keys().size(); k++) {
                OrderKeySchema.OrderKey key = ir.keys().get(k);
                clb.withMethodBody(
                    "key" + k,
                    KEY,
                    ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
                    cob -> key(cob, key));
              }
            });
  }

  private static int keyLocal(int key, int field) {
    return E_FIRST_KEY + key * E_PER_KEY + field;
  }

  /** {@code encodeKeys(frame)}: every key of each kept row, row by row. */
  private void encode(CodeBuilder cob) {
    long stride = ir.recordBytes();
    cob.aload(FRAME).getfield(CD_FRAME, "count", I).istore(E_COUNT);
    cob.aload(FRAME).getfield(CD_FRAME, "records", CD_SEGMENT).astore(E_RECORDS);
    cob.aload(FRAME).getfield(CD_FRAME, "first", J).loadConstant(stride).lmul().lstore(E_AT);
    for (int k = 0; k < ir.keys().size(); k++) {
      frameElement(cob, "keyData", CD_SEGMENTS, k);
      cob.astore(keyLocal(k, 0));
      frameElement(cob, "keyValidity", CD_SEGMENTS, k);
      cob.astore(keyLocal(k, 1));
      frameElement(cob, "keyOffsets", CD_SEGMENTS, k);
      cob.astore(keyLocal(k, 2));
      cob.aload(FRAME).getfield(CD_FRAME, "keyBase", CD_INTS).loadConstant(k).iaload();
      cob.istore(keyLocal(k, 3));
      cob.aload(FRAME).getfield(CD_FRAME, "keyMayHaveNulls", CD_BOOLS).loadConstant(k).baload();
      cob.istore(keyLocal(k, 4));
      frameElement(cob, "keyRows", CD_INTS.arrayType(), k);
      cob.astore(keyLocal(k, 5));
    }
    Label test = cob.newLabel();
    Label body = cob.newLabel();
    cob.iconst_0().istore(E_I).goto_(test);
    cob.labelBinding(body);
    for (int k = 0; k < ir.keys().size(); k++) {
      cob.aload(E_RECORDS);
      cob.lload(E_AT).loadConstant((long) ir.keys().get(k).offset()).ladd();
      cob.aload(keyLocal(k, 0)).aload(keyLocal(k, 1)).aload(keyLocal(k, 2));
      cob.iload(keyLocal(k, 3)).iload(keyLocal(k, 4));
      cob.aload(keyLocal(k, 5)).iload(E_I).iaload();
      cob.invokestatic(self, "key" + k, KEY);
    }
    cob.lload(E_AT).loadConstant(stride).ladd().lstore(E_AT);
    cob.iinc(E_I, 1);
    cob.labelBinding(test);
    cob.iload(E_I).iload(E_COUNT).if_icmplt(body);
    cob.return_();
  }

  private static void frameElement(CodeBuilder cob, String field, ClassDesc type, int index) {
    cob.aload(FRAME).getfield(CD_FRAME, field, type).loadConstant(index).aaload();
  }

  /** {@code key<k>}: the key's null pattern, or its normalized value, at {@code at}. */
  private static void key(CodeBuilder cob, OrderKeySchema.OrderKey key) {
    boolean desc = key.descending();
    Label value = cob.newLabel();
    cob.iload(K_NULLABLE).ifeq(value);
    cob.aload(K_VALIDITY);
    row(cob);
    cob.invokestatic(CD_OPS, "bit", MethodTypeDesc.of(Z, CD_SEGMENT, J)).ifne(value);
    nullKey(cob, key.form(), desc);
    cob.return_();
    cob.labelBinding(value);
    valueKey(cob, key);
    cob.return_();
  }

  /** Pushes the key's buffer row, {@code (long) base + position}. */
  private static void row(CodeBuilder cob) {
    cob.iload(K_BASE).iload(K_POSITION).iadd().i2l();
  }

  /** Pushes {@code records, at + delta}. */
  private static void at(CodeBuilder cob, long delta) {
    cob.aload(K_RECORDS).lload(K_AT);
    if (delta != 0) {
      cob.loadConstant(delta).ladd();
    }
  }

  private static void setByte(CodeBuilder cob) {
    cob.invokestatic(CD_KEYS, "setByte", MethodTypeDesc.of(V, CD_SEGMENT, J, B));
  }

  private static void setShort(CodeBuilder cob) {
    cob.invokestatic(CD_KEYS, "setShort", MethodTypeDesc.of(V, CD_SEGMENT, J, S));
  }

  private static void setInt(CodeBuilder cob) {
    cob.invokestatic(CD_KEYS, "setInt", MethodTypeDesc.of(V, CD_SEGMENT, J, I));
  }

  private static void setLong(CodeBuilder cob) {
    cob.invokestatic(CD_KEYS, "setLong", MethodTypeDesc.of(V, CD_SEGMENT, J, J));
  }

  /** A null key: every byte the inverse of a value's, as the interpreted encoders write it. */
  private static void nullKey(CodeBuilder cob, ValueForm form, boolean desc) {
    int flag = desc ? 0xFF : 0;
    long mask = desc ? -1L : 0L;
    switch (form) {
      case BOOLEAN -> {
        at(cob, 0);
        cob.loadConstant((int) (short) (desc ? 0 : 0xFFFF));
        setShort(cob);
        return;
      }
      case UTF8 -> {
        at(cob, 0);
        cob.loadConstant(desc ? 1 : 0);
        cob.invokestatic(CD_KEYS, "utf8NullKey", MethodTypeDesc.of(V, CD_SEGMENT, J, Z));
        return;
      }
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {}
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no order key for " + form);
    }
    at(cob, 0);
    cob.loadConstant((int) (byte) ~flag);
    setByte(cob);
    at(cob, 1);
    switch (form) {
      case FIXED_8, FIXED_16 -> {
        cob.loadConstant(~mask);
        setLong(cob);
        if (form == ValueForm.FIXED_16) {
          at(cob, 9);
          cob.loadConstant(~mask);
          setLong(cob);
        }
      }
      case FIXED_4 -> {
        cob.loadConstant((int) ~mask);
        setInt(cob);
      }
      case FIXED_2 -> {
        cob.loadConstant((int) (short) ~(desc ? 0xFFFF : 0));
        setShort(cob);
      }
      case FIXED_1 -> {
        cob.loadConstant((int) (byte) ~(desc ? 0xFF : 0));
        setByte(cob);
      }
      case BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no fixed order key for " + form);
    }
  }

  /** A valid key: the null byte, then the normalized value, big-endian. */
  private static void valueKey(CodeBuilder cob, OrderKeySchema.OrderKey key) {
    ValueForm form = key.form();
    boolean desc = key.descending();
    switch (form) {
      case BOOLEAN -> {
        at(cob, 0);
        cob.aload(K_DATA);
        row(cob);
        cob.invokestatic(CD_OPS, "bit", MethodTypeDesc.of(Z, CD_SEGMENT, J));
        cob.loadConstant(desc ? 0xFFFF : 0);
        cob.invokestatic(CD_ORDER, "normalizeBool", MethodTypeDesc.of(S, Z, I));
        setShort(cob);
        return;
      }
      case UTF8 -> {
        cob.aload(K_DATA).aload(K_OFFSETS).iload(K_BASE).iload(K_POSITION);
        cob.invokestatic(CD_OPS, "utf8Range", MethodTypeDesc.of(J, CD_SEGMENT, CD_SEGMENT, I, I));
        cob.lstore(K_LOW);
        at(cob, 0);
        cob.aload(K_DATA);
        cob.lload(K_LOW).invokestatic(CD_OPS, "utf8Start", MethodTypeDesc.of(J, J));
        cob.lload(K_LOW).invokestatic(CD_OPS, "utf8Length", MethodTypeDesc.of(I, J)).i2l();
        cob.loadConstant(desc ? 1 : 0);
        cob.invokestatic(
            CD_KEYS, "utf8Key", MethodTypeDesc.of(V, CD_SEGMENT, J, CD_SEGMENT, J, J, Z));
        return;
      }
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> {}
      case INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no order key for " + form);
    }
    at(cob, 0);
    cob.loadConstant((int) (byte) (desc ? 0xFF : 0));
    setByte(cob);
    if (form == ValueForm.FIXED_16) {
      wideKey(cob, key);
      return;
    }
    at(cob, 1);
    normalizedWord(cob, key);
    switch (form) {
      case FIXED_8 -> setLong(cob);
      case FIXED_4 -> setInt(cob);
      case FIXED_2 -> setShort(cob);
      case FIXED_1 -> setByte(cob);
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no one-word order key for " + form);
    }
  }

  /**
   * Pushes the normalized word of a valid 8-, 4-, 2- or 1-byte key read at {@code data, row}: a
   * {@code long}, {@code int}, {@code short} or {@code byte}.
   */
  private static void normalizedWord(CodeBuilder cob, OrderKeySchema.OrderKey key) {
    boolean desc = key.descending();
    cob.aload(K_DATA);
    row(cob);
    switch (key.form()) {
      case FIXED_8 -> {
        if (key.floating()) {
          cob.invokestatic(CD_OPS, "doubleAt", MethodTypeDesc.of(D, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1L : 0L);
          cob.invokestatic(CD_ORDER, "normalizeDouble", MethodTypeDesc.of(J, D, J));
        } else {
          cob.invokestatic(CD_OPS, "longAt", MethodTypeDesc.of(J, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1L : 0L);
          cob.invokestatic(
              CD_ORDER,
              key.unsigned() ? "normalizeUInt64" : "normalizeInt64",
              MethodTypeDesc.of(J, J, J));
        }
      }
      case FIXED_4 -> {
        if (key.floating()) {
          cob.invokestatic(CD_OPS, "floatAt", MethodTypeDesc.of(F, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1 : 0);
          cob.invokestatic(CD_ORDER, "normalizeFloat", MethodTypeDesc.of(I, F, I));
        } else {
          cob.invokestatic(CD_OPS, "intAt", MethodTypeDesc.of(I, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1 : 0);
          cob.invokestatic(
              CD_ORDER,
              key.unsigned() ? "normalizeUInt32" : "normalizeInt32",
              MethodTypeDesc.of(I, I, I));
        }
      }
      case FIXED_2 -> {
        cob.invokestatic(CD_OPS, "shortAt", MethodTypeDesc.of(S, CD_SEGMENT, J));
        cob.loadConstant(desc ? 0xFFFF : 0);
        cob.invokestatic(
            CD_ORDER,
            key.unsigned() ? "normalizeUInt16" : "normalizeInt16",
            MethodTypeDesc.of(S, S, I));
      }
      case FIXED_1 -> {
        cob.invokestatic(CD_OPS, "byteAt", MethodTypeDesc.of(B, CD_SEGMENT, J));
        cob.loadConstant(desc ? 0xFF : 0);
        cob.invokestatic(
            CD_ORDER,
            key.unsigned() ? "normalizeUInt8" : "normalizeInt8",
            MethodTypeDesc.of(B, B, I));
      }
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no one-word order key for " + key.form());
    }
  }

  /** A 16-byte key's two words: an {@code INT128}, a {@code UINT128} or an {@code INTERVAL}. */
  private static void wideKey(CodeBuilder cob, OrderKeySchema.OrderKey key) {
    long mask = key.descending() ? -1L : 0L;
    MethodTypeDesc wordAt = MethodTypeDesc.of(J, CD_SEGMENT, J);
    cob.aload(K_DATA);
    row(cob);
    cob.invokestatic(CD_OPS, "int128LowAt", wordAt).lstore(K_LOW);
    cob.aload(K_DATA);
    row(cob);
    cob.invokestatic(CD_OPS, "int128HighAt", wordAt).lstore(K_HIGH);
    at(cob, 1);
    if (key.interval()) {
      cob.lload(K_LOW).lload(K_HIGH).loadConstant(mask);
      cob.invokestatic(CD_INTERVAL, "orderKeyDays", MethodTypeDesc.of(J, J, J, J));
    } else {
      cob.lload(K_HIGH).loadConstant(mask);
      cob.invokestatic(
          CD_ORDER,
          key.unsigned() ? "normalizeUInt128High" : "normalizeInt128High",
          MethodTypeDesc.of(J, J, J));
    }
    setLong(cob);
    at(cob, 9);
    if (key.interval()) {
      cob.lload(K_HIGH).loadConstant(mask);
      cob.invokestatic(CD_INTERVAL, "orderKeyMicro", MethodTypeDesc.of(J, J, J));
    } else {
      cob.lload(K_LOW).loadConstant(mask);
      cob.invokestatic(
          CD_ORDER,
          key.unsigned() ? "normalizeUInt128Low" : "normalizeInt128Low",
          MethodTypeDesc.of(J, J, J));
    }
    setLong(cob);
  }

  /**
   * {@code keepFirstKeysAtMost(frame)}: the first key's normalized word of each row, widened to an
   * unsigned {@code long}, against the boundary's, behind the null byte; kept rows move forward.
   */
  private void prefilter(CodeBuilder cob) {
    OrderKeySchema.OrderKey key = ir.keys().getFirst();
    ValueForm form = key.form();
    if (!TopKIR.wordForm(form)) {
      throw new IllegalArgumentException("no boundary pre-filter for " + form);
    }
    boolean desc = key.descending();
    int flag = desc ? 0xFF : 0;
    cob.aload(FRAME).getfield(CD_FRAME, "count", I).istore(P_COUNT);
    cob.aload(FRAME).getfield(CD_FRAME, "tuples", CD_INTS).astore(P_POSITIONS);
    cob.aload(FRAME).getfield(CD_FRAME, "records", CD_SEGMENT).astore(P_RECORDS);
    cob.aload(FRAME).getfield(CD_FRAME, "boundaryAt", J).lstore(P_BOUNDARY_AT);
    cob.aload(P_RECORDS).lload(P_BOUNDARY_AT);
    cob.invokestatic(CD_KEYS, "byteAt", MethodTypeDesc.of(I, CD_SEGMENT, J));
    cob.istore(P_BOUNDARY_NULL);
    cob.aload(P_RECORDS).lload(P_BOUNDARY_AT).loadConstant(1L).ladd();
    switch (form) {
      case FIXED_8 -> cob.invokestatic(CD_KEYS, "longAt", MethodTypeDesc.of(J, CD_SEGMENT, J));
      case FIXED_4 -> {
        cob.invokestatic(CD_KEYS, "intAt", MethodTypeDesc.of(I, CD_SEGMENT, J));
        cob.i2l().loadConstant(0xFFFF_FFFFL).land();
      }
      case FIXED_2 ->
          cob.invokestatic(CD_KEYS, "shortAt", MethodTypeDesc.of(I, CD_SEGMENT, J)).i2l();
      case FIXED_1 ->
          cob.invokestatic(CD_KEYS, "byteAt", MethodTypeDesc.of(I, CD_SEGMENT, J)).i2l();
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no boundary pre-filter for " + form);
    }
    cob.lstore(P_BOUNDARY_WORD);
    frameElement(cob, "keyData", CD_SEGMENTS, 0);
    cob.astore(P_DATA);
    frameElement(cob, "keyValidity", CD_SEGMENTS, 0);
    cob.astore(P_VALIDITY);
    cob.aload(FRAME).getfield(CD_FRAME, "keyBase", CD_INTS).iconst_0().iaload().istore(P_BASE);
    cob.aload(FRAME).getfield(CD_FRAME, "keyMayHaveNulls", CD_BOOLS).iconst_0().baload();
    cob.istore(P_NULLABLE);
    cob.iconst_0().istore(P_KEPT);
    Label test = cob.newLabel();
    Label body = cob.newLabel();
    Label next = cob.newLabel();
    Label valid = cob.newLabel();
    Label compare = cob.newLabel();
    Label keep = cob.newLabel();
    cob.iconst_0().istore(P_I).goto_(test);
    cob.labelBinding(body);
    cob.aload(P_POSITIONS).iload(P_I).iaload().istore(P_POSITION);
    cob.iload(P_NULLABLE).ifeq(valid);
    cob.aload(P_VALIDITY).iload(P_BASE).iload(P_POSITION).iadd().i2l();
    cob.invokestatic(CD_OPS, "bit", MethodTypeDesc.of(Z, CD_SEGMENT, J)).ifne(valid);
    cob.loadConstant(flag ^ 0xFF).istore(P_NULL_BYTE);
    cob.loadConstant(nullWord(form, desc)).lstore(P_WORD);
    cob.goto_(compare);
    cob.labelBinding(valid);
    cob.loadConstant(flag).istore(P_NULL_BYTE);
    prefilterWord(cob, key);
    cob.lstore(P_WORD);
    cob.labelBinding(compare);
    cob.iload(P_NULL_BYTE).iload(P_BOUNDARY_NULL).if_icmplt(keep);
    cob.iload(P_NULL_BYTE).iload(P_BOUNDARY_NULL).if_icmpne(next);
    cob.lload(P_WORD).lload(P_BOUNDARY_WORD);
    if (form == ValueForm.FIXED_8) {
      cob.invokestatic(ConstantDescs.CD_Long, "compareUnsigned", MethodTypeDesc.of(I, J, J));
    } else {
      cob.lcmp();
    }
    cob.ifgt(next);
    cob.labelBinding(keep);
    cob.aload(P_POSITIONS).iload(P_KEPT).iload(P_POSITION).iastore();
    cob.iinc(P_KEPT, 1);
    cob.labelBinding(next);
    cob.iinc(P_I, 1);
    cob.labelBinding(test);
    cob.iload(P_I).iload(P_COUNT).if_icmplt(body);
    cob.iload(P_KEPT).ireturn();
  }

  /** Pushes the first key's normalized word at {@code positions[i]}, as an unsigned long. */
  private static void prefilterWord(CodeBuilder cob, OrderKeySchema.OrderKey key) {
    boolean desc = key.descending();
    cob.aload(P_DATA).iload(P_BASE).iload(P_POSITION).iadd().i2l();
    switch (key.form()) {
      case FIXED_8 -> {
        if (key.floating()) {
          cob.invokestatic(CD_OPS, "doubleAt", MethodTypeDesc.of(D, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1L : 0L);
          cob.invokestatic(CD_ORDER, "normalizeDouble", MethodTypeDesc.of(J, D, J));
        } else {
          cob.invokestatic(CD_OPS, "longAt", MethodTypeDesc.of(J, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1L : 0L);
          cob.invokestatic(
              CD_ORDER,
              key.unsigned() ? "normalizeUInt64" : "normalizeInt64",
              MethodTypeDesc.of(J, J, J));
        }
      }
      case FIXED_4 -> {
        if (key.floating()) {
          cob.invokestatic(CD_OPS, "floatAt", MethodTypeDesc.of(F, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1 : 0);
          cob.invokestatic(CD_ORDER, "normalizeFloat", MethodTypeDesc.of(I, F, I));
        } else {
          cob.invokestatic(CD_OPS, "intAt", MethodTypeDesc.of(I, CD_SEGMENT, J));
          cob.loadConstant(desc ? -1 : 0);
          cob.invokestatic(
              CD_ORDER,
              key.unsigned() ? "normalizeUInt32" : "normalizeInt32",
              MethodTypeDesc.of(I, I, I));
        }
        cob.i2l().loadConstant(0xFFFF_FFFFL).land();
      }
      case FIXED_2 -> {
        cob.invokestatic(CD_OPS, "shortAt", MethodTypeDesc.of(S, CD_SEGMENT, J));
        cob.loadConstant(desc ? 0xFFFF : 0);
        cob.invokestatic(
            CD_ORDER,
            key.unsigned() ? "normalizeUInt16" : "normalizeInt16",
            MethodTypeDesc.of(S, S, I));
        cob.loadConstant(0xFFFF).iand().i2l();
      }
      case FIXED_1 -> {
        cob.invokestatic(CD_OPS, "byteAt", MethodTypeDesc.of(B, CD_SEGMENT, J));
        cob.loadConstant(desc ? 0xFF : 0);
        cob.invokestatic(
            CD_ORDER,
            key.unsigned() ? "normalizeUInt8" : "normalizeInt8",
            MethodTypeDesc.of(B, B, I));
        cob.loadConstant(0xFF).iand().i2l();
      }
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no boundary pre-filter for " + key.form());
    }
  }

  /** A null key's word behind its null byte, as an unsigned long. */
  private static long nullWord(ValueForm form, boolean desc) {
    return switch (form) {
      case FIXED_8 -> desc ? 0L : -1L;
      case FIXED_4 -> Integer.toUnsignedLong(desc ? 0 : -1);
      case FIXED_2 -> Short.toUnsignedInt((short) ~(desc ? 0xFFFF : 0));
      case FIXED_1 -> Byte.toUnsignedInt((byte) ~(desc ? 0xFF : 0));
      case FIXED_16, BOOLEAN, UTF8, INTERNAL_ID, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("no boundary pre-filter for " + form);
    };
  }
}
