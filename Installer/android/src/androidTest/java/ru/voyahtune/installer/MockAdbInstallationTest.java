package ru.voyahtune.installer;

import static androidx.test.espresso.Espresso.onView;
import static androidx.test.espresso.action.ViewActions.click;
import static androidx.test.espresso.action.ViewActions.closeSoftKeyboard;
import static androidx.test.espresso.action.ViewActions.replaceText;
import static androidx.test.espresso.assertion.ViewAssertions.matches;
import static androidx.test.espresso.matcher.RootMatchers.isDialog;
import static androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom;
import static androidx.test.espresso.matcher.ViewMatchers.withText;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.os.SystemClock;
import android.widget.EditText;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.espresso.NoMatchingViewException;
import androidx.test.espresso.ViewInteraction;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

@RunWith(AndroidJUnit4.class)
public final class MockAdbInstallationTest {
    private static final UUID FIRST_BOOT = UUID.fromString("912727c8-fea3-4f07-916e-546568d44a3a");
    private static final UUID NEXT_BOOT = UUID.fromString("3cfd88bf-e2ca-4c7f-868c-f972a3cca168");

    private final MockAdb adb = new MockAdb();
    private InstallerApplication application;

    @Before
    public void connectMockTransport() {
        application = ApplicationProvider.getApplicationContext();
        resetPreferences();
        application.testConnections = adb::open;
    }

    @After
    public void disconnectMockTransport() {
        application.testConnections = null;
        application.catalogLoader = ReleaseCatalog::loadVersions;
        resetPreferences();
    }

    @Test
    public void repeatsFailedStepWithoutInstallingAnAlreadyAppliedPackage() {
        adb.unavailable = true;
        adb.dropInstallReply = true;
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            press("Проверить подключение");
            awaitText("Определение ГУ · Ошибка");

            adb.unavailable = false;
            press("Повторить шаг");
            awaitText("Установка тестового пакета · Ошибка");
            awaitText("Чтение версии Android · Готово");
            scenario.recreate();
            awaitText("Установка тестового пакета · Ошибка");

            press("Повторить шаг");
            awaitText("Проверить переподключение");
            press("Проверить переподключение");
            adb.rebooted = true;
            press("ГУ загрузилось — продолжить");
            awaitText("Проверка завершена");

            assertTrue(adb.installed);
            assertEquals(1, adb.installs.get());
            assertEquals(1, adb.versionReads.get());
        }
    }

    @Test
    public void stopsRunningSessionAndReturnsToStartWithoutUndoingInstallation() throws Exception {
        adb.holdPackageCheck = true;
        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            press("Проверить подключение");
            awaitText("Проверить переподключение");
            press("Проверить переподключение");
            adb.rebooted = true;
            press("ГУ загрузилось — продолжить");
            assertTrue(adb.packageCheckStarted.await(5, TimeUnit.SECONDS));

            press("Остановить и вернуться к началу");
            assertTrue(adb.activeCheckClosed.await(5, TimeUnit.SECONDS));
            awaitText("Проверить подключение");
            awaitText("Определение ГУ · Ожидает");
            scenario.recreate();
            awaitText("Проверить подключение");
            assertTrue(adb.installed);
            assertEquals(1, adb.installs.get());
        }
    }

    @Test
    public void loadsFromEditedCatalogAddressAndKeepsItAfterReopening() {
        String customAddress = "https://example.test/releases";
        application.catalogLoader = address -> {
            if (ReleaseCatalog.DEFAULT_ADDRESS.equals(address)) {
                return List.of("4.9.0");
            }
            if (customAddress.equals(address)) {
                return List.of("5.0.0-beta");
            }
            throw new IOException("Unexpected catalog address");
        };

        try (var scenario = ActivityScenario.launch(MainActivity.class)) {
            press("Каталог релизов");
            awaitDialogText("4.9.0");
            onView(isAssignableFrom(EditText.class)).inRoot(isDialog()).perform(replaceText(customAddress), closeSoftKeyboard());
            onView(withText("Загрузить")).inRoot(isDialog()).perform(click());
            awaitDialogText("5.0.0-beta");
            onView(withText("Закрыть")).inRoot(isDialog()).perform(click());

            scenario.recreate();
            press("Каталог релизов");
            onView(isAssignableFrom(EditText.class)).inRoot(isDialog()).check(matches(withText(customAddress)));
            awaitDialogText("5.0.0-beta");
            onView(withText("По умолчанию")).inRoot(isDialog()).perform(click());
            awaitDialogText("4.9.0");
        }
    }

    private void resetPreferences() {
        application.getSharedPreferences("reboot-checkpoint", Context.MODE_PRIVATE).edit().clear().commit();
        application.getSharedPreferences("release-catalog", Context.MODE_PRIVATE).edit().clear().commit();
    }

    private void press(String label) {
        onView(withText(label)).perform(click());
    }

    private void awaitText(String label) {
        awaitText(onView(withText(label)), label);
    }

    private void awaitDialogText(String label) {
        awaitText(onView(withText(label)).inRoot(isDialog()), label);
    }

    private void awaitText(ViewInteraction view, String label) {
        long deadline = SystemClock.uptimeMillis() + 5000;
        do {
            try {
                view.check(matches(withText(label)));
                return;
            } catch (NoMatchingViewException error) {
                SystemClock.sleep(60);
            }
        } while (SystemClock.uptimeMillis() < deadline);
        view.check(matches(withText(label)));
    }

    private static final class MockAdb {
        private final AtomicInteger installs = new AtomicInteger();
        private final AtomicInteger versionReads = new AtomicInteger();
        private final CountDownLatch packageCheckStarted = new CountDownLatch(1);
        private final CountDownLatch activeCheckClosed = new CountDownLatch(1);
        private volatile boolean unavailable;
        private volatile boolean dropInstallReply;
        private volatile boolean rebooted;
        private volatile boolean installed;
        private volatile boolean holdPackageCheck;

        HeadUnitConnection open() throws IOException {
            if (unavailable) {
                throw new IOException("USB-соединение потеряно.");
            }
            return new Connection();
        }

        private final class Connection implements HeadUnitConnection {
            private final CountDownLatch stopped = new CountDownLatch(1);
            private boolean checkingPackages;

            @Override
            public boolean rehearsesInstallation() {
                return true;
            }

            @Override
            public BootSnapshot readBoot() {
                return new BootSnapshot("mock-voyah", rebooted ? NEXT_BOOT : FIRST_BOOT, true);
            }

            @Override
            public String readModel() {
                return "Voyah Mock ADB";
            }

            @Override
            public String readAndroidVersion() {
                versionReads.incrementAndGet();
                return "11";
            }

            @Override
            public boolean testPackageInstalled() {
                return installed;
            }

            @Override
            public void installTestPackage() throws IOException {
                installs.incrementAndGet();
                installed = true;
                if (dropInstallReply) {
                    throw new IOException("USB-соединение потеряно после отправки команды.");
                }
            }

            @Override
            public void checkPackageManager() throws IOException {
                if (!holdPackageCheck) {
                    return;
                }

                checkingPackages = true;
                packageCheckStarted.countDown();
                try {
                    if (!stopped.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("Подтверждение остановки не получено.");
                    }
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Моковый ADB прерван.", error);
                }
                throw new IOException("Моковый ADB остановлен.");
            }

            @Override
            public void requestStop() {
                stopped.countDown();
            }

            @Override
            public void close() {
                if (checkingPackages) {
                    activeCheckClosed.countDown();
                }
            }
        }
    }
}
