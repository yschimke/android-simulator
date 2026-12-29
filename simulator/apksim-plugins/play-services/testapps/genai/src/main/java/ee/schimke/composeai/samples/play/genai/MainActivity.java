package ee.schimke.composeai.samples.play.genai;

import android.app.Activity;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.genai.common.DownloadCallback;
import com.google.mlkit.genai.common.FunctionArgValue;
import com.google.mlkit.genai.common.FunctionCall;
import com.google.mlkit.genai.prompt.Candidate;
import com.google.mlkit.genai.prompt.Content;
import com.google.mlkit.genai.prompt.FunctionCallPart;
import com.google.mlkit.genai.prompt.FunctionResponsePart;
import com.google.mlkit.genai.prompt.GenerateContentRequest;
import com.google.mlkit.genai.prompt.GenerateContentResponse;
import com.google.mlkit.genai.prompt.Generation;
import com.google.mlkit.genai.prompt.SystemInstruction;
import com.google.mlkit.genai.prompt.TextPart;
import com.google.mlkit.genai.prompt.java.GenerativeModelFutures;
import com.google.mlkit.genai.schema.tools.FunctionDeclaration;
import com.google.mlkit.genai.schema.tools.FunctionSchema;
import com.google.mlkit.genai.schema.tools.FunctionType;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Asks ML Kit's on-device model by a button, and shows what it answered. */
public class MainActivity extends Activity {
  static final String QUESTION = "What is the weather in Tallinn?";

  private static final FunctionDeclaration WEATHER = new FunctionDeclaration(
      "weather",
      "The weather in a city",
      new FunctionSchema(
          FunctionType.OBJECT,
          null,
          Map.of(
              "city", new FunctionSchema(FunctionType.STRING, "The city's name"),
              "days", new FunctionSchema(FunctionType.INTEGER)),
          List.of("city")));

  volatile String result;
  private TextView shown;
  private GenerativeModelFutures model;

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    model = GenerativeModelFutures.from(Generation.INSTANCE.getClient());
    LinearLayout all = new LinearLayout(this);
    all.setOrientation(LinearLayout.VERTICAL);
    all.setFitsSystemWindows(true);
    all.addView(shown = new TextView(this));
    button(all, "Status", this::status);
    button(all, "Download", this::download);
    button(all, "About", this::about);
    button(all, "Count", this::count);
    button(all, "Hello", () -> ask("Hello"));
    button(all, "Stream", () -> stream("Tell me a story"));
    button(all, "Weather", this::weather);
    setContentView(all);
    // Before the first answer to a command could be in place.
    status();
  }

  private void button(LinearLayout all, String text, Runnable action) {
    Button button = new Button(this);
    button.setText(text);
    button.setAllCaps(false);
    button.setOnClickListener(v -> action.run());
    all.addView(button);
  }

  private void say(String text) {
    result = text;
    runOnUiThread(() -> shown.setText(text));
  }

  private <T> void then(ListenableFuture<T> future, Function<T, String> says) {
    Futures.addCallback(future, new FutureCallback<T>() {
      @Override
      public void onSuccess(T value) {
        String text = says.apply(value);
        if (text != null) say(text);
      }

      @Override
      public void onFailure(Throwable t) {
        say("failed " + t.getMessage());
      }
    }, getMainExecutor());
  }

  void status() {
    then(model.checkStatus(), status -> "status " + status);
  }

  void download() {
    List<String> told = new ArrayList<>();
    then(model.download(new DownloadCallback() {
      @Override
      public void onDownloadStarted(long bytes) {
        told.add("started");
      }

      @Override
      public void onDownloadCompleted() {
        told.add("completed");
      }
    }), done -> "download " + told);
  }

  void about() {
    then(Futures.allAsList(model.getBaseModelName(), model.getTokenLimit(), model.isSystemPromptAvailable()), all -> "about " + all);
  }

  void count() {
    then(model.countTokens(new GenerateContentRequest.Builder(new TextPart("12345678")).build()), count -> "tokens " + count.getTotalTokens());
  }

  void ask(String text) {
    then(
        model.generateContent(new GenerateContentRequest.Builder(new SystemInstruction("Be brief"), new TextPart(text)).build()),
        reply -> "said " + reply.getCandidates().get(0).getText());
  }

  void stream(String text) {
    AtomicInteger pieces = new AtomicInteger();
    StringBuilder all = new StringBuilder();
    then(model.generateContent(text, piece -> {
      pieces.incrementAndGet();
      all.append(piece);
    }), reply -> (pieces.get() > 1 ? "streamed " : "at once ") + all);
  }

  /** The model asks for the weather, is told it, and says it. */
  void weather() {
    Content question = Content.Companion.builder().addPart(new TextPart(QUESTION)).build();
    then(model.generateContent(new GenerateContentRequest.Builder(List.of(question)).setTools(List.of(WEATHER)).build()), reply -> {
      List<FunctionCall> calls = reply.getCandidates().get(0).getFunctionCalls();
      if (calls.isEmpty()) return "no call: " + reply.getCandidates().get(0).getText();
      FunctionCall call = calls.get(0);
      String city = ((FunctionArgValue.StringValue) call.getArguments().get("city")).getValue();
      Content asked = Content.Companion.builder().role(Content.Role.MODEL).addPart(new FunctionCallPart(call)).build();
      Content told = Content.Companion.builder()
          .addPart(new FunctionResponsePart(call.getId(), call.getName(), Map.of("city", city, "degrees", -3, "sky", List.of("snow"))))
          .build();
      then(
          model.generateContent(new GenerateContentRequest.Builder(List.of(question, asked, told)).setTools(List.of(WEATHER)).build()),
          said -> "weather " + said.getCandidates().get(0).getText());
      return null;
    });
  }
}
