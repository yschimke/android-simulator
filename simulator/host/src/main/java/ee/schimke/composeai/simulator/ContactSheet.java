package ee.schimke.composeai.simulator;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.util.List;

/**
 * A grid of a capture's frames, each scaled to a thumbnail with its number and time under it, so
 * the frames read as one image. The labels are drawn with a small pixel font of the simulator's
 * own, so the sheet is the same on every host whatever fonts it has.
 */
final class ContactSheet {

  /** One cell: the frame's thumbnail, its label, and the colour of its border (null for none). */
  record Cell(BufferedImage thumbnail, String label, Color border) {}

  static final int PAD = 4;
  static final int SCALE = 2;
  static final int LABEL_HEIGHT = 7 * SCALE + 2 * PAD;

  private ContactSheet() {}

  /** {@code image} scaled to {@code width} across, its aspect kept. */
  static BufferedImage thumbnail(BufferedImage image, int width) {
    int w = Math.max(1, Math.min(width, image.getWidth()));
    int h = Math.max(1, (int) Math.round(image.getHeight() * (w / (double) image.getWidth())));
    BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = out.createGraphics();
    try {
      g.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
      g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
      g.drawImage(image, 0, 0, w, h, null);
    } finally {
      g.dispose();
    }
    return out;
  }

  /** The cells in rows of {@code columns}, left to right. */
  static BufferedImage render(List<Cell> cells, int columns) {
    if (cells.isEmpty()) throw new IllegalArgumentException("no frames");
    int cols = Math.max(1, Math.min(columns, cells.size()));
    int rows = (cells.size() + cols - 1) / cols;
    int cellW = 0;
    int cellH = 0;
    for (Cell c : cells) {
      cellW = Math.max(cellW, c.thumbnail().getWidth());
      cellH = Math.max(cellH, c.thumbnail().getHeight());
    }
    int stepX = cellW + 2 * PAD;
    int stepY = cellH + 2 * PAD + LABEL_HEIGHT;
    BufferedImage sheet =
        new BufferedImage(cols * stepX + PAD, rows * stepY + PAD, BufferedImage.TYPE_INT_RGB);
    Graphics2D g = sheet.createGraphics();
    try {
      g.setColor(new Color(0x20, 0x20, 0x20));
      g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
      for (int i = 0; i < cells.size(); i++) {
        Cell c = cells.get(i);
        int x = PAD + (i % cols) * stepX + PAD;
        int y = PAD + (i / cols) * stepY + PAD;
        if (c.border() != null) {
          g.setColor(c.border());
          g.fillRect(
              x - PAD + 1, y - PAD + 1, c.thumbnail().getWidth() + 2 * PAD - 2,
              c.thumbnail().getHeight() + 2 * PAD - 2);
        }
        g.drawImage(c.thumbnail(), x, y, null);
        text(sheet, c.label(), x, y + c.thumbnail().getHeight() + PAD + 1, 0xFFFFFF);
      }
    } finally {
      g.dispose();
    }
    return sheet;
  }

  /**
   * 5×7 glyphs, a row of five bits per line, for the characters a label uses; any other character
   * is drawn as a space.
   */
  private static final String GLYPHS = "0123456789#+-.:ms ";

  private static final int[][] FONT = {
    {0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E}, // 0
    {0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E}, // 1
    {0x0E, 0x11, 0x01, 0x02, 0x04, 0x08, 0x1F}, // 2
    {0x1F, 0x02, 0x04, 0x02, 0x01, 0x11, 0x0E}, // 3
    {0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02}, // 4
    {0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E}, // 5
    {0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E}, // 6
    {0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08}, // 7
    {0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E}, // 8
    {0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C}, // 9
    {0x0A, 0x0A, 0x1F, 0x0A, 0x1F, 0x0A, 0x0A}, // #
    {0x00, 0x04, 0x04, 0x1F, 0x04, 0x04, 0x00}, // +
    {0x00, 0x00, 0x00, 0x1F, 0x00, 0x00, 0x00}, // -
    {0x00, 0x00, 0x00, 0x00, 0x00, 0x0C, 0x0C}, // .
    {0x00, 0x0C, 0x0C, 0x00, 0x0C, 0x0C, 0x00}, // :
    {0x00, 0x00, 0x1A, 0x15, 0x15, 0x11, 0x11}, // m
    {0x00, 0x00, 0x0E, 0x10, 0x0E, 0x01, 0x1E}, // s
    {0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00}, // space
  };

  /** Draws {@code text} at ({@code x}, {@code y}), its top left, {@link #SCALE} times the font. */
  static void text(BufferedImage image, String text, int x, int y, int rgb) {
    int cx = x;
    for (int i = 0; i < text.length(); i++) {
      int glyph = GLYPHS.indexOf(text.charAt(i));
      int[] rows = FONT[glyph < 0 ? GLYPHS.length() - 1 : glyph];
      for (int row = 0; row < 7; row++) {
        for (int col = 0; col < 5; col++) {
          if ((rows[row] & (0x10 >> col)) == 0) continue;
          for (int dy = 0; dy < SCALE; dy++) {
            for (int dx = 0; dx < SCALE; dx++) {
              int px = cx + col * SCALE + dx;
              int py = y + row * SCALE + dy;
              if (px >= 0 && py >= 0 && px < image.getWidth() && py < image.getHeight()) {
                image.setRGB(px, py, rgb);
              }
            }
          }
        }
      }
      cx += 6 * SCALE;
    }
  }
}
