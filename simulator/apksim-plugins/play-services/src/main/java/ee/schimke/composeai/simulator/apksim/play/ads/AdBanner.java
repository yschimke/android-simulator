package ee.schimke.composeai.simulator.apksim.play.ads;

import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.TextView;

/** A test banner, as large as the app asked for, with nothing on it until it is loaded. */
final class AdBanner extends TextView implements Ads.Clickable {
  private final String unit;
  private AdSizes size;

  AdBanner(Context context, String unit, AdSizes size) {
    super(context);
    this.unit = unit;
    this.size = size;
    setGravity(Gravity.CENTER);
    setTextSize(12);
    setTextColor(Color.DKGRAY);
    setMaxLines(2);
  }

  void size(AdSizes to) {
    size = to;
    requestLayout();
  }

  void loaded(Runnable clicked) {
    setText("Test ad\n" + unit);
    setBackgroundColor(0xFFE0E0E0);
    setOnClickListener(v -> clicked.run());
    Ads.shown(this);
  }

  @Override
  public boolean click() {
    return isShown() && performClick();
  }

  @Override
  protected void onMeasure(int width, int height) {
    super.onMeasure(MeasureSpec.makeMeasureSpec(size.widthPixels, MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(size.heightPixels, MeasureSpec.EXACTLY));
  }
}
