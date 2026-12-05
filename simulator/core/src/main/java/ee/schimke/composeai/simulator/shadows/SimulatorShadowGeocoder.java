package ee.schimke.composeai.simulator.shadows;

import android.content.Context;
import android.location.Address;
import android.location.Geocoder;
import ee.schimke.composeai.simulator.SimulatorLocations;
import ee.schimke.composeai.simulator.privacy.PrivacyAudit;
import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.Resetter;

/**
 * {@link Geocoder} shadow backed by {@link SimulatorLocations}: answers forward and reverse
 * geocoding offline (without needing Android's {@code ILocationManager} geocode binder service) so
 * apps resolve Mountain View, London, and other built-in or user-supplied places instead of getting
 * an empty list. Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(Geocoder.class)
public class SimulatorShadowGeocoder {

  private static volatile boolean present = true;

  private Locale locale = Locale.getDefault();
  private List<Address> explicitFromLocation;
  private String errorMessage;

  @Implementation
  protected void __constructor__(Context context) {
    this.locale = Locale.getDefault();
  }

  @Implementation
  protected void __constructor__(Context context, Locale locale) {
    if (locale == null) throw new NullPointerException("locale == null");
    this.locale = locale;
  }

  @Implementation
  protected static boolean isPresent() {
    return present;
  }

  public static void setIsPresent(boolean isPresent) {
    present = isPresent;
  }

  public void setFromLocation(List<Address> list) {
    this.explicitFromLocation = list;
  }

  public void setErrorMessage(String errorMessage) {
    this.errorMessage = errorMessage;
  }

  @Resetter
  public static void reset() {
    present = true;
  }

  @Implementation
  protected List<Address> getFromLocation(double latitude, double longitude, int maxResults)
      throws IOException {
    PrivacyAudit.recordAccess("Geocoder.getFromLocation", "location", "Location", null);
    if (errorMessage != null) throw new IOException(errorMessage);
    if (explicitFromLocation != null) {
      return slice(explicitFromLocation, maxResults);
    }
    return SimulatorLocations.reverseGeocode(latitude, longitude, maxResults, locale);
  }

  @Implementation(minSdk = 33)
  protected void getFromLocation(
      double latitude, double longitude, int maxResults, Geocoder.GeocodeListener listener) {
    PrivacyAudit.recordAccess("Geocoder.getFromLocation", "location", "Location", null);
    if (errorMessage != null) {
      listener.onError(errorMessage);
      return;
    }
    List<Address> result =
        explicitFromLocation != null
            ? slice(explicitFromLocation, maxResults)
            : SimulatorLocations.reverseGeocode(latitude, longitude, maxResults, locale);
    listener.onGeocode(result);
  }

  @Implementation
  protected List<Address> getFromLocationName(String locationName, int maxResults)
      throws IOException {
    if (errorMessage != null) throw new IOException(errorMessage);
    if (explicitFromLocation != null) {
      return slice(explicitFromLocation, maxResults);
    }
    return SimulatorLocations.geocodeName(
        locationName, maxResults, 0, 0, 0, 0, false, locale);
  }

  @Implementation(minSdk = 33)
  protected void getFromLocationName(
      String locationName, int maxResults, Geocoder.GeocodeListener listener) {
    if (errorMessage != null) {
      listener.onError(errorMessage);
      return;
    }
    List<Address> result =
        explicitFromLocation != null
            ? slice(explicitFromLocation, maxResults)
            : SimulatorLocations.geocodeName(
                locationName, maxResults, 0, 0, 0, 0, false, locale);
    listener.onGeocode(result);
  }

  @Implementation
  protected List<Address> getFromLocationName(
      String locationName,
      int maxResults,
      double lowerLeftLatitude,
      double lowerLeftLongitude,
      double upperRightLatitude,
      double upperRightLongitude)
      throws IOException {
    if (errorMessage != null) throw new IOException(errorMessage);
    if (explicitFromLocation != null) {
      return slice(explicitFromLocation, maxResults);
    }
    return SimulatorLocations.geocodeName(
        locationName,
        maxResults,
        lowerLeftLatitude,
        lowerLeftLongitude,
        upperRightLatitude,
        upperRightLongitude,
        true,
        locale);
  }

  @Implementation(minSdk = 33)
  protected void getFromLocationName(
      String locationName,
      int maxResults,
      double lowerLeftLatitude,
      double lowerLeftLongitude,
      double upperRightLatitude,
      double upperRightLongitude,
      Geocoder.GeocodeListener listener) {
    if (errorMessage != null) {
      listener.onError(errorMessage);
      return;
    }
    List<Address> result =
        explicitFromLocation != null
            ? slice(explicitFromLocation, maxResults)
            : SimulatorLocations.geocodeName(
                locationName,
                maxResults,
                lowerLeftLatitude,
                lowerLeftLongitude,
                upperRightLatitude,
                upperRightLongitude,
                true,
                locale);
    listener.onGeocode(result);
  }

  private static List<Address> slice(List<Address> list, int maxResults) {
    if (maxResults <= 0 || list.isEmpty()) return Collections.emptyList();
    return list.subList(0, Math.min(maxResults, list.size()));
  }
}
