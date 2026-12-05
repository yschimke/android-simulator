package ee.schimke.composeai.simulator.shadows;

import android.content.AsyncQueryHandler;
import org.robolectric.annotation.Implements;

/**
 * {@code AsyncQueryHandler} as on a device: its worker thread runs each operation and the result
 * comes back later, on the handler's looper.
 *
 * <p>Robolectric's shadow runs the operation and calls {@code onQueryComplete} inside {@code
 * startQuery}, before the caller's next statement. Etar's event editor starts its calendars query
 * in {@code onCreateView} and builds the model the result is for after it: the result arrived
 * first, and the editor failed to open. This shadow implements nothing, so the platform's own
 * code runs.
 */
@Implements(AsyncQueryHandler.class)
public class SimulatorShadowAsyncQueryHandler {}
