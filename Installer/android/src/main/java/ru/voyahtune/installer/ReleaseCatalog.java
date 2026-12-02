package ru.voyahtune.installer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.HttpsURLConnection;

final class ReleaseCatalog implements AutoCloseable {
    static final String DEFAULT_ADDRESS = BuildConfig.DEFAULT_CATALOG_URL;
    private static final String ADDRESS_KEY = "address";

    interface Loader {
        List<String> load(String address) throws IOException;
    }

    private final Activity activity;
    private final Loader loader;
    private final SharedPreferences preferences;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AlertDialog dialog;
    private int requestId;

    ReleaseCatalog(Activity activity, Loader loader) {
        this.activity = activity;
        this.loader = loader;
        preferences = activity.getSharedPreferences("release-catalog", Context.MODE_PRIVATE);
    }

    void show() {
        String saved = preferences.getString(ADDRESS_KEY, DEFAULT_ADDRESS);
        var address = new EditText(activity);
        address.setHint("HTTPS-адрес каталога");
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        address.setSingleLine(true);
        address.setText(saved);

        var releases = new TextView(activity);
        releases.setTextSize(16);
        int spacing = Math.round(activity.getResources().getDisplayMetrics().density * 20);
        var content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(spacing, 0, spacing, spacing);
        content.setFocusableInTouchMode(true);
        content.addView(address);
        content.addView(releases);
        var scroll = new ScrollView(activity);
        scroll.addView(content);

        dialog = new AlertDialog.Builder(activity)
                .setTitle("Каталог релизов")
                .setView(scroll)
                .setPositiveButton("Загрузить", null)
                .setNeutralButton("По умолчанию", null)
                .setNegativeButton("Закрыть", null)
                .show();
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        content.requestFocus();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> applyAddress(address, releases));
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
            address.setText(DEFAULT_ADDRESS);
            applyAddress(address, releases);
        });
        refresh(saved, releases);
    }

    private void applyAddress(EditText input, TextView releases) {
        String address = input.getText().toString().trim();
        if (!validAddress(address)) {
            input.setError("Введите HTTPS-адрес каталога.");
            return;
        }
        if (!preferences.edit().putString(ADDRESS_KEY, address).commit()) {
            input.setError("Не удалось сохранить адрес.");
            return;
        }
        input.setError(null);
        input.clearFocus();
        refresh(address, releases);
    }

    private void refresh(String address, TextView releases) {
        int request = ++requestId;
        releases.setText("Загружаем список релизов…");
        worker.execute(() -> {
            String result;
            try {
                List<String> versions = loader.load(address);
                result = versions.isEmpty() ? "В каталоге пока нет релизов." : String.join("\n", versions);
            } catch (IOException | RuntimeException error) {
                result = "Не удалось загрузить список. Проверьте адрес и соединение.";
            }
            String message = result;
            activity.runOnUiThread(() -> {
                if (request == requestId && dialog.isShowing()) {
                    releases.setText(message);
                }
            });
        });
    }

    private static boolean validAddress(String address) {
        try {
            URI uri = URI.create(address);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    static List<String> loadVersions(String address) throws IOException {
        var connection = (HttpsURLConnection) URI.create(address).toURL().openConnection();
        connection.setConnectTimeout(6000);
        connection.setReadTimeout(6000);
        connection.setRequestProperty("Accept", "application/json");

        try (var input = connection.getInputStream(); var body = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) {
                if (body.size() + read > 1024 * 1024) {
                    throw new IOException("Release catalog is too large");
                }
                body.write(buffer, 0, read);
            }

            var releases = new JSONObject(body.toString("UTF-8")).getJSONArray("releases");
            var versions = new ArrayList<String>(releases.length());
            for (int index = 0; index < releases.length(); index++) {
                versions.add(releases.getJSONObject(index).getString("version"));
            }
            return versions;
        } catch (JSONException error) {
            throw new IOException("Invalid release catalog", error);
        } finally {
            connection.disconnect();
        }
    }

    @Override
    public void close() {
        requestId++;
        if (dialog != null) {
            dialog.dismiss();
        }
        worker.shutdownNow();
    }
}
