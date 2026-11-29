package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;

/** For gms-utilities' tests: {@link PlayServicesData}'s startup restore, as a snapshot drives it. */
public final class PlayServicesDataAccess {

  /** Reads [dir]'s {@code play-services.json}, as a simulator started from a snapshot does. */
  public static void restoreFrom(File dir) throws IOException {
    PlayServicesData.restoreFrom(dir);
  }

  public static void reset() {
    PlayServicesData.reset();
  }

  private PlayServicesDataAccess() {}
}
