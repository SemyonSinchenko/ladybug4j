package io.github.semyonsinchenko.ladybug4j.planner.plan;

import java.util.Objects;

/**
 * Native {@code planner::SIPInfo} of a hash join or intersection: where its semi maskers sit and
 * which side's pipelines run first. The planner emits {@link #NONE}; a SIP rewrite sets the other
 * forms together with the semi maskers they describe.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record SipInfo(SemiMaskPosition position, SipDependency dependency, SipDirection direction) {

  /** No side-way information passing, as native default-initializes it. */
  public static final SipInfo NONE =
      new SipInfo(SemiMaskPosition.NONE, SipDependency.NONE, SipDirection.NONE);

  /** Native {@code tryBuildToProbeHJSIP}: maskers on the build root mask probe-side scans. */
  public static final SipInfo BUILD_TO_PROBE =
      new SipInfo(
          SemiMaskPosition.ON_BUILD,
          SipDependency.BUILD_DEPENDS_ON_PROBE,
          SipDirection.BUILD_TO_PROBE);

  /** Native {@code tryProbeToBuildHJSIP}: an accumulated probe masks build-side scans. */
  public static final SipInfo PROBE_TO_BUILD =
      new SipInfo(
          SemiMaskPosition.ON_PROBE,
          SipDependency.PROBE_DEPENDS_ON_BUILD,
          SipDirection.PROBE_TO_BUILD);

  public SipInfo {
    Objects.requireNonNull(position, "position");
    Objects.requireNonNull(dependency, "dependency");
    Objects.requireNonNull(direction, "direction");
  }

  /** The explain line body, for example {@code position=ON_BUILD dependency=… direction=…}. */
  public String render() {
    return "position=" + position + " dependency=" + dependency + " direction=" + direction;
  }
}
