package ee.schimke.composeai.simulator;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.AlarmClock;
import android.provider.MediaStore;
import android.provider.Settings;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowPackageManager;

/**
 * The system apps a device answers common intents with, installed in {@code PackageManager} with
 * an activity and intent filters each, but no code: the documents and photo pickers, the camera,
 * the share sheet, a browser, a dialer, an email app, and the apps a user expects on an emulator
 * (Settings, Contacts, Messages, Calendar, Clock, a gallery, and on a Google image Maps). An app
 * that checks {@code resolveActivity} or {@code queryIntentActivities} before it opens a file
 * picker, a link, a settings screen or a map sees them; when it starts one, {@link SystemPickers},
 * {@link Radios}, {@link DeviceBrowser} or, for the rest, {@link Handoffs} answers in the
 * activity's place, since none of them has a class to run.
 *
 * <p>They are stand-ins, not apps: nothing of theirs is loaded into the app's class loader, so
 * nothing can collide with the app's own classes. A package of the device's other apps ({@code
 * --install}, {@code --apps}) is a real app and wins: a stand-in of the same name is not installed
 * over it, and an intent another app handles goes to that app ({@code DeviceApps}) before {@link
 * Handoffs} sees it.
 */
final class SystemApps {

  static final String DOCUMENTS = "com.android.documentsui";
  static final String MEDIA = "com.android.providers.media.module";
  static final String CAMERA = "com.android.camera2";
  static final String RESOLVER = "com.android.intentresolver";
  static final String BROWSER = "com.android.browser";
  static final String DIALER = "com.android.dialer";
  static final String EMAIL = "com.android.email";
  static final String SETTINGS = "com.android.settings";
  static final String CONTACTS = "com.android.contacts";
  static final String MESSAGING = "com.android.messaging";
  static final String CALENDAR = "com.android.calendar";
  static final String CLOCK = "com.android.deskclock";
  static final String GALLERY = "com.android.gallery3d";
  static final String MAPS = "com.google.android.apps.maps";

  /** The Play Store, whose {@code market:} activity {@code PlayServicesPackages} installs. */
  static final String STORE = "com.android.vending";

  /** {@code MediaStore.ACTION_PICK_IMAGES}, by name: it is API 33. */
  static final String ACTION_PICK_IMAGES = "android.provider.action.PICK_IMAGES";

  /** {@code ContactsContract.Intents.SHOW_OR_CREATE_CONTACT}. */
  static final String ACTION_SHOW_OR_CREATE_CONTACT =
      "com.android.contacts.action.SHOW_OR_CREATE_CONTACT";

  /** {@code ContactsContract.QuickContact.ACTION_QUICK_CONTACT}. */
  static final String ACTION_QUICK_CONTACT = "android.provider.action.QUICK_CONTACT";

  /** The stand-ins installed on this device: a real app of one of these names is not one. */
  private static final java.util.Set<String> STAND_INS =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** What a device names each stand-in, as the share sheet and a picker list it. */
  private static final java.util.Map<String, String> LABELS =
      java.util.Map.ofEntries(
          java.util.Map.entry(DOCUMENTS, "Files"),
          java.util.Map.entry(MEDIA, "Media picker"),
          java.util.Map.entry(CAMERA, "Camera"),
          java.util.Map.entry(RESOLVER, "Share"),
          java.util.Map.entry(BROWSER, "Browser"),
          java.util.Map.entry(DIALER, "Phone"),
          java.util.Map.entry(EMAIL, "Email"),
          java.util.Map.entry(SETTINGS, "Settings"),
          java.util.Map.entry(CONTACTS, "Contacts"),
          java.util.Map.entry(MESSAGING, "Messages"),
          java.util.Map.entry(CALENDAR, "Calendar"),
          java.util.Map.entry(CLOCK, "Clock"),
          java.util.Map.entry(GALLERY, "Gallery"),
          java.util.Map.entry(MAPS, "Maps"));

  /** What a message or an email can carry when shared to it ({@code SEND}). */
  private static final String[] MESSAGE_TYPES = {"text/plain", "image/*", "video/*", "audio/*"};

  private static final String[] ANY_TYPE = {"*/*"};
  private static final String[] NONE = {};
  private static final String[] CONTENT = {"content"};

  /**
   * The settings screens an app opens, each a {@code Settings.ACTION_*}. Those about the radios
   * ({@link Radios}) and the home app ({@code DeviceHome}) are answered there; the rest are
   * handoffs. The ones that name the app take its {@code package:} URI, so each is listed with and
   * without one.
   */
  private static final String[] SETTINGS_ACTIONS = {
    Settings.ACTION_SETTINGS,
    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    Settings.ACTION_APPLICATION_SETTINGS,
    Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS,
    Settings.ACTION_MANAGE_ALL_APPLICATIONS_SETTINGS,
    Settings.ACTION_APP_NOTIFICATION_SETTINGS,
    Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS,
    Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS,
    Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
    Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
    Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS,
    Settings.ACTION_BATTERY_SAVER_SETTINGS,
    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
    Settings.ACTION_MANAGE_WRITE_SETTINGS,
    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
    Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION,
    Settings.ACTION_APP_LOCALE_SETTINGS,
    Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS,
    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
    Settings.ACTION_REQUEST_MANAGE_MEDIA,
    Settings.ACTION_USAGE_ACCESS_SETTINGS,
    Settings.ACTION_ACCESSIBILITY_SETTINGS,
    Settings.ACTION_LOCATION_SOURCE_SETTINGS,
    Settings.ACTION_SECURITY_SETTINGS,
    Settings.ACTION_PRIVACY_SETTINGS,
    Settings.ACTION_BIOMETRIC_ENROLL,
    Settings.ACTION_FINGERPRINT_ENROLL,
    Settings.ACTION_NFC_SETTINGS,
    Settings.ACTION_NFC_PAYMENT_SETTINGS,
    Settings.ACTION_NFCSHARING_SETTINGS,
    Settings.ACTION_VPN_SETTINGS,
    Settings.ACTION_CAST_SETTINGS,
    Settings.ACTION_DATE_SETTINGS,
    Settings.ACTION_LOCALE_SETTINGS,
    Settings.ACTION_INPUT_METHOD_SETTINGS,
    Settings.ACTION_DISPLAY_SETTINGS,
    Settings.ACTION_SOUND_SETTINGS,
    Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
    Settings.ACTION_CAPTIONING_SETTINGS,
    Settings.ACTION_ADD_ACCOUNT,
    Settings.ACTION_SYNC_SETTINGS,
    Settings.ACTION_DEVICE_INFO_SETTINGS,
    Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
    Settings.ACTION_HOME_SETTINGS,
    Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
    Settings.ACTION_WIRELESS_SETTINGS,
    Settings.ACTION_WIFI_SETTINGS,
    Settings.ACTION_BLUETOOTH_SETTINGS,
    Settings.ACTION_AIRPLANE_MODE_SETTINGS,
    Settings.ACTION_DATA_ROAMING_SETTINGS,
    Settings.ACTION_DATA_USAGE_SETTINGS,
  };

  private static final String[] CONTACT_LISTS = {
    "vnd.android.cursor.dir/contact",
    "vnd.android.cursor.dir/person",
    "vnd.android.cursor.dir/phone_v2",
    "vnd.android.cursor.dir/phone",
    "vnd.android.cursor.dir/email_v2",
    "vnd.android.cursor.dir/postal-address_v2",
  };
  private static final String[] CONTACT_ITEMS = {
    "vnd.android.cursor.item/contact",
    "vnd.android.cursor.item/raw_contact",
    "vnd.android.cursor.item/person",
  };
  private static final String[] NEW_CONTACT = {
    "vnd.android.cursor.dir/contact",
    "vnd.android.cursor.dir/raw_contact",
    "vnd.android.cursor.dir/person",
    "vnd.android.cursor.item/contact",
    "vnd.android.cursor.item/person",
  };
  private static final String[] CONTACT_AUTHORITIES = {"com.android.contacts", "contacts"};
  private static final String[] EVENTS = {
    "vnd.android.cursor.item/event", "vnd.android.cursor.dir/event"
  };
  private static final String[] PICTURES = {"image/*", "video/*"};
  private static final String[] PICTURE_LISTS = {
    "vnd.android.cursor.dir/image", "vnd.android.cursor.dir/video"
  };

  static void install(Context context) {
    ShadowPackageManager packages = Shadow.extract(context.getPackageManager());
    PackageManager manager = context.getPackageManager();
    installPickers(packages, manager);
    installHandlers(packages, manager);
    installSettings(packages, manager);
    FormFactor form = FormFactor.current();
    if (form != FormFactor.CAR) installClock(packages, manager);
    if (form == FormFactor.WEAR || form == FormFactor.CAR || form == FormFactor.TV) return;
    installContacts(packages, manager);
    installMessaging(packages, manager);
    installCalendar(packages, manager);
    installGallery(packages, manager);
    if (SystemImageProfile.current().hasGms()) installMaps(packages, manager);
  }

  /**
   * Whether [packageName] is one of these stand-ins, which run nothing: one this device installed,
   * not a real app of the same name (the app itself, or one of the device's other apps).
   */
  static boolean isSystemApp(String packageName) {
    return packageName != null && STAND_INS.contains(packageName);
  }

  /** Records that [pkg] is a stand-in on this device ({@code PlayServicesPackages}' store). */
  static void standIn(String pkg, boolean installed) {
    if (installed) STAND_INS.add(pkg);
    else STAND_INS.remove(pkg);
  }

  /**
   * The stand-in that [intent] starts: its component's package, when that is one of these, or the
   * first of these that resolves it. Null when it names anything else, or one of [context]'s own
   * activities takes it, as the app's own handler wins.
   */
  static String standInFor(Intent intent, Context context) {
    if (intent.getComponent() != null) {
      String pkg = intent.getComponent().getPackageName();
      return isSystemApp(pkg) ? pkg : null;
    }
    String own = context.getPackageName();
    if (intent.getPackage() != null && !isSystemApp(intent.getPackage())) return null;
    String standIn = null;
    for (ResolveInfo info : context.getPackageManager().queryIntentActivities(intent, 0)) {
      if (info.activityInfo == null) continue;
      String pkg = info.activityInfo.packageName;
      if (pkg.equals(own)) return null;
      if (!isSystemApp(pkg)) return null;
      if (standIn == null) standIn = pkg;
    }
    return standIn;
  }

  /** The documents and photo pickers and the camera, which {@link SystemPickers} answers. */
  private static void installPickers(ShadowPackageManager packages, PackageManager manager) {
    String[] documentActions = {
      Intent.ACTION_OPEN_DOCUMENT,
      Intent.ACTION_CREATE_DOCUMENT,
      Intent.ACTION_GET_CONTENT,
      Intent.ACTION_OPEN_DOCUMENT_TREE
    };
    activity(
        packages,
        manager,
        DOCUMENTS,
        "com.android.documentsui.picker.PickActivity",
        filter(documentActions, new String[] {Intent.CATEGORY_OPENABLE}, NONE, ANY_TYPE),
        filter(documentActions, NONE, NONE, ANY_TYPE),
        filter(documentActions, NONE, NONE, NONE));
    activity(
        packages,
        manager,
        MEDIA,
        "com.android.providers.media.photopicker.PhotoPickerActivity",
        filter(new String[] {ACTION_PICK_IMAGES}, NONE, NONE, PICTURES),
        filter(new String[] {ACTION_PICK_IMAGES}, NONE, NONE, NONE));
    activity(
        packages,
        manager,
        CAMERA,
        "com.android.camera.CaptureActivity",
        filter(
            new String[] {
              MediaStore.ACTION_IMAGE_CAPTURE,
              MediaStore.ACTION_VIDEO_CAPTURE,
              MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA,
              MediaStore.INTENT_ACTION_VIDEO_CAMERA
            },
            NONE,
            NONE,
            NONE));
  }

  /** The share sheet, the browser, the dialer and email: handoffs, or the device's browser. */
  private static void installHandlers(ShadowPackageManager packages, PackageManager manager) {
    activity(
        packages,
        manager,
        RESOLVER,
        "com.android.intentresolver.ChooserActivity",
        filter(new String[] {Intent.ACTION_CHOOSER}, NONE, NONE, NONE),
        filter(
            new String[] {Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE},
            NONE,
            NONE,
            ANY_TYPE));
    activity(
        packages,
        manager,
        BROWSER,
        "com.android.browser.BrowserActivity",
        filter(
            new String[] {Intent.ACTION_VIEW},
            new String[] {Intent.CATEGORY_BROWSABLE},
            new String[] {"http", "https"},
            NONE));
    activity(
        packages,
        manager,
        DIALER,
        "com.android.dialer.DialtactsActivity",
        filter(
            new String[] {Intent.ACTION_DIAL, Intent.ACTION_VIEW, Intent.ACTION_CALL},
            new String[] {Intent.CATEGORY_BROWSABLE},
            new String[] {"tel"},
            NONE));
    activity(
        packages,
        manager,
        EMAIL,
        "com.android.email.activity.ComposeActivity",
        filter(
            new String[] {Intent.ACTION_SENDTO, Intent.ACTION_VIEW},
            new String[] {Intent.CATEGORY_BROWSABLE},
            new String[] {"mailto"},
            NONE),
        // Shared to: an email with the text or the files attached, as Gmail and AOSP Email take.
        filter(
            new String[] {Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE},
            NONE,
            NONE,
            ANY_TYPE));
  }

  /** Settings' screens, with and without the {@code package:} URI that names an app. */
  private static void installSettings(ShadowPackageManager packages, PackageManager manager) {
    activity(
        packages,
        manager,
        SETTINGS,
        "com.android.settings.Settings",
        filter(SETTINGS_ACTIONS, NONE, NONE, NONE),
        filter(SETTINGS_ACTIONS, NONE, new String[] {"package"}, NONE));
  }

  /** The clock's alarms and timers ({@code AlarmClock}), on a phone and on a watch. */
  private static void installClock(ShadowPackageManager packages, PackageManager manager) {
    activity(
        packages,
        manager,
        CLOCK,
        "com.android.deskclock.HandleApiCalls",
        filter(
            new String[] {
              AlarmClock.ACTION_SET_ALARM,
              AlarmClock.ACTION_SHOW_ALARMS,
              AlarmClock.ACTION_DISMISS_ALARM,
              AlarmClock.ACTION_SNOOZE_ALARM,
              AlarmClock.ACTION_SET_TIMER,
              AlarmClock.ACTION_SHOW_TIMERS,
              AlarmClock.ACTION_DISMISS_TIMER
            },
            NONE,
            NONE,
            NONE));
  }

  /** Picking, adding and showing a contact ({@code ContactsContract.Intents}). */
  private static void installContacts(ShadowPackageManager packages, PackageManager manager) {
    String[] pick = {Intent.ACTION_PICK};
    String[] create = {Intent.ACTION_INSERT, Intent.ACTION_INSERT_OR_EDIT};
    String[] show = {Intent.ACTION_VIEW, Intent.ACTION_EDIT, ACTION_QUICK_CONTACT};
    activity(
        packages,
        manager,
        CONTACTS,
        "com.android.contacts.activities.PeopleActivity",
        filter(pick, NONE, NONE, CONTACT_LISTS),
        filter(pick, NONE, CONTENT, CONTACT_AUTHORITIES, NONE),
        filter(create, NONE, NONE, NEW_CONTACT),
        filter(show, NONE, NONE, CONTACT_ITEMS),
        filter(show, NONE, CONTENT, CONTACT_AUTHORITIES, NONE),
        filter(
            new String[] {ACTION_SHOW_OR_CREATE_CONTACT},
            NONE,
            new String[] {"mailto", "tel"},
            NONE));
  }

  /** A text message to a number ({@code sms:}, {@code smsto:}, {@code mms:}, {@code mmsto:}). */
  private static void installMessaging(ShadowPackageManager packages, PackageManager manager) {
    activity(
        packages,
        manager,
        MESSAGING,
        "com.android.messaging.ui.conversation.LaunchConversationActivity",
        filter(
            new String[] {Intent.ACTION_SENDTO, Intent.ACTION_VIEW},
            new String[] {Intent.CATEGORY_BROWSABLE},
            new String[] {"sms", "smsto", "mms", "mmsto"},
            NONE),
        // Shared to: a new message with the text or the media, as a device's Messages takes.
        filter(
            new String[] {Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE},
            NONE,
            NONE,
            MESSAGE_TYPES));
  }

  /** Adding, editing and showing an event ({@code CalendarContract}), and a day of the calendar. */
  private static void installCalendar(ShadowPackageManager packages, PackageManager manager) {
    String[] actions = {Intent.ACTION_INSERT, Intent.ACTION_EDIT, Intent.ACTION_VIEW};
    activity(
        packages,
        manager,
        CALENDAR,
        "com.android.calendar.AllInOneActivity",
        filter(actions, NONE, NONE, EVENTS),
        filter(
            new String[] {Intent.ACTION_VIEW},
            NONE,
            CONTENT,
            new String[] {"com.android.calendar"},
            NONE));
  }

  /** Showing a picture or a video, and picking one from the media store. */
  private static void installGallery(ShadowPackageManager packages, PackageManager manager) {
    String[] pick = {Intent.ACTION_PICK};
    activity(
        packages,
        manager,
        GALLERY,
        "com.android.gallery3d.app.GalleryActivity",
        filter(new String[] {Intent.ACTION_VIEW}, NONE, NONE, PICTURES),
        filter(pick, NONE, NONE, PICTURES),
        filter(pick, NONE, NONE, PICTURE_LISTS),
        filter(pick, NONE, CONTENT, new String[] {"media"}, NONE));
  }

  /** Google Maps' places and directions, on a Google image only, as an AOSP one has no maps. */
  private static void installMaps(ShadowPackageManager packages, PackageManager manager) {
    activity(
        packages,
        manager,
        MAPS,
        "com.google.android.maps.MapsActivity",
        filter(
            new String[] {Intent.ACTION_VIEW},
            new String[] {Intent.CATEGORY_BROWSABLE},
            new String[] {"geo", "google.navigation", "google.streetview"},
            NONE));
  }

  /**
   * Installs [pkg] as a system app signed with the platform key, with the activity [name] and its
   * [filters], unless a package of that name is already installed: one of the device's other apps,
   * which is the real thing. Only an installed stand-in counts as one ({@link #isSystemApp}).
   */
  private static void activity(
      ShadowPackageManager packages,
      PackageManager manager,
      String pkg,
      String name,
      IntentFilter... filters) {
    if (installed(manager, pkg)) return;
    ApplicationInfo application = new ApplicationInfo();
    application.packageName = pkg;
    application.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
    application.enabled = true;
    application.nonLocalizedLabel = LABELS.get(pkg);
    PackageInfo info = new PackageInfo();
    info.packageName = pkg;
    info.applicationInfo = application;
    // Signed with the platform key, as a device's system apps are: AppAuth's BrowserSelector (and
    // anything that pins a browser's certificate) reads GET_SIGNATURES of each browser it finds.
    PackageSignatures.apply(info, ApkSigners.platform());
    packages.installPackage(info);
    addActivity(packages, application, new ComponentName(pkg, name), filters);
    STAND_INS.add(pkg);
  }

  /** Adds the exported activity [component] of [application], with [filters] and no others. */
  static void addActivity(
      ShadowPackageManager packages,
      ApplicationInfo application,
      ComponentName component,
      IntentFilter... filters) {
    ActivityInfo activity = packages.addActivityIfNotPresent(component);
    activity.exported = true;
    activity.applicationInfo = application;
    packages.addOrUpdateActivity(activity);
    // Replaced, not added to: a package synced again (Play services' state) keeps one set.
    packages.clearIntentFilterForActivity(component);
    for (IntentFilter filter : filters) packages.addIntentFilterForActivity(component, filter);
  }

  private static boolean installed(PackageManager manager, String pkg) {
    try {
      manager.getPackageInfo(pkg, 0);
      return true;
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  static IntentFilter filter(
      String[] actions, String[] categories, String[] schemes, String[] types) {
    return filter(actions, categories, schemes, NONE, types);
  }

  private static IntentFilter filter(
      String[] actions,
      String[] categories,
      String[] schemes,
      String[] authorities,
      String[] types) {
    IntentFilter filter = new IntentFilter();
    for (String action : actions) filter.addAction(action);
    filter.addCategory(Intent.CATEGORY_DEFAULT);
    for (String category : categories) filter.addCategory(category);
    for (String scheme : schemes) filter.addDataScheme(scheme);
    for (String authority : authorities) filter.addDataAuthority(authority, null);
    for (String type : types) {
      try {
        filter.addDataType(type);
      } catch (IntentFilter.MalformedMimeTypeException e) {
        throw new IllegalArgumentException(type, e);
      }
    }
    return filter;
  }

  private SystemApps() {}
}
