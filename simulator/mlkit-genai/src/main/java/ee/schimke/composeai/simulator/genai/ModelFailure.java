package ee.schimke.composeai.simulator.genai;

import java.util.Locale;

/** A failure of the model, which reaches the app as ML Kit's {@code GenAiException}. */
final class ModelFailure extends Exception {
  static final int REQUEST_PROCESSING_ERROR = 4;
  static final int NOT_AVAILABLE = 8;
  static final int BUSY = 9;
  static final int REQUEST_TOO_LARGE = 12;
  static final int RESPONSE_GENERATION_ERROR = 15;
  static final int NOT_SUPPORTED = 16;
  static final int PER_APP_BATTERY_USE_QUOTA_EXCEEDED = 27;
  static final int BACKGROUND_USE_BLOCKED = 30;
  static final int NOT_ENOUGH_DISK_SPACE = 501;

  /** {@code GenAiException.ErrorCode}. */
  final int code;

  ModelFailure(int code, String message) {
    super(message);
    this.code = code;
  }

  /** The error an agent names in {@code error}, as in {@code GenAiException.ErrorCode}. */
  static ModelFailure named(String name, String message) {
    int code;
    switch (name.toUpperCase(Locale.ROOT)) {
      case "REQUEST_PROCESSING_ERROR":
        code = REQUEST_PROCESSING_ERROR;
        break;
      case "NOT_AVAILABLE":
        code = NOT_AVAILABLE;
        break;
      case "BUSY":
        code = BUSY;
        break;
      case "REQUEST_TOO_LARGE":
        code = REQUEST_TOO_LARGE;
        break;
      case "RESPONSE_GENERATION_ERROR":
        code = RESPONSE_GENERATION_ERROR;
        break;
      case "NOT_SUPPORTED":
        code = NOT_SUPPORTED;
        break;
      case "PER_APP_BATTERY_USE_QUOTA_EXCEEDED":
        code = PER_APP_BATTERY_USE_QUOTA_EXCEEDED;
        break;
      case "BACKGROUND_USE_BLOCKED":
        code = BACKGROUND_USE_BLOCKED;
        break;
      case "NOT_ENOUGH_DISK_SPACE":
        code = NOT_ENOUGH_DISK_SPACE;
        break;
      default:
        throw new IllegalArgumentException("unknown GenAiException error code: " + name);
    }
    return new ModelFailure(code, message.isEmpty() ? "Simulated " + name : message);
  }
}
