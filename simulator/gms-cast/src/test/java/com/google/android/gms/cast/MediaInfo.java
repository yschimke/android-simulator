package com.google.android.gms.cast;

/** Minimal SDK mirror of {@code com.google.android.gms.cast.MediaInfo} for unit tests. */
public class MediaInfo {

  private final String contentId;
  private final long streamDuration;
  private final MediaMetadata metadata;

  public MediaInfo(String contentId, long streamDuration, MediaMetadata metadata) {
    this.contentId = contentId;
    this.streamDuration = streamDuration;
    this.metadata = metadata;
  }

  public String getContentId() {
    return contentId;
  }

  public long getStreamDuration() {
    return streamDuration;
  }

  public MediaMetadata getMetadata() {
    return metadata;
  }
}
