package ee.schimke.composeai.simulator.shadows;

import android.content.res.TypedArray;
import ee.schimke.composeai.simulator.Pseudolocales;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Applies on-the-fly pseudolocales ({@code en-XA}, {@code ar-XB}) to {@code @string/...} attributes
 * read from XML layouts via {@link TypedArray#getText(int)} and {@link TypedArray#getString(int)}.
 */
@Implements(TypedArray.class)
public class SimulatorShadowTypedArray {

  @RealObject private TypedArray realTypedArray;

  @Implementation
  protected CharSequence getText(int index) {
    CharSequence value =
        Shadow.directlyOn(
            realTypedArray, TypedArray.class, "getText", ClassParameter.from(int.class, index));
    if (value == null) return null;
    Pseudolocales.Mode mode = Pseudolocales.mode(realTypedArray.getResources());
    if (mode == Pseudolocales.Mode.NONE) return value;
    int resId = realTypedArray.getResourceId(index, 0);
    if (!Pseudolocales.isAppResource(resId)) return value;
    return Pseudolocales.transform(value, mode);
  }

  @Implementation
  protected String getString(int index) {
    String value =
        Shadow.directlyOn(
            realTypedArray, TypedArray.class, "getString", ClassParameter.from(int.class, index));
    if (value == null) return null;
    Pseudolocales.Mode mode = Pseudolocales.mode(realTypedArray.getResources());
    if (mode == Pseudolocales.Mode.NONE) return value;
    int resId = realTypedArray.getResourceId(index, 0);
    if (!Pseudolocales.isAppResource(resId)) return value;
    return Pseudolocales.transform(value, mode);
  }
}
