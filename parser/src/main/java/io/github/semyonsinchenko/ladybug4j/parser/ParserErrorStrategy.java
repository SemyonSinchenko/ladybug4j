package io.github.semyonsinchenko.ladybug4j.parser;

import org.antlr.v4.runtime.DefaultErrorStrategy;
import org.antlr.v4.runtime.NoViableAltException;
import org.antlr.v4.runtime.Parser;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.TokenStream;

/**
 * Port of native {@code parser_error_strategy.cpp}: only the no-viable-alternative report differs
 * from ANTLR's default strategy.
 */
final class ParserErrorStrategy extends DefaultErrorStrategy {

  @Override
  protected void reportNoViableAlternative(Parser recognizer, NoViableAltException e) {
    TokenStream tokens = recognizer.getInputStream();
    String message;
    if (tokens == null) {
      message = "Unknown input";
    } else if (e.getStartToken().getType() == Token.EOF) {
      message = "Unexpected end of input";
    } else {
      message = "Invalid input <" + tokens.getText(e.getStartToken(), e.getOffendingToken()) + ">";
    }
    String expectedRule = recognizer.getRuleNames()[recognizer.getContext().getRuleIndex()];
    message += ": expected rule " + expectedRule;
    recognizer.notifyErrorListeners(e.getOffendingToken(), message, e);
  }
}
