package ee.schimke.composeai.simulator;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Telephony;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The cellular network's side of text messages: what the app sends through {@code SmsManager}
 * ({@link ee.schimke.composeai.simulator.shadows.SimulatorShadowSmsManager}) is reported sent and
 * delivered, and a message from a number ({@code sms} command) arrives as the platform delivers
 * one, in 3GPP PDUs.
 *
 * <p>A sent message's {@code sentIntent} gets {@code RESULT_OK} and its {@code deliveryIntent} a
 * status report saying it was received; an app that is not the default SMS app has it written to
 * the sent box, as the platform does for it. An arriving message is {@code SMS_DELIVER} to the
 * app when it is the default SMS app, which writes it itself; otherwise it is written to the inbox
 * (by the default app, elsewhere). {@code SMS_RECEIVED} goes to the app if it holds {@code
 * RECEIVE_SMS}.
 */
public final class SmsMessages {

  private SmsMessages() {}

  /** A message the app sent: to whom, its parts, and when. */
  private record Sent(String to, List<String> parts, long time) {}

  private static final List<Sent> sent = new ArrayList<>();

  /** UCS-2 octets a single PDU holds, and a concatenated one's after its header. */
  private static final int SINGLE = 140;

  private static final int PART = 134;

  /**
   * The app sent [parts] to [to]: recorded, reported sent and delivered to its pending intents (on
   * the main thread, as the platform reports later), and kept in the sent box for an app that is
   * not the default SMS app.
   */
  public static void sent(
      String to,
      List<String> parts,
      List<PendingIntent> sentIntents,
      List<PendingIntent> deliveryIntents) {
    Application app = org.robolectric.RuntimeEnvironment.getApplication();
    long now = SimulatorClock.nowMillis();
    synchronized (sent) {
      sent.add(new Sent(to, List.copyOf(parts), now));
    }
    if (!app.getPackageName().equals(Telephony.Sms.getDefaultSmsPackage(app))) {
      ContentValues row = new ContentValues();
      row.put(Telephony.Sms.ADDRESS, to);
      row.put(Telephony.Sms.BODY, String.join("", parts));
      row.put(Telephony.Sms.DATE, now);
      row.put(Telephony.Sms.READ, 1);
      row.put(Telephony.Sms.SEEN, 1);
      row.put(Telephony.Sms.CREATOR, app.getPackageName());
      app.getContentResolver().insert(Telephony.Sms.Sent.CONTENT_URI, row);
    }
    List<PendingIntent> sentCopy = sentIntents == null ? List.of() : new ArrayList<>(sentIntents);
    List<PendingIntent> deliveredCopy =
        deliveryIntents == null ? List.of() : new ArrayList<>(deliveryIntents);
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              for (PendingIntent intent : sentCopy) send(app, intent, null);
              for (PendingIntent intent : deliveredCopy) {
                Intent report = new Intent();
                report.putExtra("pdu", statusReportPdu(to, now));
                report.putExtra("format", "3gpp");
                send(app, intent, report);
              }
            });
  }

  private static void send(Context context, PendingIntent intent, Intent fillIn) {
    if (intent == null) return;
    Navigator navigator = Navigator.current();
    try {
      if (navigator != null) {
        PendingIntents.send(intent, Activity.RESULT_OK, fillIn, navigator);
      } else {
        intent.send(context, Activity.RESULT_OK, fillIn);
      }
    } catch (PendingIntent.CanceledException | RuntimeException e) {
      // The app cancelled it, as it may.
    }
  }

  /** The {@code sms} command: [c]'s {@code from} and {@code body} arrive; replies what was sent. */
  public static JSONObject command(Application app, Navigator navigator, JSONObject c)
      throws Exception {
    JSONObject reply = new JSONObject();
    if (c.has("body")) {
      reply.put("received", receive(app, navigator, c.optString("from", "+15550100"), c.getString("body")));
    }
    JSONArray list = new JSONArray();
    synchronized (sent) {
      for (Sent message : sent) {
        list.put(
            new JSONObject()
                .put("to", message.to())
                .put("body", String.join("", message.parts()))
                .put("parts", message.parts().size())
                .put("time", message.time()));
      }
      if (c.optBoolean("clear")) sent.clear();
    }
    return reply.put("sent", list);
  }

  /** Android 17 (API 37+): OTP SMS messages are delayed 3 hours for non-default SMS apps. */
  static final long OTP_DELAY_MS = 3L * 60L * 60L * 1000L;

  private static final java.util.regex.Pattern WEB_OTP_PATTERN =
      java.util.regex.Pattern.compile("(?m)^@[\\w.-]+\\s+#[A-Za-z0-9]{4,10}\\s*$");
  private static final java.util.regex.Pattern RETRIEVER_PATTERN =
      java.util.regex.Pattern.compile("(?s)<#>.*\\s[A-Za-z0-9+/]{11}\\s*$");
  private static final java.util.regex.Pattern OTP_DIGITS =
      java.util.regex.Pattern.compile("\\b\\d{4,8}\\b");
  private static final java.util.regex.Pattern OTP_KEYWORDS =
      java.util.regex.Pattern.compile(
          "(?i)\\b(otp|code|passcode|pin|verification|verify|one[- ]time|2fa|login|sign[- ]in|confirm|authenticate)\\b");

  /** WebOTP (@host #code) or SMS Retriever (<#> ... 11-char hash): protected for all apps on API 37+. */
  static boolean isWebOtpOrRetriever(String body) {
    if (body == null || body.isEmpty()) return false;
    return WEB_OTP_PATTERN.matcher(body).find() || RETRIEVER_PATTERN.matcher(body).find();
  }

  /** Standard SMS OTP message: protected for apps targeting API 37+. */
  static boolean isStandardOtp(String body) {
    if (body == null || body.isEmpty()) return false;
    return OTP_DIGITS.matcher(body).find() && OTP_KEYWORDS.matcher(body).find();
  }

  /**
   * Play services' SMS Retriever and User Consent, which hear each incoming message (from, body):
   * installed by the simulated Play services Auth; answers what it did with it, or null.
   */
  public static volatile java.util.function.BiFunction<String, String, String> playServices;

  static boolean isOtpDelayedForApp(String body, int sdk, int targetSdk, boolean isDefaultSms) {
    if (sdk < 37 || isDefaultSms) return false;
    if (isWebOtpOrRetriever(body)) return true;
    return targetSdk >= 37 && isStandardOtp(body);
  }

  /** A message from [from] arrives, as {@link SmsMessages} says. */
  static JSONObject receive(Application app, Navigator navigator, String from, String body) {
    long now = SimulatorClock.nowMillis();
    byte[][] pdus = deliverPdus(from, body, now);
    JSONObject result = new JSONObject();
    try {
      result.put("pdus", pdus.length);
      String own = app.getPackageName();
      boolean isDefault = own.equals(Telephony.Sms.getDefaultSmsPackage(app));
      if (isDefault) {
        Intent deliver = smsIntent(Telephony.Sms.Intents.SMS_DELIVER_ACTION, pdus).setPackage(own);
        result.put("deliver", navigator.broadcast(deliver));
      } else {
        ContentValues row = new ContentValues();
        row.put(Telephony.Sms.ADDRESS, from);
        row.put(Telephony.Sms.BODY, body);
        row.put(Telephony.Sms.DATE, now);
        row.put(Telephony.Sms.DATE_SENT, now - now % 1000);
        Uri uri = app.getContentResolver().insert(Telephony.Sms.Inbox.CONTENT_URI, row);
        result.put("inbox", uri == null ? null : uri.toString());
      }
      // Play services hears every incoming message, as its SMS Retriever and User Consent APIs
      // do on a device: before the app's own receivers, whatever the app's permissions.
      java.util.function.BiFunction<String, String, String> gms = playServices;
      if (gms != null) {
        String heard = gms.apply(from, body);
        if (heard != null) result.put("playServices", heard);
      }
      boolean otpDelayed =
          isOtpDelayedForApp(body, android.os.Build.VERSION.SDK_INT, Permissions.targetSdk(app), isDefault);
      if (otpDelayed) {
        result.put("otpDelayed", true);
      } else if (app.checkSelfPermission(Manifest.permission.RECEIVE_SMS)
          == PackageManager.PERMISSION_GRANTED) {
        Intent received = smsIntent(Telephony.Sms.Intents.SMS_RECEIVED_ACTION, pdus);
        result.put("received", navigator.broadcast(received));
      }
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
    return result;
  }

  private static Intent smsIntent(String action, byte[][] pdus) {
    Intent intent = new Intent(action);
    intent.putExtra("pdus", (Object[]) pdus);
    intent.putExtra("format", "3gpp");
    intent.putExtra("subscription", 0);
    intent.putExtra("android.telephony.extra.SUBSCRIPTION_INDEX", 0);
    intent.putExtra("phone", 0);
    return intent;
  }

  /**
   * [body] from [from] as 3GPP SMS-DELIVER PDUs ({@code SmsMessage.createFromPdu}'s input, with
   * no service centre): UCS-2, in concatenated parts when it does not fit one.
   */
  static byte[][] deliverPdus(String from, String body, long time) {
    List<String> parts = ucs2Parts(body);
    int total = parts.size();
    byte[][] pdus = new byte[total][];
    int reference = (int) (time & 0xff);
    for (int i = 0; i < total; i++) {
      byte[] text = parts.get(i).getBytes(StandardCharsets.UTF_16BE);
      ByteArrayOutputStream pdu = new ByteArrayOutputStream();
      pdu.write(0x00); // No service centre address.
      pdu.write(total == 1 ? 0x04 : 0x44); // SMS-DELIVER, no more messages, and UDHI for parts.
      address(pdu, from);
      pdu.write(0x00); // Protocol identifier.
      pdu.write(0x08); // Data coding: UCS-2.
      timestamp(pdu, time);
      if (total == 1) {
        pdu.write(text.length);
      } else {
        pdu.write(6 + text.length);
        pdu.writeBytes(new byte[] {5, 0, 3, (byte) reference, (byte) total, (byte) (i + 1)});
      }
      pdu.write(text, 0, text.length);
      pdus[i] = pdu.toByteArray();
    }
    return pdus;
  }

  /**
   * [body] in the UCS-2 parts a network carries it in: one of up to 70 characters, or parts of up
   * to 67 after the concatenation header, never dividing a surrogate pair (an emoji), which each
   * part's decoding would otherwise lose.
   */
  static List<String> ucs2Parts(String body) {
    if (body.length() * 2 <= SINGLE) return List.of(body);
    int limit = PART / 2;
    List<String> parts = new ArrayList<>();
    int start = 0;
    while (start < body.length()) {
      int end = Math.min(body.length(), start + limit);
      if (end < body.length() && Character.isHighSurrogate(body.charAt(end - 1))) end--;
      parts.add(body.substring(start, end));
      start = end;
    }
    return parts;
  }

  /** A 3GPP SMS-STATUS-REPORT saying the message to [to] was received. */
  static byte[] statusReportPdu(String to, long time) {
    ByteArrayOutputStream pdu = new ByteArrayOutputStream();
    pdu.write(0x00); // No service centre address.
    pdu.write(0x06); // SMS-STATUS-REPORT.
    pdu.write(0x00); // Message reference.
    address(pdu, to);
    timestamp(pdu, time);
    timestamp(pdu, time);
    pdu.write(0x00); // Status: received by the recipient.
    return pdu.toByteArray();
  }

  /** A number in 3GPP's semi-octet form: its digit count, type, and swapped BCD digits. */
  private static void address(ByteArrayOutputStream out, String number) {
    StringBuilder digits = new StringBuilder();
    for (int i = 0; i < number.length(); i++) {
      char c = number.charAt(i);
      if (Character.isDigit(c)) digits.append(c);
    }
    out.write(digits.length());
    out.write(number.startsWith("+") ? 0x91 : 0x81);
    semiOctets(out, digits.toString());
  }

  /** A time as 3GPP's service-centre time stamp, in UTC. */
  private static void timestamp(ByteArrayOutputStream out, long time) {
    ZonedDateTime t = Instant.ofEpochMilli(time).atZone(ZoneOffset.UTC);
    semiOctets(
        out,
        String.format(
            "%02d%02d%02d%02d%02d%02d00",
            t.getYear() % 100,
            t.getMonthValue(),
            t.getDayOfMonth(),
            t.getHour(),
            t.getMinute(),
            t.getSecond()));
  }

  private static void semiOctets(ByteArrayOutputStream out, String digits) {
    for (int i = 0; i < digits.length(); i += 2) {
      int low = digits.charAt(i) - '0';
      int high = i + 1 < digits.length() ? digits.charAt(i + 1) - '0' : 0xf;
      out.write((high << 4) | low);
    }
  }
}
