package io.github.semyonsinchenko.ladybug4j.optimizer;

/** An implemented native pass named by its native class name. */
abstract class NativePass implements OptimizerPass {

  @Override
  public boolean isNative() {
    return true;
  }

  @Override
  public Status status() {
    return Status.IMPLEMENTED;
  }
}
