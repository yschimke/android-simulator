package androidx.activity.result;

/** Test-only mirror of {@code androidx.activity.result.ActivityResultLauncher}. */
public abstract class ActivityResultLauncher<I> {
  public abstract void launch(I input);
}
