package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.ExecutionEnd;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.hash.VectorHashFunctions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyEquality;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * One open {@link HashTable} under its own query scope, with typed key vectors, one nullable {@code
 * INT64} payload that numbers the appended rows, and helpers to append rows per worker and to look
 * keys up through the table's own chain walk or direct array.
 *
 * <p>Key values are Java objects: {@code Boolean}, {@code Long} for every integer type (truncated
 * to the width), {@code Double} for {@code FLOAT} and {@code DOUBLE}, {@code String}, and {@code
 * long[] {tableId, offset}} for internal IDs and {@code long[] {low, high}} for 128-bit keys;
 * {@code null} is a null key. A nested key, built with {@link #nested}, takes {@link
 * NestedTestValues} values and hashes through the table's shapes.
 */
final class HashTableFixture implements AutoCloseable {

  static final VectorLayout ID_PAYLOAD = VectorLayout.fixedWidth(8, true);

  final MemoryGovernor governor;
  final MemoryScope scope = MemoryScope.create("hash-table-test", ScopeRole.QUERY);
  final ExecutionContext context;
  final HashTable table;

  /** The physical type of each scalar key; {@code null} at a nested key. */
  final List<PhysicalTypeId> types;

  final List<LogicalType> logicalTypes;

  /** The fixture thread's nested key operations of {@link #table}. */
  final NestedValues[] nested;

  final DataChunk chunk;
  final ValueVector[] keyVectors;
  final ValueVector ids;
  final ValueVector hashes;
  final long baseline;

  /** When set, every appended and probed tuple uses this hash. */
  Long forcedHash;

  HashTableFixture(
      MemoryGovernor governor,
      ExecutionOptions options,
      List<PhysicalTypeId> types,
      KeyEquality equality,
      int stateBytes,
      long rowLimit,
      boolean uniqueKeys) {
    this(governor, options, types, equality, stateBytes, false, rowLimit, uniqueKeys);
  }

  /** A fixture whose table keeps string state when {@code stringState} is set. */
  HashTableFixture(
      MemoryGovernor governor,
      ExecutionOptions options,
      List<PhysicalTypeId> types,
      KeyEquality equality,
      int stateBytes,
      boolean stringState,
      long rowLimit,
      boolean uniqueKeys) {
    this(
        governor,
        options,
        logical(types).toArray(LogicalType[]::new),
        equality,
        stateBytes,
        stringState,
        rowLimit,
        uniqueKeys);
  }

  /**
   * A fixture keyed by complete types whose one payload column, {@link #ids}, has {@code
   * payloadLayout}, such as a node value's struct layout, instead of the numbering {@code INT64}.
   */
  static HashTableFixture withPayload(
      MemoryGovernor governor,
      ExecutionOptions options,
      List<LogicalType> types,
      VectorLayout payloadLayout) {
    return new HashTableFixture(
        governor,
        options,
        types.toArray(LogicalType[]::new),
        KeyEquality.JOIN,
        0,
        false,
        HashTable.NO_ROW_LIMIT,
        false,
        payloadLayout);
  }

  /** A fixture keyed by complete types, nested ones included. */
  static HashTableFixture nested(
      MemoryGovernor governor,
      ExecutionOptions options,
      List<LogicalType> types,
      KeyEquality equality,
      boolean uniqueKeys) {
    return new HashTableFixture(
        governor,
        options,
        types.toArray(LogicalType[]::new),
        equality,
        0,
        false,
        HashTable.NO_ROW_LIMIT,
        uniqueKeys);
  }

  private HashTableFixture(
      MemoryGovernor governor,
      ExecutionOptions options,
      LogicalType[] keyTypes,
      KeyEquality equality,
      int stateBytes,
      boolean stringState,
      long rowLimit,
      boolean uniqueKeys) {
    this(
        governor,
        options,
        keyTypes,
        equality,
        stateBytes,
        stringState,
        rowLimit,
        uniqueKeys,
        ID_PAYLOAD);
  }

  private HashTableFixture(
      MemoryGovernor governor,
      ExecutionOptions options,
      LogicalType[] keyTypes,
      KeyEquality equality,
      int stateBytes,
      boolean stringState,
      long rowLimit,
      boolean uniqueKeys,
      VectorLayout payloadLayout) {
    this(
        governor,
        options,
        keyTypes,
        equality,
        stateBytes,
        stringState,
        rowLimit,
        uniqueKeys,
        payloadLayout,
        true);
  }

  /**
   * A fixture of an aggregate's table: grouping equality, {@code stateBytes} of state, and no chain
   * links, as the spill tests need.
   */
  static HashTableFixture aggregate(
      MemoryGovernor governor,
      ExecutionOptions options,
      List<PhysicalTypeId> types,
      int stateBytes) {
    return new HashTableFixture(
        governor,
        options,
        logical(types).toArray(LogicalType[]::new),
        KeyEquality.GROUPING,
        stateBytes,
        false,
        HashTable.NO_ROW_LIMIT,
        false,
        ID_PAYLOAD,
        false);
  }

  private HashTableFixture(
      MemoryGovernor governor,
      ExecutionOptions options,
      LogicalType[] keyTypes,
      KeyEquality equality,
      int stateBytes,
      boolean stringState,
      long rowLimit,
      boolean uniqueKeys,
      VectorLayout payloadLayout,
      boolean chained) {
    this.governor = governor;
    this.baseline = governor.outstandingBytes();
    this.logicalTypes = List.of(keyTypes);
    List<PhysicalTypeId> physical = new ArrayList<>();
    for (LogicalType type : logicalTypes) {
      physical.add(NestedVectors.layoutOf(type).isNested() ? null : type.physicalType());
    }
    this.types = java.util.Collections.unmodifiableList(physical);
    context = TestPlans.context(governor, scope, options);
    context.start(
        TestPlans.plan(
            TestPlans.descriptor(1),
            TestPlans.NumberSource.of(0, 1, 1, SelectionForm.ALL),
            new TestPlans.CountingSink(
                1,
                TestPlans.NumberSource.of(0, 1, 1, SelectionForm.ALL),
                new int[] {0},
                false,
                null)));
    table =
        new HashTable(
            1,
            context,
            logicalTypes,
            List.of(payloadLayout),
            List.of(),
            stateBytes,
            stringState,
            equality,
            uniqueKeys,
            chained,
            rowLimit);
    chunk = DataChunk.create(TestPlans.capacity(), governor, scope);
    keyVectors = new ValueVector[types.size()];
    for (int k = 0; k < keyVectors.length; k++) {
      keyVectors[k] =
          install(
              k,
              types.get(k) == null
                  ? NestedVectors.layoutOf(logicalTypes.get(k))
                  : layoutOf(types.get(k)));
    }
    nested = table.newNestedKeys(governor);
    ids = install(types.size(), payloadLayout);
    hashes = install(types.size() + 1, VectorLayout.fixedWidth(8, false));
  }

  /** A single-worker-capable fixture with default options for the given key types. */
  HashTableFixture(MemoryGovernor governor, ExecutionOptions options, PhysicalTypeId... types) {
    this(governor, options, List.of(types), KeyEquality.JOIN, 0, HashTable.NO_ROW_LIMIT, false);
  }

  private ValueVector install(int slot, VectorLayout layout) {
    ValueVector vector =
        ValueVector.allocate(layout, chunk.capacity(), chunk.state(), governor, scope);
    chunk.setVector(slot, vector);
    return vector;
  }

  /**
   * The entries that fill the first {@code chunks - 1} chunks of one worker partition and open
   * chunk {@code chunks}, by {@link HashTable#nextChunkCapacity}.
   */
  int rowsOpeningChunk(int chunks) {
    long rows = 0;
    int capacity = 0;
    for (int c = 1; c < chunks; c++) {
      capacity = table.nextChunkCapacity(capacity);
      rows += capacity;
    }
    return Math.toIntExact(rows + 1);
  }

  /** The chunks one worker partition of {@code rows} entries holds. */
  int chunksHolding(long rows) {
    int chunks = 0;
    int capacity = 0;
    for (long held = 0; held < rows; chunks++) {
      capacity = table.nextChunkCapacity(capacity);
      held += capacity;
    }
    return chunks;
  }

  /** The complete scalar type of each physical key type. */
  static List<LogicalType> logical(List<PhysicalTypeId> types) {
    List<LogicalType> out = new ArrayList<>();
    for (PhysicalTypeId type : types) {
      out.add(KeyShape.scalar(type).type());
    }
    return out;
  }

  static VectorLayout layoutOf(PhysicalTypeId type) {
    return type == PhysicalTypeId.INTERNAL_ID
        ? VectorLayout.internalId(true)
        : VectorLayout.forPhysicalType(type);
  }

  /**
   * Appends {@code rows[i]} (one value per key) as one worker's partitions, numbering the rows from
   * {@code firstId} in the payload, and returns them unpublished.
   */
  HashTable.WorkerPartitions append(int worker, Object[][] rows, long firstId) {
    HashTable.WorkerPartitions partitions =
        table.openPartitions(governor, worker, 0, TestPlans.capacity());
    appendTo(partitions, rows, firstId);
    return partitions;
  }

  /** {@link #append} then {@link HashTable#publish}. */
  void publish(int worker, Object[][] rows, long firstId) {
    table.publish(worker, append(worker, rows, firstId));
  }

  void appendTo(HashTable.WorkerPartitions partitions, Object[][] rows, long firstId) {
    appendTo(partitions, rows, firstId, 1);
  }

  /** {@link #appendTo} with every batch at multiplicity {@code copies}. */
  void appendTo(HashTable.WorkerPartitions partitions, Object[][] rows, long firstId, long copies) {
    int[] tuples = new int[TestPlans.capacity()];
    for (int start = 0; start < rows.length; start += TestPlans.capacity()) {
      int count = Math.min(TestPlans.capacity(), rows.length - start);
      VectorView[] keys = load(rows, start, count);
      VectorView idView = ids.openWriteView(0, count);
      for (int i = 0; i < count; i++) {
        idView.setLong(i, firstId + start + i);
        tuples[i] = i;
      }
      partitions.append(
          keys,
          flat(keys.length),
          hashes.view(),
          new VectorView[] {ids.view()},
          new int[] {-1},
          tuples,
          count,
          new VectorView[0][],
          new int[0][],
          new int[0],
          copies);
    }
  }

  /**
   * {@link HashTable.WorkerPartitions#findOrAppend} of {@code rows} in batches of the vector
   * capacity, numbering each row from {@code firstId} in the payload; returns each row's worker
   * handle.
   */
  long[] findOrAppend(HashTable.WorkerPartitions partitions, Object[][] rows, long firstId) {
    long[] handles = new long[rows.length];
    long[] out = new long[TestPlans.capacity()];
    int[] tuples = new int[TestPlans.capacity()];
    for (int start = 0; start < rows.length; start += TestPlans.capacity()) {
      int count = Math.min(TestPlans.capacity(), rows.length - start);
      VectorView[] keys = load(rows, start, count);
      VectorView idView = ids.openWriteView(0, count);
      for (int i = 0; i < count; i++) {
        idView.setLong(i, firstId + start + i);
        tuples[i] = i;
      }
      partitions.findOrAppend(
          keys,
          flat(keys.length),
          hashes.view(),
          new VectorView[] {ids.view()},
          new int[] {-1},
          tuples,
          count,
          out);
      System.arraycopy(out, 0, handles, start, count);
    }
    return handles;
  }

  /** Writes rows {@code [start, start + count)} into the key vectors and hashes them. */
  VectorView[] load(Object[][] rows, int start, int count) {
    chunk.reset(count);
    VectorView[] views = new VectorView[keyVectors.length];
    for (int k = 0; k < keyVectors.length; k++) {
      ValueVector vector = keyVectors[k];
      PhysicalTypeId type = types.get(k);
      if (type == null) {
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < count; i++) {
          values.add(rows[start + i][k]);
        }
        NestedTestValues.write(vector, values);
        views[k] = vector.view();
        continue;
      }
      if (type == PhysicalTypeId.STRING) {
        for (int i = 0; i < count; i++) {
          Object value = rows[start + i][k];
          vector.appendUtf8(
              i, value == null ? new byte[0] : ((String) value).getBytes(StandardCharsets.UTF_8));
        }
      }
      VectorView view = vector.openWriteView(0, count);
      for (int i = 0; i < count; i++) {
        Object value = rows[start + i][k];
        if (value == null) {
          view.setNull(i);
          continue;
        }
        switch (type) {
          case BOOL -> view.setBoolean(i, (Boolean) value);
          case INT8, UINT8 -> view.setByte(i, (byte) (long) (Long) value);
          case INT16, UINT16 -> view.setShort(i, (short) (long) (Long) value);
          case INT32, UINT32 -> view.setInt(i, (int) (long) (Long) value);
          case INT64, UINT64 -> view.setLong(i, (Long) value);
          case INT128, UINT128, INTERVAL ->
              view.setInt128(i, ((long[]) value)[0], ((long[]) value)[1]);
          case FLOAT -> view.setFloat(i, (float) (double) (Double) value);
          case DOUBLE -> view.setDouble(i, (Double) value);
          case STRING -> {}
          case INTERNAL_ID -> view.setId(i, ((long[]) value)[0], ((long[]) value)[1]);
          default -> throw new AssertionError(type);
        }
      }
      views[k] = vector.view();
    }
    hashes.setBaseAndCount(0, count);
    VectorView hashView = hashes.openWriteView(0, count);
    if (forcedHash != null) {
      for (int i = 0; i < count; i++) {
        hashView.setLong(i, forcedHash);
      }
    } else {
      SelectionVector all = SelectionVector.all(0, count);
      for (int k = 0; k < keyVectors.length; k++) {
        KeyShape shape = table.keyShape(k);
        if (k == 0) {
          VectorHashFunctions.computeHash(shape, nested[k], keyVectors[k], all, hashView);
        } else {
          VectorHashFunctions.combineHash(shape, nested[k], keyVectors[k], all, hashView);
        }
      }
    }
    return views;
  }

  private static int[] flat(int keys) {
    int[] out = new int[keys];
    java.util.Arrays.fill(out, -1);
    return out;
  }

  /** The hash the fixture appends {@code key} with. */
  long hashOf(Object... key) {
    load(new Object[][] {key}, 0, 1);
    return hashes.view().getLong(0);
  }

  /**
   * The entries whose keys equal {@code key}, through the table's own lookup: the chain walk with
   * hash and key equality, or the direct array.
   */
  List<Long> entries(Object... key) {
    VectorView[] probe = load(new Object[][] {key}, 0, 1);
    long hash = hashes.view().getLong(0);
    List<Long> found = new ArrayList<>();
    switch (table.variant()) {
      case EMPTY -> {}
      case DIRECT -> {
        if (probe[0].isValid(0)) {
          long entry = table.directEntry(probe[0].tableIdAt(0), probe[0].offsetAt(0));
          if (entry != HashTable.NO_ENTRY) {
            found.add(entry);
          }
        }
      }
      case CHAINED -> {
        boolean nullProbe = false;
        for (VectorView view : probe) {
          nullProbe |= !view.isValid(0);
        }
        if (nullProbe && table.equality() == KeyEquality.JOIN) {
          return found;
        }
        for (long entry = table.first(hash);
            entry != HashTable.NO_ENTRY;
            entry = table.next(entry)) {
          boolean equal = table.hash(entry) == hash;
          for (int k = 0; k < probe.length && equal; k++) {
            equal = table.keyEquals(k, entry, table.keyShape(k), probe[k], 0, nested);
          }
          if (equal) {
            found.add(entry);
          }
        }
      }
    }
    return found;
  }

  /** The payload numbers of the entries whose keys equal {@code key}, ascending. */
  List<Long> lookup(Object... key) {
    List<Long> numbers = new ArrayList<>();
    for (long entry : entries(key)) {
      numbers.add(table.payloads(entry).getFixed(table.localRow(entry), 0));
    }
    numbers.sort(Long::compare);
    return numbers;
  }

  @Override
  public void close() {
    HashTable.closeNestedKeys(nested, null);
    table.close();
    chunk.close();
    scope.close();
    ExecutionEnd.release(governor);
    assertEquals(baseline, governor.outstandingBytes(), "every native byte was released");
  }
}
