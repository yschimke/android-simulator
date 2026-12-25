package ee.schimke.composeai.simulator.apksim.play.wallet;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Parcel;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/** IPayButtonCreator: the view in a client's PayButton, plain text on the button's colour instead of Google's logo. */
public class PayButtons extends ModuleBinder {
  private static final int LIGHT = 2;

  protected PayButtons() {
    super("com.google.android.gms.wallet.button.IPayButtonCreator");
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    if (code != 1) return false;
    Object[] contexts = (Object[]) unwrap(data.readStrongBinder());  // the module's, and the app's
    SafeParcels.Fields options = SafeParcels.readArgument(data);
    return answer(reply, wrap(button((Context) contexts[1], options)));
  }

  private static View button(Context context, SafeParcels.Fields options) {
    boolean light = options.integer(2, 0) == LIGHT;
    int type = options.integer(1, 1);
    float dp = context.getResources().getDisplayMetrics().density;
    TextView button = new TextView(context);
    button.setText(text(type));
    button.setTextSize(16);
    button.setSingleLine();
    button.setGravity(Gravity.CENTER);
    button.setTextColor(light ? Color.BLACK : Color.WHITE);
    button.setMinHeight(Math.round(48 * dp));
    button.setPadding(Math.round(24 * dp), 0, Math.round(24 * dp), 0);
    GradientDrawable shape = new GradientDrawable();
    shape.setColor(light ? Color.WHITE : Color.BLACK);
    shape.setCornerRadius(options.integer(3, 0));
    shape.setStroke(Math.round(dp), light ? 0xFF747775 : 0xFF3C4043);
    button.setBackground(new RippleDrawable(ColorStateList.valueOf(light ? 0x1F000000 : 0x3DFFFFFF), shape, null));
    return button;
  }

  /** For a ButtonConstants.ButtonType. */
  private static String text(int type) {
    return switch (type) {
      case 2 -> "Book with Google Pay";
      case 3 -> "Checkout with Google Pay";
      case 4 -> "Donate with Google Pay";
      case 5 -> "Order with Google Pay";
      case 6 -> "Pay with Google Pay";
      case 7 -> "Subscribe with Google Pay";
      case 8 -> "Google Pay";
      case 9 -> "Pay with Pix";
      case 10 -> "Pay with e-wallet";
      default -> "Buy with Google Pay";
    };
  }
}
