package ee.schimke.composeai.simulator.shadows;

import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CaptureRequest;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.VirtualCamera;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowCameraCaptureSessionImpl;

/**
 * A capture session whose requests are filled by the simulator's cameras ({@link VirtualCamera}):
 * a repeating request (or each of a repeating burst's in turn) at 15 frames a second until it
 * stops, is replaced or the session closes, its sequence then reported complete; and a single capture once, each with its capture callbacks. Robolectric's session takes requests and
 * fills none, so a camera app's preview stayed black and its captures never finished.
 */
@Implements(className = "android.hardware.camera2.impl.CameraCaptureSessionImpl", isInAndroidSdk = false)
public class SimulatorShadowCameraCaptureSessionImpl extends ShadowCameraCaptureSessionImpl {

  private static final AtomicInteger SEQUENCES = new AtomicInteger(1);

  @RealObject private CameraCaptureSession session;

  private VirtualCamera.Repeating repeating;

  @Implementation
  @Override
  protected int setRepeatingRequest(
      CaptureRequest request, CameraCaptureSession.CaptureCallback callback, Handler handler) {
    return repeat(List.of(request), callback, executor(handler));
  }

  @Implementation
  @Override
  protected int setSingleRepeatingRequest(
      CaptureRequest request, Executor executor, CameraCaptureSession.CaptureCallback callback) {
    return repeat(List.of(request), callback, executor);
  }

  @Implementation
  protected int setRepeatingBurst(
      List<CaptureRequest> requests, CameraCaptureSession.CaptureCallback callback, Handler handler) {
    return repeat(requests, callback, executor(handler));
  }

  @Implementation
  protected int setRepeatingBurstRequests(
      List<CaptureRequest> requests, Executor executor, CameraCaptureSession.CaptureCallback callback) {
    return repeat(requests, callback, executor);
  }

  @Implementation
  @Override
  protected int capture(
      CaptureRequest request, CameraCaptureSession.CaptureCallback callback, Handler handler) {
    return once(request, callback, executor(handler));
  }

  @Implementation
  @Override
  protected int captureSingleRequest(
      CaptureRequest request, Executor executor, CameraCaptureSession.CaptureCallback callback) {
    return once(request, callback, executor);
  }

  @Implementation
  protected int captureBurst(
      List<CaptureRequest> requests, CameraCaptureSession.CaptureCallback callback, Handler handler) {
    return burst(requests, callback, executor(handler));
  }

  @Implementation
  protected int captureBurstRequests(
      List<CaptureRequest> requests, Executor executor, CameraCaptureSession.CaptureCallback callback) {
    return burst(requests, callback, executor);
  }

  @Implementation
  protected void stopRepeating() {
    stop();
  }

  @Implementation
  protected void abortCaptures() {
    stop();
  }

  @Implementation
  @Override
  protected void close() {
    stop();
    super.close();
  }

  private synchronized int repeat(
      List<CaptureRequest> requests, CameraCaptureSession.CaptureCallback callback, Executor executor) {
    stop();
    int sequence = SEQUENCES.getAndIncrement();
    repeating = new VirtualCamera.Repeating(session, requests, callback, executor, sequence);
    repeating.start();
    return sequence;
  }

  private int once(
      CaptureRequest request, CameraCaptureSession.CaptureCallback callback, Executor executor) {
    int sequence = SEQUENCES.getAndIncrement();
    new Handler(Looper.getMainLooper())
        .post(() -> VirtualCamera.fill(session, request, callback, executor, sequence, true));
    return sequence;
  }

  private int burst(
      List<CaptureRequest> requests,
      CameraCaptureSession.CaptureCallback callback,
      Executor executor) {
    int sequence = SEQUENCES.getAndIncrement();
    Handler main = new Handler(Looper.getMainLooper());
    for (int i = 0; i < requests.size(); i++) {
      CaptureRequest request = requests.get(i);
      boolean last = i == requests.size() - 1;
      main.post(() -> VirtualCamera.fill(session, request, callback, executor, sequence, last));
    }
    return sequence;
  }

  private synchronized void stop() {
    if (repeating != null) {
      repeating.stop();
      repeating = null;
    }
  }

  private static Executor executor(Handler handler) {
    if (handler != null) return handler::post;
    Looper looper = Looper.myLooper();
    Handler current = new Handler(looper != null ? looper : Looper.getMainLooper());
    return current::post;
  }
}
