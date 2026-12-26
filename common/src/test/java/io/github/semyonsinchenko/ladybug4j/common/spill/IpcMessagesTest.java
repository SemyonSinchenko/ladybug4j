package io.github.semyonsinchenko.ladybug4j.common.spill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.flatbuffers.FlatBufferBuilder;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import org.apache.arrow.flatbuf.Buffer;
import org.apache.arrow.flatbuf.FieldNode;
import org.apache.arrow.flatbuf.Message;
import org.apache.arrow.flatbuf.MessageHeader;
import org.apache.arrow.flatbuf.RecordBatch;
import org.apache.arrow.vector.ipc.message.IpcOption;
import org.apache.arrow.vector.ipc.message.MessageSerializer;
import org.apache.arrow.vector.types.pojo.Schema;
import org.junit.jupiter.api.Test;

/**
 * Cross-checks the engine's IPC message encoder and decoder against Arrow Java in both directions:
 * metadata the engine writes is what Arrow Java reads, and record-batch metadata Arrow Java writes
 * decodes to the same nodes and buffers.
 */
class IpcMessagesTest {

  @Test
  void anEngineSchemaIsTheSchemaArrowJavaReads() {
    List<IpcField> fields =
        List.of(
            IpcField.leaf("i", true, new IpcType.Int(32, true)),
            new IpcField(
                "s",
                true,
                new IpcType.Struct(),
                List.of(
                    IpcField.leaf("b", false, new IpcType.Bool()),
                    IpcField.leaf("u", true, new IpcType.LargeUtf8())),
                Map.of("ladybug4j.logicalType", "STRUCT", "a", "b")),
            new IpcField(
                "l",
                true,
                new IpcType.FixedSizeList(3),
                List.of(IpcField.leaf("item", false, new IpcType.FixedSizeBinary(16))),
                Map.of()),
            new IpcField(
                "u",
                true,
                new IpcType.DenseUnion(new int[] {0, 5}),
                List.of(
                    IpcField.leaf("x", true, new IpcType.Int(8, false)),
                    new IpcField(
                        "y",
                        true,
                        new IpcType.LargeList(),
                        List.of(IpcField.leaf("item", true, new IpcType.Utf8())),
                        Map.of())),
                Map.of()),
            new IpcField(
                "m",
                true,
                new IpcType.ListType(),
                List.of(IpcField.leaf("item", true, new IpcType.Int(64, true))),
                Map.of()));
    ByteBuffer metadata = IpcMessages.schema(fields);
    Message message = Message.getRootAsMessage(metadata);
    assertEquals(MessageHeader.Schema, message.headerType());
    Schema read =
        Schema.convertSchema(
            (org.apache.arrow.flatbuf.Schema)
                message.header(new org.apache.arrow.flatbuf.Schema()));
    assertEquals(ArrowSchemas.of(fields), read);
  }

  @Test
  void engineRecordBatchMetadataIsWhatArrowJavaReads() {
    ByteBuffer metadata =
        IpcMessages.recordBatch(
            7,
            List.of(new IpcMessages.Node(7, 2), new IpcMessages.Node(12, 0)),
            List.of(
                new IpcMessages.Body(0, 1),
                new IpcMessages.Body(8, 56),
                new IpcMessages.Body(64, 0)),
            64);
    Message message = Message.getRootAsMessage(metadata);
    assertEquals(MessageHeader.RecordBatch, message.headerType());
    assertEquals(64, message.bodyLength());
    RecordBatch batch = (RecordBatch) message.header(new RecordBatch());
    assertEquals(7, batch.length());
    assertEquals(2, batch.nodesLength());
    assertEquals(12, batch.nodes(1).length());
    assertEquals(2, batch.nodes(0).nullCount());
    assertEquals(3, batch.buffersLength());
    assertEquals(8, batch.buffers(1).offset());
    assertEquals(56, batch.buffers(1).length());
  }

  @Test
  void arrowJavaRecordBatchMetadataDecodes() {
    FlatBufferBuilder builder = new FlatBufferBuilder();
    RecordBatch.startBuffersVector(builder, 2);
    Buffer.createBuffer(builder, 16, 40);
    Buffer.createBuffer(builder, 0, 3);
    int buffers = builder.endVector();
    RecordBatch.startNodesVector(builder, 1);
    FieldNode.createFieldNode(builder, 5, 1);
    int nodes = builder.endVector();
    RecordBatch.startRecordBatch(builder);
    RecordBatch.addLength(builder, 5);
    RecordBatch.addNodes(builder, nodes);
    RecordBatch.addBuffers(builder, buffers);
    int header = RecordBatch.endRecordBatch(builder);
    ByteBuffer metadata =
        MessageSerializer.serializeMessage(
            builder, MessageHeader.RecordBatch, header, 56, IpcOption.DEFAULT);

    IpcMessages.RecordBatch decoded = IpcMessages.decodeRecordBatch(metadata);
    assertEquals(56, decoded.bodyLength());
    assertEquals(5, decoded.length());
    assertFalse(decoded.compressed());
    assertEquals(List.of(new IpcMessages.Node(5, 1)), decoded.nodes());
    assertEquals(
        List.of(new IpcMessages.Body(0, 3), new IpcMessages.Body(16, 40)), decoded.buffers());
  }

  @Test
  void schemaMetadataIsNotARecordBatch() {
    ByteBuffer metadata = IpcMessages.schema(List.of());
    assertThrows(IllegalArgumentException.class, () -> IpcMessages.decodeRecordBatch(metadata));
  }

  @Test
  void truncatedMetadataFailsAtEveryLength() {
    ByteBuffer metadata =
        IpcMessages.recordBatch(
            3, List.of(new IpcMessages.Node(3, 0)), List.of(new IpcMessages.Body(0, 24)), 24);
    byte[] bytes = new byte[metadata.remaining()];
    metadata.duplicate().get(bytes);
    for (int length = 0; length < bytes.length; length++) {
      ByteBuffer cut = ByteBuffer.wrap(bytes, 0, length).slice();
      try {
        IpcMessages.RecordBatch decoded = IpcMessages.decodeRecordBatch(cut);
        // A cut that only drops the tail padding may still decode; it must decode to the same.
        assertEquals(3, decoded.length());
        assertEquals(List.of(new IpcMessages.Body(0, 24)), decoded.buffers());
      } catch (IllegalArgumentException expected) {
        // Rejected before any out-of-bounds read.
      }
    }
  }
}
