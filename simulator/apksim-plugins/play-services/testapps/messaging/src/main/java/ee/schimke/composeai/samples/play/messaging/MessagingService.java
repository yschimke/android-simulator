package ee.schimke.composeai.samples.play.messaging;

import com.google.firebase.messaging.FirebaseMessagingService;
import com.google.firebase.messaging.RemoteMessage;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Keeps what it is given for the screen and the tests. */
public final class MessagingService extends FirebaseMessagingService {
  static final Queue<RemoteMessage> MESSAGES = new ConcurrentLinkedQueue<>();
  static final Queue<String> TOKENS = new ConcurrentLinkedQueue<>();

  @Override
  public void onMessageReceived(RemoteMessage message) {
    MESSAGES.add(message);
    MainActivity.show("MESSAGE " + message.getData());
  }

  @Override
  public void onNewToken(String token) {
    TOKENS.add(token);
  }
}
