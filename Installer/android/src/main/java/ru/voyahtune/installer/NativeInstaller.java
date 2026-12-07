package ru.voyahtune.installer;

import android.content.Context;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.function.Consumer;

final class NativeInstaller {
    private static final String LOG_TAG = "VoyahTuneInstaller";

    interface AdbOverride {
        JSONObject run(JSONObject request, byte[] input, long timeout) throws Exception;
    }
    static final class Failure extends IOException {
        final String code;

        Failure(String code, String message) {
            super(message);
            this.code = code;
        }
    }
    static {
        System.loadLibrary("voyahtune_installer_android");
    }

    private final File root;
    private final AndroidAdbTransport transport;
    private final Consumer<JSONObject> events;
    private final AdbOverride adbOverride;

    NativeInstaller(Context context, AndroidAdbTransport transport, Consumer<JSONObject> events) {
        root = new File(context.getFilesDir(), "installer");
        this.transport = transport;
        this.events = events;
        adbOverride = ((InstallerApplication) context.getApplicationContext()).installerAdbOverride;
    }

    Object call(String operation, JSONObject arguments) throws IOException {
        try {
            JSONObject reply = new JSONObject(invoke(root.getPath(), operation, arguments.toString(), this));
            if (!reply.getBoolean("ok")) {
                JSONObject error = reply.getJSONObject("error");
                throw new Failure(error.getString("code"), error.getString("message") + formatDetail(error.optString("detail")));
            }
            return reply.opt("value");
        } catch (JSONException error) {
            throw new IOException("Не удалось прочитать ответ движка установщика.", error);
        }
    }

    static JSONObject object(Object... fields) {
        JSONObject value = new JSONObject();
        try {
            for (int index = 0; index < fields.length; index += 2) {
                value.put((String) fields[index], fields[index + 1]);
            }
            return value;
        } catch (JSONException error) {
            throw new IllegalArgumentException(error);
        }
    }

    private static String formatDetail(String detail) {
        return detail.isEmpty() ? "" : "\n" + detail;
    }

    @SuppressWarnings("unused")
    public String runAdb(String request, byte[] input, long timeout) {
        try {
            transport.checkCancelled();
            var command = new JSONObject(request);
            return (adbOverride == null ? transport.run(command, input, timeout)
                    : adbOverride.run(command, input, timeout)).toString();
        } catch (AndroidAdbTransport.UnconfirmedCommand error) {
            return object("error", "ADB_RESULT_UNKNOWN", "message", error.getMessage()).toString();
        } catch (Exception error) {
            return object("error", "ADB_IO", "message", error.getMessage() == null
                    ? "USB-соединение потеряно." : error.getMessage()).toString();
        }
    }

    boolean usesMockAdb() {
        return adbOverride != null;
    }

    @SuppressWarnings("unused")
    public void onCoreEvent(String document) {
        try {
            var event = new JSONObject(document);
            if ("plan-timing".equals(event.optString("kind"))) {
                JSONObject timing = event.getJSONObject("data");
                Log.i(LOG_TAG, "Plan " + timing.getString("step") + " took " + timing.getLong("durationMs") + " ms");
            } else {
                events.accept(event);
            }
        } catch (JSONException error) {
            Log.w(LOG_TAG, "Invalid native event", error);
        }
    }

    @SuppressWarnings("unused")
    public AndroidHttpResponse openHttp(String address, String headers) {
        return AndroidHttpResponse.open(address, headers);
    }

    @SuppressWarnings("unused")
    public String postLog(String address, String idempotencyKey, byte[] body) {
        if (usesMockAdb()) {
            return "Отправка журнала выключена в инструментальных тестах.";
        }
        return AndroidHttpResponse.post(address, idempotencyKey, body);
    }

    @SuppressWarnings("unused")
    public String readLogcat(String serial, String command) {
        try {
            if (usesMockAdb()) {
                return object("output", adbOverride.run(object("args", new org.json.JSONArray().put("logcat-test").put(command),
                        "serial", serial), null, 2500).getString("stdout")).toString();
            }
            return object("output", transport.readLogcat(serial, command)).toString();
        } catch (Exception error) {
            return object("error", "Logcat недоступен").toString();
        }
    }
    private static native String invoke(String root, String operation, String request, NativeInstaller callback);
    static native void cancel();
}
