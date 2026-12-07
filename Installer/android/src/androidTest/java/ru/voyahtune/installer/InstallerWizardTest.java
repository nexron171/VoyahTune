package ru.voyahtune.installer;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.Espresso.pressBack;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.scrollTo;
import static androidx.test.espresso.assertion.ViewAssertions.doesNotExist;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.hasSibling;
import static androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom;
import static androidx.test.espresso.matcher.ViewMatchers.isChecked;
import static androidx.test.espresso.matcher.ViewMatchers.isDisplayed;
import static androidx.test.espresso.matcher.ViewMatchers.isEnabled;
import static androidx.test.espresso.matcher.ViewMatchers.withContentDescription;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.not;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static ru.voyahtune.installer.NativeInstaller.object;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Base64;
import android.widget.ProgressBar;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.espresso.NoMatchingViewException;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.core.content.FileProvider;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.math.BigInteger;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.zip.ZipInputStream;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.Assume;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class InstallerWizardTest {
    @Test
    public void displaysOptionsForSupportedHeadUnitAfterVerifiedZip() throws Exception {
        checkModel("H97C", true);
    }

    @Test
    public void omitsModelSpecificOptionsOnH97X() throws Exception {
        checkModel("H97X", false);
    }

    @Test
    public void marksTheChosenCatalogEntryWhenVersionsShareAnArchive() throws Exception {
        InstallerApplication application = ApplicationProvider.getApplicationContext();
        var preferences = installerPreferences(application);
        String oldSelection = preferences.getString("selection", null);
        String address = "https://127.0.0.1:1/" + UUID.randomUUID();
        byte[] addressHash = MessageDigest.getInstance("SHA-256").digest(address.getBytes(StandardCharsets.UTF_8));
        var downloads = new File(application.getFilesDir(), "installer/downloads");
        var catalogFile = new File(downloads, String.format("ota-catalog-%064x.json", new BigInteger(1, addressHash)));
        try (var transport = new AndroidAdbTransport(application, message -> { })) {
            var installer = new NativeInstaller(application, transport, event -> { });
            var zip = new File(application.getCacheDir(), "installer-test.zip");
            JSONObject payload = (JSONObject) installer.call("import", object("path", zip.getAbsolutePath()));
            String archiveHash = new File(payload.getString("path")).getName();
            String apkVersion = payload.getString("version");
            String first = "98.0.1-beta";
            String second = "98.0.0-beta";
            JSONArray releases = new JSONArray()
                    .put(catalogEntry(first, archiveHash, address, zip.length()))
                    .put(catalogEntry(second, archiveHash, address, zip.length()))
                    .put(catalogEntry(apkVersion, "0".repeat(64), address, zip.length()));
            JSONObject catalog = object("schemaVersion", 1, "generatedAt", "", "releases", releases,
                    "installerDownloads", new JSONArray());
            Files.write(catalogFile.toPath(), catalog.toString().getBytes(StandardCharsets.UTF_8));
            JSONObject settings = (JSONObject) installer.call("settings", object());
            preferences.edit().remove("selection").commit();
            installer.call("set-address", object("address", address));
            try (var scenario = ActivityScenario.launch(InstallerActivity.class)) {
                awaitEnabled("Выбрать " + first);
                onView(withText("Выбрать " + first)).perform(scrollTo(), click());
                awaitEnabled("Далее");
                onView(allOf(withText("✓ Выбран"), hasSibling(withText(first)))).check(matches(withText("✓ Выбран")));
                onView(withText("Выбрать " + apkVersion)).check(matches(isEnabled()));

                onView(withText("Выбрать " + second)).perform(scrollTo(), click());
                awaitEnabled("Далее");
                onView(allOf(withText("✓ Выбран"), hasSibling(withText(first)))).check(doesNotExist());
                onView(allOf(withText("✓ Выбран"), hasSibling(withText(second)))).check(matches(withText("✓ Выбран")));
            } finally {
                installer.call("set-address", object("address", settings.getString("catalogUrl")));
            }
        } finally {
            preferences.edit().putString("selection", oldSelection).commit();
            Files.deleteIfExists(catalogFile.toPath());
        }
    }

    private JSONObject catalogEntry(String version, String archiveHash, String address, long size) {
        return object("version", version, "channel", "prerelease", "publishedAt", "", "notesUrl", "",
                "minimumInstallerVersion", "1.9.0", "minimumOtaVersion", "4.0.0",
                "requirements", object("minInstallerVersion", "1.9.0", "requiredCapabilities", new JSONArray()),
                "payload", object("url", address, "size", size, "sha256", archiveHash, "manifestSchema", 5));
    }

    @Test
    public void installsAndRemovesSignedPayloadUsingSharedEngineOnFakeAdb() throws Exception {
        var arguments = InstrumentationRegistry.getArguments();
        String portText = arguments.getString("fakeAdbPort");
        String token = arguments.getString("fakeAdbToken");
        Assume.assumeTrue("Start the test fixture bridge for the full installer run", portText != null && token != null);
        int port = Integer.parseInt(portText);
        InstallerApplication application = ApplicationProvider.getApplicationContext();
        var preferences = installerPreferences(application);
        String oldSelection = preferences.getString("selection", null);
        var holdRoot = new AtomicBoolean();
        var rootEntered = new CountDownLatch(1);
        var releaseRoot = new CountDownLatch(1);
        application.installerAdbOverride = (request, input, timeout) -> {
            if (holdRoot.get() && "root".equals(request.getJSONArray("args").getString(0))) {
                rootEntered.countDown();
                if (!releaseRoot.await(20, TimeUnit.SECONDS)) {
                    throw new IOException("Timed out waiting for the test to release ADB");
                }
                return object("code", 0, "stdout", "", "stderr", "");
            }
            return fixtureAdb(port, token, request, input);
        };
        try (var transport = new AndroidAdbTransport(application, message -> { })) {
            NativeInstaller installer = new NativeInstaller(application, transport, event -> { });
            var zip = new File(application.getCacheDir(), "installer-test.zip");
            JSONObject payload = (JSONObject) installer.call("import", object("path", zip.getAbsolutePath()));
            preferences.edit().putString("selection", payload.toString()).commit();

            try (var scenario = ActivityScenario.launch(InstallerActivity.class)) {
                performOperation("Установить VoyahTune");
                checkLog(preferences.getString("lastLog", ""));
                checkArchive(application, preferences.getString("lastReport", ""), preferences.getString("lastLog", ""));
                onView(withText("К началу")).perform(click());
                onView(withText("Удаление")).perform(click());
                performOperation("Удалить VoyahTune");
                checkLog(preferences.getString("lastLog", ""));

                pressBack();
                awaitEnabled("Удалить VoyahTune");
                pressBack();
                awaitEnabled("Проверить подключение");
                onView(withContentDescription("Назад")).perform(click());
                awaitEnabled("Далее");
                onView(withText("Установка")).perform(click());

                prepareOperation("Установить VoyahTune");
                holdRoot.set(true);
                confirmOperation("Установить VoyahTune");
                assertTrue("The fixture must hold a command during the operation", rootEntered.await(15, TimeUnit.SECONDS));
                onView(withText("Остановить и вернуться к началу")).perform(click());
                onView(withText("Остановка…")).check(matches(not(isEnabled())));
                onView(withContentDescription("Назад")).check(matches(not(isEnabled())));
                pressBack();
                onView(withText("Установка VoyahTune")).check(matches(withText("Установка VoyahTune")));
                releaseRoot.countDown();
                awaitEnabled("Далее");
            }
        } finally {
            releaseRoot.countDown();
            application.installerAdbOverride = null;
            preferences.edit().putString("selection", oldSelection).commit();
        }
    }

    private void performOperation(String action) throws Exception {
        prepareOperation(action);
        confirmOperation(action);
        awaitEnabled("Сохранить отчёт", 180000);
        onView(withText("Операция завершена.")).check(matches(withText("Операция завершена.")));
        onView(withText("Поделиться логами")).check(matches(isEnabled()));
    }

    private void prepareOperation(String action) {
        awaitEnabled("Далее");
        onView(withText("Далее")).perform(click());
        onView(withText("Проверить подключение")).perform(click());
        awaitEnabled(action);
    }

    private void confirmOperation(String action) {
        onView(withText(action)).perform(click());
        onView(withText("Продолжить")).inRoot(isDialog()).perform(click());
        onView(withContentDescription("Назад")).check(matches(not(isEnabled())));
        pressBack();
        onView(withText("Шаги операции")).check(matches(withText("Шаги операции")));
    }

    private JSONObject fixtureAdb(int port, String token, JSONObject request, byte[] input) throws Exception {
        var args = request.getJSONArray("args");
        String command = args.getString(0);
        if (command.equals("logcat-test")) {
            String shell = args.getString(1);
            String stdout = shell.startsWith("cat ") ? "mock-boot\n" : shell.startsWith("date ")
                    ? "12-01 10:00:00.001\n"
                    : "12-01 10:00:00.000 3 4 E AndroidRuntime: historic crash\n"
                        + "12-01 10:00:01.000 3 4 D CanBusService: wheel speed\n"
                        + "12-01 10:00:01.001 3 4 I PackageManager: fixture APK installed\n";
            return object("code", 0, "stdout", stdout, "stderr", "");
        }
        if (input != null) {
            request.put("input", Base64.encodeToString(input, Base64.NO_WRAP));
        }
        if (command.equals("push") || command.equals("install")) {
            int index = command.equals("push") ? 1 : args.length() - 1;
            File source = new File(args.getString(index));
            if (!source.getParentFile().getName().equals("common")) {
                request.put("file", Base64.encodeToString(Files.readAllBytes(source.toPath()), Base64.NO_WRAP));
            }
        }
        byte[] body = request.toString().getBytes(StandardCharsets.UTF_8);
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(105000);
            var output = socket.getOutputStream();
            String header = "POST /adb HTTP/1.0\r\nAuthorization: " + token + "\r\nContent-Length: " + body.length + "\r\n\r\n";
            output.write(header.getBytes(StandardCharsets.US_ASCII));
            output.write(body);
            output.flush();
            try (var reply = new DataInputStream(new BufferedInputStream(socket.getInputStream()))) {
                String status = reply.readLine();
                if (status == null || !status.contains(" 200 ")) {
                    throw new IOException("Mock ADB did not respond: " + status);
                }
                String line;
                while ((line = reply.readLine()) != null && !line.isEmpty()) { }
                JSONObject result = new JSONObject(new String(reply.readAllBytes(), StandardCharsets.UTF_8));
                if (command.equals("pull") && result.has("file")) {
                    Files.write(new File(args.getString(2)).toPath(), Base64.decode(result.getString("file"), Base64.DEFAULT));
                }
                return result;
            }
        }
    }

    private void checkLog(String path) throws IOException {
        String logs = new String(Files.readAllBytes(new File(path).toPath()), StandardCharsets.UTF_8);
        String entry = "fixture APK installed";
        assertTrue("Relevant Android logcat was saved", logs.contains(entry));
        assertTrue("Polling saves the same entry once", logs.indexOf(entry) == logs.lastIndexOf(entry));
        assertFalse("Logcat excludes logs before the session", logs.contains("historic crash"));
        assertFalse("Logcat filters unrelated signals", logs.contains("wheel speed"));
    }

    private void checkArchive(Context context, String reportPath, String logPath) throws IOException {
        File archive = InstallationArchive.create(context.getCacheDir(), new File(reportPath), new File(logPath));
        try {
            var uri = FileProvider.getUriForFile(context, context.getPackageName() + ".installation-logs", archive);
            var entries = new HashMap<String, String>();
            try (var source = context.getContentResolver().openInputStream(uri);
                 var zip = new ZipInputStream(source)) {
                java.util.zip.ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
            assertNotNull(entries.get("operation/report.json"));
            assertTrue(entries.get("operation/events.jsonl").contains("command-finished"));
            assertTrue(entries.get("session/logs.jsonl").contains("fixture APK installed"));
            assertNotNull(entries.get("session/session.json"));
            assertFalse(entries.keySet().stream().anyMatch(name -> name.endsWith(".apk")));
        } finally {
            Files.deleteIfExists(archive.toPath());
        }
    }

    private void checkModel(String model, boolean oemOptions) throws Exception {
        InstallerApplication application = ApplicationProvider.getApplicationContext();
        var preferences = installerPreferences(application);
        String oldSelection = preferences.getString("selection", null);
        var propertiesRequested = new CountDownLatch(1);
        var releaseProperties = new CountDownLatch(1);
        var inspectedInstalledApk = new AtomicBoolean();
        application.installerAdbOverride = (request, input, timeout) -> {
            String command = request.getJSONArray("args").getString(0);
            String script = input == null ? "" : new String(input, StandardCharsets.UTF_8);
            if (command.equals("pull") || script.startsWith("pm path ") || script.contains("sha256sum ")) {
                inspectedInstalledApk.set(true);
                return object("code", 1, "stdout", "", "stderr", "Installed APK files are unavailable");
            }
            String result = "";
            if (command.equals("devices")) {
                result = "List of devices attached\nMOCK-CAR\tdevice model:Voyah_Free\n";
            } else if (command.equals("shell")) {
                if (script.contains("ro.product.cpu.abilist")) {
                    propertiesRequested.countDown();
                    if (!releaseProperties.await(20, TimeUnit.SECONDS)) {
                        throw new IOException("Timed out waiting for the test to release the head unit check");
                    }
                    result = "voyah/mock\n" + model + "\n30\narm64-v8a\n";
                } else if (script.contains("persist.tracking.frombrand")) {
                    result = model + "\nH97C\n";
                } else if (script.contains("pm list packages")) {
                    result = """
                            package:android
                            package:com.qinggan.canbus.service
                            package:com.qinggan.keymanager.service
                            package:ru.big.town.anative
                            package:ru.big.town.restoremode
                            """;
                }
            }
            return object("code", 0, "stdout", result, "stderr", "");
        };

        var zip = new File(application.getCacheDir(), "installer-test.zip");
        var unusedTransport = new AndroidAdbTransport(application, message -> { });
        try (unusedTransport) {
            assertTrue("Copy a verified VoyahTune ZIP to cache/installer-test.zip before the emulator test", zip.isFile());
            NativeInstaller installer = new NativeInstaller(application, unusedTransport, event -> { });
            JSONObject payload = (JSONObject) installer.call("import", object("path", zip.getAbsolutePath()));
            preferences.edit().putString("selection", payload.toString()).commit();

            try (var scenario = ActivityScenario.launch(InstallerActivity.class)) {
                awaitEnabled("Далее");
                onView(withText("Открыть локальный ZIP")).check(matches(isEnabled()));
                onView(withText("Далее")).perform(click());
                onView(withText("Проверить подключение")).perform(click());
                try {
                    assertTrue("Head unit check must ask ADB for properties", propertiesRequested.await(15, TimeUnit.SECONDS));
                    onView(isAssignableFrom(ProgressBar.class)).check(matches(isDisplayed()));
                    onView(withText("Проверить подключение")).check(matches(not(isEnabled())));
                } finally {
                    releaseProperties.countDown();
                }
                awaitEnabled("Установить VoyahTune");
                assertFalse("The installation plan must not inspect installed APK files", inspectedInstalledApk.get());
                onView(withText("Яндекс DNS")).check(matches(withText("Яндекс DNS")));
                onView(withText("Оставить как есть")).check(matches(isChecked()));
                onView(withText("Выключить")).perform(click()).check(matches(isChecked()));
                onView(withText("Восстановить оригинальный звук поворотников")).check(matches(not(isChecked())));
                if (oemOptions) {
                    onView(withText("Включить Fake аккаунт")).check(matches(not(isChecked())));
                    onView(withText("Отключить китайскую навигацию")).check(matches(not(isChecked())));
                } else {
                    onView(withText("Включить Fake аккаунт")).check(doesNotExist());
                    onView(withText("Отключить китайскую навигацию")).check(doesNotExist());
                }
                pressBack();
                awaitEnabled("Проверить подключение");
                onView(isAssignableFrom(ProgressBar.class)).check(doesNotExist());
                onView(withContentDescription("Назад")).perform(click());
                awaitEnabled("Далее");
            }
        } finally {
            releaseProperties.countDown();
            application.installerAdbOverride = null;
            preferences.edit().putString("selection", oldSelection).commit();
        }
    }

    private SharedPreferences installerPreferences(InstallerApplication application) {
        String activityName = InstallerActivity.class.getName();
        String packagePrefix = application.getPackageName() + ".";
        String preferenceName = activityName.startsWith(packagePrefix)
                ? activityName.substring(packagePrefix.length()) : activityName;
        return application.getSharedPreferences(preferenceName, Context.MODE_PRIVATE);
    }

    private void awaitEnabled(String label) {
        awaitEnabled(label, 12000);
    }

    private void awaitEnabled(String label, long waitMillis) {
        long deadline = SystemClock.uptimeMillis() + waitMillis;
        do {
            try {
                onView(withText(label)).check(matches(isEnabled()));
                return;
            } catch (AssertionError | NoMatchingViewException error) {
                SystemClock.sleep(120);
            }
        } while (SystemClock.uptimeMillis() < deadline);
        onView(withText(label)).check(matches(isEnabled()));
    }
}
