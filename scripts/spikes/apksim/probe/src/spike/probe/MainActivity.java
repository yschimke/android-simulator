package spike.probe;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

/** Launches the injected agent (spike.inject.Agent, added later as classes2.dex) if present. */
public class MainActivity extends Activity {
  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    TextView t = new TextView(this);
    t.setText("apksim probe");
    t.setTextSize(28);
    setContentView(t);
    try {
      Class<?> c = Class.forName("spike.inject.Agent");
      c.getMethod("run", android.content.Context.class, android.content.Intent.class)
          .invoke(null, this, getIntent());
      t.setText("apksim probe: agent started");
    } catch (ClassNotFoundException e) {
      Log.i("SPIKE", "no injected agent: " + e);
    } catch (Throwable e) {
      Log.e("SPIKE", "agent failed", e);
    }
  }
}
