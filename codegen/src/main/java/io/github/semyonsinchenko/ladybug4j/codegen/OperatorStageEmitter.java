package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.codegen.runtime.OperatorFrame;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageConstants;
import io.github.semyonsinchenko.ladybug4j.codegen.runtime.VectorOps;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.Label;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.MethodTypeDesc;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * The part of the stage emitter that emits operator stages (change 136): one class per {@link
 * OperatorStageIR}, implementing {@link CompiledOperatorStage}, through the JDK ClassFile API like
 * {@link StageBytecodeEmitter}, into the same package and under the same constant-pool rules.
 *
 * <p>The key hash phase is a counted loop over the frame's tuple rows that combines, left to right,
 * one private static method per key; a batch whose tuples are one contiguous range runs the same
 * loop over {@code from + t} instead of {@code tuples[t]}. Each key method is the loop's operand
 * access for its key type (a {@link VectorOps} load and the validity bit) and one {@code
 * invokestatic} of the key type's hash definition; a null key is the native null hash. A flat key
 * is hashed once before the loop. The class carries no operation of its own: every hash and combine
 * is a definition call.
 *
 * <p>Lifetime: one emission; not shared.
 */
final class OperatorStageEmitter {

  /** The operator emitter's version, part of every operator stage cache key. */
  static final int VERSION = 3;

  private static final ClassDesc CD_SEGMENT = desc(MemorySegment.class);
  private static final ClassDesc CD_FRAME = desc(OperatorFrame.class);
  private static final ClassDesc CD_CONSTANTS = desc(StageConstants.class);
  private static final ClassDesc CD_STAGE = desc(CompiledOperatorStage.class);
  private static final ClassDesc CD_OPS = desc(VectorOps.class);
  private static final ClassDesc CD_HASH = desc(HashDefinitions.class);
  private static final ClassDesc CD_INTERVAL = desc(IntervalDefinitions.class);
  private static final ClassDesc CD_INTS = ConstantDescs.CD_int.arrayType();
  private static final ClassDesc CD_BOOLS = ConstantDescs.CD_boolean.arrayType();
  private static final ClassDesc CD_SEGMENTS = CD_SEGMENT.arrayType();
  private static final MethodTypeDesc PHASE = MethodTypeDesc.of(ConstantDescs.CD_void, CD_FRAME);

  /** {@code key<k>(data, validity, aux, ids, base, nullable, row)}: one key's hash at a row. */
  private static final MethodTypeDesc KEY =
      MethodTypeDesc.of(
          ConstantDescs.CD_long,
          CD_SEGMENT,
          CD_SEGMENT,
          CD_SEGMENT,
          CD_SEGMENT,
          ConstantDescs.CD_int,
          ConstantDescs.CD_boolean,
          ConstantDescs.CD_int);

  private static final MethodTypeDesc LONG_AT =
      MethodTypeDesc.of(ConstantDescs.CD_long, CD_SEGMENT, ConstantDescs.CD_long);

  private final OperatorStageIR ir;
  private final ClassDesc self;

  private OperatorStageEmitter(OperatorStageIR ir, String simpleName) {
    this.ir = ir;
    this.self = ClassDesc.of(StageBytecodeEmitter.PACKAGE, simpleName);
  }

  /** The class bytes of {@code ir}'s stage, named {@code simpleName}. */
  static byte[] emit(OperatorIR ir, String simpleName) {
    return switch (ir) {
      case OperatorStageIR keys -> new OperatorStageEmitter(keys, simpleName).build();
      case AggregateUpdateIR update -> AggregateUpdateEmitter.emit(update, simpleName);
      case TopKIR topK -> TopKEmitter.emit(topK, simpleName);
    };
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
                  MethodTypeDesc.of(ConstantDescs.CD_void, CD_CONSTANTS),
                  ClassFile.ACC_PUBLIC,
                  cob ->
                      cob.aload(0)
                          .invokespecial(
                              ConstantDescs.CD_Object,
                              ConstantDescs.INIT_NAME,
                              ConstantDescs.MTD_void)
                          .return_());
              clb.withMethodBody("hashKeys", PHASE, ClassFile.ACC_PUBLIC, this::hashKeys);
              List<KeyType> keys = ir.keys();
              for (int k = 0; k < keys.size(); k++) {
                KeyType type = keys.get(k);
                clb.withMethodBody(
                    "key" + k,
                    KEY,
                    ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC,
                    cob -> keyHash(cob, type));
              }
            });
  }

  // Locals of hashKeys: this, frame, tuples, count, out, outBase, t, row, the hash (two slots),
  // then
  // seven per key: data, validity, aux, ids, base, nullable, flat, and the flat hash (two slots),
  // then the contiguous batch's first row.
  private static final int FRAME = 1;
  private static final int TUPLES = 2;
  private static final int COUNT = 3;
  private static final int OUT = 4;
  private static final int OUT_BASE = 5;
  private static final int T = 6;
  private static final int ROW = 7;
  private static final int HASH = 8;
  private static final int FIRST_KEY = 10;
  private static final int PER_KEY = 9;

  /** The contiguous batch's first row, in the local after every key's. */
  private int from() {
    return keyLocal(ir.keys().size(), 0);
  }

  private static int keyLocal(int key, int field) {
    return FIRST_KEY + key * PER_KEY + field;
  }

  private static final int DATA = 0;
  private static final int VALIDITY = 1;
  private static final int AUX = 2;
  private static final int IDS = 3;
  private static final int BASE = 4;
  private static final int NULLABLE = 5;
  private static final int FLAT = 6;
  private static final int FLAT_HASH = 7;

  /** {@code hashKeys(OperatorFrame)}: the frame into locals, flat keys once, then the rows loop. */
  private void hashKeys(CodeBuilder cob) {
    cob.aload(FRAME).getfield(CD_FRAME, "tuples", CD_INTS).astore(TUPLES);
    cob.aload(FRAME).getfield(CD_FRAME, "count", ConstantDescs.CD_int).istore(COUNT);
    cob.aload(FRAME).getfield(CD_FRAME, "hashData", CD_SEGMENT).astore(OUT);
    cob.aload(FRAME).getfield(CD_FRAME, "hashBase", ConstantDescs.CD_int).istore(OUT_BASE);
    int keys = ir.keys().size();
    for (int k = 0; k < keys; k++) {
      loadSegment(cob, "keyData", k, keyLocal(k, DATA));
      loadSegment(cob, "keyValidity", k, keyLocal(k, VALIDITY));
      // A string key's offsets, an internal ID's table IDs; unused by the other types.
      loadSegment(
          cob,
          ir.keys().get(k) == KeyType.INTERNAL_ID ? "keyTableIds" : "keyOffsets",
          k,
          keyLocal(k, AUX));
      loadSegment(cob, "keyIdOffsets", k, keyLocal(k, IDS));
      cob.aload(FRAME).getfield(CD_FRAME, "keyBase", CD_INTS).loadConstant(k).iaload();
      cob.istore(keyLocal(k, BASE));
      cob.aload(FRAME).getfield(CD_FRAME, "keyMayHaveNulls", CD_BOOLS).loadConstant(k).baload();
      cob.istore(keyLocal(k, NULLABLE));
      cob.aload(FRAME).getfield(CD_FRAME, "keyFlat", CD_INTS).loadConstant(k).iaload();
      cob.istore(keyLocal(k, FLAT));
      // A flat key is hashed once; an unflat key's slot keeps zero and is never read.
      Label unflat = cob.newLabel();
      Label done = cob.newLabel();
      cob.iload(keyLocal(k, FLAT)).iflt(unflat);
      callKey(cob, k, keyLocal(k, FLAT));
      cob.lstore(keyLocal(k, FLAT_HASH)).goto_(done);
      cob.labelBinding(unflat);
      cob.lconst_0().lstore(keyLocal(k, FLAT_HASH));
      cob.labelBinding(done);
    }
    // A contiguous batch reads row from + t, as the interpreted hash's range loop does; any other
    // reads tuples[t]. Both loops run the same row body.
    Label indirect = cob.newLabel();
    Label end = cob.newLabel();
    cob.aload(FRAME).getfield(CD_FRAME, "tuplesFrom", ConstantDescs.CD_int).istore(from());
    cob.iload(from()).iflt(indirect);
    rowsLoop(cob, true);
    cob.goto_(end);
    cob.labelBinding(indirect);
    rowsLoop(cob, false);
    cob.labelBinding(end);
    cob.return_();
  }

  /** The loop over the batch's tuples: each row's combined key hash into the hash vector. */
  private void rowsLoop(CodeBuilder cob, boolean contiguous) {
    int keys = ir.keys().size();
    Label test = cob.newLabel();
    Label body = cob.newLabel();
    cob.iconst_0().istore(T).goto_(test);
    cob.labelBinding(body);
    if (contiguous) {
      cob.iload(from()).iload(T).iadd().istore(ROW);
    } else {
      cob.aload(TUPLES).iload(T).iaload().istore(ROW);
    }
    keyAtRow(cob, 0);
    cob.lstore(HASH);
    for (int k = 1; k < keys; k++) {
      // combine(previous, key), left to right.
      cob.lload(HASH);
      keyAtRow(cob, k);
      cob.invokestatic(
          CD_HASH,
          "combine",
          MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long, ConstantDescs.CD_long));
      cob.lstore(HASH);
    }
    cob.aload(OUT).iload(OUT_BASE).iload(ROW).iadd().i2l().lload(HASH);
    cob.invokestatic(
        CD_OPS,
        "setLong",
        MethodTypeDesc.of(
            ConstantDescs.CD_void, CD_SEGMENT, ConstantDescs.CD_long, ConstantDescs.CD_long));
    cob.iinc(T, 1);
    cob.labelBinding(test);
    cob.iload(T).iload(COUNT).if_icmplt(body);
  }

  private static void loadSegment(CodeBuilder cob, String field, int key, int local) {
    cob.aload(FRAME).getfield(CD_FRAME, field, CD_SEGMENTS).loadConstant(key).aaload();
    cob.astore(local);
  }

  /** Pushes key {@code k}'s hash at {@code row}: its flat hash, or its key method at the row. */
  private void keyAtRow(CodeBuilder cob, int k) {
    Label unflat = cob.newLabel();
    Label done = cob.newLabel();
    cob.iload(keyLocal(k, FLAT)).iflt(unflat);
    cob.lload(keyLocal(k, FLAT_HASH)).goto_(done);
    cob.labelBinding(unflat);
    callKey(cob, k, ROW);
    cob.labelBinding(done);
  }

  /** Calls key {@code k}'s method at the row held in int local {@code rowLocal}. */
  private void callKey(CodeBuilder cob, int k, int rowLocal) {
    cob.aload(keyLocal(k, DATA))
        .aload(keyLocal(k, VALIDITY))
        .aload(keyLocal(k, AUX))
        .aload(keyLocal(k, IDS))
        .iload(keyLocal(k, BASE))
        .iload(keyLocal(k, NULLABLE))
        .iload(rowLocal);
    cob.invokestatic(self, "key" + k, KEY);
  }

  // Parameters of a key method.
  private static final int K_DATA = 0;
  private static final int K_VALIDITY = 1;
  private static final int K_AUX = 2;
  private static final int K_IDS = 3;
  private static final int K_BASE = 4;
  private static final int K_NULLABLE = 5;
  private static final int K_ROW = 6;
  private static final int K_INDEX = 7;

  /**
   * {@code key<k>}: the native null hash for a null row, else the key type's hash definition of the
   * row's value, read as the interpreted vector hash reads it.
   */
  private static void keyHash(CodeBuilder cob, KeyType type) {
    Label valid = cob.newLabel();
    // index = (long) base + row
    cob.iload(K_BASE).i2l().iload(K_ROW).i2l().ladd().lstore(K_INDEX);
    cob.iload(K_NULLABLE).ifeq(valid);
    cob.aload(K_VALIDITY).lload(K_INDEX);
    cob.invokestatic(
        CD_OPS,
        "bit",
        MethodTypeDesc.of(ConstantDescs.CD_boolean, CD_SEGMENT, ConstantDescs.CD_long));
    cob.ifne(valid);
    cob.loadConstant(NativeFormat.HASH_NULL).lreturn();
    cob.labelBinding(valid);
    MethodTypeDesc integer = MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long);
    switch (type) {
      case BOOL -> {
        cob.aload(K_DATA).lload(K_INDEX);
        cob.invokestatic(
            CD_OPS,
            "bit",
            MethodTypeDesc.of(ConstantDescs.CD_boolean, CD_SEGMENT, ConstantDescs.CD_long));
        cob.invokestatic(
            CD_HASH,
            "hashBool",
            MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_boolean));
      }
      case INT8, UINT8 -> {
        load(cob, "byteAt", ConstantDescs.CD_byte);
        if (type == KeyType.UINT8) {
          cob.loadConstant(0xFF).iand();
        }
        cob.i2l();
        cob.invokestatic(CD_HASH, "hashInteger", integer);
      }
      case INT16, UINT16 -> {
        load(cob, "shortAt", ConstantDescs.CD_short);
        if (type == KeyType.UINT16) {
          cob.loadConstant(0xFFFF).iand();
        }
        cob.i2l();
        cob.invokestatic(CD_HASH, "hashInteger", integer);
      }
      case INT32, UINT32 -> {
        load(cob, "intAt", ConstantDescs.CD_int);
        cob.i2l();
        if (type == KeyType.UINT32) {
          cob.loadConstant(0xFFFF_FFFFL).land();
        }
        cob.invokestatic(CD_HASH, "hashInteger", integer);
      }
      case INT64, UINT64 -> {
        load(cob, "longAt", ConstantDescs.CD_long);
        cob.invokestatic(CD_HASH, "hashInteger", integer);
      }
      case FLOAT -> {
        load(cob, "floatAt", ConstantDescs.CD_float);
        cob.invokestatic(
            CD_HASH, "hashFloat", MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_float));
      }
      case DOUBLE -> {
        load(cob, "doubleAt", ConstantDescs.CD_double);
        cob.invokestatic(
            CD_HASH,
            "hashDouble",
            MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_double));
      }
      case INT128, UINT128, INTERVAL -> {
        load(cob, "int128LowAt", ConstantDescs.CD_long);
        load(cob, "int128HighAt", ConstantDescs.CD_long);
        MethodTypeDesc words =
            MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long, ConstantDescs.CD_long);
        if (type == KeyType.INTERVAL) {
          cob.invokestatic(CD_INTERVAL, "hashInterval", words);
        } else {
          cob.invokestatic(CD_HASH, "hashInt128", words);
        }
      }
      case INTERNAL_ID -> {
        cob.aload(K_AUX).lload(K_INDEX).invokestatic(CD_OPS, "longAt", LONG_AT);
        cob.aload(K_IDS).lload(K_INDEX).invokestatic(CD_OPS, "longAt", LONG_AT);
        cob.invokestatic(
            CD_HASH,
            "hashInternalId",
            MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long, ConstantDescs.CD_long));
      }
      case STRING -> {
        // range = utf8Range(data, offsets, base, row); hashString(data, start, length)
        cob.aload(K_DATA).aload(K_AUX).iload(K_BASE).iload(K_ROW);
        cob.invokestatic(
            CD_OPS,
            "utf8Range",
            MethodTypeDesc.of(
                ConstantDescs.CD_long,
                CD_SEGMENT,
                CD_SEGMENT,
                ConstantDescs.CD_int,
                ConstantDescs.CD_int));
        cob.lstore(K_INDEX);
        cob.aload(K_DATA);
        cob.lload(K_INDEX)
            .invokestatic(
                CD_OPS,
                "utf8Start",
                MethodTypeDesc.of(ConstantDescs.CD_long, ConstantDescs.CD_long));
        cob.lload(K_INDEX)
            .invokestatic(
                CD_OPS,
                "utf8Length",
                MethodTypeDesc.of(ConstantDescs.CD_int, ConstantDescs.CD_long));
        cob.invokestatic(
            CD_HASH,
            "hashString",
            MethodTypeDesc.of(
                ConstantDescs.CD_long, CD_SEGMENT, ConstantDescs.CD_long, ConstantDescs.CD_int));
      }
    }
    cob.lreturn();
  }

  /** Pushes {@code VectorOps.<method>(data, index)}. */
  private static void load(CodeBuilder cob, String method, ClassDesc result) {
    cob.aload(K_DATA).lload(K_INDEX);
    cob.invokestatic(CD_OPS, method, MethodTypeDesc.of(result, CD_SEGMENT, ConstantDescs.CD_long));
  }
}
