package ee.schimke.composeai.simulator.shadows;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The zones {@code android.text.format.Time} computes in, from the host's: {@code java.time}'s
 * rules for each.
 *
 * <p>On a device {@code Time} reads {@code /apex/com.android.tzdata/etc/tz/tzdata} through {@code
 * ZoneInfoDb}. The simulator's platform has no such file ({@code $ANDROID_TZDATA_ROOT} is unset,
 * the path {@code null/etc/tz/...}), so every {@code new Time()} threw a {@code
 * NullPointerException}: Etar's event editor builds one for each date it shows. {@code java.util}'s
 * and ICU's time zones do not come through here. {@code ZoneInfoDb} is not instrumented, so its
 * caller is shadowed instead.
 */
@Implements(className = SimulatorShadowTimeCalculator.TIME_CALCULATOR, isInAndroidSdk = false)
public class SimulatorShadowTimeCalculator {

  static final String TIME_CALCULATOR = "android.text.format.Time$TimeCalculator";
  private static final String ZONE_INFO_DATA = "com.android.i18n.timezone.ZoneInfoData";

  /** Transitions past the zone's history up to this year, from its current rules. */
  private static final int LAST_YEAR = 2100;

  private static final long LAST_SECOND =
      java.time.LocalDate.of(LAST_YEAR + 1, 1, 1)
          .toEpochSecond(java.time.LocalTime.MIDNIGHT, ZoneOffset.UTC);

  private static final Map<String, Object> CACHE = new ConcurrentHashMap<>();

  /** [id]'s zone, or GMT's for an id it does not know, as {@code ZoneInfoDb}'s lookup falls back. */
  @Implementation
  protected static Object lookupZoneInfoData(String id) {
    String known = "GMT";
    if (id != null) {
      try {
        ZoneId.of(id);
        known = id;
      } catch (RuntimeException e) {
        // Not a zone: GMT, as on a device.
      }
    }
    return CACHE.computeIfAbsent(known, SimulatorShadowTimeCalculator::fromRules);
  }

  /** [id]'s transitions as tzdata holds them: when, and which (offset, DST) type follows. */
  static Object fromRules(String id) {
    ZoneRules rules = ZoneId.of(id).getRules();
    List<Long> times = new ArrayList<>();
    List<Integer> typeOf = new ArrayList<>();
    List<Integer> offsets = new ArrayList<>();
    List<Boolean> dsts = new ArrayList<>();
    // The type before the first transition: tzdata's first type.
    Instant start = Instant.ofEpochSecond(Integer.MIN_VALUE);
    type(rules.getOffset(start), rules.isDaylightSavings(start), offsets, dsts);
    ZoneOffsetTransition t = rules.nextTransition(start);
    while (t != null && t.toEpochSecond() < LAST_SECOND) {
      Instant at = t.getInstant();
      times.add(t.toEpochSecond());
      typeOf.add(type(t.getOffsetAfter(), rules.isDaylightSavings(at), offsets, dsts));
      t = rules.nextTransition(at);
    }
    long[] transitions = new long[times.size()];
    byte[] types = new byte[times.size()];
    for (int i = 0; i < transitions.length; i++) {
      transitions[i] = times.get(i);
      types[i] = (byte) (int) typeOf.get(i);
    }
    int[] gmtOffsets = new int[offsets.size()];
    boolean[] isDsts = new boolean[dsts.size()];
    for (int i = 0; i < gmtOffsets.length; i++) {
      gmtOffsets[i] = offsets.get(i);
      isDsts[i] = dsts.get(i);
    }
    try {
      return ReflectionHelpers.callStaticMethod(
          Class.forName(ZONE_INFO_DATA, true, SimulatorShadowTimeCalculator.class.getClassLoader()),
          "createInstance",
          ClassParameter.from(String.class, id),
          ClassParameter.from(long[].class, transitions),
          ClassParameter.from(byte[].class, types),
          ClassParameter.from(int[].class, gmtOffsets),
          ClassParameter.from(boolean[].class, isDsts));
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  private static int type(ZoneOffset offset, boolean dst, List<Integer> offsets, List<Boolean> dsts) {
    for (int i = 0; i < offsets.size(); i++) {
      if (offsets.get(i) == offset.getTotalSeconds() && dsts.get(i) == dst) return i;
    }
    offsets.add(offset.getTotalSeconds());
    dsts.add(dst);
    return offsets.size() - 1;
  }
}
