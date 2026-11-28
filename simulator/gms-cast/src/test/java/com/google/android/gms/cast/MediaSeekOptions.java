package com.google.android.gms.cast;

/** Minimal SDK mirror of {@code com.google.android.gms.cast.MediaSeekOptions} for unit tests. */
public class MediaSeekOptions {

  public static final int RESUME_STATE_UNCHANGED = 0;
  public static final int RESUME_STATE_PLAY = 1;
  public static final int RESUME_STATE_PAUSE = 2;

  private final long position;
  private final int resumeState;

  public MediaSeekOptions(long position, int resumeState) {
    this.position = position;
    this.resumeState = resumeState;
  }

  public long getPosition() {
    return position;
  }

  public int getResumeState() {
    return resumeState;
  }
}
