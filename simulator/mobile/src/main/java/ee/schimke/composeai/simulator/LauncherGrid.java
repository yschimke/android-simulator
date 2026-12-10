package ee.schimke.composeai.simulator;

/**
 * The home screen's grid on one display, and the cell math widgets are sized by. Kept free of
 * Android types, as {@link DisplayGeometry} is, so it is tested on the plain JVM.
 *
 * <p>The cells follow the preview runtime's launcher grid ({@code runtimes/appwidget}): {@value
 * #CELL_DP}dp cells {@value #GAP_DP}dp apart, so a widget spanning {@code n} cells is {@code 72n +
 * 8(n-1)}dp across and a 4×2 widget is 312×152dp in a preview and on the simulator's home screen
 * alike. As many as fit go between the status area and the drawer handle, centred.
 *
 * <p>A display cutout's safe insets keep the grid clear of it, as a launcher's workspace is laid
 * out inside the window's insets: a side cutout (a notch turned to landscape, a waterfall edge)
 * narrows the room the columns fit in, and one at the top or bottom reaches past the status area or
 * the drawer handle only where it is deeper than they are.
 */
final class LauncherGrid {

  static final int CELL_DP = 72;
  static final int GAP_DP = 8;
  static final int SIDE_DP = 8;
  static final int TOP_DP = 32;
  static final int BOTTOM_DP = 72;

  final int widthDp;
  final int heightDp;
  final float density;
  final int columns;
  final int rows;

  /** The cutout's safe insets, in dp. */
  final int insetLeftDp;

  final int insetTopDp;
  final int insetRightDp;
  final int insetBottomDp;

  LauncherGrid(int widthDp, int heightDp, float density) {
    this(widthDp, heightDp, density, 0, 0, 0, 0);
  }

  LauncherGrid(
      int widthDp,
      int heightDp,
      float density,
      int insetLeftDp,
      int insetTopDp,
      int insetRightDp,
      int insetBottomDp) {
    this.widthDp = widthDp;
    this.heightDp = heightDp;
    this.density = density;
    this.insetLeftDp = Math.max(0, insetLeftDp);
    this.insetTopDp = Math.max(0, insetTopDp);
    this.insetRightDp = Math.max(0, insetRightDp);
    this.insetBottomDp = Math.max(0, insetBottomDp);
    int step = CELL_DP + GAP_DP;
    columns = Math.max(1, (widthDp() - 2 * SIDE_DP + GAP_DP) / step);
    rows = Math.max(1, (heightDp - topDp() - bottomDp() + GAP_DP) / step);
  }

  /** The width the columns fit in: the display's, less a cutout at either side. */
  private int widthDp() {
    return widthDp - insetLeftDp - insetRightDp;
  }

  /** What the grid keeps clear above it: the status area, or a deeper cutout. */
  private int topDp() {
    return Math.max(TOP_DP, insetTopDp);
  }

  /** What the grid keeps clear below it: the drawer handle, or a deeper cutout. */
  private int bottomDp() {
    return Math.max(BOTTOM_DP, insetBottomDp);
  }

  /**
   * The fewest cells that hold [px] at [density], at least one: a launcher never gives a widget
   * less than its {@code minWidth} or {@code minResizeWidth}, so a 250dp minimum takes four 72dp
   * cells (312dp), not three (232dp). The preview runtime rounds to the nearest instead, which only
   * matters for a size between two spans.
   */
  static int cellsAtLeast(int px, float density) {
    if (px <= 0) return 1;
    return Math.max(1, (int) Math.ceil(steps(px, density) - 1e-3));
  }

  /** The most cells that fit in [px] at [density], at least one: a {@code maxResize*} limit. */
  static int cellsAtMost(int px, float density) {
    if (px <= 0) return 1;
    return Math.max(1, (int) Math.floor(steps(px, density) + 1e-3));
  }

  /** [px] in cell steps: {@code (dp + gap) / (cell + gap)}, so {@code n} cells are exactly n. */
  private static float steps(int px, float density) {
    return (px / density + GAP_DP) / (float) (CELL_DP + GAP_DP);
  }

  /** The dp a span of [cells] covers. */
  static int sizeDp(int cells) {
    return CELL_DP * cells + GAP_DP * (cells - 1);
  }

  int px(float dp) {
    return Math.round(dp * density);
  }

  /** The left edge of the grid, centred between the display's edges or a cutout at either. */
  int left() {
    return px(insetLeftDp + (widthDp() - sizeDp(columns)) / 2f);
  }

  /** The top edge of the grid, centred between the status area and the drawer handle. */
  int top() {
    int free = heightDp - topDp() - bottomDp() - sizeDp(rows);
    return px(topDp() + Math.max(0, free) / 2f);
  }

  /**
   * Where a [spanX]×[spanY] item at [cellX],[cellY] sits, in pixels: {left, top, right, bottom}.
   */
  int[] rect(int cellX, int cellY, int spanX, int spanY) {
    int step = CELL_DP + GAP_DP;
    int l = left() + px(cellX * step);
    int t = top() + px(cellY * step);
    return new int[] {l, t, l + px(sizeDp(spanX)), t + px(sizeDp(spanY))};
  }

  boolean same(LauncherGrid other) {
    return other != null
        && other.widthDp == widthDp
        && other.heightDp == heightDp
        && other.density == density
        && other.insetLeftDp == insetLeftDp
        && other.insetTopDp == insetTopDp
        && other.insetRightDp == insetRightDp
        && other.insetBottomDp == insetBottomDp;
  }

  @Override
  public String toString() {
    return columns + "×" + rows;
  }
}
