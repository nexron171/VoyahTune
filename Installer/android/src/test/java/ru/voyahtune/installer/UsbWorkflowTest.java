package ru.voyahtune.installer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.junit.Test;

public class UsbWorkflowTest {
    private static final UUID FIRST_BOOT = UUID.fromString("912727c8-fea3-4f07-916e-546568d44a3a");
    private static final UUID NEXT_BOOT = UUID.fromString("3cfd88bf-e2ca-4c7f-868c-f972a3cca168");
    private final List<UsbWorkflow.Progress> journal = new ArrayList<>();
    private final List<String> commands = new ArrayList<>();

    @Test
    public void resumesAtFailedCommandAfterCableLoss() throws IOException {
        var firstConnection = new HeadUnit("car-1", FIRST_BOOT);
        firstConnection.failOn = "version";

        var stopped = run(UsbWorkflow.Progress.initial(), firstConnection);

        assertEquals(UsbWorkflow.Step.ANDROID_VERSION, stopped.step());
        assertEquals(UsbWorkflow.Status.FAILED, stopped.status());
        assertEquals(UsbWorkflow.Status.DONE, stopped.statusOf(UsbWorkflow.Step.MODEL));
        assertEquals(List.of("identify", "model", "version"), commands);
        assertTrue(journal.contains(stopped));

        commands.clear();
        var resumed = run(stopped, new HeadUnit("car-1", FIRST_BOOT));

        assertEquals(List.of("identify", "version"), commands);
        assertEquals("Voyah", resumed.model());
        assertEquals("11", resumed.androidVersion());
        assertEquals(UsbWorkflow.Step.PREPARE_REBOOT, resumed.step());
    }

    @Test
    public void processInterruptionPreservesInFlightStepAndCompletedResults() throws IOException {
        var firstConnection = new HeadUnit("car-1", FIRST_BOOT);
        firstConnection.failOn = "version";
        run(UsbWorkflow.Progress.initial(), firstConnection);

        var inFlight = journal.stream().filter(progress -> progress.step() == UsbWorkflow.Step.ANDROID_VERSION
                && progress.status() == UsbWorkflow.Status.RUNNING).findFirst().orElseThrow();
        var restored = inFlight.restoreInterrupted();

        assertEquals(UsbWorkflow.Status.FAILED, restored.status());
        assertEquals(UsbWorkflow.Status.DONE, restored.statusOf(UsbWorkflow.Step.MODEL));
        commands.clear();
        run(restored, new HeadUnit("car-1", FIRST_BOOT));
        assertEquals(List.of("identify", "version"), commands);
    }

    @Test
    public void cannotRunAnUnfinishedCommandOnAnotherHeadUnit() throws IOException {
        var firstConnection = new HeadUnit("car-1", FIRST_BOOT);
        firstConnection.failOn = "version";
        var stopped = run(UsbWorkflow.Progress.initial(), firstConnection);

        commands.clear();
        var wrongCar = run(stopped, new HeadUnit("car-2", FIRST_BOOT));

        assertEquals(List.of("identify"), commands);
        assertEquals(stopped.step(), wrongCar.step());
        assertEquals(UsbWorkflow.Status.FAILED, wrongCar.status());
    }

    @Test
    public void waitsForRebootAndRetriesOnlyFinalCommandIfCableDropsAgain() throws IOException {
        var prepared = run(UsbWorkflow.Progress.initial(), new HeadUnit("car-1", FIRST_BOOT));
        var waiting = prepared.awaitReboot();
        var stillWaiting = run(waiting, new HeadUnit("car-1", FIRST_BOOT));
        assertEquals(UsbWorkflow.Status.WAITING, stillWaiting.status());
        assertEquals(UsbWorkflow.Step.VERIFY_REBOOT, stillWaiting.step());

        var rebooted = new HeadUnit("car-1", NEXT_BOOT);
        rebooted.failOn = "package";
        var stopped = run(stillWaiting, rebooted);
        assertEquals(UsbWorkflow.Status.DONE, stopped.statusOf(UsbWorkflow.Step.VERIFY_REBOOT));
        assertEquals(UsbWorkflow.Step.PACKAGE_MANAGER, stopped.step());

        commands.clear();
        var finished = run(stopped, new HeadUnit("car-1", NEXT_BOOT));
        assertEquals(List.of("identify", "package"), commands);
        assertEquals(UsbWorkflow.Step.COMPLETE, finished.step());
    }

    private UsbWorkflow.Progress run(UsbWorkflow.Progress previous, HeadUnit headUnit) throws IOException {
        return UsbWorkflow.run(previous, headUnit, journal::add);
    }

    private final class HeadUnit implements UsbWorkflow.Commands {
        private final String serial;
        private final UUID bootId;
        private String failOn;

        HeadUnit(String serial, UUID bootId) {
            this.serial = serial;
            this.bootId = bootId;
        }

        @Override
        public BootSnapshot readBoot() throws IOException {
            command("identify");
            return new BootSnapshot(serial, bootId, true);
        }

        @Override
        public String readModel() throws IOException {
            command("model");
            return "Voyah";
        }

        @Override
        public String readAndroidVersion() throws IOException {
            command("version");
            return "11";
        }

        @Override
        public void checkPackageManager() throws IOException {
            command("package");
        }

        private void command(String name) throws IOException {
            commands.add(name);
            if (name.equals(failOn)) {
                throw new IOException("USB-соединение потеряно.");
            }
        }
    }
}
