package com.google.android.gms.cast;

/**
 * Minimal SDK mirror of {@code com.google.android.gms.cast.MediaLoadRequestData} for unit tests.
 */
public class MediaLoadRequestData {

  private final MediaInfo mediaInfo;
  private final Boolean autoplay;
  private final long currentTime;

  public MediaLoadRequestData(MediaInfo mediaInfo, Boolean autoplay, long currentTime) {
    this.mediaInfo = mediaInfo;
    this.autoplay = autoplay;
    this.currentTime = currentTime;
  }

  public MediaInfo getMediaInfo() {
    return mediaInfo;
  }

  public Boolean getAutoplay() {
    return autoplay;
  }

  public long getCurrentTime() {
    return currentTime;
  }
}
