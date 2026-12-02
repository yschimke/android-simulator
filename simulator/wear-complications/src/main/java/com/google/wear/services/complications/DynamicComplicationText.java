package com.google.wear.services.complications;

import com.google.wear.expression.ProtoLayoutDynamicString;

/** Complication text from a ProtoLayout dynamic string expression, evaluated by the watch face. */
public final class DynamicComplicationText extends ComplicationText {

  private final ProtoLayoutDynamicString expression;

  public DynamicComplicationText(ProtoLayoutDynamicString expression) {
    this.expression = expression;
  }

  public ProtoLayoutDynamicString getExpression() {
    return expression;
  }

  @Override
  public String summary() {
    return "(dynamic)";
  }
}
