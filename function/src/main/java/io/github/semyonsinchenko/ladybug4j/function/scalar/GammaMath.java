package io.github.semyonsinchenko.ladybug4j.function.scalar;

/**
 * The gamma function and the logarithm of its magnitude over {@code DOUBLE}, as native's {@code
 * GAMMA} and {@code LGAMMA} (glibc {@code tgamma} and {@code lgamma}). No Java library has them:
 * {@link #gamma} is a port of musl's {@code tgamma} (MIT, a Lanczos approximation after Boost and
 * Python) and {@link #logGamma} of fdlibm's {@code e_lgamma_r.c} (Sun Microsystems, notice below)
 * as musl carries it, both over {@link StrictMath}, so every platform computes the same bits.
 * Finite results may differ from glibc's in the last places; the special values are glibc's.
 *
 * <pre>
 * ====================================================
 * Copyright (C) 1993 by Sun Microsystems, Inc. All rights reserved.
 *
 * Developed at SunSoft, a Sun Microsystems, Inc. business.
 * Permission to use, copy, modify, and distribute this
 * software is freely granted, provided that this notice
 * is preserved.
 * ====================================================
 * </pre>
 */
public final class GammaMath {

  private static final double PI = 3.141592653589793238462643383279502884;

  // Lanczos sum for g = 6.024680040776729583740234375 (musl tgamma.c).
  private static final double G_MINUS_HALF = 5.524680040776729583740234375;
  private static final double[] S_NUMERATOR = {
    23531376880.410759688572007674451636754734846804940,
    42919803642.649098768957899047001988850926355848959,
    35711959237.355668049440185451547166705960488635843,
    17921034426.037209699919755754458931112671403265390,
    6039542586.3520280050642916443072979210699388420708,
    1439720407.3117216736632230727949123939715485786772,
    248874557.86205415651146038641322942321632125127801,
    31426415.585400194380614231628318205362874684987640,
    2876370.6289353724412254090516208496135991145378768,
    186056.26539522349504029498971604569928220784236328,
    8071.6720023658162106380029022722506138218516325024,
    210.82427775157934587250973392071336271166969580291,
    2.5066282746310002701649081771338373386264310793408,
  };
  private static final double[] S_DENOMINATOR = {
    0, 39916800, 120543840, 150917976, 105258076, 45995730, 13339535, 2637558, 357423, 32670, 1925,
    66, 1,
  };

  /**
   * {@code (n - 1)!} at index {@code n - 1} for n up to 171, correctly rounded, so an integer
   * operand gives the nearest double to its gamma, as glibc does.
   */
  private static final double[] FACTORIALS = factorials();

  // fdlibm e_lgamma_r.c coefficients.
  private static final double A0 = 7.72156649015328655494e-02;
  private static final double A1 = 3.22467033424113591611e-01;
  private static final double A2 = 6.73523010531292681824e-02;
  private static final double A3 = 2.05808084325167332806e-02;
  private static final double A4 = 7.38555086081402883957e-03;
  private static final double A5 = 2.89051383673415629091e-03;
  private static final double A6 = 1.19270763183362067845e-03;
  private static final double A7 = 5.10069792153511336608e-04;
  private static final double A8 = 2.20862790713908385557e-04;
  private static final double A9 = 1.08011567247583939954e-04;
  private static final double A10 = 2.52144565451257326939e-05;
  private static final double A11 = 4.48640949618915160150e-05;
  private static final double TC = 1.46163214496836224576e+00;
  private static final double TF = -1.21486290535849611461e-01;
  private static final double TT = -3.63867699703950536541e-18;
  private static final double T0 = 4.83836122723810047042e-01;
  private static final double T1 = -1.47587722994593911752e-01;
  private static final double T2 = 6.46249402391333854778e-02;
  private static final double T3 = -3.27885410759859649565e-02;
  private static final double T4 = 1.79706750811820387126e-02;
  private static final double T5 = -1.03142241298341437450e-02;
  private static final double T6 = 6.10053870246291332635e-03;
  private static final double T7 = -3.68452016781138256760e-03;
  private static final double T8 = 2.25964780900612472250e-03;
  private static final double T9 = -1.40346469989232843813e-03;
  private static final double T10 = 8.81081882437654011382e-04;
  private static final double T11 = -5.38595305356740546715e-04;
  private static final double T12 = 3.15632070903625950361e-04;
  private static final double T13 = -3.12754168375120860518e-04;
  private static final double T14 = 3.35529192635519073543e-04;
  private static final double U0 = -7.72156649015328655494e-02;
  private static final double U1 = 6.32827064025093366517e-01;
  private static final double U2 = 1.45492250137234768737e+00;
  private static final double U3 = 9.77717527963372745603e-01;
  private static final double U4 = 2.28963728064692451092e-01;
  private static final double U5 = 1.33810918536787660377e-02;
  private static final double V1 = 2.45597793713041134822e+00;
  private static final double V2 = 2.12848976379893395361e+00;
  private static final double V3 = 7.69285150456672783825e-01;
  private static final double V4 = 1.04222645593369134254e-01;
  private static final double V5 = 3.21709242282423911810e-03;
  private static final double S0 = -7.72156649015328655494e-02;
  private static final double S1 = 2.14982415960608852501e-01;
  private static final double S2 = 3.25778796408930981787e-01;
  private static final double S3 = 1.46350472652464452805e-01;
  private static final double S4 = 2.66422703033638609560e-02;
  private static final double S5 = 1.84028451407337715652e-03;
  private static final double S6 = 3.19475326584100867617e-05;
  private static final double R1 = 1.39200533467621045958e+00;
  private static final double R2 = 7.21935547567138069525e-01;
  private static final double R3 = 1.71933865632803078993e-01;
  private static final double R4 = 1.86459191715652901344e-02;
  private static final double R5 = 7.77942496381893596434e-04;
  private static final double R6 = 7.32668430744625636189e-06;
  private static final double W0 = 4.18938533204672725052e-01;
  private static final double W1 = 8.33333333333329678849e-02;
  private static final double W2 = -2.77777777728775536470e-03;
  private static final double W3 = 7.93650558643019558500e-04;
  private static final double W4 = -5.95187557450339963135e-04;
  private static final double W5 = 8.36339918996282139126e-04;
  private static final double W6 = -1.63092934096575273989e-03;

  private GammaMath() {}

  private static double[] factorials() {
    double[] values = new double[171];
    java.math.BigInteger product = java.math.BigInteger.ONE;
    for (int n = 1; n <= values.length; n++) {
      values[n - 1] = product.doubleValue();
      product = product.multiply(java.math.BigInteger.valueOf(n));
    }
    return values;
  }

  /**
   * glibc {@code tgamma}: a NaN operand is returned as is; {@code +inf} gives {@code +inf}; {@code
   * -inf} and the negative integers give NaN; {@code ±0} gives {@code ±inf}; the result overflows
   * to {@code +inf} from 171.62 and underflows to a signed zero below -184.
   */
  public static double gamma(double x) {
    if (x != x) {
      return x;
    }
    if (Double.isInfinite(x)) {
      return x > 0 ? x : Double.NaN;
    }
    double absolute = Math.abs(x);
    if (absolute < 0x1p-54) {
      return 1 / x;
    }
    if (x == StrictMath.floor(x)) {
      if (x < 0) {
        return Double.NaN;
      }
      if (x <= FACTORIALS.length) {
        return FACTORIALS[(int) x - 1];
      }
      return Double.POSITIVE_INFINITY;
    }
    if (absolute >= 184) {
      if (x < 0) {
        return StrictMath.floor(x) * 0.5 == StrictMath.floor(x * 0.5) ? 0.0 : -0.0;
      }
      return Double.POSITIVE_INFINITY;
    }
    // The rounding error of |x| + g - 0.5.
    double y = absolute + G_MINUS_HALF;
    double dy;
    if (absolute > G_MINUS_HALF) {
      dy = y - absolute;
      dy -= G_MINUS_HALF;
    } else {
      dy = y - G_MINUS_HALF;
      dy -= absolute;
    }
    double z = absolute - 0.5;
    double r = lanczosSum(absolute) * StrictMath.exp(-y);
    if (x < 0) {
      // Reflection: Gamma(x) Gamma(-x) = -pi / (x sin(pi x)); sinpi(|x|) is not 0 here.
      r = -PI / (sinPi(absolute) * absolute * r);
      dy = -dy;
      z = -z;
    }
    r += dy * (G_MINUS_HALF + 0.5) * r / y;
    z = StrictMath.pow(y, 0.5 * z);
    return r * z * z;
  }

  /** The Lanczos rational function S(x) for positive {@code x}. */
  private static double lanczosSum(double x) {
    double numerator = 0;
    double denominator = 0;
    if (x < 8) {
      for (int i = S_NUMERATOR.length - 1; i >= 0; i--) {
        numerator = numerator * x + S_NUMERATOR[i];
        denominator = denominator * x + S_DENOMINATOR[i];
      }
    } else {
      // Dividing keeps large arguments from overflowing.
      for (int i = 0; i < S_NUMERATOR.length; i++) {
        numerator = numerator / x + S_NUMERATOR[i];
        denominator = denominator / x + S_DENOMINATOR[i];
      }
    }
    return numerator / denominator;
  }

  /**
   * glibc {@code lgamma}, {@code log|Gamma(x)|} with the sign dropped: a NaN operand is returned as
   * is; {@code ±inf}, zero and the negative integers give {@code +inf}.
   */
  public static double logGamma(double x) {
    if (x != x) {
      return x;
    }
    if (Double.isInfinite(x)) {
      return Double.POSITIVE_INFINITY;
    }
    long bits = Double.doubleToRawLongBits(x);
    boolean negative = bits < 0;
    int high = (int) (bits >>> 32) & 0x7fffffff;
    int low = (int) bits;
    if (high < (0x3ff - 70) << 20) {
      // |x| < 2^-70 (zero included): -log|x|.
      return -StrictMath.log(Math.abs(x));
    }
    double adjustment = 0;
    if (negative) {
      x = -x;
      double t = sinPi(x);
      if (t == 0.0) {
        return Double.POSITIVE_INFINITY;
      }
      adjustment = StrictMath.log(PI / (Math.abs(t) * x));
    }
    double r;
    if ((high == 0x3ff00000 || high == 0x40000000) && low == 0) {
      r = 0;
    } else if (high < 0x40000000) {
      r = belowTwo(x, high);
    } else if (high < 0x40200000) {
      r = belowEight(x);
    } else if (high < 0x43900000) {
      double t = StrictMath.log(x);
      double z = 1.0 / x;
      double y = z * z;
      double w = W0 + z * (W1 + y * (W2 + y * (W3 + y * (W4 + y * (W5 + y * W6)))));
      r = (x - 0.5) * (t - 1.0) + w;
    } else {
      r = x * (StrictMath.log(x) - 1.0);
    }
    return negative ? adjustment - r : r;
  }

  /** {@code lgamma} over (0, 2), {@code high} the operand's high word. */
  private static double belowTwo(double x, int high) {
    double r;
    double y;
    int form;
    if (high <= 0x3feccccc) {
      // lgamma(x) = lgamma(x + 1) - log(x)
      r = -StrictMath.log(x);
      if (high >= 0x3FE76944) {
        y = 1.0 - x;
        form = 0;
      } else if (high >= 0x3FCDA661) {
        y = x - (TC - 1.0);
        form = 1;
      } else {
        y = x;
        form = 2;
      }
    } else {
      r = 0.0;
      if (high >= 0x3FFBB4C3) {
        y = 2.0 - x;
        form = 0;
      } else if (high >= 0x3FF3B4C4) {
        y = x - TC;
        form = 1;
      } else {
        y = x - 1.0;
        form = 2;
      }
    }
    if (form == 0) {
      double z = y * y;
      double p1 = A0 + z * (A2 + z * (A4 + z * (A6 + z * (A8 + z * A10))));
      double p2 = z * (A1 + z * (A3 + z * (A5 + z * (A7 + z * (A9 + z * A11)))));
      double p = y * p1 + p2;
      return r + (p - 0.5 * y);
    }
    if (form == 1) {
      double z = y * y;
      double w = z * y;
      double p1 = T0 + w * (T3 + w * (T6 + w * (T9 + w * T12)));
      double p2 = T1 + w * (T4 + w * (T7 + w * (T10 + w * T13)));
      double p3 = T2 + w * (T5 + w * (T8 + w * (T11 + w * T14)));
      double p = z * p1 - (TT - w * (p2 + y * p3));
      return r + (TF + p);
    }
    double p1 = y * (U0 + y * (U1 + y * (U2 + y * (U3 + y * (U4 + y * U5)))));
    double p2 = 1.0 + y * (V1 + y * (V2 + y * (V3 + y * (V4 + y * V5))));
    return r + (-0.5 * y + p1 / p2);
  }

  /** {@code lgamma} over [2, 8): lgamma(1 + s) = log(s) + lgamma(s) down to [2, 3). */
  private static double belowEight(double x) {
    int whole = (int) x;
    double y = x - whole;
    double p = y * (S0 + y * (S1 + y * (S2 + y * (S3 + y * (S4 + y * (S5 + y * S6))))));
    double q = 1.0 + y * (R1 + y * (R2 + y * (R3 + y * (R4 + y * (R5 + y * R6)))));
    double r = 0.5 * y + p / q;
    double z = 1.0;
    for (int k = whole - 1; k >= 2; k--) {
      z *= y + k;
    }
    return whole >= 3 ? r + StrictMath.log(z) : r;
  }

  /** {@code sin(pi x)} for positive {@code x}; the sign of a zero result is arbitrary. */
  private static double sinPi(double x) {
    x = 2.0 * (x * 0.5 - StrictMath.floor(x * 0.5));
    int quadrant = (int) (x * 4.0);
    quadrant = (quadrant + 1) / 2;
    x -= quadrant * 0.5;
    x *= PI;
    return switch (quadrant) {
      case 1 -> StrictMath.cos(x);
      case 2 -> StrictMath.sin(-x);
      case 3 -> -StrictMath.cos(x);
      default -> StrictMath.sin(x);
    };
  }
}
