package io.github.semyonsinchenko.ladybug4j.codegen;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.SourceRef;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampText;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The typed, validated SSA form of one expression-stage region of an already mapped pipeline: its
 * input columns, its nodes in scalar post-order, the selection refinements and column writes of its
 * steps, and a typed constant slot table. Every value carries its logical and physical type,
 * nullability, validity source, encoding, row domain, side effect, error behavior, source span, and
 * last use.
 *
 * <p>Construction validates the IR: types against kernel descriptors, SSA order, row domains (the
 * unflat inputs of a call share one domain, as the scalar function evaluator requires), slot types,
 * and actions. Invalid IR is rejected with an {@link IllegalStateException} naming the node and is
 * never rendered. Generated source is rendered only from a constructed, therefore valid, IR.
 *
 * <p>Row domains are chunk positions; {@link #FLAT} marks a broadcast value read at its chunk's
 * single selected row. Literal values, UTF-8 constants, and the source references fallible nodes
 * raise errors with live in slots, never in the {@link #canonical()} form, so regions differing
 * only in literal values share one generated class.
 *
 * <p>Lifetime: immutable plan-stage state ({@code IMMUTABLE_PLAN}), shared read-only across
 * compilation and every execution of its prepared statement.
 */
public final class StageIR {

  /** The row domain of a flat (broadcast) value. */
  public static final int FLAT = -1;

  /** How a value's rows are laid out. */
  public enum Encoding {
    /** One value per row of the row domain. */
    PLAIN,
    /** One value, read at the single selected row of its chunk. */
    FLAT
  }

  /** The operation of a node. */
  public enum Op {
    LITERAL,
    /**
     * A query parameter: a constant slot filled for each execution from the parameter at the slot's
     * {@link Slot#parameter()} index. Generated code reads it exactly like a literal slot; the
     * canonical form names the parameter index, never its value.
     */
    PARAMETER,
    COLUMN,
    CALL,
    /**
     * A {@code CASE}: its inputs are each alternative's WHEN and THEN root, then the ELSE root, and
     * every non-leaf node of a branch lies between the previous branch's root and its own, in CASE
     * order (see {@link StageIR#caseBranch}).
     */
    CASE,
    /** An expression family or literal type the stage cannot represent; forces scalar fallback. */
    UNSUPPORTED
  }

  /** Where a value's validity comes from. */
  public enum ValiditySource {
    /** The validity buffer of the input vector the column reads. */
    INPUT_VALIDITY,
    /** The literal: always valid, or always null for a null literal. */
    CONSTANT,
    /** The conjunction of the inputs' validity ({@code PROPAGATE} null rule). */
    PROPAGATED,
    /** Computed by the kernel from its inputs' values and validity, such as three-valued AND. */
    KERNEL,
    /** An unsupported node, which is never rendered. */
    NONE
  }

  /** The type of a constant slot. */
  public enum SlotType {
    LONG,
    INT,
    /** A 16-bit integer constant, signed or unsigned by its node's type. */
    SHORT,
    /** An 8-bit integer constant, signed or unsigned by its node's type. */
    BYTE,
    /** A {@code DOUBLE} constant, held with its exact bits. */
    DOUBLE,
    /** A {@code FLOAT} constant, held with its exact bits. */
    FLOAT,
    BOOLEAN,
    UTF8,
    SOURCE_REF,
    /**
     * An {@code INT128} constant or the scaled integer of a decimal above precision 18, held as its
     * two words.
     */
    INT128,
    /** A {@code UINT128} constant, held as the two words of its bit pattern. */
    UINT128
  }

  /**
   * One input vector the stage reads.
   *
   * @param nullable whether the column may hold nulls. Plan schemas record no nullability, so every
   *     column is nullable here; a batch whose vector reports no nulls takes the null-free path at
   *     run time without changing the generated class.
   * @param domain the chunk position for a plain column, {@link #FLAT} for a flat one
   */
  public record Column(
      DataPos position,
      LogicalType logicalType,
      PhysicalTypeId physicalType,
      boolean nullable,
      Encoding encoding,
      int domain) {}

  /**
   * One SSA value.
   *
   * @param inputs the node IDs this node reads, in argument order
   * @param kernel the descriptor of a call, else {@code null}
   * @param slot the value slot of a literal, the source-reference slot of a fallible call, else -1
   * @param column the input column of a column read, else -1
   * @param domain the row domain: a chunk position, or {@link #FLAT}
   * @param step the step whose expression created the node
   * @param lastUse the highest event index that reads the node (see {@link #events()}), or -1
   */
  public record Node(
      int id,
      Op op,
      List<Integer> inputs,
      KernelDescriptor kernel,
      int slot,
      int column,
      LogicalType logicalType,
      PhysicalTypeId physicalType,
      boolean nullable,
      Encoding encoding,
      int domain,
      ErrorBehavior errorBehavior,
      SideEffect sideEffect,
      SourceRef source,
      int step,
      int lastUse) {

    public Node {
      inputs = List.copyOf(inputs);
    }

    /** Whether the node can raise an evaluation error. */
    public boolean fallible() {
      return errorBehavior != ErrorBehavior.NEVER;
    }

    /** Where the node's validity comes from, by its operation and the kernel's null rule. */
    public ValiditySource validitySource() {
      return switch (op) {
        case COLUMN -> ValiditySource.INPUT_VALIDITY;
        case LITERAL, PARAMETER -> ValiditySource.CONSTANT;
        case CALL ->
            kernel.nullRule() == NullRule.PROPAGATE
                ? ValiditySource.PROPAGATED
                : ValiditySource.KERNEL;
        case CASE -> ValiditySource.KERNEL;
        case UNSUPPORTED -> ValiditySource.NONE;
      };
    }

    /** Whether the node reads a constant slot: a literal or a parameter. */
    public boolean constant() {
      return op == Op.LITERAL || op == Op.PARAMETER;
    }

    /** Whether the node is a leaf, evaluated by no code of its own. */
    public boolean leaf() {
      return op == Op.LITERAL || op == Op.PARAMETER || op == Op.COLUMN;
    }

    Node withLastUse(int use) {
      return new Node(
          id,
          op,
          inputs,
          kernel,
          slot,
          column,
          logicalType,
          physicalType,
          nullable,
          encoding,
          domain,
          errorBehavior,
          sideEffect,
          source,
          step,
          use);
    }
  }

  /** A selection refinement or a column write, executed after its step's nodes. */
  public sealed interface Action permits RefineSelection, WriteColumn {

    /** The node the action reads. */
    int node();

    /** The step index of the action. */
    int step();

    /** The operator the step belongs to. */
    int operatorId();
  }

  /**
   * A filter step: keeps the rows of {@code domain} whose node value is a valid {@code true}, or,
   * for {@link #FLAT}, passes or drops the whole batch.
   */
  public record RefineSelection(int node, int domain, int step, int operatorId) implements Action {}

  /**
   * A projection result: the node's values go to {@code target}, an unflat vector of the node's
   * domain or a one-row flat vector in an operator-owned chunk.
   *
   * @param output the index among the IR's writes
   * @param strings the node is an {@code INT32} code, per row, of a {@code STRING} result chosen
   *     from constant slots: the stage writes the code (the chosen {@code UTF8} slot, null for a
   *     null result) into scratch, and the region writes that slot's string into the {@code STRING}
   *     target after the stage ran
   */
  public record WriteColumn(
      int node, DataPos target, boolean flat, int step, int operatorId, int output, boolean strings)
      implements Action {}

  /**
   * One typed constant: a literal value (or {@code null}), a UTF-8 constant, or a source ref. A
   * parameter slot holds no value; {@code parameter} is the index of the query parameter that fills
   * it for each execution, and -1 for every other slot.
   */
  public record Slot(SlotType type, Object value, int parameter) {

    /** A slot holding {@code value}. */
    public Slot(SlotType type, Object value) {
      this(type, value, -1);
    }

    public Slot {
      if (parameter >= 0 && value != null) {
        throw new IllegalArgumentException("a parameter slot holds no value");
      }
    }

    /** Whether the slot is filled per execution from a query parameter. */
    public boolean isParameter() {
      return parameter >= 0;
    }
  }

  /**
   * One evaluation event in order: a call node or an action. Leaves are not events; they are read
   * where they are used.
   *
   * @param node the call node, or -1 for an action
   * @param action the action, or {@code null} for a node
   */
  public record Event(int index, int node, Action action) {}

  private final ExpressionStageRegion region;
  private final List<Column> columns;
  private final List<Node> nodes;
  private final List<Action> actions;
  private final List<Slot> slots;
  private final List<Integer> domains;
  private final List<Event> events;
  private final String canonical;

  /**
   * Validates and freezes the IR. {@code actionPositions.get(i)} is the number of nodes created
   * before action {@code i}; an action runs after those nodes.
   *
   * @throws IllegalStateException naming the node or action for any invariant violation
   */
  StageIR(
      ExpressionStageRegion region,
      List<Column> columns,
      List<Node> nodes,
      List<Action> actions,
      List<Integer> actionPositions,
      List<Slot> slots) {
    this.region = region;
    this.columns = List.copyOf(columns);
    this.slots = List.copyOf(slots);
    this.actions = List.copyOf(actions);
    if (actionPositions.size() != actions.size()) {
      throw invariant("one position per action");
    }
    validateNodes(nodes);
    this.domains = domainsOf(nodes);
    this.events = eventsOf(nodes, actions, actionPositions);
    validateActions(nodes);
    this.nodes = withLastUses(nodes, events);
    this.canonical = render();
  }

  /** The region the IR was lowered from. */
  public ExpressionStageRegion region() {
    return region;
  }

  /** The input columns, in first-use order; frame input {@code i} is column {@code i}. */
  public List<Column> columns() {
    return columns;
  }

  /** The nodes in scalar post-order; node {@code i} has ID {@code i}. */
  public List<Node> nodes() {
    return nodes;
  }

  /** The actions in region order. */
  public List<Action> actions() {
    return actions;
  }

  /** The constant slots. */
  public List<Slot> slots() {
    return slots;
  }

  /** The unflat row domains (chunk positions) in first-use order; frame domain {@code d}. */
  public List<Integer> domains() {
    return domains;
  }

  /** The call nodes and actions in evaluation order. */
  public List<Event> events() {
    return events;
  }

  /** The frame index of chunk {@code chunkPosition}'s row domain. */
  public int domainIndex(int chunkPosition) {
    int index = domains.indexOf(chunkPosition);
    if (index < 0) {
      throw new IllegalArgumentException("chunk " + chunkPosition + " is no row domain");
    }
    return index;
  }

  /** The column writes, in output order. */
  public List<WriteColumn> writes() {
    List<WriteColumn> writes = new ArrayList<>();
    for (Action action : actions) {
      if (action instanceof WriteColumn write) {
        writes.add(write);
      }
    }
    return writes;
  }

  /**
   * The deterministic rendering of inputs, nodes, actions, and slot types with dense numbering: row
   * domains, columns, and outputs become frame indices. Literal values, source spans, data
   * positions, and operator IDs are not part of it.
   */
  public String canonical() {
    return canonical;
  }

  @Override
  public String toString() {
    return canonical;
  }

  private void validateNodes(List<Node> nodes) {
    for (int i = 0; i < nodes.size(); i++) {
      Node node = nodes.get(i);
      if (node.id() != i) {
        throw invariant("node " + i + " has ID " + node.id());
      }
      for (int input : node.inputs()) {
        if (input < 0 || input >= i) {
          throw invariant(name(node) + " reads n" + input + ", which is not an earlier node");
        }
      }
      switch (node.op()) {
        case COLUMN -> validateColumn(node);
        case LITERAL -> validateLiteral(node);
        case PARAMETER -> validateParameter(node);
        case CALL -> validateCall(node, nodes);
        case CASE -> validateCase(node, nodes);
        case UNSUPPORTED -> {}
      }
    }
  }

  /**
   * A CASE's inputs alternate BOOL conditions and results of its own physical type and end with the
   * ELSE; its row domain is its unflat inputs' one domain; it is nullable exactly when a result is;
   * and its branches occupy disjoint node ranges in CASE order.
   */
  private void validateCase(Node node, List<Node> nodes) {
    int inputs = node.inputs().size();
    if (inputs < 3 || inputs % 2 == 0) {
      throw invariant(name(node) + " has " + inputs + " inputs, not alternatives and an ELSE");
    }
    if (node.fallible()) {
      throw invariant(name(node) + " is a CASE that can fail itself");
    }
    int domain = FLAT;
    boolean nullable = false;
    for (int i = 0; i < inputs; i++) {
      Node input = nodes.get(node.inputs().get(i));
      boolean condition = i % 2 == 0 && i < inputs - 1;
      if (input.op() != Op.UNSUPPORTED) {
        PhysicalTypeId expected = condition ? PhysicalTypeId.BOOL : node.physicalType();
        if (input.physicalType() != expected) {
          throw invariant(
              name(node) + " input " + i + " (" + name(input) + ") is " + input.physicalType());
        }
      }
      if (!condition) {
        nullable |= input.nullable();
      }
      if (input.domain() != FLAT) {
        if (domain != FLAT && domain != input.domain()) {
          throw invariant(name(node) + " reads unflat inputs of two row domains");
        }
        domain = input.domain();
      }
    }
    if (node.domain() != domain || (node.encoding() == Encoding.FLAT) != (domain == FLAT)) {
      throw invariant(name(node) + " has row domain " + node.domain() + ", its inputs " + domain);
    }
    if (nullable != node.nullable()) {
      throw invariant(name(node) + " records nullable=" + node.nullable());
    }
    int previous = -1;
    for (int branch = 0; branch < inputs; branch++) {
      List<Integer> members = branchMembers(node, branch, nodes);
      int root = node.inputs().get(branch);
      for (int member : members) {
        if (member <= previous || member > root) {
          throw invariant(
              name(node) + " branch " + branch + " holds n" + member + " outside its range");
        }
      }
      if (!members.isEmpty()) {
        previous = root;
      }
    }
  }

  /**
   * The non-leaf nodes of branch {@code branch} of CASE node {@code node}, ascending: the branch
   * root and its descendants of the same step. Earlier steps' projections and leaves are read, not
   * evaluated, by the branch. The first WHEN runs over every row of the CASE, so a later branch may
   * read its nodes, which then stay members of the first WHEN only (a short-circuit {@code AND} or
   * {@code OR} reads its left operand so).
   */
  public List<Integer> caseBranch(Node node, int branch) {
    return branchMembers(node, branch, nodes);
  }

  /** Whether some node of a CASE's branches can fail, so the branches must run guarded. */
  public boolean guardedCase(Node node) {
    for (int branch = 0; branch < node.inputs().size(); branch++) {
      for (int member : caseBranch(node, branch)) {
        if (nodes.get(member).fallible()) {
          return true;
        }
      }
    }
    return false;
  }

  private static List<Integer> branchMembers(Node owner, int branch, List<Node> nodes) {
    java.util.Set<Integer> firstWhen =
        branch == 0 ? java.util.Set.of() : new java.util.HashSet<>(branchMembers(owner, 0, nodes));
    java.util.TreeSet<Integer> members = new java.util.TreeSet<>();
    java.util.ArrayDeque<Integer> pending = new java.util.ArrayDeque<>();
    pending.push(owner.inputs().get(branch));
    while (!pending.isEmpty()) {
      Node member = nodes.get(pending.pop());
      if (member.leaf()
          || member.step() != owner.step()
          || firstWhen.contains(member.id())
          || !members.add(member.id())) {
        continue;
      }
      for (int input : member.inputs()) {
        pending.push(input);
      }
    }
    return List.copyOf(members);
  }

  private void validateColumn(Node node) {
    if (node.column() < 0 || node.column() >= columns.size()) {
      throw invariant(name(node) + " reads the missing column i" + node.column());
    }
    Column column = columns.get(node.column());
    if (column.physicalType() != node.physicalType()
        || column.domain() != node.domain()
        || column.nullable() != node.nullable()) {
      throw invariant(name(node) + " does not match its column " + column);
    }
    if ((column.encoding() == Encoding.FLAT) != (column.domain() == FLAT)) {
      throw invariant("column i" + node.column() + " has encoding " + column.encoding());
    }
  }

  private void validateLiteral(Node node) {
    if (node.slot() < 0 || node.slot() >= slots.size()) {
      throw invariant(name(node) + " reads the missing slot s" + node.slot());
    }
    Slot slot = slots.get(node.slot());
    SlotType expected = valueSlotType(node.physicalType());
    if (slot.type() != expected) {
      throw invariant(
          name(node) + " of type " + node.physicalType() + " reads a " + slot.type() + " slot");
    }
    if (!slotHolds(slot) || slot.isParameter()) {
      throw invariant("slot s" + node.slot() + " of type " + slot.type() + " holds " + slot);
    }
    if (node.domain() != FLAT) {
      throw invariant(name(node) + " is a literal outside the flat domain");
    }
  }

  private void validateParameter(Node node) {
    if (node.slot() < 0 || node.slot() >= slots.size()) {
      throw invariant(name(node) + " reads the missing slot s" + node.slot());
    }
    Slot slot = slots.get(node.slot());
    SlotType expected = valueSlotType(node.physicalType());
    if (slot.type() != expected || expected == null) {
      throw invariant(
          name(node) + " of type " + node.physicalType() + " reads a " + slot.type() + " slot");
    }
    if (!slot.isParameter()) {
      throw invariant(name(node) + " reads the slot s" + node.slot() + ", which has no parameter");
    }
    if (node.domain() != FLAT) {
      throw invariant(name(node) + " is a parameter outside the flat domain");
    }
  }

  private void validateCall(Node node, List<Node> nodes) {
    KernelDescriptor kernel = node.kernel();
    if (kernel == null) {
      throw invariant(name(node) + " has no kernel descriptor");
    }
    if (kernel.inputTypes().size() != node.inputs().size()) {
      throw invariant(
          name(node)
              + " takes "
              + kernel.inputTypes().size()
              + " inputs, got "
              + node.inputs().size());
    }
    int domain = FLAT;
    for (int i = 0; i < node.inputs().size(); i++) {
      Node input = nodes.get(node.inputs().get(i));
      PhysicalTypeId expected = kernel.inputTypes().get(i);
      if (expected != PhysicalTypeId.ANY && input.physicalType() != expected) {
        throw invariant(
            name(node)
                + " takes "
                + kernel.inputTypes()
                + " but input "
                + i
                + " ("
                + name(input)
                + ") is "
                + input.physicalType());
      }
      if (input.domain() != FLAT) {
        if (domain != FLAT && domain != input.domain()) {
          throw invariant(
              name(node)
                  + " reads unflat inputs of two row domains, chunks "
                  + domain
                  + " and "
                  + input.domain());
        }
        domain = input.domain();
      }
    }
    if (node.domain() != domain) {
      throw invariant(name(node) + " has row domain " + node.domain() + ", its inputs " + domain);
    }
    if ((node.encoding() == Encoding.FLAT) != (domain == FLAT)) {
      throw invariant(name(node) + " has encoding " + node.encoding());
    }
    if (kernel.outputType() != node.physicalType()) {
      throw invariant(
          name(node) + " returns " + kernel.outputType() + ", recorded " + node.physicalType());
    }
    if (node.fallible()) {
      if (node.slot() < 0
          || node.slot() >= slots.size()
          || slots.get(node.slot()).type() != SlotType.SOURCE_REF
          || !(slots.get(node.slot()).value() instanceof SourceRef)) {
        throw invariant(name(node) + " can fail but has no source-reference slot");
      }
    }
    boolean nullable =
        switch (kernel.nullRule()) {
          case NEVER_NULL_INPUT_SENSITIVE, NEVER_NULL -> false;
          case PROPAGATE, THREE_VALUED_AND, THREE_VALUED_OR, IGNORE_NULLS ->
              anyNullable(node, nodes);
        };
    if (kernel.nullRule() != NullRule.IGNORE_NULLS && nullable != node.nullable()) {
      throw invariant(name(node) + " records nullable=" + node.nullable());
    }
  }

  private static boolean anyNullable(Node node, List<Node> nodes) {
    for (int input : node.inputs()) {
      if (nodes.get(input).nullable()) {
        return true;
      }
    }
    return false;
  }

  private void validateActions(List<Node> nodes) {
    int outputs = 0;
    for (Action action : actions) {
      if (action.node() < 0 || action.node() >= nodes.size()) {
        throw invariant(action + " reads a missing node");
      }
      Node node = nodes.get(action.node());
      switch (action) {
        case RefineSelection refine -> {
          if (node.op() != Op.UNSUPPORTED && node.physicalType() != PhysicalTypeId.BOOL) {
            throw invariant(
                action + " refines by " + name(node) + " of type " + node.physicalType());
          }
          if (node.op() != Op.UNSUPPORTED && refine.domain() != node.domain()) {
            throw invariant(action + " refines domain " + refine.domain() + " by " + name(node));
          }
        }
        case WriteColumn write -> {
          if (write.output() != outputs++) {
            throw invariant(action + " is not output " + (outputs - 1));
          }
          if (node.op() != Op.UNSUPPORTED
              && write.flat() != (node.domain() == FLAT)
              && !node.leaf()) {
            throw invariant(action + " writes " + name(node) + " of domain " + node.domain());
          }
          if (!write.flat()
              && node.domain() != FLAT
              && write.target().chunkPosition() != node.domain()) {
            throw invariant(action + " writes outside the row domain of " + name(node));
          }
        }
      }
    }
  }

  private static List<Integer> domainsOf(List<Node> nodes) {
    List<Integer> domains = new ArrayList<>();
    for (Node node : nodes) {
      if (node.domain() != FLAT && !domains.contains(node.domain())) {
        domains.add(node.domain());
      }
    }
    return List.copyOf(domains);
  }

  private static List<Event> eventsOf(
      List<Node> nodes, List<Action> actions, List<Integer> actionPositions) {
    List<Event> events = new ArrayList<>();
    int action = 0;
    for (int node = 0; node <= nodes.size(); node++) {
      while (action < actions.size() && actionPositions.get(action) == node) {
        events.add(new Event(events.size(), -1, actions.get(action)));
        action++;
      }
      if (node < nodes.size() && !nodes.get(node).leaf()) {
        events.add(new Event(events.size(), node, null));
      }
    }
    if (action != actions.size()) {
      throw invariant("action positions are not ascending node counts: " + actionPositions);
    }
    return List.copyOf(events);
  }

  private static List<Node> withLastUses(List<Node> nodes, List<Event> events) {
    int[] lastUse = new int[nodes.size()];
    Arrays.fill(lastUse, -1);
    for (Event event : events) {
      if (event.action() != null) {
        lastUse[event.action().node()] = event.index();
      } else {
        for (int input : nodes.get(event.node()).inputs()) {
          lastUse[input] = event.index();
        }
      }
    }
    List<Node> result = new ArrayList<>(nodes.size());
    for (Node node : nodes) {
      result.add(node.withLastUse(lastUse[node.id()]));
    }
    return List.copyOf(result);
  }

  private String render() {
    Map<Integer, Integer> denseDomains = new HashMap<>();
    for (int d = 0; d < domains.size(); d++) {
      denseDomains.put(domains.get(d), d);
    }
    StringBuilder out = new StringBuilder();
    out.append("columns:\n");
    for (int i = 0; i < columns.size(); i++) {
      Column column = columns.get(i);
      out.append("  i")
          .append(i)
          .append(' ')
          .append(column.physicalType())
          .append(logicalText(column.logicalType()))
          .append(column.nullable() ? " nullable " : " valid ")
          .append(column.encoding())
          .append(' ')
          .append(domain(column.domain(), denseDomains))
          .append('\n');
    }
    out.append("nodes:\n");
    for (Node node : nodes) {
      out.append("  n").append(node.id()).append(' ').append(node.op());
      switch (node.op()) {
        case COLUMN -> out.append(" i").append(node.column());
        case LITERAL -> out.append(" s").append(node.slot());
        // The parameter index stays out of the key: the class reads a parameter slot as it reads
        // a literal slot, and each bound region fills its slots from its own IR.
        case PARAMETER -> out.append(" s").append(node.slot());
        case CALL -> {
          KernelDescriptor kernel = node.kernel();
          out.append(' ')
              .append(kernel.implementation())
              .append(kernel.inputTypes())
              .append(" v")
              .append(kernel.kernelVersion())
              .append(" abi")
              .append(kernel.kernelAbiVersion());
          if (!kernel.constants().isEmpty()) {
            out.append(" constants=").append(Arrays.toString(constants(node)));
          }
          if (node.fallible()) {
            out.append(" source=s").append(node.slot());
          }
        }
        case CASE -> out.append(guardedCase(node) ? " guarded" : " branch-free");
        case UNSUPPORTED -> {}
      }
      out.append(' ')
          .append(node.inputs())
          .append(" -> ")
          .append(node.physicalType())
          .append(logicalText(node.logicalType()))
          .append(node.nullable() ? " nullable " : " valid ")
          .append(node.validitySource())
          .append(' ')
          .append(domain(node.domain(), denseDomains))
          .append(" step")
          .append(node.step())
          .append(" last")
          .append(node.lastUse())
          .append('\n');
    }
    out.append("events:\n");
    for (Event event : events) {
      out.append("  e").append(event.index()).append(' ');
      switch (event.action()) {
        case null -> out.append("eval n").append(event.node());
        case RefineSelection refine ->
            out.append("refine n")
                .append(refine.node())
                .append(' ')
                .append(domain(refine.domain(), denseDomains))
                .append(" step")
                .append(refine.step());
        case WriteColumn write ->
            out.append("write n")
                .append(write.node())
                .append(" out")
                .append(write.output())
                .append(write.flat() ? " flat" : " plain")
                .append(write.strings() ? " strings" : "")
                .append(" step")
                .append(write.step());
      }
      out.append('\n');
    }
    out.append("slots:");
    for (int i = 0; i < slots.size(); i++) {
      out.append(" s").append(i).append('=').append(slots.get(i).type());
    }
    return out.append('\n').toString();
  }

  /**
   * The values of a call node's kernel constants, in argument order: a decimal kernel's precision
   * bound and rescaling factor, from its first input's and its own logical type, and an exact
   * comparison's operand factors, from both inputs' types. Empty for every other kernel.
   */
  public long[] constants(Node node) {
    KernelDescriptor kernel = node.kernel();
    if (kernel == null || kernel.constants().isEmpty()) {
      return new long[0];
    }
    List<LogicalType> inputs = new ArrayList<>(node.inputs().size());
    for (int input : node.inputs()) {
      inputs.add(nodes.get(input).logicalType());
    }
    return KernelDescriptors.constants(kernel, inputs, node.logicalType());
  }

  /**
   * What the physical type does not show, for the canonical form and so the cache key: a decimal's
   * precision and scale, and a timestamp's unit, since every timestamp is physical {@code INT64}
   * and its casts' kernels differ only in their definitions; empty for every other type.
   */
  private static String logicalText(LogicalType type) {
    if (type.id() == LogicalTypeId.DECIMAL) {
      return " " + type.toString().replace(" ", "");
    }
    return TimestampText.isTimestamp(type.id()) ? " " + type.id() : "";
  }

  private static String domain(int domain, Map<Integer, Integer> dense) {
    return domain == FLAT ? "flat" : "d" + dense.get(domain);
  }

  /** The slot type of a literal of physical type {@code type}, or {@code null} for none. */
  static SlotType valueSlotType(PhysicalTypeId type) {
    return switch (type) {
      case INT64 -> SlotType.LONG;
      case INT32 -> SlotType.INT;
      // Unsigned widths hold their bit pattern in the same-width slot.
      case UINT64 -> SlotType.LONG;
      case UINT32 -> SlotType.INT;
      case INT16, UINT16 -> SlotType.SHORT;
      case INT8, UINT8 -> SlotType.BYTE;
      case DOUBLE -> SlotType.DOUBLE;
      case FLOAT -> SlotType.FLOAT;
      case BOOL -> SlotType.BOOLEAN;
      case STRING -> SlotType.UTF8;
      case INT128 -> SlotType.INT128;
      case UINT128 -> SlotType.UINT128;
      // The two native words of an interval, held like an INT128 constant.
      case INTERVAL -> SlotType.INT128;
      case ANY,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          null;
    };
  }

  private static boolean slotHolds(Slot slot) {
    Object value = slot.value();
    return switch (slot.type()) {
      case LONG -> value == null || value instanceof Long;
      case INT -> value == null || value instanceof Integer;
      case SHORT -> value == null || value instanceof Short;
      case BYTE -> value == null || value instanceof Byte;
      case DOUBLE -> value == null || value instanceof Double;
      case FLOAT -> value == null || value instanceof Float;
      case BOOLEAN -> value == null || value instanceof Boolean;
      case UTF8 -> value == null || value instanceof Utf8Constant;
      case SOURCE_REF -> value instanceof SourceRef;
      case INT128, UINT128 -> value == null || value instanceof Int128;
    };
  }

  static String name(Node node) {
    return "n"
        + node.id()
        + (node.kernel() == null ? " " + node.op() : " " + node.kernel().implementation())
        + (node.source() == null ? "" : " (" + node.source().renderedText() + ")");
  }

  private static IllegalStateException invariant(String detail) {
    return new IllegalStateException("stage IR invariant violated: " + detail);
  }
}
