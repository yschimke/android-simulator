package ee.schimke.composeai.samples.appfunctions;

import android.app.appfunctions.AppFunctionException;
import android.app.appfunctions.AppFunctionService;
import android.app.appfunctions.ExecuteAppFunctionRequest;
import android.app.appfunctions.ExecuteAppFunctionResponse;
import android.app.appsearch.GenericDocument;
import android.content.pm.SigningInfo;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;

/** The function of {@code times_service.xml}. */
public final class TimesService extends AppFunctionService {
  @Override
  public void onExecuteFunction(
      ExecuteAppFunctionRequest request,
      String caller,
      SigningInfo signer,
      CancellationSignal cancelled,
      OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> answer) {
    if (!request.getFunctionIdentifier().equals("Times#multiply")) {
      answer.onError(
          new AppFunctionException(
              AppFunctionException.ERROR_FUNCTION_NOT_FOUND, request.getFunctionIdentifier()));
      return;
    }
    GenericDocument given = request.getParameters();
    long product = given.getPropertyLong("a") * given.getPropertyLong("b");
    answer.onResult(
        new ExecuteAppFunctionResponse(
            new GenericDocument.Builder<>("", "", "")
                .setPropertyLong(ExecuteAppFunctionResponse.PROPERTY_RETURN_VALUE, product)
                .build()));
  }
}
