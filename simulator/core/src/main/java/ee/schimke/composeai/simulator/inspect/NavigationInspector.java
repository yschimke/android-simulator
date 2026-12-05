package ee.schimke.composeai.simulator.inspect;

import android.app.Activity;
import android.app.Application;
import android.content.res.Resources;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * In-sandbox navigation inspector: reads Jetpack Navigation ({@code NavController} / {@code
 * NavGraph} / {@code NavDestination} / back stack), AndroidX {@code FragmentManager}, and the
 * simulator's activity stack to enumerate declared screens and track exploration progress.
 *
 * <p>Has no compile-time reference to AndroidX Navigation or Fragment so an app without either
 * links nothing extra; every call into them is reflective and fails closed.
 */
public final class NavigationInspector {

  private static final String LISTENER_INTERFACE =
      "androidx.navigation.NavController$OnDestinationChangedListener";
  private static final String NAV_GRAPH_CLASS = "androidx.navigation.NavGraph";
  private static final String DIALOG_FRAGMENT_CLASS = "androidx.fragment.app.DialogFragment";
  private static final int MAX_ARG_VALUE_LEN = 200;

  /** Live {@code NavController}s weakly held; value is whether a listener was attached. */
  private static final Map<Object, Boolean> controllers = new WeakHashMap<>();

  private static final Set<String> visitedDestinations = new LinkedHashSet<>();
  private static final Set<String> visitedActivities = new LinkedHashSet<>();
  private static final Set<String> visitedFragments = new LinkedHashSet<>();
  private static final List<Consumer<JSONObject>> listeners = new CopyOnWriteArrayList<>();

  private static volatile Resources resources;

  private NavigationInspector() {}

  /** Supplies the app's resources so destination and fragment ids resolve to entry names. */
  public static void attach(Application app) {
    resources = app == null ? null : app.getResources();
  }

  /**
   * Called by {@link NavigationHook} at the end of {@code NavController.<init>(Context)}, and by
   * fallback scans of view tags and {@code NavHostFragment}s. Never throws.
   */
  public static void registerController(Object controller) {
    if (controller == null) return;
    boolean attachListener;
    synchronized (controllers) {
      Boolean existing = controllers.get(controller);
      if (Boolean.TRUE.equals(existing)) return;
      controllers.put(controller, Boolean.TRUE);
      attachListener = true;
    }
    if (attachListener) {
      boolean attached = attachDestinationListener(controller);
      if (!attached) {
        synchronized (controllers) {
          if (controllers.containsKey(controller)) controllers.put(controller, Boolean.FALSE);
        }
      }
    }
  }

  /** Registers [listener] to receive {@code navigation} event payloads as destinations change. */
  public static void addListener(Consumer<JSONObject> listener) {
    if (listener != null) listeners.add(listener);
  }

  public static void removeListener(Consumer<JSONObject> listener) {
    listeners.remove(listener);
  }

  /** Records an activity becoming active on screen. */
  public static void recordActivity(String className) {
    if (className == null || className.isEmpty()) return;
    synchronized (visitedActivities) {
      visitedActivities.add(className);
    }
  }

  /** Clears recorded progress (visited destinations, activities, fragments). */
  public static void clear() {
    synchronized (visitedDestinations) {
      visitedDestinations.clear();
    }
    synchronized (visitedActivities) {
      visitedActivities.clear();
    }
    synchronized (visitedFragments) {
      visitedFragments.clear();
    }
  }

  /** Resets all static state; for tests. */
  static void reset() {
    clear();
    synchronized (controllers) {
      controllers.clear();
    }
    listeners.clear();
    resources = null;
  }

  /** What {@link NavigationHook} decided for {@code NavController}; null before it loaded. */
  public static String hookStatus() {
    return System.getProperty(NavigationHook.STATUS_PROPERTY);
  }

  /**
   * Snapshots the current navigation state and coverage across all known {@code NavController}s,
   * active {@code Fragment}s, and activities.
   */
  public static JSONObject snapshot(
      Application app,
      Activity topActivity,
      List<String> activityBackStack,
      List<String> declaredActivities)
      throws JSONException {
    return snapshotInternal(app, topActivity, activityBackStack, declaredActivities);
  }

  static JSONObject snapshotInternal(
      Application app,
      Object topActivity,
      List<String> activityBackStack,
      List<String> declaredActivities)
      throws JSONException {
    if (app != null && resources == null) resources = app.getResources();
    if (topActivity != null) {
      recordActivity(topActivity.getClass().getName());
      if (app != null && topActivity instanceof Activity act) {
        discoverControllersFromViewTree(app, act);
      }
    }

    JSONArray fragmentsJson = new JSONArray();
    Integer fragmentBackStack = null;
    if (topActivity != null) {
      fragmentBackStack = inspectFragments(topActivity, fragmentsJson);
    }

    List<Object> liveControllers;
    synchronized (controllers) {
      liveControllers = new ArrayList<>(controllers.keySet());
    }

    JSONArray controllersJson = new JSONArray();
    Set<String> allDeclaredDestinations = new LinkedHashSet<>();
    for (Object controller : liveControllers) {
      JSONObject described = describeController(controller, allDeclaredDestinations);
      if (described != null) controllersJson.put(described);
    }

    JSONObject result = new JSONObject();
    result.put("activity", topActivity == null ? JSONObject.NULL : topActivity.getClass().getName());
    result.put("activityBackStack", new JSONArray(activityBackStack == null ? List.of() : activityBackStack));
    String hook = hookStatus();
    if (hook != null) result.put("hook", hook);
    result.put("controllers", controllersJson);
    result.put("fragments", fragmentsJson);
    if (fragmentBackStack != null) result.put("fragmentBackStack", fragmentBackStack);
    result.put("coverage", buildCoverage(allDeclaredDestinations, declaredActivities));
    return result;
  }

  private static JSONObject buildCoverage(
      Set<String> allDeclaredDestinations, List<String> declaredActivities) throws JSONException {
    Set<String> visitedDestCopy;
    synchronized (visitedDestinations) {
      visitedDestCopy = new LinkedHashSet<>(visitedDestinations);
    }
    Set<String> visitedActCopy;
    synchronized (visitedActivities) {
      visitedActCopy = new LinkedHashSet<>(visitedActivities);
    }
    Set<String> visitedFragCopy;
    synchronized (visitedFragments) {
      visitedFragCopy = new LinkedHashSet<>(visitedFragments);
    }

    List<String> unvisitedDest = new ArrayList<>();
    int matchedDest = 0;
    for (String key : allDeclaredDestinations) {
      if (visitedDestCopy.contains(key)) matchedDest++;
      else unvisitedDest.add(key);
    }

    List<String> allAct = declaredActivities == null ? List.of() : declaredActivities;
    List<String> unvisitedAct = new ArrayList<>();
    int matchedAct = 0;
    for (String act : allAct) {
      if (visitedActCopy.contains(act)) matchedAct++;
      else unvisitedAct.add(act);
    }

    JSONObject coverage = new JSONObject();
    coverage.put("destinationsVisited", matchedDest);
    coverage.put("destinationsTotal", allDeclaredDestinations.size());
    coverage.put("visitedDestinations", new JSONArray(visitedDestCopy));
    coverage.put("unvisitedDestinations", new JSONArray(unvisitedDest));
    coverage.put("activitiesVisited", matchedAct);
    coverage.put("activitiesTotal", allAct.size());
    coverage.put("unvisitedActivities", new JSONArray(unvisitedAct));
    coverage.put("fragmentsVisited", new JSONArray(visitedFragCopy));
    return coverage;
  }

  private static boolean attachDestinationListener(Object controller) {
    try {
      ClassLoader loader = controller.getClass().getClassLoader();
      Class<?> listenerType = Class.forName(LISTENER_INTERFACE, false, loader);
      Method addMethod =
          controller.getClass().getMethod("addOnDestinationChangedListener", listenerType);
      Object proxy =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {listenerType},
              (p, method, args) -> {
                if ("onDestinationChanged".equals(method.getName())
                    && args != null
                    && args.length >= 2) {
                  onDestinationChanged(
                      args[0], args[1], args.length >= 3 && args[2] instanceof Bundle b ? b : null);
                  return null;
                }
                if ("equals".equals(method.getName()) && args != null && args.length == 1) {
                  return p == args[0];
                }
                if ("hashCode".equals(method.getName())) return System.identityHashCode(p);
                if ("toString".equals(method.getName())) return "NavigationInspectorListener";
                return null;
              });
      addMethod.invoke(controller, proxy);
      return true;
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static void onDestinationChanged(
      Object controller, Object destination, Bundle arguments) {
    if (destination == null) return;
    try {
      String key = destinationKey(destination);
      if (key != null) {
        synchronized (visitedDestinations) {
          visitedDestinations.add(key);
        }
      }
      if (listeners.isEmpty()) return;

      JSONObject destJson = describeDestination(destination, false);
      if (arguments != null && !arguments.isEmpty()) {
        JSONObject argsJson = bundleToJson(arguments);
        if (argsJson.length() > 0) destJson.put("arguments", argsJson);
      }

      Set<String> declared = new LinkedHashSet<>();
      Object graph = invokeOrNull(controller, "getGraph");
      if (graph != null) collectDestinationKeys(graph, declared, Collections.newSetFromMap(new IdentityHashMap<>()));
      int visitedCount = 0;
      synchronized (visitedDestinations) {
        for (String k : declared) {
          if (visitedDestinations.contains(k)) visitedCount++;
        }
      }

      JSONObject event = new JSONObject();
      event.put("source", "navController");
      event.put("destination", destJson);
      event.put("backStackDepth", leafBackStack(controller).size());
      if (!declared.isEmpty()) {
        event.put("visited", visitedCount);
        event.put("total", declared.size());
      }
      for (Consumer<JSONObject> l : listeners) {
        try {
          l.accept(event);
        } catch (RuntimeException ignored) {
          // Listener failure must never disrupt app navigation.
        }
      }
    } catch (Throwable ignored) {
      // Inspection must never disrupt app navigation.
    }
  }

  private static JSONObject describeController(
      Object controller, Set<String> allDeclaredDestinations) {
    try {
      JSONObject json = new JSONObject();
      json.put("class", controller.getClass().getName());

      Object currentDest = invokeOrNull(controller, "getCurrentDestination");
      if (currentDest != null) {
        String key = destinationKey(currentDest);
        if (key != null) {
          synchronized (visitedDestinations) {
            visitedDestinations.add(key);
          }
        }
      }

      Object graph = invokeOrNull(controller, "getGraph");
      if (graph != null) {
        JSONObject graphJson = new JSONObject();
        int graphId = invokeInt(graph, "getId", 0);
        if (graphId != 0) {
          graphJson.put("id", graphId);
          String idName = resourceEntryName(graphId);
          if (idName != null) graphJson.put("idName", idName);
        }
        String graphRoute = invokeString(graph, "getRoute");
        if (graphRoute != null) graphJson.put("route", graphRoute);
        int startId = invokeInt(graph, "getStartDestinationId", 0);
        if (startId != 0) {
          graphJson.put("startDestinationId", startId);
          String startName = resourceEntryName(startId);
          if (startName != null) graphJson.put("startDestinationIdName", startName);
        }
        String startRoute = invokeString(graph, "getStartDestinationRoute");
        if (startRoute != null) graphJson.put("startDestinationRoute", startRoute);

        JSONArray destsJson = new JSONArray();
        walkGraph(
            graph,
            destsJson,
            allDeclaredDestinations,
            Collections.newSetFromMap(new IdentityHashMap<>()));
        graphJson.put("destinations", destsJson);
        json.put("graph", graphJson);
      }

      if (currentDest != null) {
        JSONObject currentJson = describeDestination(currentDest, false);
        Object currentEntry = invokeOrNull(controller, "getCurrentBackStackEntry");
        Object argsObj = currentEntry == null ? null : invokeOrNull(currentEntry, "getArguments");
        if (argsObj != null && argsObj instanceof Bundle bundle && !bundle.isEmpty()) {
          JSONObject argsJson = bundleToJson(bundle);
          if (argsJson.length() > 0) currentJson.put("arguments", argsJson);
        }
        json.put("current", currentJson);
      }

      JSONArray backStackJson = new JSONArray();
      for (Object entry : leafBackStack(controller)) {
        Object dest = invokeOrNull(entry, "getDestination");
        if (dest == null) continue;
        JSONObject entryJson = describeDestination(dest, false);
        Object argsObj = invokeOrNull(entry, "getArguments");
        if (argsObj != null && argsObj instanceof Bundle bundle && !bundle.isEmpty()) {
          JSONObject argsJson = bundleToJson(bundle);
          if (argsJson.length() > 0) entryJson.put("arguments", argsJson);
        }
        backStackJson.put(entryJson);
      }
      json.put("backStack", backStackJson);
      return json;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static void walkGraph(
      Object graph,
      JSONArray out,
      Set<String> declaredKeys,
      Set<Object> seen)
      throws JSONException {
    if (!seen.add(graph) || !(graph instanceof Iterable<?> iterable)) return;
    for (Object child : iterable) {
      if (child == null) continue;
      if (isNavGraph(child)) {
        walkGraph(child, out, declaredKeys, seen);
      } else {
        String key = destinationKey(child);
        if (key != null) declaredKeys.add(key);
        out.put(describeDestination(child, true));
      }
    }
  }

  private static void collectDestinationKeys(
      Object graph, Set<String> declaredKeys, Set<Object> seen) {
    if (!seen.add(graph) || !(graph instanceof Iterable<?> iterable)) return;
    for (Object child : iterable) {
      if (child == null) continue;
      if (isNavGraph(child)) {
        collectDestinationKeys(child, declaredKeys, seen);
      } else {
        String key = destinationKey(child);
        if (key != null) declaredKeys.add(key);
      }
    }
  }

  private static boolean isNavGraph(Object obj) {
    return isInstanceOf(obj, NAV_GRAPH_CLASS)
        || (obj instanceof Iterable<?>
            && "navigation".equals(invokeString(obj, "getNavigatorName")));
  }

  private static JSONObject describeDestination(Object dest, boolean includeMetadata)
      throws JSONException {
    JSONObject json = new JSONObject();
    int id = invokeInt(dest, "getId", 0);
    if (id != 0) {
      json.put("id", id);
      String idName = resourceEntryName(id);
      if (idName != null) json.put("idName", idName);
    }
    String route = invokeString(dest, "getRoute");
    if (route != null) json.put("route", route);
    String navigator = invokeString(dest, "getNavigatorName");
    if (navigator != null) json.put("navigator", navigator);
    Object labelObj = invokeOrNull(dest, "getLabel");
    if (labelObj != null) json.put("label", labelObj.toString());

    if (includeMetadata) {
      String key = destinationKey(dest);
      boolean visited;
      synchronized (visitedDestinations) {
        visited = key != null && visitedDestinations.contains(key);
      }
      json.put("visited", visited);

      JSONArray argsJson = describeNavArguments(dest);
      if (argsJson.length() > 0) json.put("arguments", argsJson);
      JSONArray deepLinksJson = describeDeepLinks(dest);
      if (deepLinksJson.length() > 0) json.put("deepLinks", deepLinksJson);
    }
    return json;
  }

  private static JSONArray describeNavArguments(Object dest) throws JSONException {
    JSONArray out = new JSONArray();
    Object mapObj = invokeOrNull(dest, "getArguments");
    if (!(mapObj instanceof Map<?, ?> map)) return out;
    for (Map.Entry<?, ?> entry : map.entrySet()) {
      if (entry.getKey() == null || entry.getValue() == null) continue;
      Object navArg = entry.getValue();
      JSONObject arg = new JSONObject();
      arg.put("name", String.valueOf(entry.getKey()));
      Object navType = invokeOrNull(navArg, "getType");
      if (navType != null) {
        String typeName = invokeString(navType, "getName");
        if (typeName != null) arg.put("type", typeName);
      }
      arg.put("nullable", invokeBoolean(navArg, "isNullable", false));
      arg.put("hasDefault", invokeBoolean(navArg, "isDefaultValuePresent", false));
      out.put(arg);
    }
    return out;
  }

  private static JSONArray describeDeepLinks(Object dest) throws JSONException {
    JSONArray out = new JSONArray();
    Object linksObj = invokeOrNull(dest, "getDeepLinks");
    if (linksObj == null) linksObj = readFieldOrNull(dest, "deepLinks");
    if (!(linksObj instanceof Iterable<?> iterable)) return out;
    for (Object link : iterable) {
      if (link == null) continue;
      JSONObject json = new JSONObject();
      String uri = invokeString(link, "getUriPattern");
      String action = invokeString(link, "getAction");
      String mime = invokeString(link, "getMimeType");
      if (uri != null) json.put("uriPattern", uri);
      if (action != null) json.put("action", action);
      if (mime != null) json.put("mimeType", mime);
      if (json.length() > 0) out.put(json);
    }
    return out;
  }

  private static List<Object> leafBackStack(Object controller) {
    // NavController updates its internal backQueue before dispatching OnDestinationChangedListener,
    // whereas the currentBackStack StateFlow is updated right after. Prefer backQueue when present.
    Iterable<?> entries = null;
    Object queue = invokeOrNull(controller, "getBackQueue");
    if (queue == null) queue = readFieldOrNull(controller, "backQueue");
    if (queue instanceof Iterable<?> it) entries = it;
    if (entries == null) {
      Object flow = invokeOrNull(controller, "getCurrentBackStack");
      if (flow != null) {
        Object value = invokeOrNull(flow, "getValue");
        if (value instanceof Iterable<?> it) entries = it;
      }
    }
    if (entries == null) return List.of();
    List<Object> leaves = new ArrayList<>();
    for (Object entry : entries) {
      if (entry == null) continue;
      Object dest = invokeOrNull(entry, "getDestination");
      if (dest != null && !isNavGraph(dest)) {
        leaves.add(entry);
      }
    }
    return leaves;
  }

  /** Stable identifier for a destination: route pattern, else resource entry name, else #id. */
  static String destinationKey(Object dest) {
    String route = invokeString(dest, "getRoute");
    if (route != null && !route.isEmpty()) return route;
    int id = invokeInt(dest, "getId", 0);
    if (id != 0) {
      String idName = resourceEntryName(id);
      return idName != null ? idName : "#" + id;
    }
    return null;
  }

  private static void discoverControllersFromViewTree(Application app, Activity activity) {
    if (app == null || activity == null) return;
    int tagId = app.getResources().getIdentifier("nav_controller_view_tag", "id", app.getPackageName());
    if (tagId == 0) return;
    Window window = activity.getWindow();
    View decor = window == null ? null : window.getDecorView();
    if (decor == null) return;
    scanViewForNavController(decor, tagId);
  }

  private static void scanViewForNavController(View view, int tagId) {
    Object tag = view.getTag(tagId);
    if (tag != null && isInstanceOf(tag, "androidx.navigation.NavController")) {
      registerController(tag);
    }
    if (view instanceof ViewGroup group) {
      for (int i = 0; i < group.getChildCount(); i++) {
        View child = group.getChildAt(i);
        if (child != null) scanViewForNavController(child, tagId);
      }
    }
  }

  private static Integer inspectFragments(Object activity, JSONArray out) throws JSONException {
    Object fm = invokeOrNull(activity, "getSupportFragmentManager");
    if (fm == null) return null;
    int backStack = invokeInt(fm, "getBackStackEntryCount", 0);
    walkFragmentManager(fm, out, Collections.newSetFromMap(new IdentityHashMap<>()));
    return backStack;
  }

  private static void walkFragmentManager(Object fm, JSONArray out, Set<Object> seen)
      throws JSONException {
    Object listObj = invokeOrNull(fm, "getFragments");
    if (!(listObj instanceof Iterable<?> fragments)) return;
    for (Object fragment : fragments) {
      if (fragment == null || !seen.add(fragment)) continue;
      // If this is a NavHostFragment, discover its NavController even if the hook was skipped.
      Object navController = invokeOrNull(fragment, "getNavController");
      if (navController != null
          && (isInstanceOf(navController, "androidx.navigation.NavController")
              || invokeOrNull(navController, "getGraph") != null)) {
        registerController(navController);
      }
      boolean resumed = invokeBoolean(fragment, "isResumed", false);
      boolean visible = invokeBoolean(fragment, "isVisible", false);
      if (resumed) {
        synchronized (visitedFragments) {
          visitedFragments.add(fragment.getClass().getName());
        }
      }
      JSONObject json = new JSONObject();
      json.put("class", fragment.getClass().getName());
      String tag = invokeString(fragment, "getTag");
      if (tag != null) json.put("tag", tag);
      int id = invokeInt(fragment, "getId", 0);
      if (id != 0) {
        json.put("id", id);
        String idName = resourceEntryName(id);
        if (idName != null) json.put("idName", idName);
      }
      json.put("resumed", resumed);
      json.put("visible", visible);
      json.put("dialog", isInstanceOf(fragment, DIALOG_FRAGMENT_CLASS));
      out.put(json);

      Object childFm = invokeOrNull(fragment, "getChildFragmentManager");
      if (childFm != null) walkFragmentManager(childFm, out, seen);
    }
  }

  private static JSONObject bundleToJson(Bundle bundle) throws JSONException {
    JSONObject out = new JSONObject();
    Map<String, Object> entries = new LinkedHashMap<>();
    for (String key : bundle.keySet()) {
      if (key == null || key.startsWith("android-support-nav:")) continue;
      entries.put(key, bundle.get(key));
    }
    for (Map.Entry<String, Object> entry : entries.entrySet()) {
      Object v = entry.getValue();
      if (v == null) {
        out.put(entry.getKey(), JSONObject.NULL);
      } else if (v instanceof Boolean || v instanceof Number || v instanceof String) {
        out.put(entry.getKey(), v);
      } else {
        String s = String.valueOf(v);
        if (s.length() > MAX_ARG_VALUE_LEN) s = s.substring(0, MAX_ARG_VALUE_LEN) + "…";
        out.put(entry.getKey(), s);
      }
    }
    return out;
  }

  private static String resourceEntryName(int id) {
    Resources res = resources;
    if (res == null || id == 0) return null;
    try {
      return res.getResourceEntryName(id);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  private static boolean isInstanceOf(Object obj, String className) {
    if (obj == null) return false;
    for (Class<?> c = obj.getClass(); c != null; c = c.getSuperclass()) {
      if (className.equals(c.getName())) return true;
      for (Class<?> iface : c.getInterfaces()) {
        if (className.equals(iface.getName())) return true;
      }
    }
    return false;
  }

  private static Object invokeOrNull(Object target, String methodName) {
    if (target == null) return null;
    try {
      Method m = target.getClass().getMethod(methodName);
      return m.invoke(target);
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static String invokeString(Object target, String methodName) {
    Object value = invokeOrNull(target, methodName);
    return value == null ? null : value.toString();
  }

  private static int invokeInt(Object target, String methodName, int fallback) {
    Object value = invokeOrNull(target, methodName);
    return value instanceof Number n ? n.intValue() : fallback;
  }

  private static boolean invokeBoolean(Object target, String methodName, boolean fallback) {
    Object value = invokeOrNull(target, methodName);
    return value instanceof Boolean b ? b : fallback;
  }

  private static Object readFieldOrNull(Object target, String fieldName) {
    for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
      try {
        Field f = c.getDeclaredField(fieldName);
        f.setAccessible(true);
        return f.get(target);
      } catch (NoSuchFieldException ignored) {
        // Walk superclass.
      } catch (Throwable ignored) {
        return null;
      }
    }
    return null;
  }
}
