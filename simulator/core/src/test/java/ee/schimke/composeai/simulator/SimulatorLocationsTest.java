package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Locale;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public final class SimulatorLocationsTest {

  private String previousLocationProperty;

  @Before
  public void setUp() {
    previousLocationProperty = System.getProperty(SimulatorLocations.PROPERTY);
    System.clearProperty(SimulatorLocations.PROPERTY);
    SimulatorLocations.reset();
  }

  @After
  public void tearDown() {
    SimulatorLocations.reset();
    if (previousLocationProperty == null) {
      System.clearProperty(SimulatorLocations.PROPERTY);
    } else {
      System.setProperty(SimulatorLocations.PROPERTY, previousLocationProperty);
    }
  }

  @Test
  public void defaultPlaceMatchesAndroidEmulatorMountainView() {
    SimulatorLocations.Place place = SimulatorLocations.defaultPlace();
    assertNotNull(place);
    assertEquals("Mountain View", place.locality);
    assertEquals("California", place.adminArea);
    assertEquals("United States", place.countryName);
    assertEquals("US", place.countryCode);
    assertEquals("94043", place.postalCode);
    assertEquals(37.4220, place.lat, 0.0001);
    assertEquals(-122.0840, place.lng, 0.0001);
  }

  @Test
  public void defaultPlaceHonorsSystemPropertyForCityCoordsOrNone() {
    System.setProperty(SimulatorLocations.PROPERTY, "London");
    SimulatorLocations.Place london = SimulatorLocations.defaultPlace();
    assertNotNull(london);
    assertEquals("London", london.locality);
    assertEquals("GB", london.countryCode);
    assertEquals(51.5074, london.lat, 0.01);
    assertEquals(-0.1278, london.lng, 0.01);

    System.setProperty(SimulatorLocations.PROPERTY, "48.8566, 2.3522");
    SimulatorLocations.Place paris = SimulatorLocations.defaultPlace();
    assertNotNull(paris);
    assertEquals("Paris", paris.locality);
    assertEquals("FR", paris.countryCode);
    assertEquals(48.8566, paris.lat, 0.0001);
    assertEquals(2.3522, paris.lng, 0.0001);

    System.setProperty(SimulatorLocations.PROPERTY, "none");
    assertNull(SimulatorLocations.defaultPlace());

    System.setProperty(SimulatorLocations.PROPERTY, "off");
    assertNull(SimulatorLocations.defaultPlace());
  }

  @Test
  public void parseSpecHandlesAliasesAndRejectsUnknownOrOutOfRange() {
    assertEquals("New York", SimulatorLocations.parseSpec("NYC").locality);
    assertEquals("San Francisco", SimulatorLocations.parseSpec("sf").locality);
    assertEquals("Mountain View", SimulatorLocations.parseSpec("Googleplex").locality);
    assertEquals("London", SimulatorLocations.parseSpec("London, UK").locality);
    assertEquals("Tallinn", SimulatorLocations.parseSpec("tallinn").locality);

    assertThrows(IllegalArgumentException.class, () -> SimulatorLocations.parseSpec("Atlantis"));
    assertThrows(IllegalArgumentException.class, () -> SimulatorLocations.parseSpec("95.0,0.0"));
    assertThrows(IllegalArgumentException.class, () -> SimulatorLocations.parseSpec("0.0,190.0"));
  }

  @Test
  public void reversePlacesResolvesBuiltInCitiesAndReturnsEmptyInOpenOcean() {
    List<SimulatorLocations.Place> mtv = SimulatorLocations.reversePlaces(37.4220, -122.0840, 1);
    assertEquals(1, mtv.size());
    assertEquals("Mountain View", mtv.get(0).locality);
    assertEquals("US", mtv.get(0).countryCode);

    // Nearby Westminster coordinates still resolve to London.
    List<SimulatorLocations.Place> london = SimulatorLocations.reversePlaces(51.5007, -0.1246, 1);
    assertEquals(1, london.size());
    assertEquals("London", london.get(0).locality);
    assertEquals("GB", london.get(0).countryCode);

    // Open Pacific Ocean has no city within MAX_REVERSE_RADIUS_KM.
    assertTrue(SimulatorLocations.reversePlaces(0.0, -160.0, 3).isEmpty());

    assertThrows(
        IllegalArgumentException.class, () -> SimulatorLocations.reversePlaces(91.0, 0.0, 1));
  }

  @Test
  public void customRegisteredPlaceTakesPriorityForReverseAndForwardGeocoding() {
    SimulatorLocations.register(
        new SimulatorLocations.Place(
            51.5074,
            -0.1278,
            "Greenwich",
            "England",
            "United Kingdom",
            "GB",
            "SE10 8XJ",
            null,
            null,
            "Royal Observatory",
            "Royal Observatory, Greenwich",
            null));

    List<SimulatorLocations.Place> rev = SimulatorLocations.reversePlaces(51.5074, -0.1278, 2);
    assertEquals(2, rev.size());
    assertEquals("Greenwich", rev.get(0).locality);
    assertEquals("London", rev.get(1).locality);

    List<SimulatorLocations.Place> fwd =
        SimulatorLocations.geocodePlaces("Greenwich", 2, 0, 0, 0, 0, false);
    assertEquals(1, fwd.size());
    assertEquals("Greenwich", fwd.get(0).locality);
  }

  @Test
  public void geocodePlacesSupportsMultiTokenQueriesBoundsAndValidation() {
    List<SimulatorLocations.Place> londonUk =
        SimulatorLocations.geocodePlaces("London, United Kingdom", 3, 0, 0, 0, 0, false);
    assertFalse(londonUk.isEmpty());
    assertEquals("London", londonUk.get(0).locality);

    // Restricting bounds to Europe filters out US cities even on a broad query.
    List<SimulatorLocations.Place> inEurope =
        SimulatorLocations.geocodePlaces("Paris", 5, 35.0, -10.0, 60.0, 30.0, true);
    assertEquals(1, inEurope.size());
    assertEquals("Paris", inEurope.get(0).locality);

    List<SimulatorLocations.Place> outsideBox =
        SimulatorLocations.geocodePlaces("Tokyo", 5, 35.0, -10.0, 60.0, 30.0, true);
    assertTrue(outsideBox.isEmpty());

    assertTrue(SimulatorLocations.geocodePlaces("   ", 5, 0, 0, 0, 0, false).isEmpty());
    assertThrows(
        IllegalArgumentException.class,
        () -> SimulatorLocations.geocodePlaces(null, 5, 0, 0, 0, 0, false));
  }

  @Test
  public void localizedCountryNameRespectsLocale() {
    SimulatorLocations.Place london = SimulatorLocations.findByName("London");
    assertNotNull(london);
    assertEquals("United Kingdom", london.localizedCountryName(Locale.US));
    assertEquals("Royaume-Uni", london.localizedCountryName(Locale.FRENCH));
  }

  @Test
  public void everyBuiltInPresetResolvesAndMatchesBack() {
    assertEquals("Mountain View", SimulatorLocations.presetNameFor(37.4220, -122.0840));
    assertEquals("London", SimulatorLocations.presetNameFor(51.5007, -0.1246));
    assertEquals("Custom", SimulatorLocations.presetNameFor(0.0, -160.0));

    for (String preset : BuiltInControlPanels.LOCATION_PRESETS) {
      if ("Custom".equals(preset)) continue;
      SimulatorLocations.Place p = SimulatorLocations.findByName(preset);
      assertNotNull("preset must resolve: " + preset, p);
      assertEquals(preset, SimulatorLocations.presetNameFor(p.lat, p.lng));
    }
  }
}
