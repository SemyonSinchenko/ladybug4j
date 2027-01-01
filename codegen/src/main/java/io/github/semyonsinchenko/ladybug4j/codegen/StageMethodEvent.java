package io.github.semyonsinchenko.ladybug4j.codegen;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * One method of a generated stage class at its definition, with its bytecode length, so a recording
 * can relate the JIT's compilations of the method ({@code jdk.Compilation}) to its size. Disabled
 * unless a recording enables it.
 */
@Name("ladybug4j.StageMethod")
@Label("Stage Method")
@Category({"Ladybug4j", "Codegen"})
@Description("One method of a defined generated stage class and its bytecode length")
@StackTrace(false)
@Enabled(false)
final class StageMethodEvent extends jdk.jfr.Event {

  @Label("Stage Class")
  @Description("The generated class's name without the hidden-class suffix")
  String stageClass;

  @Label("Method")
  String method;

  @Label("Bytecode Length")
  @Description("The length of the method's code attribute in bytes")
  int bytecodeBytes;
}
