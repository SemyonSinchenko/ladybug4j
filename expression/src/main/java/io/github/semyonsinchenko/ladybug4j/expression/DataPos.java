package io.github.semyonsinchenko.ladybug4j.expression;

/**
 * The position of one input vector: its chunk's position in the caller's ordered chunk list and its
 * slot inside that chunk. Native counterpart: {@code processor::DataPos}.
 *
 * <p>Lifetime: immutable plan data ({@code IMMUTABLE_PLAN}).
 */
public record DataPos(int chunkPosition, int vectorPosition) {

  public DataPos {
    if (chunkPosition < 0 || vectorPosition < 0) {
      throw new IllegalArgumentException(
          "negative data position (" + chunkPosition + ", " + vectorPosition + ")");
    }
  }
}
