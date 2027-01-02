package ee.schimke.composeai.simulator.apksim.host;

import android.app.Activity;
import android.app.Application;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import dev.apksim.plugin.ActivityHandler;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Tells the bridge what the app asks of the system that a desktop does: open a link, write a mail, share, pick a file or
 * a place to save one, use the camera, and what the app copies. Each is a line {@value #MARK} and JSON on stderr, in the shape of the
 * simulator's own events. {@code plugin host pick} answers a picker, and {@code plugin host clip} sets the clipboard.
 */
public final class HostPlugin implements ApksimPlugin {
  /** AgloseHost.MARK reads it. */
  static final String MARK = "[host] ";

  /** The system property that says where the files of a share are copied to. AgloseHost sets it. */
  static final String DIR = "composeai.simulator.hostDir";

  private static final Set<String> LINKS = Set.of("http", "https", "mailto", "tel", "sms", "smsto");
  private static final Set<String> OPENS = Set.of(Intent.ACTION_VIEW, Intent.ACTION_SENDTO, Intent.ACTION_DIAL);
  private static final Set<String> SHARES = Set.of(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, Intent.ACTION_CHOOSER);

  /** The device's shared storage, as its documents provider names it. */
  private static final String DOCUMENTS = "com.android.externalstorage.documents";
  private static final String DOWNLOADS = "primary:Download";

  /** stderr itself, whatever the app has made of System.err. */
  private final PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.err), true, StandardCharsets.UTF_8);

  /** A picker that waits for its answer; on the main thread only. */
  private record Picker(String kind, Intent intent, ActivityHandler.Result result) {}

  private final Map<Integer, Picker> waiting = new HashMap<>();
  private int lastPicker;
  private int lastShare;
  private Application app;

  @Override
  public void onInstall(PluginContext context) {
    app = context.application();
    context.addActivity(this::takes, this::started);
    context.addCommand(this::command);
    ClipboardManager clipboard = app.getSystemService(ClipboardManager.class);
    clipboard.addPrimaryClipChangedListener(() -> copied(clipboard));
    watchCameras(app.getSystemService(CameraManager.class));
  }

  private boolean takes(Intent intent) {
    String action = intent.getAction();
    if (action == null || intent.getComponent() != null) return false;
    String scheme = scheme(intent);
    return (pickerKind(action, scheme) != null || SHARES.contains(action) || OPENS.contains(action) && LINKS.contains(scheme)) && !isTheApps(intent);
  }

  private void started(Activity from, Intent intent, ActivityHandler.Result result) {
    String kind = pickerKind(intent.getAction(), scheme(intent));
    if (kind != null) {
      pick(kind, intent, result);
      return;
    }
    if (SHARES.contains(intent.getAction())) share(intent);
    else say(handoff(intent));
    result.set(Activity.RESULT_CANCELED, null);
  }

  private static String scheme(Intent intent) {
    return intent.getScheme() == null ? "" : intent.getScheme().toLowerCase(java.util.Locale.ROOT);
  }

  private String command(String[] args) throws IOException {
    return switch (args.length == 0 ? "" : args[0]) {
      case "pick" -> answer(args);
      case "clip" -> clip(args);
      default -> "usage: plugin host pick|clip ...";
    };
  }

  /** Whether the app has an activity of its own for it, which apksim then starts. */
  private boolean isTheApps(Intent intent) {
    if (app.getPackageName().equals(intent.getPackage())) return true;
    if (Intent.ACTION_CHOOSER.equals(intent.getAction())) return false;
    for (ResolveInfo found : app.getPackageManager().queryIntentActivities(intent, 0)) {
      if (found.activityInfo != null && app.getPackageName().equals(found.activityInfo.packageName)) return true;
    }
    return false;
  }

  private static JSONObject handoff(Intent intent) {
    try {
      JSONObject of = new JSONObject().put("action", intent.getAction());
      if (intent.getData() != null) of.put("data", intent.getDataString());
      return new JSONObject().put("event", "handoff").put("intent", of);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  // ---- sharing ----------------------------------------------------------------------------------

  private void share(Intent asked) {
    Intent inner = Intent.ACTION_CHOOSER.equals(asked.getAction()) ? asked.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class) : asked;
    Intent sent = inner == null ? asked : inner;
    JSONObject event = handoff(sent);
    // A chooser of who opens a link is that link.
    if (!SHARES.contains(String.valueOf(sent.getAction()))) {
      say(event);
      return;
    }
    CharSequence text = sent.getCharSequenceExtra(Intent.EXTRA_TEXT);
    put(event, "text", text == null ? null : text.toString());
    List<Uri> streams = streams(sent);
    if (streams.isEmpty()) {
      say(event);
      return;
    }
    int id = ++lastShare;
    // Not on the main thread: a file can be large, and the app's own provider may want that thread.
    Thread copying = new Thread(() -> {
      JSONArray files = new JSONArray();
      for (Uri stream : streams) {
        try {
          files.put(new JSONObject().put("hostPath", copy(stream, id, files.length()).toString()));
        } catch (IOException | JSONException | RuntimeException e) {
          out.println("host plugin: could not read the shared " + stream.getScheme() + " file: " + e);
        }
      }
      if (files.length() == 0 && text == null) return;
      if (files.length() > 0) put(event, "files", files);
      say(event);
    }, "host-share");
    copying.setDaemon(true);
    copying.start();
  }

  private static List<Uri> streams(Intent sent) {
    List<Uri> streams = new ArrayList<>();
    if (Intent.ACTION_SEND_MULTIPLE.equals(sent.getAction())) {
      List<Uri> many = sent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class);
      if (many != null) streams.addAll(many);
    } else {
      Uri one = sent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
      if (one != null) streams.add(one);
    }
    streams.removeIf(java.util.Objects::isNull);
    return streams;
  }

  /** A copy of the file at {@code from}, by the name its provider gives it, where the shell may read it. */
  private Path copy(Uri from, int share, int index) throws IOException {
    Path folder = Path.of(System.getProperty(DIR, System.getProperty("java.io.tmpdir")), "shared-" + share + "-" + index);
    Files.createDirectories(folder);
    Path to = folder.resolve(name(from));
    try (InputStream in = app.getContentResolver().openInputStream(from)) {
      if (in == null) throw new IOException("nothing there");
      Files.copy(in, to);
    }
    return to;
  }

  private String name(Uri of) {
    String name = null;
    if (ContentResolver.SCHEME_CONTENT.equals(of.getScheme())) {
      try (Cursor row = app.getContentResolver().query(of, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
        if (row != null && row.moveToFirst()) name = row.getString(0);
      } catch (RuntimeException e) {
        // A provider with no such column: its address has a name too.
      }
    }
    if (name == null) name = of.getLastPathSegment();
    name = name == null ? "" : name.substring(name.lastIndexOf('/') + 1).replaceAll("\\p{Cntrl}", "");
    return name.isBlank() || name.equals(".") || name.equals("..") ? "shared" : name;
  }

  // ---- pickers ----------------------------------------------------------------------------------

  private static String pickerKind(String action, String scheme) {
    return switch (action) {
      case Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT -> "open";
      case MediaStore.ACTION_PICK_IMAGES -> "media";
      // Of a contact or another app's list, not a file.
      case Intent.ACTION_PICK -> scheme.isEmpty() || scheme.equals("content") ? "media" : null;
      case Intent.ACTION_CREATE_DOCUMENT -> "create";
      case Intent.ACTION_OPEN_DOCUMENT_TREE -> "tree";
      default -> null;
    };
  }

  private void pick(String kind, Intent intent, ActivityHandler.Result result) {
    int id = ++lastPicker;
    waiting.put(id, new Picker(kind, intent, result));
    JSONObject event = new JSONObject();
    put(event, "event", "pick");
    put(event, "waiting", true);
    put(event, "id", id);
    put(event, "kind", kind);
    put(event, "title", intent.getStringExtra(Intent.EXTRA_TITLE));
    put(event, "mime", intent.getType());
    put(event, "multiple", intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) || intent.hasExtra(MediaStore.EXTRA_PICK_IMAGES_MAX));
    say(event);
  }

  /**
   * {@code pick ID cancel}, or {@code pick ID [FILE...]}, each file's path in base64. With none, a picker of a
   * place gets one in Download. Answers {@code picked}, and the document's id for a file to save.
   */
  private String answer(String[] args) throws IOException {
    if (args.length < 2) return "usage: plugin host pick ID [cancel | BASE64-PATH...]";
    Picker picker = waiting.get(Integer.parseInt(args[1]));
    if (picker == null) return "error: no picker " + args[1] + " is waiting";
    List<String> given = Arrays.asList(args).subList(2, args.length);
    if (given.equals(List.of("cancel"))) return deliver(args[1], picker, null, "cancelled");
    if (picker.kind.equals("create") || picker.kind.equals("tree")) {
      if (!given.isEmpty()) return "error: this picker chooses a place in the device's Download folder, not a file";
      return place(args[1], picker);
    }
    if (given.isEmpty()) return "error: this picker needs a file";
    List<Uri> files = new ArrayList<>();
    for (String path : given) {
      Path file = Path.of(new String(Base64.getDecoder().decode(path), StandardCharsets.UTF_8));
      if (!Files.isReadable(file)) return "error: cannot read " + file;
      files.add(document(file));
    }
    Intent result = new Intent().addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
    if (files.size() == 1) result.setData(files.get(0));
    // As a device's picker: several are only here.
    ClipData clip = ClipData.newRawUri(null, files.get(0));
    for (Uri more : files.subList(1, files.size())) clip.addItem(new ClipData.Item(more));
    result.setClipData(clip);
    return deliver(args[1], picker, result, "picked");
  }

  /** A document of the device's storage that is {@code file}, by a link in a hidden folder there: nothing is copied. */
  private static Uri document(Path file) throws IOException {
    Path storage = Environment.getExternalStorageDirectory().toPath();
    Path folder = Files.createDirectories(storage.resolve(".picked").resolve(java.util.UUID.randomUUID().toString()));
    Path link = Files.createSymbolicLink(folder.resolve(file.getFileName().toString()), file.toAbsolutePath());
    return DocumentsContract.buildDocumentUri(DOCUMENTS, "primary:" + storage.relativize(link));
  }

  private String place(String id, Picker picker) throws IOException {
    File downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
    if (!downloads.isDirectory() && !downloads.mkdirs()) return "error: the device has no Download folder";
    int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION;
    if (picker.kind.equals("tree")) {
      Uri tree = DocumentsContract.buildTreeDocumentUri(DOCUMENTS, DOWNLOADS);
      return deliver(id, picker, new Intent().setData(tree).addFlags(flags | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION), "picked");
    }
    String type = picker.intent.getType() == null ? "application/octet-stream" : picker.intent.getType();
    String title = picker.intent.getStringExtra(Intent.EXTRA_TITLE);
    Uri made = DocumentsContract.createDocument(
        app.getContentResolver(), DocumentsContract.buildDocumentUri(DOCUMENTS, DOWNLOADS), type, title == null || title.isBlank() ? "Untitled" : title);
    if (made == null) return "error: the file could not be made";
    String document = Base64.getEncoder().encodeToString(DocumentsContract.getDocumentId(made).getBytes(StandardCharsets.UTF_8));
    return deliver(id, picker, new Intent().setData(made).addFlags(flags), "picked " + document);
  }

  private String deliver(String id, Picker picker, Intent result, String answer) {
    waiting.remove(Integer.parseInt(id));
    picker.result.set(result == null ? Activity.RESULT_CANCELED : Activity.RESULT_OK, result);
    return answer;
  }

  // ---- the camera -------------------------------------------------------------------------------

  /** Says when the first camera opens and the last one closes. */
  private void watchCameras(CameraManager cameras) {
    if (cameras == null) return;
    Set<String> open = new HashSet<>();
    cameras.registerAvailabilityCallback(new CameraManager.AvailabilityCallback() {
      @Override
      public void onCameraUnavailable(String id) {
        if (open.add(id) && open.size() == 1) camera("open", facing(cameras, id));
      }

      @Override
      public void onCameraAvailable(String id) {
        if (open.remove(id) && open.isEmpty()) camera("closed", null);
      }
    }, new Handler(Looper.getMainLooper()));
  }

  private void camera(String state, String facing) {
    JSONObject event = new JSONObject();
    put(event, "event", "camera");
    put(event, "state", state);
    put(event, "facing", facing);
    say(event);
  }

  private static String facing(CameraManager cameras, String id) {
    try {
      Integer facing = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
      return facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "back";
    } catch (CameraAccessException | IllegalArgumentException e) {
      return "back";
    }
  }

  // ---- the clipboard ----------------------------------------------------------------------------

  private void copied(ClipboardManager clipboard) {
    ClipData clip = clipboard.getPrimaryClip();
    if (clip == null || clip.getItemCount() == 0) return;
    CharSequence text = clip.getItemAt(0).coerceToText(app);
    if (text == null || text.isEmpty()) return;
    JSONObject event = new JSONObject();
    put(event, "event", "clipboard");
    put(event, "text", text.toString());
    say(event);
  }

  /** {@code clip BASE64}: apksim's own `clipboard set` takes one line. */
  private String clip(String[] args) {
    if (args.length != 2) return "usage: plugin host clip BASE64-TEXT";
    String text = new String(Base64.getDecoder().decode(args[1]), StandardCharsets.UTF_8);
    app.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("desktop", text));
    return "ok";
  }

  private void say(JSONObject event) {
    out.println(MARK + event);
  }

  private static void put(JSONObject to, String key, Object value) {
    try {
      to.put(key, value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
