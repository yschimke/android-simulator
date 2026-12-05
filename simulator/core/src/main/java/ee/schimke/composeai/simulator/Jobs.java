package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.shadows.SimulatorShadowJobScheduler;
import android.app.Application;
import android.app.Service;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.os.BatteryManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PowerManager;
import android.os.SystemClock;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The app's {@code JobScheduler} jobs run. Robolectric records a scheduled job and never starts
 * it. Each cycle a job whose latency has passed and whose constraints the device meets (a network,
 * an unmetered one, charging, idle: {@link WorkTiming}), or whose deadline has passed, starts as
 * the system starts it: its {@code JobService} is created and bound, and {@code startJob} goes
 * through the service's own {@code JobServiceEngine}, so {@code onStartJob}, {@code jobFinished}
 * and {@code onStopJob} behave as on a device. A one-off job leaves the schedule when it starts; a
 * periodic one runs again an interval later. Starts and finishes are {@code job} events.
 *
 * <p>WorkManager's own {@code SystemJobService} is left alone: in the simulator WorkManager
 * already runs its work in-process ({@link SimulatorTestEnvironment}), and running its job too
 * would start the same work twice. {@code jobs} lists every job and why it waits; {@code run}
 * starts one now.
 */
final class Jobs {

  static final String WORK_MANAGER_SERVICE =
      "androidx.work.impl.background.systemjob.SystemJobService";

  private final Application app;
  private final Protocol protocol;
  private final PowerIdle powerIdle;

  /** When each pending job was scheduled, by id, with the {@code JobInfo} seen then. */
  private final Map<Integer, Seen> seen = new HashMap<>();

  /** Jobs started and not yet finished, by id. */
  private final java.util.Set<Integer> running = new java.util.HashSet<>();

  private static final class Seen {
    final JobInfo info;
    long at;

    Seen(JobInfo info, long at) {
      this.info = info;
      this.at = at;
    }
  }

  Jobs(Application app, Protocol protocol, PowerIdle powerIdle) {
    this.app = app;
    this.protocol = protocol;
    this.powerIdle = powerIdle;
  }

  /** Every job scheduled through any context, with the scheduler that holds it. */
  private static Map<JobInfo, JobScheduler> pending() {
    Map<JobInfo, JobScheduler> all = new java.util.LinkedHashMap<>();
    for (SimulatorShadowJobScheduler owner : SimulatorShadowJobScheduler.all()) {
      for (JobInfo info : owner.getAllPendingJobs()) all.put(info, owner.real());
    }
    return all;
  }

  /** Records any newly-scheduled jobs at [now] and drops cancelled ones. */
  private Map<JobInfo, JobScheduler> syncSeen(long now) {
    Map<JobInfo, JobScheduler> owners = pending();
    List<JobInfo> list = new java.util.ArrayList<>(owners.keySet());
    seen.keySet().retainAll(ids(list));
    for (JobInfo info : list) {
      Seen record = seen.get(info.getId());
      if (record == null || record.info != info) {
        seen.put(info.getId(), new Seen(info, now));
      }
    }
    return owners;
  }

  /**
   * Milliseconds until the soonest pending job (including WorkManager's {@code SystemJobService})
   * becomes runnable, or {@link Long#MAX_VALUE} when none can run.
   */
  long nextDueInMs() {
    long now = SystemClock.elapsedRealtime();
    Map<JobInfo, JobScheduler> owners = syncSeen(now);
    if (owners.isEmpty()) return Long.MAX_VALUE;
    if (powerIdle != null && powerIdle.isDozeRestricted()) {
      // Deferred by Doze until the next maintenance window (which DeviceClock steps to).
      return Long.MAX_VALUE;
    }
    long standbyWait = powerIdle != null ? powerIdle.standbyJobRemainingMs(now) : 0L;
    WorkTiming.DeviceState device = device();
    long soonest = Long.MAX_VALUE;
    for (JobInfo info : owners.keySet()) {
      if (running.contains(info.getId())) continue;
      Seen record = seen.get(info.getId());
      if (record == null) continue;
      long in = WorkTiming.nextJobInMs(needs(info), device, record.at, now);
      if (in == Long.MAX_VALUE) continue;
      long effective = Math.max(in, standbyWait);
      if (effective < soonest) soonest = effective;
    }
    return soonest;
  }

  /** Pending WorkManager {@code SystemJobService} jobs that are due right now (id -> JobInfo). */
  Map<Integer, JobInfo> dueWorkManagerJobs() {
    long now = SystemClock.elapsedRealtime();
    Map<JobInfo, JobScheduler> owners = syncSeen(now);
    if (powerIdle != null && powerIdle.jobDeferredReason(now) != null) {
      return java.util.Collections.emptyMap();
    }
    WorkTiming.DeviceState device = null;
    Map<Integer, JobInfo> due = new java.util.LinkedHashMap<>();
    for (JobInfo info : owners.keySet()) {
      if (!isWorkManagers(info)) continue;
      Seen record = seen.get(info.getId());
      if (record == null) continue;
      if (device == null) device = device();
      if (WorkTiming.waitingFor(needs(info), device, record.at, now) == null) {
        due.put(info.getId(), info);
      }
    }
    return due;
  }

  /** True when any job id in [snapshot] still has the exact same pending {@code JobInfo}. */
  boolean anyStillPendingUnchanged(Map<Integer, JobInfo> snapshot) {
    if (snapshot.isEmpty()) return false;
    Map<JobInfo, JobScheduler> owners = pending();
    for (Map.Entry<Integer, JobInfo> e : snapshot.entrySet()) {
      for (JobInfo current : owners.keySet()) {
        if (current.getId() == e.getKey().intValue() && current == e.getValue()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * True when WorkManager has scheduled a new {@code SystemJobService} {@code JobInfo} that was
   * not part of [snapshot] (for example, the next period of a periodic worker).
   */
  boolean hasNewWorkManagerJob(Map<Integer, JobInfo> snapshot) {
    if (snapshot.isEmpty()) return false;
    Map<JobInfo, JobScheduler> owners = pending();
    for (JobInfo current : owners.keySet()) {
      if (!isWorkManagers(current)) continue;
      JobInfo old = snapshot.get(current.getId());
      if (old == null || old != current) return true;
    }
    return false;
  }

  /**
   * Emits a {@code job} event for any WorkManager job from [snapshot] that completed/rescheduled
   * since the snapshot was taken. Returns the number of completed WorkManager jobs.
   */
  int reportCompletedWorkManagerJobs(Map<Integer, JobInfo> snapshot) {
    if (snapshot.isEmpty()) return 0;
    long now = SystemClock.elapsedRealtime();
    Map<JobInfo, JobScheduler> owners = syncSeen(now);
    int completed = 0;
    for (Map.Entry<Integer, JobInfo> e : snapshot.entrySet()) {
      boolean unchanged = false;
      for (JobInfo current : owners.keySet()) {
        if (current.getId() == e.getKey().intValue() && current == e.getValue()) {
          unchanged = true;
          break;
        }
      }
      if (!unchanged) {
        completed++;
        if (powerIdle != null) powerIdle.recordJobStarted(now);
        protocol.event(
            "job",
            new Protocol.Json()
                .put("state", "finished")
                .put("why", "due")
                .put("jobId", e.getKey())
                .put("service", WORK_MANAGER_SERVICE)
                .put("workManager", true)
                .object());
      }
    }
    return completed;
  }

  boolean hasRunningJobs() {
    return !running.isEmpty();
  }

  int cycle() {
    long now = SystemClock.elapsedRealtime();
    Map<JobInfo, JobScheduler> owners = pending();
    List<JobInfo> pending = new java.util.ArrayList<>(owners.keySet());
    seen.keySet().retainAll(ids(pending));
    WorkTiming.DeviceState device = null;
    int startedCount = 0;
    for (JobInfo info : pending) {
      Seen record = seen.get(info.getId());
      if (record == null || record.info != info) {
        // New, or scheduled again under the same id: the clock starts over.
        seen.put(info.getId(), new Seen(info, now));
        continue;
      }
      if (isWorkManagers(info) || running.contains(info.getId())) continue;
      if (powerIdle != null && powerIdle.jobDeferredReason(now) != null) continue;
      if (device == null) device = device();
      if (WorkTiming.waitingFor(needs(info), device, record.at, now) != null) continue;
      start(info, owners.get(info), "due");
      record.at = now;
      startedCount++;
    }
    return startedCount;
  }

  private static java.util.Set<Integer> ids(List<JobInfo> jobs) {
    java.util.Set<Integer> ids = new java.util.HashSet<>();
    for (JobInfo info : jobs) ids.add(info.getId());
    return ids;
  }

  private static boolean isWorkManagers(JobInfo info) {
    return info.getService() != null
        && WORK_MANAGER_SERVICE.equals(info.getService().getClassName());
  }

  private static WorkTiming.JobNeeds needs(JobInfo info) {
    WorkTiming.JobNeeds needs = new WorkTiming.JobNeeds();
    needs.minLatencyMs = info.getMinLatencyMillis();
    needs.deadlineMs = info.getMaxExecutionDelayMillis();
    int network = info.getNetworkType();
    needs.network = network != JobInfo.NETWORK_TYPE_NONE;
    needs.unmetered = network == JobInfo.NETWORK_TYPE_UNMETERED;
    needs.cellular = network == JobInfo.NETWORK_TYPE_CELLULAR;
    needs.charging = info.isRequireCharging();
    needs.idle = info.isRequireDeviceIdle();
    needs.periodic = info.isPeriodic();
    needs.intervalMs = info.getIntervalMillis();
    return needs;
  }

  private WorkTiming.DeviceState device() {
    WorkTiming.DeviceState device = new WorkTiming.DeviceState();
    ConnectivityManager connectivity = app.getSystemService(ConnectivityManager.class);
    device.online = connectivity.getActiveNetwork() != null;
    device.metered = connectivity.isActiveNetworkMetered();
    android.net.NetworkCapabilities capabilities =
        connectivity.getNetworkCapabilities(connectivity.getActiveNetwork());
    device.cellular =
        capabilities != null
            && capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR);
    device.charging = app.getSystemService(BatteryManager.class).isCharging();
    device.idle = app.getSystemService(PowerManager.class).isDeviceIdleMode();
    return device;
  }

  /** Starts [info]'s job through its service's {@code JobServiceEngine}. */
  private JSONObject start(JobInfo info, JobScheduler owner, String why) {
    ComponentName component = info.getService();
    if (running.contains(info.getId())) {
      // A device runs one instance of a job at a time.
      return new Protocol.Json()
          .put("state", "running")
          .put("jobId", info.getId())
          .put("service", component.getClassName())
          .object();
    }
    running.add(info.getId());
    if (powerIdle != null && "due".equals(why)) {
      powerIdle.recordJobStarted(SystemClock.elapsedRealtime());
    }
    Protocol.Json event =
        new Protocol.Json()
            .put("state", "started")
            .put("why", why)
            .put("jobId", info.getId())
            .put("service", component.getClassName());
    if (!info.isPeriodic()) owner.cancel(info.getId());
    try {
      Service service = Navigator.serviceFor(component);
      if (!(service instanceof JobService)) {
        throw new IllegalStateException(component.getClassName() + " is not a JobService");
      }
      // JobService.onBind creates its engine; startJob through it reaches onStartJob on the main
      // thread, and the engine reports back to the callback below.
      IBinder engine = service.onBind(new Intent().setComponent(component));
      Object parameters = parameters(info, new Callback(info, owner));
      Class<?> stub = Class.forName("android.app.job.IJobService$Stub");
      Object jobService = stub.getMethod("asInterface", IBinder.class).invoke(null, engine);
      Method startJob = null;
      for (Method method : jobService.getClass().getMethods()) {
        if (method.getName().equals("startJob")) startJob = method;
      }
      if (startJob == null) throw new IllegalStateException("IJobService has no startJob");
      startJob.invoke(jobService, parameters);
    } catch (ReflectiveOperationException | RuntimeException e) {
      Throwable cause = e instanceof java.lang.reflect.InvocationTargetException ? e.getCause() : e;
      running.remove(info.getId());
      event.put("state", "failed").put("error", String.valueOf(cause));
    }
    JSONObject started = event.object();
    protocol.event("job", started);
    return started;
  }

  /**
   * A {@code JobParameters} for [info], built through its hidden constructor, whose parameters
   * differ by API level: they are filled by type, the first {@code int} being the job id.
   */
  private static Object parameters(JobInfo info, IBinder callback)
      throws ReflectiveOperationException {
    Class<?> type = android.app.job.JobParameters.class;
    Constructor<?> constructor = null;
    for (Constructor<?> candidate : type.getDeclaredConstructors()) {
      Class<?>[] types = candidate.getParameterTypes();
      if (types.length > 0 && types[0] == IBinder.class) constructor = candidate;
    }
    if (constructor == null) throw new IllegalStateException("no JobParameters constructor");
    Class<?>[] types = constructor.getParameterTypes();
    Object[] args = new Object[types.length];
    boolean idGiven = false;
    for (int i = 0; i < types.length; i++) {
      Class<?> t = types[i];
      if (t == IBinder.class) args[i] = callback;
      else if (t == int.class) {
        args[i] = idGiven ? 0 : info.getId();
        idGiven = true;
      } else if (t == boolean.class) args[i] = false;
      else if (t == long.class) args[i] = 0L;
      else if (t == android.os.PersistableBundle.class) args[i] = info.getExtras();
      else if (t == android.os.Bundle.class) args[i] = info.getTransientExtras();
      else if (t == android.content.ClipData.class) args[i] = info.getClipData();
      else args[i] = null;
    }
    constructor.setAccessible(true);
    return constructor.newInstance(args);
  }

  /**
   * The system's end of {@code IJobCallback}: answers every call as the service expects (no work
   * to dequeue) and reports the job finishing, which the engine says through {@code
   * acknowledgeStartMessage} (no work ongoing) or {@code jobFinished}.
   */
  private final class Callback extends Binder {
    private final JobInfo info;
    private final JobScheduler owner;

    Callback(JobInfo info, JobScheduler owner) {
      this.info = info;
      this.owner = owner;
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
      if (code == transaction("acknowledgeStartMessage")) {
        data.setDataPosition(0);
        skipInterface(data);
        data.readInt();
        boolean ongoing = data.readInt() != 0;
        if (!ongoing) finished(false);
      } else if (code == transaction("jobFinished")) {
        data.setDataPosition(0);
        skipInterface(data);
        data.readInt();
        finished(data.readInt() != 0);
      }
      if (reply != null) {
        reply.writeNoException();
        // dequeueWork's null JobWorkItem; completeWork's false.
        reply.writeInt(0);
      }
      return true;
    }

    /**
     * The job ended. A one-off job that asks to be rescheduled is scheduled again, to run once its
     * initial backoff has passed (the backoff does not grow with retries here).
     */
    private void finished(boolean reschedule) {
      if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
        new android.os.Handler(android.os.Looper.getMainLooper())
            .post(() -> finished(reschedule));
        return;
      }
      if (!running.remove(info.getId())) return;
      Long retryInMs = null;
      if (reschedule && !info.isPeriodic()) {
        owner.schedule(info);
        retryInMs = info.getInitialBackoffMillis();
        seen.put(info.getId(), new Seen(info, SystemClock.elapsedRealtime() + retryInMs));
      }
      protocol.event(
          "job",
          new Protocol.Json()
              .put("state", "finished")
              .put("jobId", info.getId())
              .put("service", info.getService().getClassName())
              .put("wantsReschedule", reschedule)
              .put("retryInMs", retryInMs)
              .object());
    }
  }

  private static void skipInterface(Parcel data) {
    try {
      data.enforceInterface("android.app.job.IJobCallback");
    } catch (SecurityException e) {
      // A layout this API level writes differently; the ints that follow are read regardless.
    }
  }

  /** The AIDL transaction code of IJobCallback's [method], or -1 on a level without it. */
  private static int transaction(String method) {
    try {
      java.lang.reflect.Field field =
          Class.forName("android.app.job.IJobCallback$Stub")
              .getDeclaredField("TRANSACTION_" + method);
      field.setAccessible(true);
      return field.getInt(null);
    } catch (ReflectiveOperationException e) {
      return -1;
    }
  }

  /** The {@code jobs} command. */
  JSONObject command(JSONObject c) throws JSONException {
    if (c.has("run")) {
      int id = c.getInt("run");
      for (Map.Entry<JobInfo, JobScheduler> e : pending().entrySet()) {
        if (e.getKey().getId() != id) continue;
        if (isWorkManagers(e.getKey())) {
          throw new IllegalArgumentException(
              "job " + id + " is WorkManager's: WorkManager runs that work in-process already,"
                  + " and starting its job too would run it twice");
        }
        return start(e.getKey(), e.getValue(), "command");
      }
      throw new IllegalArgumentException("no job " + id + " is scheduled");
    }
    long now = SystemClock.elapsedRealtime();
    WorkTiming.DeviceState device = device();
    JSONArray list = new JSONArray();
    for (JobInfo info : pending().keySet()) {
      Seen record = seen.get(info.getId());
      long at = record == null ? now : record.at;
      WorkTiming.JobNeeds needs = needs(info);
      String waiting;
      if (isWorkManagers(info)) {
        String deferred = powerIdle == null ? null : powerIdle.jobDeferredReason(now);
        waiting = deferred != null ? deferred : "WorkManager runs it in-process";
      } else {
        String deferred = powerIdle == null ? null : powerIdle.jobDeferredReason(now);
        waiting = deferred != null ? deferred : WorkTiming.waitingFor(needs, device, at, now);
      }
      list.put(
          new Protocol.Json()
              .put("jobId", info.getId())
              .put("service", info.getService().getClassName())
              .put("periodic", needs.periodic)
              .put("intervalMs", needs.periodic ? needs.intervalMs : null)
              .put("minLatencyMs", needs.minLatencyMs)
              .put("deadlineMs", needs.deadlineMs > 0 ? needs.deadlineMs : null)
              .put("network", needs.network)
              .put("charging", needs.charging)
              .put("idle", needs.idle)
              .put("scheduledMsAgo", now - at)
              .put("waitingFor", waiting)
              .object());
    }
    return new Protocol.Json().put("jobs", list).object();
  }
}
