package com.google.wear.services.complications;

/** Fixed complication text. */
public final class PlainComplicationText extends ComplicationText {

  private final CharSequence text;

  public PlainComplicationText(CharSequence text) {
    this.text = text;
  }

  public CharSequence getText() {
    return text;
  }

  @Override
  public String summary() {
    return text == null ? "" : text.toString();
  }
}
