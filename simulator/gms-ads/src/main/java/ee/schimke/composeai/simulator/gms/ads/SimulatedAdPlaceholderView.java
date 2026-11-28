package ee.schimke.composeai.simulator.gms.ads;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * Lightweight Canvas-rendered banner placeholder attached inside a shadowed {@code BaseAdView} /
 * {@code AdView} so layout, inset, and screenshot tests see a realistic ad slot of the requested
 * {@code AdSize} without contacting any ad network.
 */
final class SimulatedAdPlaceholderView extends View {

  private final Paint bgPaint = new Paint();
  private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint badgeBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

  private int widthDp = 320;
  private int heightDp = 50;
  private int desiredWidthPx = 320;
  private int desiredHeightPx = 50;
  private String adUnitId;

  SimulatedAdPlaceholderView(Context context) {
    super(context);
    bgPaint.setColor(0xFFF1F5F9);
    borderPaint.setColor(0xFF94A3B8);
    borderPaint.setStyle(Paint.Style.STROKE);
    borderPaint.setStrokeWidth(2f);
    borderPaint.setPathEffect(new DashPathEffect(new float[] {8f, 6f}, 0f));
    badgeBgPaint.setColor(0xFF334155);
    badgeTextPaint.setColor(Color.WHITE);
    badgeTextPaint.setTextSize(18f);
    badgeTextPaint.setFakeBoldText(true);
    labelPaint.setColor(0xFF334155);
    labelPaint.setTextSize(20f);
  }

  void configure(int widthDp, int heightDp, int widthPx, int heightPx, String adUnitId) {
    this.widthDp = widthDp;
    this.heightDp = heightDp;
    this.desiredWidthPx = widthPx;
    this.desiredHeightPx = heightPx;
    this.adUnitId = adUnitId;
    setContentDescription("Simulated Ad " + widthDp + "x" + heightDp);
    requestLayout();
    invalidate();
  }

  int widthDp() {
    return widthDp;
  }

  int heightDp() {
    return heightDp;
  }

  @Override
  protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
    int measuredW = resolveSize(Math.max(0, desiredWidthPx), widthMeasureSpec);
    int measuredH = resolveSize(Math.max(0, desiredHeightPx), heightMeasureSpec);
    setMeasuredDimension(measuredW, measuredH);
  }

  @Override
  protected void onDraw(Canvas canvas) {
    super.onDraw(canvas);
    int w = getWidth();
    int h = getHeight();
    if (w <= 0 || h <= 0) return;

    canvas.drawRect(0, 0, w, h, bgPaint);
    canvas.drawRect(1f, 1f, w - 1f, h - 1f, borderPaint);

    // "AD" badge in top-left corner.
    float badgeH = Math.min(26f, Math.max(16f, h * 0.45f));
    badgeTextPaint.setTextSize(badgeH * 0.65f);
    float adTextW = badgeTextPaint.measureText("AD");
    RectF badgeRect = new RectF(6f, 6f, 6f + adTextW + 12f, 6f + badgeH);
    canvas.drawRoundRect(badgeRect, 4f, 4f, badgeBgPaint);
    Paint.FontMetrics bfm = badgeTextPaint.getFontMetrics();
    float badgeBaseline = badgeRect.centerY() - (bfm.ascent + bfm.descent) / 2f;
    canvas.drawText("AD", badgeRect.left + 6f, badgeBaseline, badgeTextPaint);

    // Centered size label (e.g., "Ad · 320x50").
    String label = "Ad · " + widthDp + "x" + heightDp;
    if (adUnitId != null && !adUnitId.isEmpty() && h >= 120) {
      label = label + " (" + adUnitId + ")";
    }
    labelPaint.setTextSize(Math.min(22f, Math.max(12f, h * 0.32f)));
    float lw = labelPaint.measureText(label);
    Paint.FontMetrics lfm = labelPaint.getFontMetrics();
    float baseline = h / 2f - (lfm.ascent + lfm.descent) / 2f;
    canvas.drawText(label, Math.max(badgeRect.right + 8f, (w - lw) / 2f), baseline, labelPaint);
  }
}
