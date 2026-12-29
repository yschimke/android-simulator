package ee.schimke.composeai.simulator.genai;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.google.mlkit.genai.common.DownloadStatus;
import com.google.mlkit.genai.common.FunctionArgValue;
import com.google.mlkit.genai.common.FunctionCall;
import com.google.mlkit.genai.common.GenAiException;
import com.google.mlkit.genai.prompt.Candidate;
import com.google.mlkit.genai.prompt.Content;
import com.google.mlkit.genai.prompt.FunctionCallPart;
import com.google.mlkit.genai.prompt.FunctionResponsePart;
import com.google.mlkit.genai.prompt.GenerateContentRequest;
import com.google.mlkit.genai.prompt.GenerateContentResponse;
import com.google.mlkit.genai.prompt.GenerativeModel;
import com.google.mlkit.genai.prompt.SystemInstruction;
import com.google.mlkit.genai.prompt.TextPart;
import com.google.mlkit.genai.schema.tools.FunctionDeclaration;
import com.google.mlkit.genai.schema.tools.FunctionSchema;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.BuildersKt;
import kotlinx.coroutines.TimeoutCancellationException;
import kotlinx.coroutines.TimeoutKt;
import kotlinx.coroutines.flow.Flow;
import kotlinx.coroutines.flow.FlowKt;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The simulated client, called through ML Kit's real classes and real coroutines. */
public class GenAiClientTest {
  private final BlockingQueue<JSONObject> events = new LinkedBlockingQueue<>();
  private OnDeviceModel engine;
  private GenerativeModel model;

  @Before
  public void setUp() {
    engine = OnDeviceModel.install();
    engine.setListener(events::add);
    model = (GenerativeModel) GenAiClient.create(getClass().getClassLoader());
  }

  @After
  public void tearDown() {
    engine.shutdown();
  }

  private interface Suspending {
    Object call(Continuation<Object> caller);
  }

  @SuppressWarnings("unchecked")
  private static <T> T await(Suspending call) throws Exception {
    return (T)
        BuildersKt.runBlocking(
            EmptyCoroutineContext.INSTANCE,
            (scope, caller) -> call.call((Continuation<Object>) caller));
  }

  private static <T> List<T> collect(Flow<T> flow) throws Exception {
    return await(caller -> FlowKt.toList(flow, new ArrayList<>(), (Continuation) caller));
  }

  private static String text(List<GenerateContentResponse> responses) {
    return responses.stream()
        .map(response -> response.getCandidates().get(0).getText())
        .collect(Collectors.joining());
  }

  private JSONObject nextEvent() throws Exception {
    JSONObject event = events.poll(10, TimeUnit.SECONDS);
    assertTrue("no genai event", event != null);
    return event;
  }

  private void set(String json) throws Exception {
    engine.command(new JSONObject(json));
  }

  @Test
  public void hasNoModelUntilAsked() throws Exception {
    assertEquals(0, (int) DeviceAnswer.status(model));
    GenAiException e =
        assertThrows(GenAiException.class, () -> await(c -> model.generateContent("Hi", (Continuation) c)));
    assertEquals(GenAiException.ErrorCode.NOT_AVAILABLE, e.getErrorCode());
  }

  /** Keeps the one unchecked call in one place. */
  private static final class DeviceAnswer {
    static Integer status(GenerativeModel model) throws Exception {
      return await(c -> model.checkStatus((Continuation) c));
    }
  }

  @Test
  public void downloadsTheModel() throws Exception {
    set("{status: downloadable}");
    assertEquals(1, (int) DeviceAnswer.status(model));
    List<DownloadStatus> steps = collect(model.download());
    assertEquals(DownloadStatus.DownloadCompleted.INSTANCE, steps.get(steps.size() - 1));
    assertEquals(3, (int) DeviceAnswer.status(model));
  }

  @Test
  public void aFailedDownloadLeavesItDownloadable() throws Exception {
    set("{status: downloadable, downloadOutcome: error}");
    List<DownloadStatus> steps = collect(model.download());
    assertTrue(steps.get(steps.size() - 1) instanceof DownloadStatus.DownloadFailed);
    assertEquals(1, (int) DeviceAnswer.status(model));
  }

  @Test
  public void usesRepliesInOrderAndStreamsThem() throws Exception {
    set("{tokensPerSecond: 200, replies: [{text: 'Hello from here'}, {error: BUSY}]}");
    List<GenerateContentResponse> responses = collect(model.generateContentStream("Hi"));
    assertTrue(responses.size() > 3);
    assertEquals("Hello from here", text(responses));
    Candidate last = responses.get(responses.size() - 1).getCandidates().get(0);
    assertEquals(Candidate.FinishReason.STOP, (int) last.getFinishReason());

    GenAiException e =
        assertThrows(GenAiException.class, () -> collect(model.generateContentStream("Again")));
    assertEquals(GenAiException.ErrorCode.BUSY, e.getErrorCode());
  }

  @Test
  public void theAgentAnswersAFunctionCall() throws Exception {
    set("{status: available}");
    GenerateContentRequest.Builder builder =
        new GenerateContentRequest.Builder(
            List.of(
                new Content.Builder().role(Content.Role.USER).text("Any Compose talks?").build(),
                new Content.Builder()
                    .role(Content.Role.MODEL)
                    .addPart(
                        new FunctionCallPart(
                            new FunctionCall(
                                "search",
                                Map.of("query", new FunctionArgValue.StringValue("compose")),
                                "c1")))
                    .build(),
                new Content.Builder()
                    .role(Content.Role.USER)
                    .addPart(
                        new FunctionResponsePart("c1", "search", Map.of("result", List.of("A", "B"))))
                    .build()));
    builder.setSystemInstruction(new SystemInstruction("Be brief."));
    builder.setTools(
        List.of(
            new FunctionDeclaration(
                "getSession",
                "One session",
                new FunctionSchema(
                    6, null, Map.of("id", new FunctionSchema(1, "Its ID")), List.of("id")))));

    Thread agent =
        new Thread(
            () -> {
              try {
                JSONObject event = nextEvent();
                events.add(event);
                engine.command(
                    new JSONObject()
                        .put("op", "respond")
                        .put("promptId", event.getInt("promptId"))
                        .put(
                            "functionCalls",
                            new JSONArray("[{name: getSession, arguments: {id: '7', n: 2}}]")));
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    agent.start();
    List<GenerateContentResponse> responses = collect(model.generateContentStream(builder.build()));

    FunctionCall call = responses.get(0).getCandidates().get(0).getFunctionCalls().get(0);
    assertEquals("getSession", call.getName());
    assertEquals(new FunctionArgValue.StringValue("7"), call.getArguments().get("id"));
    assertEquals(new FunctionArgValue.IntValue(2), call.getArguments().get("n"));

    JSONObject request = nextEvent().getJSONObject("request");
    JSONArray messages = request.getJSONArray("messages");
    assertEquals("Be brief.", messages.getJSONObject(0).getString("content"));
    assertEquals("Any Compose talks?", messages.getJSONObject(1).getString("content"));
    JSONObject made = messages.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0);
    assertEquals("c1", made.getString("id"));
    assertEquals("{\"query\":\"compose\"}", made.getJSONObject("function").getString("arguments"));
    assertEquals("tool", messages.getJSONObject(3).getString("role"));
    assertEquals("{\"result\":[\"A\",\"B\"]}", messages.getJSONObject(3).getString("content"));
    JSONObject parameters =
        request
            .getJSONArray("tools")
            .getJSONObject(0)
            .getJSONObject("function")
            .getJSONObject("parameters");
    assertEquals("object", parameters.getString("type"));
    assertEquals("id", parameters.getJSONArray("required").getString(0));
    assertEquals(
        "string",
        parameters.getJSONObject("properties").getJSONObject("id").getString("type"));
  }

  @Test
  public void promptsAskedAtOnceAreEachAnsweredByTheirOwnId() throws Exception {
    set("{status: available}");
    int prompts = 50;
    java.util.concurrent.ExecutorService callers =
        java.util.concurrent.Executors.newFixedThreadPool(prompts);
    try {
      List<java.util.concurrent.Future<String>> answers = new ArrayList<>();
      for (int i = 0; i < prompts; i++) {
        String question = "Question " + i;
        answers.add(callers.submit(() -> text(collect(model.generateContentStream(question)))));
      }
      java.util.Set<Integer> ids = new java.util.HashSet<>();
      for (int i = 0; i < prompts; i++) {
        JSONObject event = nextEvent();
        assertTrue("a second prompt has this id", ids.add(event.getInt("promptId")));
        JSONArray messages = event.getJSONObject("request").getJSONArray("messages");
        String question = messages.getJSONObject(messages.length() - 1).getString("content");
        set("{op: respond, promptId: " + event.getInt("promptId") + ", text: 'To " + question + "'}");
      }
      for (int i = 0; i < prompts; i++) {
        assertEquals("To Question " + i, answers.get(i).get(10, TimeUnit.SECONDS));
      }
    } finally {
      callers.shutdownNow();
    }
  }

  @Test
  public void aPromptOverTheLimitIsRefused() throws Exception {
    set("{replies: [{text: unused}], tokenLimit: 20}");
    GenAiException e =
        assertThrows(
            GenAiException.class,
            () -> await(c -> model.generateContent("word ".repeat(100), (Continuation) c)));
    assertEquals(GenAiException.ErrorCode.REQUEST_TOO_LARGE, e.getErrorCode());
    assertEquals(1, engine.stateJson().getInt("replies"));
  }

  @Test
  public void cancellingTheAppsCallDropsThePrompt() throws Exception {
    set("{status: available}");
    assertThrows(
        TimeoutCancellationException.class,
        () ->
            await(
                caller ->
                    TimeoutKt.withTimeout(
                        300,
                        (scope, inner) ->
                            FlowKt.toList(
                                model.generateContentStream("Hi"),
                                new ArrayList<>(),
                                (Continuation) inner),
                        (Continuation) caller)));
    assertEquals("request", nextEvent().getString("op"));
    assertEquals("cancelled", nextEvent().getString("op"));
    assertEquals(0, engine.stateJson().getInt("pending"));
  }

  @Test
  public void asksAnOpenAiCompatibleEndpoint() throws Exception {
    HttpServer server =
        HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    BlockingQueue<String> bodies = new LinkedBlockingQueue<>();
    server.createContext(
        "/v1/chat/completions",
        exchange -> {
          bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
          String events =
              "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"Let me \"}}]}\n\n"
                  + "data: {\"choices\":[{\"delta\":{\"content\":\"look.\"}}]}\n\n"
                  + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"x\","
                  + "\"function\":{\"name\":\"search\",\"arguments\":\"{\\\"query\\\":\"}}]}}]}\n\n"
                  + "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                  + "\"function\":{\"arguments\":\"\\\"ai\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                  + "data: [DONE]\n\n";
          byte[] bytes = events.getBytes(StandardCharsets.UTF_8);
          exchange.sendResponseHeaders(200, bytes.length);
          exchange.getResponseBody().write(bytes);
          exchange.close();
        });
    server.start();
    try {
      set(
          "{endpoint: 'http://127.0.0.1:"
              + server.getAddress().getPort()
              + "/v1', model: 'gemma4:e4b'}");
      List<GenerateContentResponse> responses =
          collect(
              model.generateContentStream(
                  new GenerateContentRequest.Builder(new TextPart("AI talks?")).build()));
      assertEquals("Let me look.", text(responses));
      FunctionCall call =
          responses.get(responses.size() - 1).getCandidates().get(0).getFunctionCalls().get(0);
      assertEquals("search", call.getName());
      assertEquals(new FunctionArgValue.StringValue("ai"), call.getArguments().get("query"));
      JSONObject sent = new JSONObject(bodies.take());
      assertEquals("gemma4:e4b", sent.getString("model"));
      assertTrue(sent.getBoolean("stream"));
      assertFalse(sent.has("tools"));
    } finally {
      server.stop(0);
    }
  }

  @Test
  public void badRepliesAreRefusedWhenSet() {
    assertThrows(IllegalArgumentException.class, () -> set("{replies: [{}]}"));
    assertThrows(IllegalArgumentException.class, () -> set("{endpoint: 'http://localhost/v1'}"));
    assertThrows(IllegalStateException.class, () -> set("{op: respond, text: hi}"));
    assertNull(events.poll());
  }

  private static final String ASKED =
      "{messages: [{role: system, content: s}, {role: user, content: 'Any talks about Compose?'}]}";

  /** {@link #ASKED}, once the model has called {@code function} and got {@code result}. */
  private static JSONObject afterCall(String function, String result) throws Exception {
    JSONObject request = new JSONObject(ASKED);
    request
        .getJSONArray("messages")
        .put(
            new JSONObject()
                .put("role", "assistant")
                .put("content", JSONObject.NULL)
                .put(
                    "tool_calls",
                    new JSONArray()
                        .put(
                            new JSONObject()
                                .put("id", "c1")
                                .put("function", new JSONObject().put("name", function)))))
        .put(
            new JSONObject()
                .put("role", "tool")
                .put("tool_call_id", "c1")
                .put("content", result));
    return request;
  }

  @Test
  public void aRuleCallsWithWhatWasAsked() throws Exception {
    ReplyRule rule =
        ReplyRule.parse(
            new JSONObject(
                "{match: 'about (\\\\w+)', reply: {functionCalls: "
                    + "[{name: search, arguments: {query: '$1', limit: 3}}]}}"));
    JSONObject reply = rule.replyTo(new JSONObject(ASKED));
    assertEquals(
        "Compose",
        reply
            .getJSONArray("functionCalls")
            .getJSONObject(0)
            .getJSONObject("arguments")
            .getString("query"));
    assertNull(rule.replyTo(new JSONObject("{messages: [{role: user, content: 'Hello'}]}")));
    assertNull(rule.replyTo(afterCall("search", "{}")));
  }

  @Test
  public void aRuleAnswersFromTheFunctionsResult() throws Exception {
    ReplyRule rule =
        ReplyRule.parse(
            new JSONObject(
                "{after: search, reply: {text: 'First ${title} by ${name}.\\n${title:2}'}}"));
    String result =
        "{result: [{title: 'A $1', speakers: [{name: Ann}]}, {title: B}, {title: B}, {title: C}]}";
    assertEquals(
        "First A $1 by Ann.\n- A $1\n- B",
        rule.replyTo(afterCall("search", result)).getString("text"));
    assertNull("nothing found", rule.replyTo(afterCall("search", "{result: []}")));
    assertNull("another function", rule.replyTo(afterCall("other", result)));
    assertNull("not text", rule.replyTo(new JSONObject(ASKED)));
  }

  @Test
  public void aRuleThatCannotWorkIsRefused() {
    assertThrows(IllegalArgumentException.class, () -> set("{rules: [{match: '('}]}"));
    assertThrows(
        IllegalArgumentException.class, () -> set("{rules: [{match: '(', reply: {text: a}}]}"));
    assertThrows(
        IllegalArgumentException.class, () -> set("{rules: [{match: 'a', reply: {text: '$1'}}]}"));
    assertThrows(IllegalArgumentException.class, () -> set("{rules: [{match: 'a', reply: {}}]}"));
  }

  @Test
  public void rulesAnswerEveryTimeAndLeaveTheRestToTheDriver() throws Exception {
    set("{timeoutMs: 50, rules: [{match: '^hello', reply: {text: 'Hi!'}}]}");
    assertEquals(3, (int) DeviceAnswer.status(model));
    assertEquals("Hi!", text(collect(model.generateContentStream("Hello there"))));
    assertEquals("Hi!", text(collect(model.generateContentStream("hello again"))));
    assertThrows(GenAiException.class, () -> collect(model.generateContentStream("Bye")));
    assertEquals("request", nextEvent().getString("op"));
  }

  @Test
  public void aDriverAnswersInPieces() throws Exception {
    set("{status: available}");
    Thread driver =
        new Thread(
            () -> {
              try {
                int id = nextEvent().getInt("promptId");
                set("{op: respond, promptId: " + id + ", delta: 'Two '}");
                set("{op: respond, promptId: " + id + ", delta: 'pieces'}");
                set("{op: respond, promptId: " + id + "}");
              } catch (Exception e) {
                throw new IllegalStateException(e);
              }
            });
    driver.start();
    List<GenerateContentResponse> responses = collect(model.generateContentStream("Hi"));
    driver.join();
    assertEquals("Two pieces", text(responses));
    assertTrue(responses.size() >= 2);
  }

  @Test
  public void aPromptIsCountedByItsText() throws Exception {
    assertEquals(
        5,
        OnDeviceModel.promptTokens(
            new JSONObject(
                "{messages: [{role: system, content: 'Be brief'}, {role: assistant, content: null},"
                    + " {role: user, content: [{type: text, text: '123456789'}]}]}")));
  }
}
