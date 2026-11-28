package com.google.android.gms.cast.framework.media;

import com.google.android.gms.common.api.Result;

/**
 * Minimal SDK mirror of {@code com.google.android.gms.cast.framework.media.RemoteMediaClient} for
 * unit tests.
 */
public class RemoteMediaClient {

  private RemoteMediaClient() {}

  public interface MediaChannelResult extends Result {}

  public abstract static class Callback {
    public void onStatusUpdated() {}

    public void onMetadataUpdated() {}

    public void onQueueStatusUpdated() {}

    public void onPreloadStatusUpdated() {}

    public void onSendingRemoteMediaRequest() {}

    public void onAdBreakStatusUpdated() {}
  }

  public interface ProgressListener {
    void onProgressUpdated(long progressMs, long durationMs);
  }
}
