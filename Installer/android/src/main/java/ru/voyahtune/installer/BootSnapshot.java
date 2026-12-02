package ru.voyahtune.installer;

import java.util.UUID;

record BootSnapshot(String serial, UUID bootId, boolean bootComplete) {
    enum ResumeState { WRONG_DEVICE, SAME_BOOT, BOOTING, READY }

    static BootSnapshot parse(String output) {
        String[] fields = output.replace("\r", "").split("\n", -1);
        if (fields.length < 3 || fields[0].trim().isEmpty()) {
            throw new IllegalArgumentException("ГУ не вернуло серийный номер.");
        }

        UUID bootId;
        try {
            bootId = UUID.fromString(fields[1].trim());
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("ГУ не вернуло идентификатор загрузки.", error);
        }

        return new BootSnapshot(fields[0].trim(), bootId, fields[2].trim().equals("1"));
    }

    ResumeState resumeFrom(BootSnapshot previous) {
        if (!serial.equals(previous.serial)) {
            return ResumeState.WRONG_DEVICE;
        }
        if (bootId.equals(previous.bootId)) {
            return ResumeState.SAME_BOOT;
        }
        return bootComplete ? ResumeState.READY : ResumeState.BOOTING;
    }
}
