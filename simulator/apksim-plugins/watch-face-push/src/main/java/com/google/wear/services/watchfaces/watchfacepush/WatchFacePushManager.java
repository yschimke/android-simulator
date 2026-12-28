package com.google.wear.services.watchfaces.watchfacepush;

import android.content.Context;
import android.os.OutcomeReceiver;
import android.os.ParcelFileDescriptor;
import ee.schimke.composeai.simulator.apksim.facepush.slots.PushedFaces;
import java.util.concurrent.Executor;

/**
 * The Wear SDK's side of Watch Face Push, as {@code androidx.wear.watchfacepush} calls it: the
 * public shape is that of {@code wear-sdk.jar} in the Android SDK's platform 36. What it does is in
 * {@link PushedFaces}.
 */
public final class WatchFacePushManager {
  private final String client;
  private final PushedFaces faces;

  public WatchFacePushManager(Context context, PushedFaces faces) {
    this.client = context.getPackageName();
    this.faces = faces;
  }

  public void listWatchFaceSlots(
      Executor executor, OutcomeReceiver<ListWatchFaceSlotsResponse, ListException> receiver) {
    faces.list(executor, receiver);
  }

  public void addWatchFace(
      ParcelFileDescriptor apk,
      String validationToken,
      Executor executor,
      OutcomeReceiver<WatchFaceSlot, AddException> receiver) {
    faces.add(client, apk, validationToken, executor, receiver);
  }

  public void updateWatchFace(
      String slotId,
      ParcelFileDescriptor apk,
      String validationToken,
      Executor executor,
      OutcomeReceiver<WatchFaceSlot, UpdateException> receiver) {
    faces.update(client, slotId, apk, validationToken, executor, receiver);
  }

  public void removeWatchFace(
      String slotId, Executor executor, OutcomeReceiver<Void, RemoveException> receiver) {
    faces.remove(slotId, executor, receiver);
  }

  public void setWatchFaceAsActive(
      String slotId, Executor executor, OutcomeReceiver<Void, SetActiveException> receiver) {
    faces.setActive(slotId, executor, receiver);
  }

  public void isWatchFaceActive(
      String packageName,
      Executor executor,
      OutcomeReceiver<Boolean, IsActiveException> receiver) {
    faces.isActive(client, packageName, executor, receiver);
  }

  public static class AddException extends RuntimeException {
    public static final int ADD_UNKNOWN_ERROR = 1;
    public static final int ADD_SECURITY_ERROR = 2;
    public static final int ADD_INVALID_PACKAGE_NAME_ERROR = 3;
    public static final int ADD_INVALID_CONTENT_ERROR = 4;
    public static final int ADD_SLOT_LIMIT_REACHED_ERROR = 5;
    public static final int ADD_INVALID_VALIDATION_TOKEN_ERROR = 6;

    private final int errorCode;

    public AddException(int errorCode) {
      super("error " + errorCode);
      this.errorCode = errorCode;
    }

    public AddException(Throwable cause) {
      super(cause);
      this.errorCode = ADD_UNKNOWN_ERROR;
    }

    public int getErrorCode() {
      return errorCode;
    }
  }

  public static class UpdateException extends RuntimeException {
    public static final int UPDATE_UNKNOWN_ERROR = 1;
    public static final int UPDATE_SECURITY_ERROR = 2;
    public static final int UPDATE_INVALID_PACKAGE_NAME_ERROR = 3;
    public static final int UPDATE_INVALID_CONTENT_ERROR = 4;
    public static final int UPDATE_INVALID_SLOT_ID_ERROR = 5;
    public static final int UPDATE_INVALID_VALIDATION_TOKEN_ERROR = 6;

    private final int errorCode;

    public UpdateException(int errorCode) {
      super("error " + errorCode);
      this.errorCode = errorCode;
    }

    public UpdateException(Throwable cause) {
      super(cause);
      this.errorCode = UPDATE_UNKNOWN_ERROR;
    }

    public int getErrorCode() {
      return errorCode;
    }
  }

  public static class RemoveException extends RuntimeException {
    public static final int REMOVE_UNKNOWN_ERROR = 1;
    public static final int REMOVE_INVALID_SLOT_ID_ERROR = 2;

    private final int errorCode;

    public RemoveException(int errorCode) {
      super("error " + errorCode);
      this.errorCode = errorCode;
    }

    public RemoveException(Throwable cause) {
      super(cause);
      this.errorCode = REMOVE_UNKNOWN_ERROR;
    }

    public int getErrorCode() {
      return errorCode;
    }
  }

  public static class ListException extends RuntimeException {
    public static final int LIST_UNKNOWN_ERROR = 1;

    private final int errorCode;

    public ListException(int errorCode) {
      super("error " + errorCode);
      this.errorCode = errorCode;
    }

    public ListException(Throwable cause) {
      super(cause);
      this.errorCode = LIST_UNKNOWN_ERROR;
    }

    public int getErrorCode() {
      return errorCode;
    }
  }

  public static class SetActiveException extends RuntimeException {
    public static final int SET_ACTIVE_UNKNOWN_ERROR = 1;
    public static final int SET_ACTIVE_MAXIMUM_ATTEMPTS_REACHED_ERROR = 2;
    public static final int SET_ACTIVE_INVALID_SLOT_ID_ERROR = 3;

    private final int errorCode;

    public SetActiveException(int errorCode) {
      super("error " + errorCode);
      this.errorCode = errorCode;
    }

    public SetActiveException(Throwable cause) {
      super(cause);
      this.errorCode = SET_ACTIVE_UNKNOWN_ERROR;
    }

    public int getErrorCode() {
      return errorCode;
    }
  }

  public static class IsActiveException extends RuntimeException {
    public static final int IS_ACTIVE_UNKNOWN_ERROR = 1;
    public static final int IS_ACTIVE_FORBIDDEN_ERROR = 2;

    private final int errorCode;

    public IsActiveException(int errorCode) {
      super("error " + errorCode);
      this.errorCode = errorCode;
    }

    public IsActiveException(Throwable cause) {
      super(cause);
      this.errorCode = IS_ACTIVE_UNKNOWN_ERROR;
    }

    public int getErrorCode() {
      return errorCode;
    }
  }
}
