package dev.canarygate.controller.decision;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import org.junit.jupiter.api.Test;

/**
 * Known-answer tests. Expected values were computed with an independent implementation of the same
 * published formulas (Wilson 1927, Newcombe 1998 method 10), not with this code.
 */
class IntervalMathTest {

  private static final double TOL = 1e-9;

  @Test
  void wilsonWithZeroSuccessesHasClosedFormUpperBound() {
    IntervalMath.Interval i = IntervalMath.wilson(0, 150, 1.645);
    assertThat(i.lo()).isEqualTo(0.0);
    assertThat(i.hi()).isCloseTo(0.017720486143228464, within(TOL));
    // closed form for x = 0: z^2 / (n + z^2)
    assertThat(i.hi()).isCloseTo(1.645 * 1.645 / (150 + 1.645 * 1.645), within(TOL));
  }

  @Test
  void wilsonMatchesReferenceForTypicalCounts() {
    IntervalMath.Interval i = IntervalMath.wilson(3, 612, 1.96);
    assertThat(i.lo()).isCloseTo(0.0016684498380264996, within(TOL));
    assertThat(i.hi()).isCloseTo(0.014312282869864619, within(TOL));
  }

  @Test
  void wilsonWithNoTrialsIsTheWholeUnitInterval() {
    IntervalMath.Interval i = IntervalMath.wilson(0, 0, 1.96);
    assertThat(i.lo()).isEqualTo(0.0);
    assertThat(i.hi()).isEqualTo(1.0);
  }

  @Test
  void wilsonStaysInsideUnitInterval() {
    IntervalMath.Interval all = IntervalMath.wilson(50, 50, 3.09);
    assertThat(all.hi()).isLessThanOrEqualTo(1.0);
    // closed form for x = n: lower bound is n / (n + z^2)
    assertThat(all.lo()).isCloseTo(50.0 / (50.0 + 3.09 * 3.09), within(TOL));
  }

  @Test
  void differenceBoundsMatchReference() {
    assertThat(IntervalMath.differenceLower(3, 612, 4, 1840, 3.09))
        .isCloseTo(-0.005110375588473978, within(TOL));
    assertThat(IntervalMath.differenceUpper(3, 612, 4, 1840, 1.645))
        .isCloseTo(0.010126021121810819, within(TOL));
  }

  @Test
  void differenceBoundsBracketTheObservedDifference() {
    double diff = 8.0 / 150 - 1.0 / 2850;
    double lo = IntervalMath.differenceLower(8, 150, 1, 2850, 3.09);
    double hi = IntervalMath.differenceUpper(8, 150, 1, 2850, 1.645);
    assertThat(lo).isLessThan(diff);
    assertThat(hi).isGreaterThan(diff);
    assertThat(lo).isCloseTo(0.01839623833984503, within(TOL));
    assertThat(hi).isCloseTo(0.0918394300664406, within(TOL));
  }

  @Test
  void moreDataNarrowsTheInterval() {
    double narrow = IntervalMath.differenceUpper(0, 1000, 0, 1000, 1.645);
    double wide = IntervalMath.differenceUpper(0, 100, 0, 100, 1.645);
    assertThat(narrow).isLessThan(wide);
  }
}
