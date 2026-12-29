package ee.schimke.composeai.samples.appfunctions;

import android.app.appfunctions.AppFunctionException;
import android.app.appfunctions.AppFunctionService;
import android.app.appfunctions.ExecuteAppFunctionRequest;
import android.app.appfunctions.ExecuteAppFunctionResponse;
import android.app.appsearch.GenericDocument;
import android.content.pm.SigningInfo;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;

/** The functions of {@code sum_service.xml}. */
public final class SumService extends AppFunctionService {
  @Override
  public void onExecuteFunction(
      ExecuteAppFunctionRequest request,
      String caller,
      SigningInfo signer,
      CancellationSignal cancelled,
      OutcomeReceiver<ExecuteAppFunctionResponse, AppFunctionException> answer) {
    switch (request.getFunctionIdentifier()) {
      case "Sum#add" -> {
        GenericDocument given = request.getParameters();
        long sum = given.getPropertyLong("a") + given.getPropertyLong("b");
        answer.onResult(
            new ExecuteAppFunctionResponse(
                new GenericDocument.Builder<>("", "", "")
                    .setPropertyLong(ExecuteAppFunctionResponse.PROPERTY_RETURN_VALUE, sum)
                    .build()));
      }
      case "Sum#slow" -> cancelled.setOnCancelListener(() -> MainActivity.show("cancelled in the service"));
      default ->
          answer.onError(
              new AppFunctionException(
                  AppFunctionException.ERROR_FUNCTION_NOT_FOUND, request.getFunctionIdentifier()));
    }
  }
}
