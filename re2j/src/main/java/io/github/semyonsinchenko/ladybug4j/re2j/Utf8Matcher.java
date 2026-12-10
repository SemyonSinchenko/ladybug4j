/*
 * Ladybug4j addition to the vendored RE2/J (see re2j/provenance.yaml); not upstream code.
 */
package io.github.semyonsinchenko.ladybug4j.re2j;

/**
 * A compiled pattern with its own matching machine, over UTF-8 bytes in a caller's array. Unlike
 * {@link Matcher}, it allocates nothing per match once the machine reached the pattern's size: the
 * input object, the machine, and the capture positions are reused, and the machine is not shared
 * through RE2's atomic pool.
 *
 * <p>Positions are byte offsets into the matched array. Lifetime: one owner thread at a time (a
 * worker-local evaluator cache). Not thread-safe.
 */
public final class Utf8Matcher {

  private final RE2 re2;
  private final Machine machine;
  private final MachineInput.UTF8Input input = new MachineInput.UTF8Input();
  private final int[] groups;

  private Utf8Matcher(RE2 re2) {
    this.re2 = re2;
    this.machine = new Machine(re2);
    this.groups = new int[2 + 2 * re2.numberOfCapturingGroups()];
  }

  /**
   * Compiles {@code pattern} with RE2/J's default Perl-like syntax.
   *
   * @throws PatternSyntaxException if RE2/J rejects the pattern
   */
  public static Utf8Matcher compile(String pattern) {
    return new Utf8Matcher(RE2.compile(pattern));
  }

  /** The number of capturing groups of the pattern. */
  public int groupCount() {
    return re2.numberOfCapturingGroups();
  }

  /**
   * Finds the leftmost match in bytes {@code [0, length)} of {@code bytes} that starts at or after
   * {@code from}, with the bytes before {@code from} as context for {@code ^} and {@code \b}; with
   * {@code anchorBoth}, only a match of the whole range from offset zero counts. On success the
   * group positions are available through {@link #start} and {@link #end} until the next call.
   */
  public boolean find(byte[] bytes, int length, int from, boolean anchorBoth) {
    if (from < 0 || from > length || length > bytes.length) {
      throw new IndexOutOfBoundsException(
          "match from " + from + " in " + length + " of " + bytes.length + " bytes");
    }
    input.reset(bytes, length);
    machine.init(groups.length);
    if (!machine.match(input, from, anchorBoth ? RE2.ANCHOR_BOTH : RE2.UNANCHORED)) {
      return false;
    }
    machine.submatches(groups);
    return true;
  }

  /** The start offset of group {@code group} of the last match, or -1 if it did not take part. */
  public int start(int group) {
    return groups[2 * group];
  }

  /** The end offset of group {@code group} of the last match, or -1 if it did not take part. */
  public int end(int group) {
    return groups[2 * group + 1];
  }
}
