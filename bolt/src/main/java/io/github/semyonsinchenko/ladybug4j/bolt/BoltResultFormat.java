package io.github.semyonsinchenko.ladybug4j.bolt;

import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultContext;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultWriter;
import java.util.Arrays;
import java.util.List;

/**
 * The {@code bolt} result format: every result row becomes one complete Bolt {@code RECORD}
 * message, already split into chunks and terminated, so a connection sends any run of whole records
 * with one write. A unit holds at most {@link #UNIT_ROWS} records and closes once it passes {@link
 * #UNIT_BYTES} bytes; its bytes are leased from the result's memory.
 *
 * <p>Register it through the database options ({@code withResultFormat}) or plugin discovery; a
 * {@link BoltConnection} selects it on its connection. Stateless: one instance serves every
 * database.
 */
public final class BoltResultFormat implements ResultFormat {

  /** The format's name. */
  public static final String NAME = "bolt";

  /** The most records in one unit. */
  public static final int UNIT_ROWS = 1024;

  /** A unit is handed over once its bytes reach this size; one record may pass it. */
  public static final int UNIT_BYTES = 64 * 1024;

  private static final int RECORD = 0x71;
  private static final int MAX_CHUNK = 0xFFFF;

  @Override
  public String name() {
    return NAME;
  }

  /**
   * @throws io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException {@code
   *     LBJ-bolt-column-type} for a column without a Bolt form
   */
  @Override
  public void check(List<String> columnNames, List<LogicalType> columnTypes) {
    BoltValues.check(columnNames, columnTypes);
  }

  @Override
  public ResultWriter open(ResultContext context) {
    return new Writer(context);
  }

  /** One worker's records: a reused buffer and the end offset of every record in it. */
  private static final class Writer implements ResultWriter {

    private final ResultContext context;
    private final BoltValues.Shape[] shapes;
    private final PackStreamWriter out = new PackStreamWriter(UNIT_BYTES + UNIT_BYTES / 4);
    private final int[] ends = new int[UNIT_ROWS];
    private final byte[] scratch = new byte[64];
    private int rows;
    private long copied;

    Writer(ResultContext context) {
      this.context = context;
      List<LogicalType> types = context.columnTypes();
      this.shapes = new BoltValues.Shape[types.size()];
      for (int c = 0; c < shapes.length; c++) {
        shapes[c] = BoltValues.shape(types.get(c));
      }
    }

    @Override
    public void append(VectorView[] columns, int[] groupOf, int[][] positions, int count) {
      if (count > room()) {
        throw new IllegalArgumentException(count + " rows exceed the room " + room());
      }
      int before = out.length();
      for (int r = 0; r < count; r++) {
        int start = out.length();
        // The chunk header, filled in once the record's size is known.
        out.rawShort(0);
        out.structHeader(1, RECORD);
        out.listHeader(shapes.length);
        for (int c = 0; c < shapes.length; c++) {
          try {
            BoltValues.encode(out, columns[c], shapes[c], positions[groupOf[c]][r], scratch);
          } catch (BoltValues.WideIntegerException wide) {
            throw new UnsupportedFeatureException(
                MainContracts.BOLT_COLUMN_TYPE,
                "column '"
                    + context.columnNames().get(c)
                    + "' holds "
                    + wide.value()
                    + ", which is outside a Bolt Integer");
          }
        }
        frame(start);
        ends[rows++] = out.length();
      }
      copied += out.length() - before;
    }

    /**
     * Fills the chunk header of the record at {@code start}, splitting a large one, and ends it.
     */
    private void frame(int start) {
      int size = out.length() - start - 2;
      if (size <= MAX_CHUNK) {
        out.putShort(start, size);
      } else {
        byte[] body = Arrays.copyOfRange(out.buffer(), start + 2, out.length());
        out.truncate(start);
        for (int at = 0; at < body.length; at += MAX_CHUNK) {
          int chunk = Math.min(MAX_CHUNK, body.length - at);
          out.rawShort(chunk);
          out.rawBytes(body, at, at + chunk);
        }
      }
      out.rawShort(0);
    }

    @Override
    public int room() {
      return UNIT_ROWS - rows;
    }

    @Override
    public boolean full() {
      return rows == UNIT_ROWS || out.length() >= UNIT_BYTES;
    }

    @Override
    public int rowCount() {
      return rows;
    }

    @Override
    public ResultUnit take() {
      if (rows == 0) {
        throw new IllegalStateException("no Bolt unit is open");
      }
      byte[] bytes = Arrays.copyOf(out.buffer(), out.length());
      int[] recordEnds = Arrays.copyOf(ends, rows);
      BoltRecordUnit unit =
          new BoltRecordUnit(
              bytes, recordEnds, context.lease(bytes.length + 4L * recordEnds.length));
      out.reset();
      rows = 0;
      return unit;
    }

    @Override
    public long copiedBytes() {
      return copied;
    }

    @Override
    public void close() {
      out.reset();
      rows = 0;
    }
  }
}
