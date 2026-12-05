package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class NavigationInspectorTest {

  @Before
  @After
  public void resetInspector() {
    NavigationInspector.reset();
    System.clearProperty(NavigationHook.STATUS_PROPERTY);
  }

  @Test
  public void enumeratesNestedGraphDestinationsAndTracksCoverage() throws Exception {
    FakeDestination home =
        new FakeDestination(
            1,
            "for_you",
            "composable",
            "For You",
            Map.of(),
            List.of(new FakeDeepLink("https://nia.example/for_you", null, null)));
    FakeDestination topic =
        new FakeDestination(
            2,
            "topic/{topicId}",
            "composable",
            "Topic",
            Map.of("topicId", new FakeNavArgument(new FakeNavType("string"), false, false)),
            List.of());
    FakeDestination settings =
        new FakeDestination(3, "settings", "dialog", "Settings", Map.of(), List.of());

    FakeNavGraph nested = new FakeNavGraph(10, "interests_graph", 2, "topic/{topicId}", List.of(topic));
    FakeNavGraph root =
        new FakeNavGraph(100, "root", 1, "for_you", List.of(home, nested, settings));

    FakeNavController controller = new FakeNavController(root);
    List<JSONObject> events = new ArrayList<>();
    NavigationInspector.addListener(events::add);

    NavigationInspector.registerController(controller);
    controller.navigateTo(home);

    JSONObject snap1 =
        NavigationInspector.snapshot(
            null,
            null,
            List.of("com.example.MainActivity"),
            List.of("com.example.MainActivity", "com.example.SettingsActivity"));

    JSONArray controllers = snap1.getJSONArray("controllers");
    assertEquals(1, controllers.length());
    JSONObject c0 = controllers.getJSONObject(0);
    JSONArray destinations = c0.getJSONObject("graph").getJSONArray("destinations");
    // Nested graph is flattened to its leaf destinations.
    assertEquals(3, destinations.length());
    assertEquals("for_you", destinations.getJSONObject(0).getString("route"));
    assertTrue(destinations.getJSONObject(0).getBoolean("visited"));
    assertEquals("topic/{topicId}", destinations.getJSONObject(1).getString("route"));
    assertFalse(destinations.getJSONObject(1).getBoolean("visited"));
    assertEquals(
        "topicId",
        destinations.getJSONObject(1).getJSONArray("arguments").getJSONObject(0).getString("name"));
    assertEquals(
        "https://nia.example/for_you",
        destinations
            .getJSONObject(0)
            .getJSONArray("deepLinks")
            .getJSONObject(0)
            .getString("uriPattern"));

    JSONObject cov1 = snap1.getJSONObject("coverage");
    assertEquals(1, cov1.getInt("destinationsVisited"));
    assertEquals(3, cov1.getInt("destinationsTotal"));
    assertEquals(2, cov1.getJSONArray("unvisitedDestinations").length());

    // Navigating to a second destination updates coverage and emits a navigation event.
    controller.navigateTo(topic);
    JSONObject snap2 =
        NavigationInspector.snapshot(
            null,
            null,
            List.of("com.example.MainActivity"),
            List.of("com.example.MainActivity"));
    JSONObject cov2 = snap2.getJSONObject("coverage");
    assertEquals(2, cov2.getInt("destinationsVisited"));
    assertEquals(3, cov2.getInt("destinationsTotal"));
    assertEquals(1, cov2.getJSONArray("unvisitedDestinations").length());
    assertEquals("settings", cov2.getJSONArray("unvisitedDestinations").getString(0));
    assertEquals(2, c0.getJSONArray("backStack").length() + 1); // snap2 has depth 2
    assertEquals(2, snap2.getJSONArray("controllers").getJSONObject(0).getJSONArray("backStack").length());

    // Clear resets visited tracking while keeping the registered controller.
    NavigationInspector.clear();
    JSONObject snap3 = NavigationInspector.snapshot(null, null, List.of(), List.of());
    // Current destination ("topic/{topicId}") is immediately marked visited on snapshot.
    assertEquals(1, snap3.getJSONObject("coverage").getInt("destinationsVisited"));
  }

  @Test
  public void discoversFragmentsAndNavHostFragmentController() throws Exception {
    FakeDestination home = new FakeDestination(1, "home", "fragment", "Home", Map.of(), List.of());
    FakeNavGraph root = new FakeNavGraph(10, "root", 1, "home", List.of(home));
    FakeNavController nav = new FakeNavController(root);
    nav.navigateTo(home);

    FakeFragment child = new FakeFragment("detail", 42, true, true, null, List.of());
    FakeFragment host = new FakeFragment("nav_host", 1, true, true, nav, List.of(child));
    FakeFragmentActivity activity = new FakeFragmentActivity(new FakeFragmentManager(2, List.of(host)));

    JSONObject snap =
        NavigationInspector.snapshotInternal(
            null, activity, List.of(activity.getClass().getName()), List.of(activity.getClass().getName()));

    assertEquals(2, snap.getInt("fragmentBackStack"));
    JSONArray fragments = snap.getJSONArray("fragments");
    assertEquals(2, fragments.length());
    assertEquals("nav_host", fragments.getJSONObject(0).getString("tag"));
    assertEquals("detail", fragments.getJSONObject(1).getString("tag"));
    assertTrue(fragments.getJSONObject(1).getBoolean("resumed"));
    assertFalse(fragments.getJSONObject(1).getBoolean("dialog"));

    // FragmentManager scan discovers NavHostFragment's controller without needing the hook.
    assertEquals(1, snap.getJSONArray("controllers").length());
    JSONObject cov = snap.getJSONObject("coverage");
    assertEquals(1, cov.getInt("destinationsVisited"));
    assertEquals(1, cov.getInt("destinationsTotal"));
    assertEquals(1, cov.getInt("activitiesVisited"));
    assertEquals(1, cov.getInt("activitiesTotal"));
  }

  /** Minimal stand-in shaped like {@code androidx.navigation.NavController}. */
  public static final class FakeNavController {
    private final FakeNavGraph graph;
    private final List<FakeBackStackEntry> backQueue = new ArrayList<>();

    FakeNavController(FakeNavGraph graph) {
      this.graph = graph;
      this.backQueue.add(new FakeBackStackEntry(graph));
    }

    void navigateTo(FakeDestination dest) {
      backQueue.add(new FakeBackStackEntry(dest));
    }

    public FakeNavGraph getGraph() {
      return graph;
    }

    public FakeDestination getCurrentDestination() {
      return backQueue.isEmpty() ? null : backQueue.get(backQueue.size() - 1).getDestination();
    }

    public FakeBackStackEntry getCurrentBackStackEntry() {
      return backQueue.isEmpty() ? null : backQueue.get(backQueue.size() - 1);
    }

    public List<FakeBackStackEntry> getBackQueue() {
      return backQueue;
    }
  }

  public static final class FakeBackStackEntry {
    private final FakeDestination destination;

    FakeBackStackEntry(FakeDestination destination) {
      this.destination = destination;
    }

    public FakeDestination getDestination() {
      return destination;
    }
  }

  public static class FakeDestination {
    private final int id;
    private final String route;
    private final String navigatorName;
    private final String label;
    private final Map<String, FakeNavArgument> arguments;
    private final List<FakeDeepLink> deepLinks;

    FakeDestination(
        int id,
        String route,
        String navigatorName,
        String label,
        Map<String, FakeNavArgument> arguments,
        List<FakeDeepLink> deepLinks) {
      this.id = id;
      this.route = route;
      this.navigatorName = navigatorName;
      this.label = label;
      this.arguments = new LinkedHashMap<>(arguments);
      this.deepLinks = deepLinks;
    }

    public int getId() {
      return id;
    }

    public String getRoute() {
      return route;
    }

    public String getNavigatorName() {
      return navigatorName;
    }

    public CharSequence getLabel() {
      return label;
    }

    public Map<String, FakeNavArgument> getArguments() {
      return arguments;
    }

    public List<FakeDeepLink> getDeepLinks() {
      return deepLinks;
    }
  }

  /** Named {@code NavGraph} via interface? No: NavigationInspector checks class name, so subclassing or helper. */
  public static final class FakeNavGraph extends FakeDestination
      implements Iterable<FakeDestination> {
    private final int startId;
    private final String startRoute;
    private final List<FakeDestination> children;

    FakeNavGraph(
        int id,
        String route,
        int startId,
        String startRoute,
        List<FakeDestination> children) {
      super(id, route, "navigation", null, Map.of(), List.of());
      this.startId = startId;
      this.startRoute = startRoute;
      this.children = children;
    }

    public int getStartDestinationId() {
      return startId;
    }

    public String getStartDestinationRoute() {
      return startRoute;
    }

    @Override
    public Iterator<FakeDestination> iterator() {
      return children.iterator();
    }
  }

  public static final class FakeNavArgument {
    private final FakeNavType type;
    private final boolean nullable;
    private final boolean hasDefault;

    FakeNavArgument(FakeNavType type, boolean nullable, boolean hasDefault) {
      this.type = type;
      this.nullable = nullable;
      this.hasDefault = hasDefault;
    }

    public FakeNavType getType() {
      return type;
    }

    public boolean isNullable() {
      return nullable;
    }

    public boolean isDefaultValuePresent() {
      return hasDefault;
    }
  }

  public static final class FakeNavType {
    private final String name;

    FakeNavType(String name) {
      this.name = name;
    }

    public String getName() {
      return name;
    }
  }

  public static final class FakeDeepLink {
    private final String uriPattern;
    private final String action;
    private final String mimeType;

    FakeDeepLink(String uriPattern, String action, String mimeType) {
      this.uriPattern = uriPattern;
      this.action = action;
      this.mimeType = mimeType;
    }

    public String getUriPattern() {
      return uriPattern;
    }

    public String getAction() {
      return action;
    }

    public String getMimeType() {
      return mimeType;
    }
  }

  public static final class FakeFragmentActivity {
    private final FakeFragmentManager fm;

    FakeFragmentActivity(FakeFragmentManager fm) {
      this.fm = fm;
    }

    public FakeFragmentManager getSupportFragmentManager() {
      return fm;
    }
  }

  public static final class FakeFragmentManager {
    private final int backStackCount;
    private final List<FakeFragment> fragments;

    FakeFragmentManager(int backStackCount, List<FakeFragment> fragments) {
      this.backStackCount = backStackCount;
      this.fragments = fragments;
    }

    public int getBackStackEntryCount() {
      return backStackCount;
    }

    public List<FakeFragment> getFragments() {
      return fragments;
    }
  }

  public static final class FakeFragment {
    private final String tag;
    private final int id;
    private final boolean resumed;
    private final boolean visible;
    private final Object navController;
    private final FakeFragmentManager childFm;

    FakeFragment(
        String tag,
        int id,
        boolean resumed,
        boolean visible,
        Object navController,
        List<FakeFragment> children) {
      this.tag = tag;
      this.id = id;
      this.resumed = resumed;
      this.visible = visible;
      this.navController = navController;
      this.childFm = new FakeFragmentManager(0, children);
    }

    public String getTag() {
      return tag;
    }

    public int getId() {
      return id;
    }

    public boolean isResumed() {
      return resumed;
    }

    public boolean isVisible() {
      return visible;
    }

    public Object getNavController() {
      return navController;
    }

    public FakeFragmentManager getChildFragmentManager() {
      return childFm;
    }
  }
}
