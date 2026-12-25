package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.provider.Telephony;
import android.telephony.SmsMessage;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowLinux;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSmsManager;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
// The provider's SQLite makes the sandbox's libcore Linux, whose shadow then stays: the simulator's.
@Config(sdk = 35, shadows = SimulatorShadowLinux.class)
public class SmsProviderTest {

  private Application app;
  private ContentResolver resolver;

  @BeforeEach
  public void install() {
    app = RuntimeEnvironment.getApplication();
    SmsProvider.install(app);
    resolver = app.getContentResolver();
  }

  /** A messaging app's first send: the conversation of a number, made once and found again. */
  @Test
  public void aRecipientsConversationIsMadeOnceAndFoundByNumber() {
    long thread = Telephony.Threads.getOrCreateThreadId(app, "+1 555-0100");
    assertTrue(thread > 0);
    assertEquals(thread, Telephony.Threads.getOrCreateThreadId(app, "+15550100"));
    assertNotEquals(thread, Telephony.Threads.getOrCreateThreadId(app, "+15550199"));
    assertNotEquals(
        thread, Telephony.Threads.getOrCreateThreadId(app, Set.of("+15550100", "+15550199")));
  }

  @Test
  public void messagesFillTheirBoxAndConversation() {
    ContentValues received = new ContentValues();
    received.put(Telephony.Sms.ADDRESS, "+15550100");
    received.put(Telephony.Sms.BODY, "Lunch?");
    received.put(Telephony.Sms.DATE, 1_000L);
    Uri in = resolver.insert(Telephony.Sms.Inbox.CONTENT_URI, received);
    ContentValues sent = new ContentValues();
    sent.put(Telephony.Sms.ADDRESS, "+15550100");
    sent.put(Telephony.Sms.BODY, "Sure, 12:30");
    sent.put(Telephony.Sms.DATE, 2_000L);
    sent.put(Telephony.Sms.READ, 1);
    resolver.insert(Telephony.Sms.Sent.CONTENT_URI, sent);

    long thread;
    try (Cursor c =
        resolver.query(
            in, new String[] {Telephony.Sms.TYPE, Telephony.Sms.THREAD_ID}, null, null, null)) {
      assertTrue(c.moveToFirst());
      assertEquals(Telephony.Sms.MESSAGE_TYPE_INBOX, c.getInt(0));
      thread = c.getLong(1);
    }
    assertEquals(thread, Telephony.Threads.getOrCreateThreadId(app, "+15550100"));
    try (Cursor c = resolver.query(Telephony.Sms.Sent.CONTENT_URI, null, null, null, null)) {
      assertEquals(1, c.getCount());
    }

    // Fossify Messages' conversation list: the simple conversations, with bound arguments.
    Uri conversations =
        Telephony.Threads.CONTENT_URI.buildUpon().appendQueryParameter("simple", "true").build();
    try (Cursor c =
        resolver.query(
            conversations,
            new String[] {
              Telephony.Threads._ID,
              Telephony.Threads.SNIPPET,
              Telephony.Threads.MESSAGE_COUNT,
              Telephony.Threads.READ,
              Telephony.Threads.RECIPIENT_IDS
            },
            Telephony.Threads.MESSAGE_COUNT + ">?",
            new String[] {"0"},
            Telephony.Threads.DATE + " DESC")) {
      assertEquals(1, c.getCount());
      c.moveToFirst();
      assertEquals(thread, c.getLong(0));
      assertEquals("Sure, 12:30", c.getString(1));
      assertEquals(2, c.getInt(2));
      assertEquals(0, c.getInt(3));
      long address = Long.parseLong(c.getString(4));
      try (Cursor a =
          resolver.query(
              ContentUris.withAppendedId(
                  Uri.parse("content://mms-sms/canonical-address"), address),
              null,
              null,
              null,
              null)) {
        a.moveToFirst();
        assertEquals("+15550100", a.getString(a.getColumnIndexOrThrow("address")));
      }
    }

    // Reading the conversation marks it read.
    ContentValues read = new ContentValues();
    read.put(Telephony.Sms.READ, 1);
    resolver.update(Telephony.Sms.CONTENT_URI, read, Telephony.Sms.THREAD_ID + "=?",
        new String[] {Long.toString(thread)});
    try (Cursor c =
        resolver.query(
            ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, thread),
            new String[] {Telephony.Sms.BODY},
            null,
            null,
            Telephony.Sms.DATE)) {
      assertEquals(2, c.getCount());
    }
    try (Cursor c =
        resolver.query(conversations, new String[] {Telephony.Threads.READ}, null, null, null)) {
      c.moveToFirst();
      assertEquals(1, c.getInt(0));
    }

    // Deleting the conversation deletes its messages.
    assertEquals(
        2, resolver.delete(ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, thread), null, null));
    try (Cursor c = resolver.query(Telephony.Sms.CONTENT_URI, null, null, null, null)) {
      assertEquals(0, c.getCount());
    }
  }

  @Test
  public void aMultimediaPartKeepsItsData() throws Exception {
    long thread = Telephony.Threads.getOrCreateThreadId(app, "+15550100");
    ContentValues pdu = new ContentValues();
    pdu.put(Telephony.Mms.THREAD_ID, thread);
    pdu.put(Telephony.Mms.SUBJECT, "Photo");
    Uri message = resolver.insert(Telephony.Mms.Sent.CONTENT_URI, pdu);
    long id = ContentUris.parseId(message);
    ContentValues part = new ContentValues();
    part.put(Telephony.Mms.Part.CONTENT_TYPE, "image/png");
    Uri partUri = resolver.insert(Uri.parse("content://mms/" + id + "/part"), part);
    try (OutputStream out = resolver.openOutputStream(partUri)) {
      out.write("png".getBytes(StandardCharsets.UTF_8));
    }
    try (InputStream in = resolver.openInputStream(partUri)) {
      assertEquals("png", new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals("image/png", resolver.getType(partUri));
    try (Cursor c =
        resolver.query(
            Uri.parse("content://mms/" + id + "/part"),
            new String[] {Telephony.Mms.Part.MSG_ID},
            null,
            null,
            null)) {
      assertEquals(1, c.getCount());
    }
    try (Cursor c =
        resolver.query(Telephony.Mms.CONTENT_URI, new String[] {Telephony.Mms.MESSAGE_BOX}, null, null, null)) {
      c.moveToFirst();
      assertEquals(Telephony.Mms.MESSAGE_BOX_SENT, c.getInt(0));
    }
  }

  /** An insert at the root, with no box, lands in the inbox. */
  @Test
  public void aRootInsertGoesToTheInbox() {
    ContentValues sms = new ContentValues();
    sms.put(Telephony.Sms.ADDRESS, "+15550100");
    sms.put(Telephony.Sms.BODY, "Hi");
    Uri row = resolver.insert(Telephony.Sms.CONTENT_URI, sms);
    try (Cursor c = resolver.query(row, new String[] {Telephony.Sms.TYPE}, null, null, null)) {
      c.moveToFirst();
      assertEquals(Telephony.Sms.MESSAGE_TYPE_INBOX, c.getInt(0));
    }
    Uri mms = resolver.insert(Telephony.Mms.CONTENT_URI, new ContentValues());
    try (Cursor c =
        resolver.query(mms, new String[] {Telephony.Mms.MESSAGE_BOX}, null, null, null)) {
      c.moveToFirst();
      assertEquals(Telephony.Mms.MESSAGE_BOX_INBOX, c.getInt(0));
    }
  }

  /** A conversation's messages through {@code mms-sms}: its texts and its multimedia, in order. */
  @Test
  public void aConversationListsBothKindsOfMessage() {
    long thread = Telephony.Threads.getOrCreateThreadId(app, "+15550100");
    ContentValues sms = new ContentValues();
    sms.put(Telephony.Sms.ADDRESS, "+15550100");
    sms.put(Telephony.Sms.BODY, "Look");
    sms.put(Telephony.Sms.DATE, 1_000_000L);
    resolver.insert(Telephony.Sms.Inbox.CONTENT_URI, sms);
    ContentValues pdu = new ContentValues();
    pdu.put(Telephony.Mms.THREAD_ID, thread);
    pdu.put(Telephony.Mms.DATE, 2_000L);
    resolver.insert(Telephony.Mms.Inbox.CONTENT_URI, pdu);
    Uri conversation =
        ContentUris.withAppendedId(Uri.parse("content://mms-sms/conversations"), thread);
    try (Cursor c =
        resolver.query(
            conversation,
            new String[] {"transport_type", "normalized_date"},
            null,
            null,
            "normalized_date")) {
      assertEquals(2, c.getCount());
      c.moveToFirst();
      assertEquals("sms", c.getString(0));
      c.moveToNext();
      assertEquals("mms", c.getString(0));
      assertEquals(2_000_000L, c.getLong(1));
    }
  }

  /** A message divides as the network carries it, with no SMS service to ask. */
  @Test
  public void aMessageDividesIntoParts() {
    assertEquals(1, SimulatorShadowSmsManager.divide("Yes! See you at 12:30").size());
    assertEquals(3, SimulatorShadowSmsManager.divide("x".repeat(400)).size());
    assertEquals(2, SimulatorShadowSmsManager.divide("\u0416".repeat(100)).size());
  }

  /** An arriving message's PDUs read back as the message, in one part and in several. */
  @Test
  public void deliverPdusReadBackAsTheMessage() {
    long time = 1_780_000_000_000L;
    byte[][] one = SmsMessages.deliverPdus("+15550100", "Hello \uD83D\uDC4B", time);
    assertEquals(1, one.length);
    SmsMessage message = SmsMessage.createFromPdu(one[0], "3gpp");
    assertEquals("+15550100", message.getOriginatingAddress());
    assertEquals("Hello \uD83D\uDC4B", message.getMessageBody());
    assertEquals(time, message.getTimestampMillis());

    String longer = "x".repeat(150);
    byte[][] parts = SmsMessages.deliverPdus("5550100", longer, time);
    assertEquals(3, parts.length);
    StringBuilder body = new StringBuilder();
    for (byte[] pdu : parts) body.append(SmsMessage.createFromPdu(pdu, "3gpp").getMessageBody());
    assertEquals(longer, body.toString());

    // An emoji across a part's boundary stays whole, in the part it starts.
    String emoji = "x".repeat(66) + "\uD83D\uDC4B" + "y".repeat(10);
    StringBuilder whole = new StringBuilder();
    for (byte[] pdu : SmsMessages.deliverPdus("5550100", emoji, time)) {
      whole.append(SmsMessage.createFromPdu(pdu, "3gpp").getMessageBody());
    }
    assertEquals(emoji, whole.toString());

    SmsMessage report =
        SmsMessage.createFromPdu(SmsMessages.statusReportPdu("+15550100", time), "3gpp");
    assertTrue(report.isStatusReportMessage());
    assertEquals(0, report.getStatus());
  }
}
