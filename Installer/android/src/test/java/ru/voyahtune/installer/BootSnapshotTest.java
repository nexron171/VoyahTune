package ru.voyahtune.installer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class BootSnapshotTest {
    private static final String ORIGINAL_BOOT = "912727c8-fea3-4f07-916e-546568d44a3a";
    private static final String NEXT_BOOT = "3cfd88bf-e2ca-4c7f-868c-f972a3cca168";

    @Test
    public void resumesOnlyAfterSameDeviceHasFinishedAnotherBoot() {
        BootSnapshot before = snapshot("device-1", ORIGINAL_BOOT, "1");

        assertEquals(BootSnapshot.ResumeState.SAME_BOOT,
                snapshot("device-1", ORIGINAL_BOOT, "1").resumeFrom(before));
        assertEquals(BootSnapshot.ResumeState.BOOTING,
                snapshot("device-1", NEXT_BOOT, "").resumeFrom(before));
        assertEquals(BootSnapshot.ResumeState.WRONG_DEVICE,
                snapshot("device-2", NEXT_BOOT, "1").resumeFrom(before));
        assertEquals(BootSnapshot.ResumeState.READY,
                snapshot("device-1", NEXT_BOOT, "1").resumeFrom(before));
    }

    @Test
    public void rejectsMissingBootIdentity() {
        assertThrows(IllegalArgumentException.class, () -> snapshot("device-1", "", "1"));
    }

    private BootSnapshot snapshot(String serial, String bootId, String bootCompleted) {
        String output = String.join("\r\n", serial, bootId, bootCompleted);
        return BootSnapshot.parse(output);
    }
}
