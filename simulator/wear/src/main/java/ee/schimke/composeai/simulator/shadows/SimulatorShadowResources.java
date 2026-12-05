package ee.schimke.composeai.simulator.shadows;

import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.util.TypedValue;
import ee.schimke.composeai.simulator.Pseudolocales;
import ee.schimke.composeai.simulator.WatchFaceDynamicColors;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowResources;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Serves watch-face-derived {@code android.R.color.system_*} dynamic colors ({@link
 * WatchFaceDynamicColors}) to Wear Tiles, Glance Wear widgets, and Wear Compose apps when dynamic
 * theming from the active watch face is enabled, and applies on-the-fly pseudolocales ({@link
 * Pseudolocales}) when {@code en-XA} or {@code ar-XB} is active.
 */
@Implements(Resources.class)
public class SimulatorShadowResources extends ShadowResources {

  @RealObject private Resources realResources;

  @Implementation
  protected CharSequence getText(int id) throws Resources.NotFoundException {
    CharSequence value =
        Shadow.directlyOn(
            realResources, Resources.class, "getText", ClassParameter.from(int.class, id));
    return maybePseudo(id, value);
  }

  @Implementation
  protected CharSequence getText(int id, CharSequence def) {
    CharSequence value =
        Shadow.directlyOn(
            realResources,
            Resources.class,
            "getText",
            ClassParameter.from(int.class, id),
            ClassParameter.from(CharSequence.class, def));
    return maybePseudo(id, value);
  }

  @Implementation
  protected String getString(int id) throws Resources.NotFoundException {
    String value =
        Shadow.directlyOn(
            realResources, Resources.class, "getString", ClassParameter.from(int.class, id));
    return maybePseudoString(id, value);
  }

  @Implementation
  protected CharSequence getQuantityText(int id, int quantity) throws Resources.NotFoundException {
    CharSequence value =
        Shadow.directlyOn(
            realResources,
            Resources.class,
            "getQuantityText",
            ClassParameter.from(int.class, id),
            ClassParameter.from(int.class, quantity));
    return maybePseudo(id, value);
  }

  @Implementation
  protected String getQuantityString(int id, int quantity) throws Resources.NotFoundException {
    String value =
        Shadow.directlyOn(
            realResources,
            Resources.class,
            "getQuantityString",
            ClassParameter.from(int.class, id),
            ClassParameter.from(int.class, quantity));
    return maybePseudoString(id, value);
  }

  @Implementation
  protected CharSequence[] getTextArray(int id) throws Resources.NotFoundException {
    CharSequence[] values =
        Shadow.directlyOn(
            realResources, Resources.class, "getTextArray", ClassParameter.from(int.class, id));
    if (values == null || !Pseudolocales.isAppResource(id)) return values;
    Pseudolocales.Mode mode = Pseudolocales.mode(realResources);
    if (mode == Pseudolocales.Mode.NONE) return values;
    CharSequence[] out = new CharSequence[values.length];
    for (int i = 0; i < values.length; i++) out[i] = Pseudolocales.transform(values[i], mode);
    return out;
  }

  @Implementation
  protected String[] getStringArray(int id) throws Resources.NotFoundException {
    String[] values =
        Shadow.directlyOn(
            realResources, Resources.class, "getStringArray", ClassParameter.from(int.class, id));
    if (values == null || !Pseudolocales.isAppResource(id)) return values;
    Pseudolocales.Mode mode = Pseudolocales.mode(realResources);
    if (mode == Pseudolocales.Mode.NONE) return values;
    String[] out = new String[values.length];
    for (int i = 0; i < values.length; i++) out[i] = Pseudolocales.transform(values[i], mode);
    return out;
  }

  private CharSequence maybePseudo(int id, CharSequence value) {
    if (value == null || !Pseudolocales.isAppResource(id)) return value;
    Pseudolocales.Mode mode = Pseudolocales.mode(realResources);
    return mode == Pseudolocales.Mode.NONE ? value : Pseudolocales.transform(value, mode);
  }

  private String maybePseudoString(int id, String value) {
    if (value == null || !Pseudolocales.isAppResource(id)) return value;
    Pseudolocales.Mode mode = Pseudolocales.mode(realResources);
    return mode == Pseudolocales.Mode.NONE ? value : Pseudolocales.transform(value, mode);
  }

  @Implementation
  protected int getColor(int id) throws Resources.NotFoundException {
    Integer override = WatchFaceDynamicColors.lookup(id);
    if (override != null) return override.intValue();
    return Shadow.directlyOn(
        realResources, Resources.class, "getColor", ClassParameter.from(int.class, id));
  }

  @Implementation
  protected int getColor(int id, Resources.Theme theme) throws Resources.NotFoundException {
    Integer override = WatchFaceDynamicColors.lookup(id);
    if (override != null) return override.intValue();
    return Shadow.directlyOn(
        realResources,
        Resources.class,
        "getColor",
        ClassParameter.from(int.class, id),
        ClassParameter.from(Resources.Theme.class, theme));
  }

  @Implementation
  protected ColorStateList getColorStateList(int id) throws Resources.NotFoundException {
    Integer override = WatchFaceDynamicColors.lookup(id);
    if (override != null) return ColorStateList.valueOf(override.intValue());
    return Shadow.directlyOn(
        realResources, Resources.class, "getColorStateList", ClassParameter.from(int.class, id));
  }

  @Implementation
  protected ColorStateList getColorStateList(int id, Resources.Theme theme)
      throws Resources.NotFoundException {
    Integer override = WatchFaceDynamicColors.lookup(id);
    if (override != null) return ColorStateList.valueOf(override.intValue());
    return Shadow.directlyOn(
        realResources,
        Resources.class,
        "getColorStateList",
        ClassParameter.from(int.class, id),
        ClassParameter.from(Resources.Theme.class, theme));
  }

  @Implementation
  protected void getValue(int id, TypedValue outValue, boolean resolveRefs)
      throws Resources.NotFoundException {
    Integer override = WatchFaceDynamicColors.lookup(id);
    if (override != null && outValue != null) {
      outValue.resourceId = id;
      outValue.type = TypedValue.TYPE_INT_COLOR_ARGB8;
      outValue.data = override.intValue();
      outValue.changingConfigurations = 0;
      return;
    }
    Shadow.directlyOn(
        realResources,
        Resources.class,
        "getValue",
        ClassParameter.from(int.class, id),
        ClassParameter.from(TypedValue.class, outValue),
        ClassParameter.from(boolean.class, resolveRefs));
  }
}
