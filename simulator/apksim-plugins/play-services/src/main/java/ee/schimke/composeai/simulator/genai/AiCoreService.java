package ee.schimke.composeai.simulator.genai;

import static ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder.send;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.Fields;
import java.util.function.Consumer;
import org.json.JSONObject;

/**
 * AICore's service, as ML Kit's clients call it: the numbers of the calls and the fields are those of genai-prompt 1.0.0, whose AIDL keeps its names.
 * A client binds the {@link Provider}, gets the {@link Features} from it, and the {@link Model} for a feature from those.
 */
abstract class AiCoreService extends Binder {
  private static final String AIDL = "com.google.android.apps.aicore.aidl.";
  private static final String STREAMING_CALLBACK = AIDL + "ILLMStreamingCallback";

  /** The code of {@code AiCoreException} for a failed inference. */
  private static final int INFERENCE_ERROR = 2;

  private static final int INTERNAL_ERROR = 14;

  /** Of each interface that has one: a client leaves out what an older service lacks. */
  private static final int VERSION = 100;

  private final String descriptor;

  private AiCoreService(String name) {
    descriptor = AIDL + name;
    attachInterface(null, descriptor);
  }

  /** A call, its token read and {@code reply} begun. False for one that is not answered. */
  abstract boolean call(int code, Parcel data, Parcel reply) throws RemoteException;

  @Override
  protected final boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
    if (code == INTERFACE_TRANSACTION) {
      reply.writeString(descriptor);
      return true;
    }
    data.enforceInterface(descriptor);
    if (reply != null) reply.writeNoException();
    if (call(code, data, reply)) return true;
    System.err.println("[apksim] AICore: no answer to call " + code + " of " + descriptor);
    return super.onTransact(code, data, reply, flags);
  }

  /** What the app binds. */
  static final class Provider extends AiCoreService {
    Provider() {
      super("IAiCoreServiceProvider");
    }

    @Override
    boolean call(int code, Parcel data, Parcel reply) {
      if (code != 2) return false;
      send(data.readStrongBinder(), AIDL + "IAiCoreServiceProviderCallback", 2, p -> p.writeStrongBinder(new Features()));
      return true;
    }
  }

  /** What AICore can do: each feature the client names is there, and is the one model. */
  private static final class Features extends AiCoreService {
    private static final String DOWNLOAD = AIDL + "IDownloadListener2";

    Features() {
      super("IAICoreService");
    }

    @Override
    boolean call(int code, Parcel data, Parcel reply) {
      OnDeviceModel model = OnDeviceModel.current();
      switch (code) {
        case 3: // its status
          reply.writeInt(model.featureStatus());
          return true;
        case 5:
          reply.writeStrongBinder(new Model());
          return true;
        case 11:
          reply.writeInt(VERSION);
          return true;
        case 12:
          Fields feature = readArgument(data);
          IBinder listener = data.readStrongBinder();
          String name = feature == null ? "" : feature.string(1);
          model.executor.execute(() -> download(name, listener));
          reply.writeInt(0);
          return true;
        case 22:
          reply.writeInt(model.tokenLimit());
          return true;
        case 32:
          int id = data.readInt();
          reply.writeInt(1);
          feature(reply, id, model.modelName());
          return true;
        default:
          return false;
      }
    }

    private static void feature(Parcel p, int id, String modelName) {
      int feature = beginSafeParcel(p);
      writeStringField(p, 1, "simulated");
      writeStringField(p, 2, modelName);
      writeIntField(p, 5, id);
      writeIntField(p, 6, 1);
      writeStringField(p, 8, "");
      finishSafeParcel(p, feature);
    }

    private static void download(String feature, IBinder listener) {
      long bytes = ChatRequests.MODEL_BYTES;
      send(listener, DOWNLOAD, 2, p -> { // started
        p.writeString(feature);
        p.writeLong(bytes);
      });
      send(listener, DOWNLOAD, 3, p -> { // so far
        p.writeString(feature);
        p.writeLong(bytes / 2);
      });
      if (OnDeviceModel.current().finishDownload()) {
        send(listener, DOWNLOAD, 5, p -> p.writeString(feature));
        return;
      }
      send(listener, DOWNLOAD, 4, p -> {
        p.writeString(feature);
        p.writeInt(ModelFailure.NOT_ENOUGH_DISK_SPACE);
        p.writeString("Simulated failed download");
      });
    }
  }

  /** The model for one feature. */
  private static final class Model extends AiCoreService {
    private static final String PREPARED = AIDL + "IPrepareInferenceEngineCallback";
    private static final String TOKENS = AIDL + "ITokenizationCallback";
    private static final String METADATA = AIDL + "IFeatureMetadataCallback";

    /** Function calls and system prompts. Not what {@link GenAiClient} lacks too: thinking, caches and structured output. */
    private static final int[] CAPABILITIES = {2, 4};

    Model() {
      super("ILLMService");
    }

    @Override
    boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
      switch (code) {
        case 4: // the interface's version: from 2 on it prepares, from 3 on it describes itself
          reply.writeInt(VERSION);
          return true;
        case 5:
          prepare(data.readStrongBinder());
          reply.writeStrongBinder(new Cancellation(() -> {}));
          return true;
        case 6:
          reply.writeStrongBinder(new Cancellation(generate(readArgument(data), data.readStrongBinder())));
          return true;
        case 7:
          Fields counted = readArgument(data);
          data.readInt();
          count(counted, data.readStrongBinder());
          reply.writeStrongBinder(new Cancellation(() -> {}));
          return true;
        case 8:
          send(data.readStrongBinder(), METADATA, 1, p -> object(p, out -> {
            writeInts(out, 1, CAPABILITIES);
            writeIntField(out, 7, OnDeviceModel.current().tokenLimit());
          }));
          return true;
        default:
          return false;
      }
    }

    private static void prepare(IBinder callback) {
      OnDeviceModel model = OnDeviceModel.current();
      model.executor.execute(() -> {
        if ("available".equals(ModelStatus.NAMES[model.featureStatus()])) {
          send(callback, PREPARED, 2, p -> {});
        } else {
          send(callback, PREPARED, 3, p -> p.writeInt(ModelFailure.NOT_AVAILABLE));
        }
      });
    }

    private static void count(Fields request, IBinder callback) {
      try {
        int tokens = OnDeviceModel.promptTokens(AiCoreMessages.request(request));
        send(callback, TOKENS, 4, p -> object(p, out -> writeIntField(out, 1, tokens)));
      } catch (Exception e) {
        send(callback, TOKENS, 3, p -> p.writeInt(ModelFailure.REQUEST_PROCESSING_ERROR));
      }
    }

    /** Asks the model, and returns what cancels that. */
    private static Runnable generate(Fields request, IBinder callback) {
      AsyncQueue pieces = new AsyncQueue();
      IBinder streaming = request.binder(7);
      JSONObject json;
      try {
        json = AiCoreMessages.request(request);
      } catch (Exception e) {
        System.err.println("[apksim] AICore: the request cannot be read");
        e.printStackTrace();
        fail(callback, new ModelFailure(ModelFailure.REQUEST_PROCESSING_ERROR, e.toString()));
        return () -> {};
      }
      OnDeviceModel.current().generate(json, pieces);
      forward(pieces, streaming, callback, OnDeviceModel.promptTokens(json));
      return pieces::cancel;
    }

    private static void forward(AsyncQueue from, IBinder streaming, IBinder callback, int promptTokens) {
      from.next().whenComplete((item, error) -> {
        if (error != null) {
          fail(callback, error);
          return;
        }
        if (item == AsyncQueue.END) return;
        if (item instanceof ModelReply reply) {
          send(callback, AiCoreMessages.RESULT_CALLBACK, 2, p -> object(p, out -> AiCoreMessages.result(out, reply, promptTokens)));
        } else if (streaming != null) {
          send(streaming, STREAMING_CALLBACK, 2, p -> {
            p.writeInt(0);
            p.writeString((String) item);
          });
        }
        forward(from, streaming, callback, promptTokens);
      });
    }

    private static void fail(IBinder callback, Throwable cause) {
      int code = cause instanceof ModelFailure failure ? failure.code : INTERNAL_ERROR;
      send(callback, AiCoreMessages.RESULT_CALLBACK, 3, p -> object(p, out -> {
        writeIntField(out, 1, code);
        writeParcelableField(out, 3, details -> {
          int exception = beginSafeParcel(details);
          writeIntField(details, 1, INFERENCE_ERROR);
          writeIntField(details, 2, code);
          writeStringField(details, 3, String.valueOf(cause.getMessage()));
          finishSafeParcel(details, exception);
        });
      }));
    }
  }

  /** What a call that takes a while answers at once: the app may cancel it. */
  private static final class Cancellation extends AiCoreService {
    private final Runnable cancel;

    Cancellation(Runnable cancel) {
      super("ICancellationCallback");
      this.cancel = cancel;
    }

    @Override
    boolean call(int code, Parcel data, Parcel reply) {
      if (code != 2) return false;
      cancel.run();
      return true;
    }
  }

  /** One SafeParcelable as an argument, which is not null. */
  private static void object(Parcel p, Consumer<Parcel> fields) {
    p.writeInt(1);
    int object = beginSafeParcel(p);
    fields.accept(p);
    finishSafeParcel(p, object);
  }

  /** A List of Integers. */
  private static void writeInts(Parcel p, int field, int[] values) {
    writeParcelableField(p, field, out -> {
      out.writeInt(values.length);
      for (int value : values) out.writeInt(value);
    });
  }
}
