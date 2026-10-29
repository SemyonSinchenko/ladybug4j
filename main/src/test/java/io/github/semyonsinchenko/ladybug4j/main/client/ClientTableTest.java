package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class ClientTableTest {

  @Test
  void valuesAreCopiedOnTheWayInAndOut() {
    long[] values = {1, 2, 3};
    ClientTable.Column column = ClientTable.Column.int64s("value", values);
    values[0] = 99;
    assertEquals(1, column.int64(0));
    long[] out = (long[]) column.values();
    out[1] = 99;
    assertEquals(2, column.int64(1));
    assertNotSame(out, column.values());
    assertArrayEquals(new long[] {1, 2, 3}, (long[]) column.values());
  }

  @Test
  void stringCellsMayBeNull() {
    ClientTable table =
        new ClientTable(
            List.of(
                ClientTable.Column.strings("name", new String[] {"a", null}),
                ClientTable.Column.bools("flag", new boolean[] {true, false})));
    assertEquals(2, table.rowCount());
    assertEquals("a", table.column("name").string(0));
    assertNull(table.column("name").string(1));
    assertEquals(false, table.column("flag").bool(1));
  }

  @Test
  void columnsOfDifferentLengthsAreRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ClientTable(
                List.of(
                    ClientTable.Column.strings("a", new String[] {"x"}),
                    ClientTable.Column.int64s("b", new long[] {1, 2}))));
  }

  @Test
  void valuesMustMatchTheColumnType() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new ClientTable.Column("a", ClientTable.ColumnType.INT64, new String[] {"x"}));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ClientTable(
                List.of(
                    ClientTable.Column.int64s("a", new long[0]),
                    ClientTable.Column.int64s("a", new long[0]))));
    assertThrows(
        IllegalStateException.class,
        () -> ClientTable.Column.int64s("a", new long[] {1}).string(0));
  }

  @Test
  void equalTablesCompareByValues() {
    ClientTable first =
        new ClientTable(List.of(ClientTable.Column.strings("line", new String[] {"x", null})));
    ClientTable second =
        new ClientTable(List.of(ClientTable.Column.strings("line", new String[] {"x", null})));
    assertEquals(first, second);
    assertEquals(first.hashCode(), second.hashCode());
    assertEquals(0, new ClientTable(List.of()).rowCount());
  }
}
