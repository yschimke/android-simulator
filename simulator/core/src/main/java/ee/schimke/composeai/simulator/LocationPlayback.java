package ee.schimke.composeai.simulator;

import java.util.function.LongSupplier;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Plays a {@link LocationRoute} back as a stream of fixes, one every {@code intervalMs} of the
 * simulator's monotonic clock ({@code SystemClock.elapsedRealtime()}), so the app's listeners hear
 * a device moving. The clock is the simulator's virtual one: running, it keeps up with real time;
 * {@code clock advance} steps through each fix's time in turn (this is a {@link
 * DeviceClock.PluginTimerBridge} the clock steps to), so a jump of a minute delivers sixty fixes,
 * each at its own time, the same on every run.
 *
 * <p>{@code speed} plays the route faster or slower (the reported ground speed scales with it);
 * {@code loop} starts it again at its end. Fix {@code k} is the route at {@code k × intervalMs ×
 * speed}; a route that does not loop ends with a fix at its last point and a {@code finished}
 * state.
 *
 * <p>Plain Java: the clock, the delivery and the scheduling are passed in.
 */
final class LocationPlayback implements DeviceClock.PluginTimerBridge {

  /** Where fixes and state changes go. */
  interface Sink {
    /** Fix {@code index}, {@code routeMs} into the route, due {@code lateMs} ago. */
    void fix(int index, int lap, long routeMs, LocationRoute.Fix fix, long lateMs);

    void state(String state);
  }

  /** At most this many late fixes are delivered at once; older ones are skipped. */
  static final int MAX_CATCH_UP = 120;

  final LocationRoute route;
  final double speed;
  final boolean loop;
  final long intervalMs;
  private final LongSupplier elapsedMs;
  private final Sink sink;

  private long startElapsed;
  private long pausedAt = -1;
  private long pausedTotal;
  private long next;
  private boolean finished;
  private boolean stopped;

  LocationPlayback(
      LocationRoute route,
      double speed,
      boolean loop,
      long intervalMs,
      LongSupplier elapsedMs,
      Sink sink) {
    if (!(speed > 0)) throw new IllegalArgumentException("location route speed must be > 0");
    if (intervalMs <= 0) throw new IllegalArgumentException("location intervalMs must be > 0");
    this.route = route;
    this.speed = speed;
    this.loop = loop;
    this.intervalMs = intervalMs;
    this.elapsedMs = elapsedMs;
    this.sink = sink;
  }

  /** Starts at the route's first point, delivered at once. */
  void start() {
    startElapsed = elapsedMs.getAsLong();
    sink.state("started");
    tick();
  }

  boolean running() {
    return !stopped && !finished && pausedAt < 0;
  }

  String state() {
    if (stopped) return "stopped";
    if (finished) return "finished";
    return pausedAt >= 0 ? "paused" : "playing";
  }

  void pause() {
    if (!running()) return;
    pausedAt = elapsedMs.getAsLong();
    sink.state("paused");
  }

  void resume() {
    if (stopped || finished || pausedAt < 0) return;
    pausedTotal += elapsedMs.getAsLong() - pausedAt;
    pausedAt = -1;
    sink.state("resumed");
    tick();
  }

  void stop() {
    if (stopped) return;
    stopped = true;
    sink.state("stopped");
  }

  /** Playback time: ms of the clock since the start, leaving out pauses. */
  private long playbackMs() {
    long now = pausedAt >= 0 ? pausedAt : elapsedMs.getAsLong();
    return now - startElapsed - pausedTotal;
  }

  /** Delivers every fix now due. */
  void tick() {
    if (!running()) return;
    long p = playbackMs();
    long due = p / intervalMs; // the last fix index due
    if (due - next >= MAX_CATCH_UP) next = due - MAX_CATCH_UP + 1;
    while (next <= due && !finished) {
      long routeMs = Math.round(next * intervalMs * speed);
      long duration = route.durationMs();
      int lap = 0;
      if (loop) {
        lap = (int) (routeMs / duration);
        routeMs = routeMs % duration;
      } else if (routeMs >= duration) {
        routeMs = duration;
        finished = true;
      }
      long late = p - next * intervalMs;
      sink.fix((int) next, lap, routeMs, route.sample(routeMs, speed), late);
      next++;
    }
    if (finished) sink.state("finished");
  }

  /** Milliseconds until the next fix, or {@link Long#MAX_VALUE} when none is coming. */
  long nextDueInMs() {
    if (!running()) return Long.MAX_VALUE;
    return Math.max(0, next * intervalMs - playbackMs());
  }

  @Override
  public long nextTimerInMs(long wallNowMs, long elapsedNowMs) {
    return nextDueInMs();
  }

  @Override
  public void onCycle() {
    tick();
  }

  JSONObject describe() throws JSONException {
    return route
        .describe()
        .put("state", state())
        .put("speed", speed)
        .put("loop", loop)
        .put("intervalMs", intervalMs)
        .put("fixes", next)
        .put("playbackMs", Math.max(0, playbackMs()));
  }
}
