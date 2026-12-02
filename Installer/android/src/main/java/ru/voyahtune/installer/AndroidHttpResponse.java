package ru.voyahtune.installer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Arrays;

import javax.net.ssl.HttpsURLConnection;

final class AndroidHttpResponse implements AutoCloseable {
    private final HttpsURLConnection connection;
    private final InputStream body;
    private final JSONObject descriptor;

    private AndroidHttpResponse(HttpsURLConnection connection, InputStream body, JSONObject descriptor) {
        this.connection = connection;
        this.body = body;
        this.descriptor = descriptor;
    }

    static String post(String address, String idempotencyKey, byte[] body) {
        HttpsURLConnection connection = null;
        try {
            URI uri = URI.create(address);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !"voyahtune.ru".equalsIgnoreCase(uri.getHost())
                    || uri.getUserInfo() != null) {
                return "Недопустимый адрес выгрузки журнала.";
            }
            connection = (HttpsURLConnection) uri.toURL().openConnection();
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Idempotency-Key", idempotencyKey);
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(10000);
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(body.length);
            try (var output = connection.getOutputStream()) {
                output.write(body);
            }
            int status = connection.getResponseCode();
            return status >= 200 && status < 300 ? "" : "HTTP " + status;
        } catch (IOException | RuntimeException error) {
            return error.toString();
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    static AndroidHttpResponse open(String address, String headers) {
        HttpsURLConnection connection = null;
        try {
            URI uri = URI.create(address);
            var requestHeaders = new JSONArray(headers);
            for (int redirect = 0; redirect <= 5; redirect++) {
                if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null) {
                    throw new IOException("Требуется HTTPS-адрес без учётных данных.");
                }
                connection = (HttpsURLConnection) uri.toURL().openConnection();
                connection.setConnectTimeout(10000);
                connection.setReadTimeout(30000);
                connection.setInstanceFollowRedirects(false);
                for (int index = 0; index < requestHeaders.length(); index++) {
                    var header = requestHeaders.getJSONArray(index);
                    connection.setRequestProperty(header.getString(0), header.getString(1));
                }

                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) {
                        throw new IOException("Сервер не указал адрес перенаправления.");
                    }
                    uri = uri.resolve(location);
                    connection.disconnect();
                    connection = null;
                    continue;
                }

                JSONObject descriptor = NativeInstaller.object("status", status,
                        "range", connection.getHeaderField("Content-Range"),
                        "length", connection.getHeaderField("Content-Length"),
                        "encoding", connection.getHeaderField("Content-Encoding"));
                InputStream body = status >= 200 && status < 300 ? connection.getInputStream() : null;
                return new AndroidHttpResponse(connection, body, descriptor);
            }
            throw new IOException("Слишком много перенаправлений.");
        } catch (Exception error) {
            if (connection != null) {
                connection.disconnect();
            }
            return new AndroidHttpResponse(null, null, NativeInstaller.object("error", error.toString()));
        }
    }

    @SuppressWarnings("unused")
    public String describe() {
        return descriptor.toString();
    }

    @SuppressWarnings("unused")
    public byte[] read(int length) {
        if (body == null || length == 0) {
            return new byte[0];
        }
        byte[] buffer = new byte[length];
        try {
            int count = body.read(buffer);
            return count == length ? buffer : Arrays.copyOf(buffer, Math.max(count, 0));
        } catch (IOException interrupted) {
            return null;
        }
    }

    @Override
    public void close() {
        try {
            if (body != null) {
                body.close();
            }
        } catch (IOException error) {
            android.util.Log.d("VoyahTuneInstaller", "HTTP response closed", error);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }
}
