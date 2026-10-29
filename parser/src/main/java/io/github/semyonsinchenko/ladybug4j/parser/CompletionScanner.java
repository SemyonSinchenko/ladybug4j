package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.antlr.CypherLexer;
import io.github.semyonsinchenko.ladybug4j.parser.antlr.CypherParser;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.atn.ATN;
import org.antlr.v4.runtime.atn.ATNState;
import org.antlr.v4.runtime.atn.NotSetTransition;
import org.antlr.v4.runtime.atn.RuleStopState;
import org.antlr.v4.runtime.atn.RuleTransition;
import org.antlr.v4.runtime.atn.Transition;
import org.antlr.v4.runtime.atn.WildcardTransition;
import org.antlr.v4.runtime.misc.IntervalSet;

/**
 * Computes {@link Completions} by walking the generated parser's ATN over the tokens before the
 * cursor word.
 *
 * <p>A configuration is an ATN state and an immutable stack of rule-return states. The closure
 * follows epsilon, action, and predicate transitions, pushes on rule transitions, and pops at rule
 * stops. Every predicate, including the precedence predicates of left-recursive rules, is taken as
 * true, so the result can only over-approximate what the parser accepts. After the last token, the
 * consuming transitions of the remaining configurations are the tokens the grammar accepts at the
 * cursor, and their rule stacks tell which kind of identifier is accepted there.
 *
 * <p>ANTLR's own {@code getExpectedTokens()} at the first error is not used: under ALL(*)
 * prediction a clause-level decision reports the error at the clause start, not at the cursor.
 */
final class CompletionScanner {

  private static final ATN PARSER_ATN = CypherParser._ATN;
  private static final int MAX_TOKEN_TYPE = CypherLexer.VOCABULARY.getMaxTokenType();

  /**
   * Bounds for hostile or pathological input. A walk that exceeds them yields no candidates rather
   * than an unbounded amount of work.
   */
  private static final int MAX_CONFIGURATIONS = 100_000;

  private static final int MAX_STACK_DEPTH = 512;

  /** The display text of each keyword token type, or null for a token that is not a keyword. */
  private static final String[] KEYWORD_TEXT = keywordTexts();

  private CompletionScanner() {}

  static Completions complete(String text, int cursor) {
    int end = text.offsetByCodePoints(0, cursor);
    int wordStart = end;
    while (wordStart > 0) {
      int codePoint = text.codePointBefore(wordStart);
      if (!isIdentifierPart(codePoint)) {
        break;
      }
      wordStart -= Character.charCount(codePoint);
    }
    int replaceStart = cursor - text.codePointCount(wordStart, end);
    Completions none =
        new Completions(List.of(), Completions.IdentifierPosition.NONE, replaceStart);

    List<Token> tokens = lex(text.substring(0, wordStart));
    if (tokens == null) {
      return none;
    }
    Set<Configuration> configurations =
        closure(
            List.of(
                new Configuration(
                    PARSER_ATN.ruleToStartState[CypherParser.RULE_iC_Statements], null)));
    for (Token token : tokens) {
      if (configurations == null || configurations.isEmpty()) {
        return none;
      }
      configurations = closure(step(configurations, token.getType()));
    }
    if (configurations == null || configurations.isEmpty()) {
      return none;
    }
    return accepted(configurations, replaceStart);
  }

  /** The configurations reached from {@code configurations} by consuming {@code tokenType}. */
  private static List<Configuration> step(Set<Configuration> configurations, int tokenType) {
    List<Configuration> next = new ArrayList<>();
    for (Configuration configuration : configurations) {
      ATNState state = configuration.state();
      for (int i = 0; i < state.getNumberOfTransitions(); i++) {
        Transition transition = state.transition(i);
        if (!transition.isEpsilon()
            && transition.matches(tokenType, Token.MIN_USER_TOKEN_TYPE, MAX_TOKEN_TYPE)) {
          next.add(new Configuration(transition.target, configuration.stack()));
        }
      }
    }
    return next;
  }

  /**
   * The configurations reachable from {@code seeds} without consuming a token that have at least
   * one consuming transition, or null when the walk exceeds its bounds.
   */
  private static Set<Configuration> closure(List<Configuration> seeds) {
    Set<Configuration> visited = new HashSet<>();
    Set<Configuration> consuming = new LinkedHashSet<>();
    ArrayDeque<Configuration> pending = new ArrayDeque<>(seeds);
    while (!pending.isEmpty()) {
      Configuration configuration = pending.pop();
      if (!visited.add(configuration)) {
        continue;
      }
      if (visited.size() > MAX_CONFIGURATIONS) {
        return null;
      }
      ATNState state = configuration.state();
      Frame stack = configuration.stack();
      if (state instanceof RuleStopState) {
        // An empty stack means the start rule ended, after its EOF: nothing more is accepted.
        if (stack != null) {
          pending.push(new Configuration(stack.returnState, stack.parent));
        }
        continue;
      }
      for (int i = 0; i < state.getNumberOfTransitions(); i++) {
        Transition transition = state.transition(i);
        if (transition instanceof RuleTransition call) {
          if (stack != null && stack.depth >= MAX_STACK_DEPTH) {
            return null;
          }
          pending.push(new Configuration(call.target, new Frame(call.followState, stack)));
        } else if (transition.isEpsilon()) {
          pending.push(new Configuration(transition.target, stack));
        } else {
          consuming.add(configuration);
        }
      }
    }
    return consuming;
  }

  /** The keywords and identifier position that {@code configurations} accept next. */
  private static Completions accepted(Set<Configuration> configurations, int replaceStart) {
    Set<String> keywords = new HashSet<>();
    Set<Completions.IdentifierPosition> identifiers =
        EnumSet.noneOf(Completions.IdentifierPosition.class);
    for (Configuration configuration : configurations) {
      ATNState state = configuration.state();
      // A keyword consumed inside iC_NonReservedKeywords is used as an identifier there.
      boolean asIdentifier = state.ruleIndex == CypherParser.RULE_iC_NonReservedKeywords;
      for (int i = 0; i < state.getNumberOfTransitions(); i++) {
        Transition transition = state.transition(i);
        if (transition.isEpsilon()) {
          continue;
        }
        IntervalSet tokens = acceptedTokens(transition);
        if (tokens.contains(CypherLexer.UnescapedSymbolicName)) {
          identifiers.add(identifierPosition(configuration));
        }
        if (asIdentifier) {
          continue;
        }
        for (int type : tokens.toArray()) {
          if (type > 0 && type < KEYWORD_TEXT.length && KEYWORD_TEXT[type] != null) {
            keywords.add(KEYWORD_TEXT[type]);
          }
        }
      }
    }
    List<String> sorted = new ArrayList<>(keywords);
    sorted.sort(null);
    Completions.IdentifierPosition identifier =
        switch (identifiers.size()) {
          case 0 -> Completions.IdentifierPosition.NONE;
          case 1 -> identifiers.iterator().next();
          default -> Completions.IdentifierPosition.OTHER;
        };
    return new Completions(sorted, identifier, replaceStart);
  }

  private static IntervalSet acceptedTokens(Transition transition) {
    IntervalSet vocabulary = IntervalSet.of(Token.MIN_USER_TOKEN_TYPE, MAX_TOKEN_TYPE);
    if (transition instanceof WildcardTransition) {
      return vocabulary;
    }
    if (transition instanceof NotSetTransition) {
      return vocabulary.subtract(transition.label());
    }
    return transition.label();
  }

  /** The innermost pattern or property rule on the configuration's rule stack decides the kind. */
  private static Completions.IdentifierPosition identifierPosition(Configuration configuration) {
    Completions.IdentifierPosition position = positionOf(configuration.state().ruleIndex);
    for (Frame frame = configuration.stack();
        position == null && frame != null;
        frame = frame.parent) {
      position = positionOf(frame.returnState.ruleIndex);
    }
    return position == null ? Completions.IdentifierPosition.OTHER : position;
  }

  private static Completions.IdentifierPosition positionOf(int ruleIndex) {
    if (ruleIndex == CypherParser.RULE_oC_NodeLabels) {
      return Completions.IdentifierPosition.NODE_LABEL;
    }
    if (ruleIndex == CypherParser.RULE_oC_RelationshipTypes) {
      return Completions.IdentifierPosition.REL_TYPE;
    }
    if (ruleIndex == CypherParser.RULE_oC_PropertyLookup
        || ruleIndex == CypherParser.RULE_oC_PropertyKeyName) {
      return Completions.IdentifierPosition.PROPERTY;
    }
    return null;
  }

  /** The default-channel tokens of {@code text} without EOF, or null when the lexer rejects it. */
  private static List<Token> lex(String text) {
    CypherLexer lexer = new CypherLexer(CharStreams.fromString(text));
    lexer.removeErrorListeners();
    boolean[] failed = {false};
    lexer.addErrorListener(
        new BaseErrorListener() {
          @Override
          public void syntaxError(
              Recognizer<?, ?> recognizer,
              Object offendingSymbol,
              int line,
              int charPositionInLine,
              String message,
              RecognitionException e) {
            failed[0] = true;
          }
        });
    List<Token> tokens = new ArrayList<>();
    for (Token token = lexer.nextToken(); token.getType() != Token.EOF; token = lexer.nextToken()) {
      if (token.getChannel() == Token.DEFAULT_CHANNEL) {
        tokens.add(token);
      }
    }
    return failed[0] ? null : tokens;
  }

  /** The lexer's {@code IdentifierPart}: Unicode identifier parts and currency symbols. */
  private static boolean isIdentifierPart(int codePoint) {
    return Character.isUnicodeIdentifierPart(codePoint)
        || Character.getType(codePoint) == Character.CURRENCY_SYMBOL;
  }

  /**
   * The keyword tokens: a lexer rule whose single path spells one upper-case word, which the lexer
   * reads back as exactly that token. The word is the display text, so a token named {@code L_SKIP}
   * shows as {@code SKIP}.
   */
  private static String[] keywordTexts() {
    String[] texts = new String[MAX_TOKEN_TYPE + 1];
    ATN lexerAtn = CypherLexer._ATN;
    for (int rule = 0; rule < lexerAtn.ruleToStartState.length; rule++) {
      int type = lexerAtn.ruleToTokenType[rule];
      if (type <= 0 || type > MAX_TOKEN_TYPE) {
        continue;
      }
      String word = spelledWord(lexerAtn.ruleToStartState[rule]);
      if (word == null || !word.matches("[A-Z][A-Z_]*")) {
        continue;
      }
      List<Token> tokens = lex(word);
      if (tokens != null && tokens.size() == 1 && tokens.getFirst().getType() == type) {
        texts[type] = word;
      }
    }
    return texts;
  }

  /**
   * The word a lexer rule spells when every state has a single path and every step is one letter:
   * each step's smallest character, which is the upper-case letter of a case-insensitive {@code
   * ('A' | 'a')}. Null for a rule that branches, calls another rule, matches a wider character set,
   * or is longer than any keyword.
   */
  private static String spelledWord(ATNState start) {
    StringBuilder word = new StringBuilder();
    ATNState state = start;
    for (int steps = 0; steps < 256; steps++) {
      if (state instanceof RuleStopState) {
        return word.toString();
      }
      if (state.getNumberOfTransitions() != 1) {
        return null;
      }
      Transition transition = state.transition(0);
      if (transition instanceof RuleTransition) {
        return null;
      }
      if (!transition.isEpsilon()) {
        IntervalSet label = transition.label();
        if (label == null || !isOneLetter(label)) {
          return null;
        }
        word.appendCodePoint(label.getMinElement());
      }
      state = transition.target;
    }
    return null;
  }

  /**
   * Whether {@code label} is one character or one letter in both cases. A wider set, such as the
   * {@code A}-{@code F} of {@code HexLetter}, does not spell a word.
   */
  private static boolean isOneLetter(IntervalSet label) {
    int size = label.size();
    int first = label.getMinElement();
    int last = label.getMaxElement();
    return size == 1 || (size == 2 && Character.toLowerCase(first) == last && first != last);
  }

  /** One configuration of the walk: an ATN state and the rule-return stack. */
  private record Configuration(ATNState state, Frame stack) {}

  /**
   * One frame of an immutable rule-return stack. Its hash is cached because configurations of deep
   * stacks are hashed on every deduplication.
   */
  private static final class Frame {

    final ATNState returnState;
    final Frame parent;
    final int depth;
    private final int hash;

    Frame(ATNState returnState, Frame parent) {
      this.returnState = returnState;
      this.parent = parent;
      this.depth = parent == null ? 1 : parent.depth + 1;
      this.hash = 31 * (parent == null ? 0 : parent.hash) + returnState.stateNumber;
    }

    @Override
    public boolean equals(Object other) {
      if (!(other instanceof Frame frame)) {
        return false;
      }
      Frame left = this;
      Frame right = frame;
      while (left != null && right != null) {
        if (left == right) {
          return true;
        }
        if (left.hash != right.hash
            || left.depth != right.depth
            || left.returnState.stateNumber != right.returnState.stateNumber) {
          return false;
        }
        left = left.parent;
        right = right.parent;
      }
      return left == right;
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }
}
