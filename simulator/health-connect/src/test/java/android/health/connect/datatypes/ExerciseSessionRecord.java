package android.health.connect.datatypes;

import java.time.Instant;

/** Test mirror of platform {@code ExerciseSessionRecord}. */
public final class ExerciseSessionRecord extends Record {
  private final Instant startTime;
  private final Instant endTime;
  private final int exerciseType;
  private final CharSequence title;
  private final CharSequence notes;

  ExerciseSessionRecord(
      Metadata metadata,
      Instant startTime,
      Instant endTime,
      int exerciseType,
      CharSequence title,
      CharSequence notes) {
    super(metadata);
    this.startTime = startTime;
    this.endTime = endTime;
    this.exerciseType = exerciseType;
    this.title = title;
    this.notes = notes;
  }

  public Instant getStartTime() {
    return startTime;
  }

  public Instant getEndTime() {
    return endTime;
  }

  public int getExerciseType() {
    return exerciseType;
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
    private final int exerciseType;
    private CharSequence title;
    private CharSequence notes;

    public Builder(Metadata metadata, Instant startTime, Instant endTime, int exerciseType) {
      this.metadata = metadata;
      this.startTime = startTime;
      this.endTime = endTime;
      this.exerciseType = exerciseType;
    }

    public Builder setTitle(CharSequence title) {
      this.title = title;
      return this;
    }

    public Builder setNotes(CharSequence notes) {
      this.notes = notes;
      return this;
    }

    public ExerciseSessionRecord build() {
      return new ExerciseSessionRecord(metadata, startTime, endTime, exerciseType, title, notes);
    }
  }
}
