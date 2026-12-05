package ee.schimke.composeai.simulator.shadows;

import android.app.PendingIntent;
import android.telephony.SmsManager;
import ee.schimke.composeai.simulator.SmsMessages;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSmsManager;

/**
 * A text message the app sends is sent: its sent and delivery intents are told so ({@link
 * SmsMessages}), as the network tells a device's. Robolectric's shadow only records the last one,
 * so a messaging app (Fossify Messages) showed every message it sent as still sending.
 *
 * <p>{@code divideMessage} asks the platform's SMS service for the subscription first, which a
 * sandbox has not got ("Sms is not supported"), so it splits the text itself, as a 3GPP network
 * would: 160 GSM characters, or 70 UCS-2, in one part, and 153 or 67 in each of several.
 */
@Implements(SmsManager.class)
public class SimulatorShadowSmsManager extends ShadowSmsManager {

  @Implementation
  @Override
  protected void sendTextMessage(
      String destination,
      String serviceCenter,
      String text,
      PendingIntent sentIntent,
      PendingIntent deliveryIntent) {
    super.sendTextMessage(destination, serviceCenter, text, sentIntent, deliveryIntent);
    SmsMessages.sent(destination, List.of(text), one(sentIntent), one(deliveryIntent));
  }

  @Implementation(minSdk = 30)
  @Override
  protected void sendTextMessage(
      String destination,
      String serviceCenter,
      String text,
      PendingIntent sentIntent,
      PendingIntent deliveryIntent,
      long messageId) {
    super.sendTextMessage(
        destination, serviceCenter, text, sentIntent, deliveryIntent, messageId);
    SmsMessages.sent(destination, List.of(text), one(sentIntent), one(deliveryIntent));
  }

  @Implementation
  @Override
  protected void sendMultipartTextMessage(
      String destination,
      String serviceCenter,
      ArrayList<String> parts,
      ArrayList<PendingIntent> sentIntents,
      ArrayList<PendingIntent> deliveryIntents) {
    super.sendMultipartTextMessage(
        destination, serviceCenter, parts, sentIntents, deliveryIntents);
    SmsMessages.sent(destination, parts, sentIntents, deliveryIntents);
  }

  @Implementation(minSdk = 30)
  @Override
  protected void sendMultipartTextMessage(
      String destination,
      String serviceCenter,
      List<String> parts,
      List<PendingIntent> sentIntents,
      List<PendingIntent> deliveryIntents,
      long messageId) {
    super.sendMultipartTextMessage(
        destination, serviceCenter, parts, sentIntents, deliveryIntents, messageId);
    SmsMessages.sent(destination, parts, sentIntents, deliveryIntents);
  }

  @Implementation
  protected ArrayList<String> divideMessage(String text) {
    return divide(text);
  }

  /** [text] in the parts a network carries it in. */
  public static ArrayList<String> divide(String text) {
    ArrayList<String> parts = new ArrayList<>();
    if (text == null) return parts;
    boolean gsm = isGsm(text);
    int single = gsm ? 160 : 70;
    int part = gsm ? 153 : 67;
    if (text.length() <= single) {
      parts.add(text);
      return parts;
    }
    for (int start = 0; start < text.length(); ) {
      int end = Math.min(text.length(), start + part);
      // Keep a surrogate pair in one part.
      if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) end--;
      parts.add(text.substring(start, end));
      start = end;
    }
    return parts;
  }

  /** Whether [text] is all printable ASCII and newlines, which GSM's 7-bit alphabet holds. */
  private static boolean isGsm(String text) {
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '\n' || c == '\r') continue;
      if (c < 0x20 || c > 0x7e || "[]{}\\^~|`".indexOf(c) >= 0) return false;
    }
    return true;
  }

  private static List<PendingIntent> one(PendingIntent intent) {
    return intent == null ? Collections.emptyList() : List.of(intent);
  }
}
