package android.health.connect.datatypes;

import java.time.Instant;

/** Test mirror of platform {@code SleepSessionRecord}. */
public final class SleepSessionRecord extends Record {
  private final Instant startTime;
  private final Instant endTime;
  private final CharSequence title;
  private final CharSequence notes;

  SleepSessionRecord(
      Metadata metadata, Instant startTime, Instant endTime, CharSequence title, CharSequence notes) {
    super(metadata);
    this.startTime = startTime;
    this.endTime = endTime;
    this.title = title;
    this.notes = notes;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public CharSequence getTitle() {
    return title;
  }

  public CharSequence getNotes() {
    return notes;
  }

  public static final class Builder {
    private final Metadata metadata;
    private final Instant startTime;
    private final Instant endTime;
    private CharSequence title;
    private CharSequence notes;

    public Builder(Metadata metadata, Instant startTime, Instant endTime) {
      this.metadata = metadata;
      this.startTime = startTime;
      this.endTime = endTime;
    }

    public Builder setTitle(CharSequence title) {
      this.title = title;
      return this;
    }

    public Builder setNotes(CharSequence notes) {
      this.notes = notes;
      return this;
    }

    public SleepSessionRecord build() {
      return new SleepSessionRecord(metadata, startTime, endTime, title, notes);
    }
  }
}
