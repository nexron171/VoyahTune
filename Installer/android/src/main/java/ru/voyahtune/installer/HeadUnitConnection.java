package ru.voyahtune.installer;

import android.hardware.usb.UsbDevice;

interface HeadUnitConnection extends UsbWorkflow.Commands, AutoCloseable {
    default boolean matches(UsbDevice device) {
        return false;
    }

    default void onDetach() {}

    void requestStop();

    @Override
    void close();
}
