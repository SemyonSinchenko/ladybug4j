package io.github.semyonsinchenko.ladybug4j.function.scalar;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * {@link GammaMath} against glibc: the table holds operands and glibc 2.43's {@code tgamma} and
 * {@code lgamma} results (x86-64, through ctypes; the native oracle links the same libm), and the
 * port stays within the distances the numeric spec states.
 */
class GammaMathTest {

  /** {operand, tgamma, lgamma}. */
  private static final double[][] GLIBC = {
    {0.5, 1.772453850905516, 0.5723649429247001},
    {2.5, 1.329340388179137, 0.2846828704729192},
    {4.5, 11.631728396567448, 2.4537365708424423},
    {10.1, 454760.7514415856, 13.027526738633236},
    {0.001, 999.4237724845955, 6.907178885383853},
    {1e-10, 9999999999.422785, 23.025850929882736},
    {-0.5, -3.544907701811032, 1.2655121234846454},
    {-1.5, 2.363271801207355, 0.860047015376481},
    {-2.5, -0.9453087204829419, -0.056243716497674054},
    {-2.457024738220797, -1.0000000000000056, 5.44069702501331e-15},
    {-3.1435, 1.0006298311420798, 0.0006296328816886808},
    {100.0, 9.332621544394415e+155, 359.1342053695754},
    {170.5, 5.56209241456e+305, 704.0044277342047},
    {171.0, 7.257415615307999e+306, 706.5730622457874},
    {171.6, 1.5858969096672565e+308, 709.6573587630563},
    {-171.5, 1.9316265431712e-310, -713.1430164116848},
    {-183.7, 0.0, -776.1533222967079},
    {-100.5, -3.3536908198076787e-159, -364.90096830942736},
    {-99.99, 1.1222490557802339e-156, -359.0879397497547},
    {99.99, 8.913035245168963e+155, 359.08820425357317},
    {3.636863638042856, 3.876778306289833, 1.3550044752869794},
    {1e-300, 9.999999999999999e+299, 690.7755278982137},
    {20.0, 1.21645100408832e+17, 39.339884187199495},
    {23.0, 1.1240007277776077e+21, 48.47118135183523},
    {24.0, 2.585201673888498e+22, 51.60667556776438},
    {50.5, 4.29046291235196e+63, 146.51925549072064},
    {-26.963424586727484, -2.8406554585200316e-27, -61.12576269004171},
    {-129.34979623789098, 1.2929792888937087e-218, -501.7066011909108},
    {91.42119517449191, 9.91956589257318e+138, 320.05125199268826},
    {-102.4309500403267, -4.5457863725927427e-163, -373.80716942609376},
    {104.5039969874731, 1.0275884284860828e+165, 379.9537550694896},
    {97.09592086177861, 1.537266289046755e+150, 345.8177696511271},
    {-39.350307443600144, 4.758761438474037e-47, -106.66151193833649},
    {0.2464220778001902, 3.6812747751076014, 1.3032590984752763},
    {-97.27257632918497, 1.2401856474630685e-152, -349.77767305098826},
    {-174.8676665123742, -1.370708e-317, -729.6041469124498},
    {12.315080088572444, 86548603.10677804, 18.276216699730977},
    {-120.86690081287142, -1.810504012539124e-200, -459.9234133323278},
    {142.7330738598809, 7.174908384085847e+244, 563.8013526833428},
    {-18.159836776178878, -6.390592423092357e-16, -34.98653451284361},
    {-107.9671256588699, 2.6836637944903026e-173, -397.3600381395641},
    {27.91240573698613, 8.146368524676853e+27, 64.26736975899757},
    {19.05601700477493, 7539871267315893.0, 36.55898150348452},
    {99.32508957287672, 4.194180572303929e+154, 356.0318023075486},
    {159.99320588522517, 2.84688882130946e+282, 650.3752229806809},
    {-139.76191289936, 1.1134717890295121e-240, -552.5129394465789},
    {-10.041340770721348, -6.06486605905449e-06, -12.012998100057052},
    {-114.31474958332679, -3.323763028535474e-187, -429.382314806489},
    {-124.84312017559176, -7.526204721067679e-209, -479.2218935421116},
    {-1.4859302131290235, 2.3889855992584708, 0.8708688403884891},
    {2.957194355298287, 1.9232388330152999, 0.654010657030574},
    {3.434077742322037, 3.092482212952476, 1.1289740735953624},
    {2.9662032286438738, 1.9390275772854357, 0.6621865985861103},
    {3.3373475251475053, 2.7898619321328915, 1.0259921079180476},
    {3.331709929684158, 2.773443804124578, 1.0200897985896829},
    {4.860815978409876, 19.503468825712346, 2.9705923382474873},
    {1.4811397960377815, 0.8857653071512407, -0.121303253815188},
    {2.027122906567045, 1.0117717790955587, 0.011703030705295128},
    {0.8455560405200935, 1.1167432685109808, 0.11041665348263445},
    {4.465460124301831, 11.088559832807606, 2.4059139311447977},
  };

  @Test
  void finiteValuesStayWithinTheStatedDistanceOfGlibc() {
    for (double[] row : GLIBC) {
      double x = row[0];
      double gamma = GammaMath.gamma(x);
      if (Double.isFinite(row[1]) && row[1] != 0) {
        assertTrue(
            ulps(gamma, row[1]) <= 8, () -> "gamma(" + x + ") = " + gamma + ", glibc " + row[1]);
      } else {
        assertEquals(row[1], gamma, "gamma(" + x + ")");
      }
      double logGamma = GammaMath.logGamma(x);
      if (x > 0) {
        assertTrue(
            ulps(logGamma, row[2]) <= 2,
            () -> "lgamma(" + x + ") = " + logGamma + ", glibc " + row[2]);
      } else {
        assertTrue(
            Math.abs(logGamma - row[2]) <= 1e-15 * Math.max(1, Math.abs(row[2])),
            () -> "lgamma(" + x + ") = " + logGamma + ", glibc " + row[2]);
      }
    }
  }

  @Test
  void integersGiveTheNearestDoubleOfTheirFactorial() {
    assertEquals(24.0, GammaMath.gamma(5.0));
    assertEquals(1.1240007277776077E21, GammaMath.gamma(23.0));
    assertEquals(7.257415615307999e306, GammaMath.gamma(171.0));
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.gamma(172.0));
    assertEquals(0.0, GammaMath.logGamma(1.0));
    assertEquals(0.0, GammaMath.logGamma(2.0));
  }

  @Test
  void specialOperandsGiveGlibcsValues() {
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.gamma(0.0));
    assertEquals(Double.NEGATIVE_INFINITY, GammaMath.gamma(-0.0));
    assertTrue(Double.isNaN(GammaMath.gamma(-1.0)));
    assertTrue(Double.isNaN(GammaMath.gamma(-2.0e5)));
    assertTrue(Double.isNaN(GammaMath.gamma(Double.NEGATIVE_INFINITY)));
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.gamma(Double.POSITIVE_INFINITY));
    assertEquals(-0.0, GammaMath.gamma(-200.5));
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.logGamma(0.0));
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.logGamma(-0.0));
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.logGamma(-3.0));
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.logGamma(Double.NEGATIVE_INFINITY));
    assertEquals(Double.POSITIVE_INFINITY, GammaMath.logGamma(Double.POSITIVE_INFINITY));
    double nan = Double.longBitsToDouble(0xfff8000000000001L);
    assertEquals(Double.doubleToRawLongBits(nan), Double.doubleToRawLongBits(GammaMath.gamma(nan)));
    assertEquals(
        Double.doubleToRawLongBits(nan), Double.doubleToRawLongBits(GammaMath.logGamma(nan)));
  }

  private static long ulps(double actual, double expected) {
    return Math.abs(Double.doubleToLongBits(actual) - Double.doubleToLongBits(expected));
  }
}
