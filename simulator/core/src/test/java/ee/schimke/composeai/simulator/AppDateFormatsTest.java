package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import org.junit.Test;
import org.objectweb.asm.Opcodes;

/** {@link AppDateFormats}: ART's pattern letters, written as the JDK's. */
public class AppDateFormatsTest {

  @Test
  public void theStandAloneDayOfWeekIsTheDayOfWeek() {
    assertEquals("EEEE", AppDateFormats.pattern("cccc"));
    assertEquals("EEE, d LLL", AppDateFormats.pattern("ccc, d LLL"));
  }

  @Test
  public void quotedTextIsLeftAsWritten() {
    assertEquals("'cccc' EEE", AppDateFormats.pattern("'cccc' ccc"));
    assertEquals("'o''clock' EEE", AppDateFormats.pattern("'o''clock' ccc"));
    assertEquals("h'' EEE", AppDateFormats.pattern("h'' ccc"));
  }

  @Test
  public void aPatternWithoutArtLettersIsTheSameString() {
    String pattern = "yyyy-MM-dd";
    assertEquals(pattern, AppDateFormats.pattern(pattern));
    assertNull(AppDateFormats.pattern(null));
  }

  @Test
  public void theJdkFormatsWhatDesugaringAsksFor() {
    // DesugarDateTimeTextProviderHelper's day names: cccc and ccc, in UTC.
    SimpleDateFormat full = new SimpleDateFormat(AppDateFormats.pattern("cccc"), Locale.US);
    SimpleDateFormat shortName = new SimpleDateFormat(AppDateFormats.pattern("ccc"), Locale.US);
    full.setTimeZone(TimeZone.getTimeZone("UTC"));
    shortName.setTimeZone(TimeZone.getTimeZone("UTC"));
    assertEquals("Thursday", full.format(new Date(0)));
    assertEquals("Thu", shortName.format(new Date(0)));
  }

  @Test
  public void theConverterRewritesPatternsWhereverTheyAreSet() {
    String sdf = "java/text/SimpleDateFormat";
    assertEquals(
        0,
        ApkClassConverter.datePatternDepth(
            Opcodes.INVOKESPECIAL, sdf, "<init>", "(Ljava/lang/String;)V"));
    assertEquals(
        1,
        ApkClassConverter.datePatternDepth(
            Opcodes.INVOKESPECIAL, sdf, "<init>", "(Ljava/lang/String;Ljava/util/Locale;)V"));
    assertEquals(
        1,
        ApkClassConverter.datePatternDepth(
            Opcodes.INVOKESPECIAL,
            sdf,
            "<init>",
            "(Ljava/lang/String;Ljava/text/DateFormatSymbols;)V"));
    assertEquals(
        0,
        ApkClassConverter.datePatternDepth(
            Opcodes.INVOKEVIRTUAL, sdf, "applyPattern", "(Ljava/lang/String;)V"));
    assertEquals(
        -1, ApkClassConverter.datePatternDepth(Opcodes.INVOKESPECIAL, sdf, "<init>", "()V"));
    assertEquals(
        -1,
        ApkClassConverter.datePatternDepth(
            Opcodes.INVOKEVIRTUAL, sdf, "applyLocalizedPattern", "(Ljava/lang/String;)V"));
    assertEquals(
        -1,
        ApkClassConverter.datePatternDepth(
            Opcodes.INVOKEVIRTUAL, sdf, "format", "(Ljava/util/Date;)Ljava/lang/String;"));
  }
}
