package ee.schimke.composeai.simulator;

import android.location.Address;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Offline places and geocoding data for the simulator: supplies the Android Emulator's default
 * location (Mountain View, CA) or a user-chosen default ({@value #PROPERTY}, e.g. {@code London}
 * or {@code 51.5074,-0.1278}), plus offline forward and reverse geocoding for {@link
 * android.location.Geocoder}.
 *
 * <p>Custom places registered via the {@code location} command take priority over built-in cities.
 */
public final class SimulatorLocations {

  /** System property setting the default startup location: a place name, {@code lat,lng}, or {@code none}. */
  public static final String PROPERTY = "composeai.simulator.location";

  /** Maximum distance (km) from a built-in city for reverse geocoding to match. */
  static final double MAX_REVERSE_RADIUS_KM = 150.0;

  /** Distance (km) within which a registered custom place takes priority over built-in cities. */
  static final double CUSTOM_PLACE_RADIUS_KM = 50.0;

  /** Distance (km) within which a coordinate is reported as a named preset in the controls panel. */
  static final double PRESET_MATCH_RADIUS_KM = 15.0;

  /** A known or user-supplied place with coordinates and address metadata. */
  public static final class Place {
    public final double lat;
    public final double lng;
    public final String locality;
    public final String adminArea;
    public final String countryName;
    public final String countryCode;
    public final String postalCode;
    public final String thoroughfare;
    public final String subThoroughfare;
    public final String featureName;
    public final String addressLine;
    public final List<String> aliases;

    public Place(
        double lat,
        double lng,
        String locality,
        String adminArea,
        String countryName,
        String countryCode,
        String postalCode,
        String thoroughfare,
        String subThoroughfare,
        String featureName,
        String addressLine,
        List<String> aliases) {
      this.lat = lat;
      this.lng = lng;
      this.locality = locality;
      this.adminArea = adminArea;
      this.countryName = countryName;
      this.countryCode = countryCode;
      this.postalCode = postalCode;
      this.thoroughfare = thoroughfare;
      this.subThoroughfare = subThoroughfare;
      this.featureName = featureName;
      this.addressLine = addressLine;
      this.aliases =
          aliases == null ? Collections.emptyList() : Collections.unmodifiableList(aliases);
    }

    /** Display label for control responses and logs, or null when only coordinates are known. */
    public String displayName() {
      if (locality != null && !locality.isEmpty()) return locality;
      if (featureName != null && !featureName.isEmpty()) return featureName;
      if (addressLine != null && !addressLine.isEmpty()) return addressLine;
      return null;
    }

    /** Builds an Android {@link Address} populated with this place's fields in {@code locale}. */
    public Address toAddress(Locale locale, double latitude, double longitude) {
      Locale effective = locale != null ? locale : Locale.getDefault();
      Address address = new Address(effective);
      address.setLatitude(latitude);
      address.setLongitude(longitude);
      if (featureName != null) address.setFeatureName(featureName);
      if (subThoroughfare != null) address.setSubThoroughfare(subThoroughfare);
      if (thoroughfare != null) address.setThoroughfare(thoroughfare);
      if (locality != null) address.setLocality(locality);
      if (adminArea != null) address.setAdminArea(adminArea);
      if (postalCode != null) address.setPostalCode(postalCode);
      if (countryCode != null) address.setCountryCode(countryCode);
      String localizedCountry = localizedCountryName(effective);
      if (localizedCountry != null) address.setCountryName(localizedCountry);
      String line = buildAddressLine(localizedCountry);
      if (line != null && !line.isEmpty()) address.setAddressLine(0, line);
      return address;
    }

    String localizedCountryName(Locale locale) {
      if (countryCode != null && !countryCode.isEmpty()) {
        String display = new Locale("", countryCode).getDisplayCountry(locale);
        if (display != null && !display.isEmpty() && !display.equalsIgnoreCase(countryCode)) {
          return display;
        }
      }
      return countryName;
    }

    String buildAddressLine(String localizedCountry) {
      if (addressLine != null && !addressLine.isEmpty()) return addressLine;
      StringBuilder sb = new StringBuilder();
      if (subThoroughfare != null && thoroughfare != null) {
        sb.append(subThoroughfare).append(' ').append(thoroughfare);
      } else if (thoroughfare != null) {
        sb.append(thoroughfare);
      }
      appendPart(sb, locality);
      appendPart(sb, adminArea);
      appendPart(sb, postalCode);
      appendPart(sb, localizedCountry);
      return sb.toString();
    }

    private static void appendPart(StringBuilder sb, String part) {
      if (part == null || part.isEmpty()) return;
      if (sb.length() > 0) sb.append(", ");
      sb.append(part);
    }
  }

  /** The Android Emulator's default location: Googleplex in Mountain View, CA. */
  public static final Place MOUNTAIN_VIEW =
      city(
          37.4220,
          -122.0840,
          "Mountain View",
          "California",
          "United States",
          "US",
          "94043",
          "Amphitheatre Parkway",
          "1600",
          "1600 Amphitheatre Pkwy, Mountain View, CA 94043, USA",
          "googleplex",
          "mtv",
          "ca",
          "usa");

  private static final List<Place> BUILT_IN =
      Collections.unmodifiableList(
          Arrays.asList(
              MOUNTAIN_VIEW,
              city(
                  51.5074,
                  -0.1278,
                  "London",
                  "England",
                  "United Kingdom",
                  "GB",
                  "SW1A 2AA",
                  "Whitehall",
                  "10",
                  "London, United Kingdom",
                  "uk",
                  "britain",
                  "westminster"),
              city(
                  40.7128,
                  -74.0060,
                  "New York",
                  "New York",
                  "United States",
                  "US",
                  "10007",
                  "Broadway",
                  "260",
                  "New York, NY, USA",
                  "nyc",
                  "new york city",
                  "manhattan"),
              city(
                  37.7749,
                  -122.4194,
                  "San Francisco",
                  "California",
                  "United States",
                  "US",
                  "94102",
                  "Market St",
                  "1",
                  "San Francisco, CA, USA",
                  "sf",
                  "san fran"),
              city(
                  34.0522,
                  -118.2437,
                  "Los Angeles",
                  "California",
                  "United States",
                  "US",
                  "90012",
                  "Spring St",
                  "200",
                  "Los Angeles, CA, USA",
                  "la"),
              city(
                  47.6062,
                  -122.3321,
                  "Seattle",
                  "Washington",
                  "United States",
                  "US",
                  "98104",
                  "4th Ave",
                  "600",
                  "Seattle, WA, USA"),
              city(
                  41.8781,
                  -87.6298,
                  "Chicago",
                  "Illinois",
                  "United States",
                  "US",
                  "60602",
                  "N LaSalle St",
                  "121",
                  "Chicago, IL, USA"),
              city(
                  42.3601,
                  -71.0589,
                  "Boston",
                  "Massachusetts",
                  "United States",
                  "US",
                  "02201",
                  "City Hall Sq",
                  "1",
                  "Boston, MA, USA"),
              city(
                  30.2672,
                  -97.7431,
                  "Austin",
                  "Texas",
                  "United States",
                  "US",
                  "78701",
                  "W 2nd St",
                  "301",
                  "Austin, TX, USA"),
              city(
                  43.6532,
                  -79.3832,
                  "Toronto",
                  "Ontario",
                  "Canada",
                  "CA",
                  "M5H 2N2",
                  "Queen St W",
                  "100",
                  "Toronto, ON, Canada"),
              city(
                  49.2827,
                  -123.1207,
                  "Vancouver",
                  "British Columbia",
                  "Canada",
                  "CA",
                  "V5Y 1V4",
                  "W 12th Ave",
                  "453",
                  "Vancouver, BC, Canada"),
              city(
                  19.4326,
                  -99.1332,
                  "Mexico City",
                  "CDMX",
                  "Mexico",
                  "MX",
                  "06000",
                  "Plaza de la Constitución",
                  "1",
                  "Mexico City, Mexico",
                  "cdmx"),
              city(
                  -23.5505,
                  -46.6333,
                  "São Paulo",
                  "São Paulo",
                  "Brazil",
                  "BR",
                  "01001-000",
                  "Praça da Sé",
                  "1",
                  "São Paulo, Brazil",
                  "sao paulo"),
              city(
                  -34.6037,
                  -58.3816,
                  "Buenos Aires",
                  "Buenos Aires",
                  "Argentina",
                  "AR",
                  "C1043",
                  "Av. de Mayo",
                  "525",
                  "Buenos Aires, Argentina"),
              city(
                  53.3498,
                  -6.2603,
                  "Dublin",
                  "Leinster",
                  "Ireland",
                  "IE",
                  "D02",
                  "O'Connell Street",
                  "1",
                  "Dublin, Ireland"),
              city(
                  48.8566,
                  2.3522,
                  "Paris",
                  "Île-de-France",
                  "France",
                  "FR",
                  "75004",
                  "Place de l'Hôtel de Ville",
                  "1",
                  "Paris, France"),
              city(
                  52.5200,
                  13.4050,
                  "Berlin",
                  "Berlin",
                  "Germany",
                  "DE",
                  "10178",
                  "Rathausstraße",
                  "15",
                  "Berlin, Germany"),
              city(
                  48.1351,
                  11.5820,
                  "Munich",
                  "Bavaria",
                  "Germany",
                  "DE",
                  "80331",
                  "Marienplatz",
                  "8",
                  "Munich, Germany",
                  "münchen",
                  "munchen"),
              city(
                  52.3676,
                  4.9041,
                  "Amsterdam",
                  "North Holland",
                  "Netherlands",
                  "NL",
                  "1012",
                  "Dam",
                  "1",
                  "Amsterdam, Netherlands"),
              city(
                  40.4168,
                  -3.7038,
                  "Madrid",
                  "Community of Madrid",
                  "Spain",
                  "ES",
                  "28013",
                  "Puerta del Sol",
                  "1",
                  "Madrid, Spain"),
              city(
                  41.9028,
                  12.4964,
                  "Rome",
                  "Lazio",
                  "Italy",
                  "IT",
                  "00186",
                  "Piazza Venezia",
                  "1",
                  "Rome, Italy",
                  "roma"),
              city(
                  47.3769,
                  8.5417,
                  "Zurich",
                  "Zurich",
                  "Switzerland",
                  "CH",
                  "8001",
                  "Bahnhofstrasse",
                  "1",
                  "Zurich, Switzerland",
                  "zürich"),
              city(
                  59.3293,
                  18.0686,
                  "Stockholm",
                  "Stockholm",
                  "Sweden",
                  "SE",
                  "111 22",
                  "Hantverkargatan",
                  "1",
                  "Stockholm, Sweden"),
              city(
                  59.4370,
                  24.7536,
                  "Tallinn",
                  "Harju County",
                  "Estonia",
                  "EE",
                  "10114",
                  "Raekoja plats",
                  "1",
                  "Tallinn, Estonia"),
              city(
                  52.2297,
                  21.0122,
                  "Warsaw",
                  "Masovian Voivodeship",
                  "Poland",
                  "PL",
                  "00-950",
                  "Plac Bankowy",
                  "3",
                  "Warsaw, Poland",
                  "warszawa"),
              city(
                  50.0755,
                  14.4378,
                  "Prague",
                  "Prague",
                  "Czechia",
                  "CZ",
                  "110 00",
                  "Staroměstské náměstí",
                  "1",
                  "Prague, Czechia",
                  "praha"),
              city(
                  48.2082,
                  16.3738,
                  "Vienna",
                  "Vienna",
                  "Austria",
                  "AT",
                  "1010",
                  "Stephansplatz",
                  "1",
                  "Vienna, Austria",
                  "wien"),
              city(
                  41.0082,
                  28.9784,
                  "Istanbul",
                  "Istanbul",
                  "Türkiye",
                  "TR",
                  "34122",
                  "Sultanahmet",
                  "1",
                  "Istanbul, Türkiye"),
              city(
                  30.0444,
                  31.2357,
                  "Cairo",
                  "Cairo Governorate",
                  "Egypt",
                  "EG",
                  "11511",
                  "Tahrir Square",
                  "1",
                  "Cairo, Egypt"),
              city(
                  -33.9249,
                  18.4241,
                  "Cape Town",
                  "Western Cape",
                  "South Africa",
                  "ZA",
                  "8001",
                  "Darling St",
                  "12",
                  "Cape Town, South Africa"),
              city(
                  25.2048,
                  55.2708,
                  "Dubai",
                  "Dubai",
                  "United Arab Emirates",
                  "AE",
                  "00000",
                  "Sheikh Zayed Rd",
                  "1",
                  "Dubai, United Arab Emirates",
                  "uae"),
              city(
                  19.0760,
                  72.8777,
                  "Mumbai",
                  "Maharashtra",
                  "India",
                  "IN",
                  "400001",
                  "Mahatma Gandhi Road",
                  "1",
                  "Mumbai, India",
                  "bombay"),
              city(
                  12.9716,
                  77.5946,
                  "Bengaluru",
                  "Karnataka",
                  "India",
                  "IN",
                  "560001",
                  "MG Road",
                  "1",
                  "Bengaluru, India",
                  "bangalore"),
              city(
                  1.3521,
                  103.8198,
                  "Singapore",
                  "Central Singapore",
                  "Singapore",
                  "SG",
                  "178957",
                  "Raffles Blvd",
                  "1",
                  "Singapore"),
              city(
                  13.7563,
                  100.5018,
                  "Bangkok",
                  "Bangkok",
                  "Thailand",
                  "TH",
                  "10200",
                  "Ratchadamnoen Klang Rd",
                  "1",
                  "Bangkok, Thailand"),
              city(
                  22.3193,
                  114.1694,
                  "Hong Kong",
                  "Hong Kong",
                  "Hong Kong",
                  "HK",
                  "00000",
                  "Queen's Road Central",
                  "1",
                  "Hong Kong",
                  "hk"),
              city(
                  25.0330,
                  121.5654,
                  "Taipei",
                  "Taipei",
                  "Taiwan",
                  "TW",
                  "110",
                  "Shifu Rd",
                  "1",
                  "Taipei, Taiwan"),
              city(
                  37.5665,
                  126.9780,
                  "Seoul",
                  "Seoul",
                  "South Korea",
                  "KR",
                  "04524",
                  "Sejong-daero",
                  "110",
                  "Seoul, South Korea"),
              city(
                  35.6762,
                  139.6503,
                  "Tokyo",
                  "Tokyo",
                  "Japan",
                  "JP",
                  "100-0005",
                  "Marunouchi",
                  "1",
                  "Tokyo, Japan"),
              city(
                  -33.8688,
                  151.2093,
                  "Sydney",
                  "New South Wales",
                  "Australia",
                  "AU",
                  "2000",
                  "George St",
                  "483",
                  "Sydney, NSW, Australia"),
              city(
                  -37.8136,
                  144.9631,
                  "Melbourne",
                  "Victoria",
                  "Australia",
                  "AU",
                  "3000",
                  "Swanston St",
                  "90",
                  "Melbourne, VIC, Australia"),
              city(
                  -36.8485,
                  174.7633,
                  "Auckland",
                  "Auckland",
                  "New Zealand",
                  "NZ",
                  "1010",
                  "Queen St",
                  "1",
                  "Auckland, New Zealand")));

  /** Quick-pick place names shown in the built-in {@code location} control panel. */
  public static final List<String> PRESET_OPTIONS = BuiltInControlPanels.LOCATION_PRESETS;

  /** Session-scoped custom places registered via the {@code location} command (newest first). */
  private static final List<Place> customPlaces = new CopyOnWriteArrayList<>();

  private SimulatorLocations() {}

  private static Place city(
      double lat,
      double lng,
      String locality,
      String adminArea,
      String countryName,
      String countryCode,
      String postalCode,
      String thoroughfare,
      String subThoroughfare,
      String addressLine,
      String... aliases) {
    return new Place(
        lat,
        lng,
        locality,
        adminArea,
        countryName,
        countryCode,
        postalCode,
        thoroughfare,
        subThoroughfare,
        subThoroughfare,
        addressLine,
        Arrays.asList(aliases));
  }

  /** Clears session-scoped custom places, for tests. */
  public static void reset() {
    customPlaces.clear();
  }

  /** Registers a custom place so forward and reverse geocoding return it with priority. */
  public static void register(Place place) {
    if (place == null) return;
    customPlaces.add(0, place);
  }

  /**
   * The configured default startup place: {@value #PROPERTY} when set (a city name, {@code
   * lat,lng}, or {@code none}/{@code off} for no initial fix), otherwise {@link #MOUNTAIN_VIEW}
   * (matching the Android Emulator).
   */
  public static Place defaultPlace() {
    String raw = System.getProperty(PROPERTY);
    if (raw == null || raw.trim().isEmpty()) return MOUNTAIN_VIEW;
    return parseSpec(raw);
  }

  /**
   * Parses a user location spec: {@code none}/{@code off} (returns {@code null}), {@code lat,lng},
   * or a known place name (e.g. {@code London}, {@code Mountain View}, {@code New York}).
   *
   * @throws IllegalArgumentException when the spec is neither coordinates nor a known place.
   */
  public static Place parseSpec(String spec) {
    if (spec == null) return MOUNTAIN_VIEW;
    String trimmed = spec.trim();
    if (trimmed.isEmpty()) return MOUNTAIN_VIEW;
    if (trimmed.equalsIgnoreCase("none") || trimmed.equalsIgnoreCase("off")) return null;
    Place coords = tryParseCoordinates(trimmed);
    if (coords != null) return coords;
    Place named = findByName(trimmed);
    if (named != null) return named;
    throw new IllegalArgumentException(
        "unknown location \""
            + trimmed
            + "\" (pass a city such as Mountain View, London, New York, Tokyo, "
            + "coordinates \"lat,lng\", or \"none\")");
  }

  private static Place tryParseCoordinates(String text) {
    int comma = text.indexOf(',');
    if (comma <= 0 || comma != text.lastIndexOf(',')) return null;
    String left = text.substring(0, comma).trim();
    String right = text.substring(comma + 1).trim();
    double lat;
    double lng;
    try {
      lat = Double.parseDouble(left);
      lng = Double.parseDouble(right);
    } catch (NumberFormatException e) {
      return null;
    }
    validateLatLng(lat, lng);
    Place nearby = nearestPlace(lat, lng, MAX_REVERSE_RADIUS_KM);
    if (nearby != null) {
      return new Place(
          lat,
          lng,
          nearby.locality,
          nearby.adminArea,
          nearby.countryName,
          nearby.countryCode,
          nearby.postalCode,
          nearby.thoroughfare,
          nearby.subThoroughfare,
          nearby.featureName,
          nearby.addressLine,
          nearby.aliases);
    }
    return new Place(lat, lng, null, null, null, null, null, null, null, null, null, null);
  }

  /** Looks up the best matching known or custom place by name, or {@code null}. */
  public static Place findByName(String query) {
    List<Place> matches = matchPlaces(query, 1, 0, 0, 0, 0, false);
    return matches.isEmpty() ? null : matches.get(0);
  }

  /** Nearest custom or built-in place within {@code maxRadiusKm}, or {@code null}. */
  public static Place nearestPlace(double lat, double lng, double maxRadiusKm) {
    Place bestCustom = null;
    double bestCustomDist = CUSTOM_PLACE_RADIUS_KM;
    for (Place p : customPlaces) {
      double d = haversineKm(lat, lng, p.lat, p.lng);
      if (d <= bestCustomDist) {
        bestCustomDist = d;
        bestCustom = p;
      }
    }
    if (bestCustom != null) return bestCustom;

    Place best = null;
    double bestDist = maxRadiusKm;
    for (Place p : BUILT_IN) {
      double d = haversineKm(lat, lng, p.lat, p.lng);
      if (d <= bestDist) {
        bestDist = d;
        best = p;
      }
    }
    return best;
  }

  /** Preset option name matching {@code (lat, lng)}, or {@code "Custom"}. */
  public static String presetNameFor(double lat, double lng) {
    String best = "Custom";
    double bestDist = PRESET_MATCH_RADIUS_KM;
    for (String option : PRESET_OPTIONS) {
      if ("Custom".equals(option)) continue;
      Place p = findByName(option);
      if (p == null) continue;
      double d = haversineKm(lat, lng, p.lat, p.lng);
      if (d <= bestDist) {
        bestDist = d;
        best = option;
      }
    }
    return best;
  }

  /** Reverse-geocodes {@code (lat, lng)} offline into up to {@code maxResults} addresses. */
  public static List<Address> reverseGeocode(
      double lat, double lng, int maxResults, Locale locale) {
    List<Place> places = reversePlaces(lat, lng, maxResults);
    List<Address> out = new ArrayList<>(places.size());
    for (Place p : places) {
      out.add(p.toAddress(locale, p.lat, p.lng));
    }
    return out;
  }

  /** Reverse-geocodes {@code (lat, lng)} into up to {@code maxResults} matching places. */
  static List<Place> reversePlaces(double lat, double lng, int maxResults) {
    validateLatLng(lat, lng);
    if (maxResults <= 0) return Collections.emptyList();

    List<ScoredPlace> scored = new ArrayList<>();
    for (Place p : customPlaces) {
      double d = haversineKm(lat, lng, p.lat, p.lng);
      if (d <= CUSTOM_PLACE_RADIUS_KM) {
        scored.add(new ScoredPlace(p, 0, d));
      }
    }
    for (Place p : BUILT_IN) {
      double d = haversineKm(lat, lng, p.lat, p.lng);
      if (d <= MAX_REVERSE_RADIUS_KM) {
        scored.add(new ScoredPlace(p, 1, d));
      }
    }
    scored.sort(
        Comparator.comparingInt((ScoredPlace s) -> s.tier)
            .thenComparingDouble(s -> s.distanceKm));

    List<Place> out = new ArrayList<>(Math.min(maxResults, scored.size()));
    for (int i = 0; i < scored.size() && out.size() < maxResults; i++) {
      out.add(scored.get(i).place);
    }
    return out;
  }

  /** Forward-geocodes {@code locationName} offline into up to {@code maxResults} addresses. */
  public static List<Address> geocodeName(
      String locationName,
      int maxResults,
      double lowerLeftLat,
      double lowerLeftLng,
      double upperRightLat,
      double upperRightLng,
      boolean hasBounds,
      Locale locale) {
    List<Place> matches =
        geocodePlaces(
            locationName,
            maxResults,
            lowerLeftLat,
            lowerLeftLng,
            upperRightLat,
            upperRightLng,
            hasBounds);
    List<Address> out = new ArrayList<>(matches.size());
    for (Place p : matches) {
      out.add(p.toAddress(locale, p.lat, p.lng));
    }
    return out;
  }

  /** Forward-geocodes {@code locationName} into up to {@code maxResults} matching places. */
  static List<Place> geocodePlaces(
      String locationName,
      int maxResults,
      double lowerLeftLat,
      double lowerLeftLng,
      double upperRightLat,
      double upperRightLng,
      boolean hasBounds) {
    if (locationName == null) {
      throw new IllegalArgumentException("locationName == null");
    }
    if (hasBounds) {
      validateLatLng(lowerLeftLat, lowerLeftLng);
      validateLatLng(upperRightLat, upperRightLng);
    }
    if (maxResults <= 0 || locationName.trim().isEmpty()) return Collections.emptyList();

    return matchPlaces(
        locationName,
        maxResults,
        lowerLeftLat,
        lowerLeftLng,
        upperRightLat,
        upperRightLng,
        hasBounds);
  }

  private static List<Place> matchPlaces(
      String rawQuery,
      int maxResults,
      double lowerLeftLat,
      double lowerLeftLng,
      double upperRightLat,
      double upperRightLng,
      boolean hasBounds) {
    String q = normalize(rawQuery);
    if (q.isEmpty()) return Collections.emptyList();
    String[] tokens = q.split("[,\\s]+");

    List<ScoredPlace> scored = new ArrayList<>();
    scoreCandidates(
        customPlaces,
        0,
        q,
        tokens,
        lowerLeftLat,
        lowerLeftLng,
        upperRightLat,
        upperRightLng,
        hasBounds,
        scored);
    scoreCandidates(
        BUILT_IN,
        1,
        q,
        tokens,
        lowerLeftLat,
        lowerLeftLng,
        upperRightLat,
        upperRightLng,
        hasBounds,
        scored);

    scored.sort(
        Comparator.comparingInt((ScoredPlace s) -> s.tier)
            .thenComparingDouble(s -> s.distanceKm));

    List<Place> out = new ArrayList<>(Math.min(maxResults, scored.size()));
    for (int i = 0; i < scored.size() && out.size() < maxResults; i++) {
      out.add(scored.get(i).place);
    }
    return out;
  }

  private static void scoreCandidates(
      List<Place> places,
      int sourceOffset,
      String q,
      String[] tokens,
      double lowerLeftLat,
      double lowerLeftLng,
      double upperRightLat,
      double upperRightLng,
      boolean hasBounds,
      List<ScoredPlace> out) {
    for (int i = 0; i < places.size(); i++) {
      Place p = places.get(i);
      if (hasBounds && !inBounds(p.lat, p.lng, lowerLeftLat, lowerLeftLng, upperRightLat, upperRightLng)) {
        continue;
      }
      int rank = matchRank(p, q, tokens);
      if (rank >= 0) {
        out.add(new ScoredPlace(p, rank * 2 + sourceOffset, i));
      }
    }
  }

  private static int matchRank(Place p, String q, String[] tokens) {
    String locality = normalize(p.locality);
    String admin = normalize(p.adminArea);
    String country = normalize(p.countryName);
    String code = normalize(p.countryCode);
    String line = normalize(p.addressLine);
    String postal = normalize(p.postalCode);

    // 0: exact locality or alias match
    if (!locality.isEmpty() && locality.equals(q)) return 0;
    for (String alias : p.aliases) {
      if (normalize(alias).equals(q)) return 0;
    }

    // 1: exact "locality, ..." prefix or address line match
    if (!line.isEmpty() && line.equals(q)) return 1;
    if (!locality.isEmpty() && locality.startsWith(q)) return 1;
    if (!postal.isEmpty() && postal.equals(q)) return 1;

    // 2: all query tokens appear across the place's fields (e.g. "London, UK", "Mountain View CA")
    StringBuilder haystack = new StringBuilder();
    appendSpace(haystack, locality);
    appendSpace(haystack, admin);
    appendSpace(haystack, country);
    appendSpace(haystack, code);
    appendSpace(haystack, postal);
    appendSpace(haystack, line);
    for (String alias : p.aliases) appendSpace(haystack, normalize(alias));
    String hay = haystack.toString();
    if (hay.contains(q)) return 2;

    if (tokens.length > 1) {
      boolean allMatch = true;
      for (String token : tokens) {
        if (token.isEmpty()) continue;
        if (!hay.contains(token)) {
          allMatch = false;
          break;
        }
      }
      if (allMatch) return 3;
    }
    return -1;
  }

  private static boolean inBounds(
      double lat,
      double lng,
      double lowerLeftLat,
      double lowerLeftLng,
      double upperRightLat,
      double upperRightLng) {
    if (lat < lowerLeftLat || lat > upperRightLat) return false;
    if (lowerLeftLng <= upperRightLng) {
      return lng >= lowerLeftLng && lng <= upperRightLng;
    }
    // Antimeridian-crossing box.
    return lng >= lowerLeftLng || lng <= upperRightLng;
  }

  private static void appendSpace(StringBuilder sb, String text) {
    if (text == null || text.isEmpty()) return;
    if (sb.length() > 0) sb.append(' ');
    sb.append(text);
  }

  private static String normalize(String text) {
    return text == null ? "" : text.trim().toLowerCase(Locale.ROOT);
  }

  static void validateLatLng(double lat, double lng) {
    if (Double.isNaN(lat) || lat < -90.0 || lat > 90.0) {
      throw new IllegalArgumentException("Latitude must be between -90 and 90, got " + lat);
    }
    if (Double.isNaN(lng) || lng < -180.0 || lng > 180.0) {
      throw new IllegalArgumentException("Longitude must be between -180 and 180, got " + lng);
    }
  }

  static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
    double r = 6371.0;
    double dLat = Math.toRadians(lat2 - lat1);
    double dLng = Math.toRadians(lng2 - lng1);
    double a =
        Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2)
                * Math.sin(dLng / 2);
    return 2.0 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1.0 - a));
  }

  private static final class ScoredPlace {
    final Place place;
    final int tier;
    final double distanceKm;

    ScoredPlace(Place place, int tier, double distanceKm) {
      this.place = place;
      this.tier = tier;
      this.distanceKm = distanceKm;
    }
  }
}
