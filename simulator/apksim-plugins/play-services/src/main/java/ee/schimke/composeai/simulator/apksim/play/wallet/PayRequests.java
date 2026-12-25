package ee.schimke.composeai.simulator.apksim.play.wallet;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** The JSON of Google Pay's requests, checked as its reference describes them, and the answer to a payment. */
final class PayRequests {
  private static final Set<String> AUTHENTICATION = Set.of("PAN_ONLY", "CRYPTOGRAM_3DS");
  private static final Set<String> PRICES = Set.of("NOT_CURRENTLY_KNOWN", "ESTIMATED", "FINAL");

  private PayRequests() {}

  /** What is wrong with an IsReadyToPayRequest, or with the same part of a PaymentDataRequest. */
  static List<String> problems(JSONObject request) {
    List<String> wrong = new ArrayList<>();
    if (request.optInt("apiVersion", -1) != 2) wrong.add("apiVersion must be 2");
    if (request.optInt("apiVersionMinor", -1) < 0) wrong.add("apiVersionMinor must be set");
    JSONArray methods = request.optJSONArray("allowedPaymentMethods");
    if (methods == null || methods.length() == 0) wrong.add("allowedPaymentMethods must have a payment method");
    for (int i = 0; methods != null && i < methods.length(); i++) {
      String at = "allowedPaymentMethods[" + i + "]";
      JSONObject method = methods.optJSONObject(i);
      if (method == null || method.optString("type").isEmpty()) wrong.add(at + ".type must be set");
      else if (method.optString("type").equals("CARD")) {
        JSONObject parameters = method.optJSONObject("parameters");
        List<String> authentication = strings(parameters, "allowedAuthMethods");
        if (authentication.isEmpty()) wrong.add(at + ".parameters.allowedAuthMethods must be set");
        for (String a : authentication) if (!AUTHENTICATION.contains(a)) wrong.add(at + ": no such auth method: " + a);
        if (strings(parameters, "allowedCardNetworks").isEmpty()) wrong.add(at + ".parameters.allowedCardNetworks must be set");
      }
    }
    return wrong;
  }

  /** What is wrong with a PaymentDataRequest. */
  static List<String> paymentProblems(JSONObject request) {
    List<String> wrong = problems(request);
    JSONArray methods = request.optJSONArray("allowedPaymentMethods");
    for (int i = 0; methods != null && i < methods.length(); i++) {
      JSONObject method = methods.optJSONObject(i);
      if (method == null || !method.optString("type").equals("CARD")) continue;
      String at = "allowedPaymentMethods[" + i + "].tokenizationSpecification";
      JSONObject specification = method.optJSONObject("tokenizationSpecification");
      JSONObject parameters = specification == null ? null : specification.optJSONObject("parameters");
      switch (specification == null ? "" : specification.optString("type")) {
        case "PAYMENT_GATEWAY" -> {
          if (parameters == null || parameters.optString("gateway").isEmpty()) wrong.add(at + ".parameters.gateway must be set");
        }
        case "DIRECT" -> {
          if (parameters == null || parameters.optString("protocolVersion").isEmpty() || parameters.optString("publicKey").isEmpty()) {
            wrong.add(at + ".parameters must have protocolVersion and publicKey");
          }
        }
        default -> wrong.add(at + ".type must be PAYMENT_GATEWAY or DIRECT");
      }
    }
    JSONObject transaction = request.optJSONObject("transactionInfo");
    if (transaction == null) {
      wrong.add("transactionInfo must be set");
      return wrong;
    }
    if (!transaction.optString("currencyCode").matches("[A-Za-z]{3}")) wrong.add("transactionInfo.currencyCode must have three letters");
    String status = transaction.optString("totalPriceStatus");
    if (!PRICES.contains(status)) wrong.add("transactionInfo.totalPriceStatus must be one of " + new java.util.TreeSet<>(PRICES));
    String price = transaction.optString("totalPrice");
    if (price.isEmpty() ? !status.equals("NOT_CURRENTLY_KNOWN") : !price.matches("[0-9]+(\\.[0-9][0-9])?")) {
      wrong.add("transactionInfo.totalPrice must be a number, with two decimals or none");
    }
    return wrong;
  }

  /** The first payment method that is a card, or null. */
  static JSONObject card(JSONObject request) {
    JSONArray methods = request.optJSONArray("allowedPaymentMethods");
    for (int i = 0; methods != null && i < methods.length(); i++) {
      JSONObject method = methods.optJSONObject(i);
      if (method != null && method.optString("type").equals("CARD")) return method;
    }
    return null;
  }

  /** {@code network} when the app takes it, else the first that it does. */
  static String network(JSONObject request, String network) {
    List<String> allowed = strings(card(request).optJSONObject("parameters"), "allowedCardNetworks");
    return allowed.contains(network) ? network : allowed.get(0);
  }

  /** The shipping option chosen at first, or null. */
  static String shippingOption(JSONObject request) {
    JSONObject parameters = request.optJSONObject("shippingOptionParameters");
    if (parameters == null || !request.optBoolean("shippingOptionRequired")) return null;
    String chosen = parameters.optString("defaultSelectedOptionId");
    JSONArray options = parameters.optJSONArray("shippingOptions");
    JSONObject first = options == null ? null : options.optJSONObject(0);
    return !chosen.isEmpty() || first == null ? chosen : first.optString("id");
  }

  static JSONObject shippingAddress(JSONObject request) throws JSONException {
    JSONObject parameters = request.optJSONObject("shippingAddressParameters");
    List<String> countries = strings(parameters, "allowedCountryCodes");
    return address(countries.isEmpty() || countries.contains("US") ? "US" : countries.get(0), true,
        parameters != null && parameters.optBoolean("phoneNumberRequired"));
  }

  /** The PaymentData for a payment with a card, with what the request asks for and no more. */
  static JSONObject paymentData(JSONObject request, String network, String last4, String token) throws JSONException {
    JSONObject card = card(request);
    JSONObject parameters = card.getJSONObject("parameters");
    JSONObject info = new JSONObject().put("cardNetwork", network).put("cardDetails", last4).put("cardFundingSource", "CREDIT");
    if (parameters.optBoolean("assuranceDetailsRequired")) {
      info.put("assuranceDetails", new JSONObject().put("accountVerified", true)
          .put("cardHolderAuthenticated", strings(parameters, "allowedAuthMethods").contains("CRYPTOGRAM_3DS")));
    }
    if (parameters.optBoolean("billingAddressRequired")) {
      JSONObject billing = parameters.optJSONObject("billingAddressParameters");
      info.put("billingAddress", address("US", billing != null && billing.optString("format").startsWith("FULL"),
          billing != null && billing.optBoolean("phoneNumberRequired")));
    }
    JSONObject specification = card.getJSONObject("tokenizationSpecification");
    JSONObject data = new JSONObject().put("apiVersion", 2).put("apiVersionMinor", request.optInt("apiVersionMinor"))
        .put("paymentMethodData", new JSONObject().put("type", "CARD").put("description", network + " •••• " + last4)
            .put("info", info).put("tokenizationData", new JSONObject().put("type", specification.getString("type"))
                .put("token", token != null ? token : token(specification))));
    if (request.optBoolean("emailRequired")) data.put("email", "test.user@example.com");
    if (request.optBoolean("shippingAddressRequired")) data.put("shippingAddress", shippingAddress(request));
    String option = shippingOption(request);
    if (option != null) data.put("shippingOptionData", new JSONObject().put("id", option));
    return data;
  }

  /** Google's own for its example gateway. Any other says that it is a test's: no gateway takes it. */
  private static String token(JSONObject specification) throws JSONException {
    JSONObject parameters = specification.getJSONObject("parameters");
    if (specification.getString("type").equals("DIRECT")) {
      return new JSONObject().put("protocolVersion", parameters.getString("protocolVersion")).put("signature", "apksim-test")
          .put("intermediateSigningKey", new JSONObject().put("signedKey", "{}").put("signatures", new JSONArray().put("apksim-test")))
          .put("signedMessage", "{\"apksim\":\"a test payment, not encrypted\"}").toString();
    }
    return parameters.getString("gateway").equals("example") ? "examplePaymentMethodToken" : "apksim-test-payment-token";
  }

  private static JSONObject address(String country, boolean full, boolean phone) throws JSONException {
    boolean us = country.equals("US");
    JSONObject address = new JSONObject().put("name", "Test User").put("postalCode", us ? "94043" : "10000").put("countryCode", country);
    if (full) {
      address.put("address1", "1 Test Street").put("address2", "").put("address3", "")
          .put("locality", us ? "Mountain View" : "Test City").put("administrativeArea", us ? "CA" : "").put("sortingCode", "");
    }
    if (phone) address.put("phoneNumber", "+1 650-555-0100");
    return address;
  }

  private static List<String> strings(JSONObject in, String name) {
    List<String> out = new ArrayList<>();
    JSONArray values = in == null ? null : in.optJSONArray(name);
    for (int i = 0; values != null && i < values.length(); i++) out.add(values.optString(i));
    return out;
  }
}
