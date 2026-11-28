package com.google.wear.services.ambient;

import android.app.Activity;
import android.content.ComponentName;

/**
 * What an {@link AmbientManager} controller is for: one activity, or one watch face, and its
 * listeners.
 */
public final class AmbientOptions {

  final Activity activity;
  final AmbientComponentState.ActivityStateRegistry registry;
  /** A watch face's: its service, and its visibility. Null for an activity's. */
  final ComponentName watchFace;
  final AmbientComponentState.WatchFaceStateRegistry watchFaceRegistry;
  final AmbientManager.AmbientComponentListener listener;
  final AmbientManager.AmbientTransitionListener transitions;

  private AmbientOptions(
      Activity activity,
      AmbientComponentState.ActivityStateRegistry registry,
      AmbientManager.AmbientComponentListener listener,
      AmbientManager.AmbientTransitionListener transitions) {
    this(activity, registry, null, null, listener, transitions);
  }

  private AmbientOptions(
      Activity activity,
      AmbientComponentState.ActivityStateRegistry registry,
      ComponentName watchFace,
      AmbientComponentState.WatchFaceStateRegistry watchFaceRegistry,
      AmbientManager.AmbientComponentListener listener,
      AmbientManager.AmbientTransitionListener transitions) {
    this.activity = activity;
    this.registry = registry;
    this.watchFace = watchFace;
    this.watchFaceRegistry = watchFaceRegistry;
    this.listener = listener;
    this.transitions = transitions;
  }

  /** A watch face's controller, as Google's Declarative Watch Face runtime asks for one. */
  public static AmbientOptions makeWatchFaceOptions(
      ComponentName watchFace,
      AmbientComponentState.WatchFaceStateRegistry registry,
      AmbientManager.AmbientComponentListener listener,
      AmbientManager.AmbientTransitionListener transitions) {
    return new AmbientOptions(null, null, watchFace, registry, listener, transitions);
  }

  public static AmbientOptions makeActivityOptions(
      Activity activity,
      AmbientComponentState.ActivityStateRegistry registry,
      AmbientManager.AmbientComponentListener listener,
      AmbientManager.AmbientTransitionListener transitions) {
    return new AmbientOptions(activity, registry, listener, transitions);
  }
}
