package ru.big.town.anative;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Message;
import android.os.Messenger;

import ru.big.town.common.WiperMaintenanceProtocol;

import java.util.Collections;

final class WiperMaintenanceWidgetController {
    private static final long FEEDBACK_TIMEOUT_MS = 4000;

    private final Context context;
    private final VehiclePort vehicle;
    private final HandlerThread thread = new HandlerThread("WiperMaintenanceWidget");
    private final Handler worker;
    private final WidgetClients clients = new WidgetClients();
    private final Runnable feedbackTimeout = this::finishWaiting;
    private VehiclePort.Subscription subscription;
    private int position = WiperMaintenanceProtocol.UNKNOWN;
    private int target = WiperMaintenanceProtocol.UNKNOWN;
    private boolean sending;
    private volatile boolean closed;
    private String error = "";

    WiperMaintenanceWidgetController(Context context) {
        this.context = context.getApplicationContext();
        vehicle = VehiclePort.oem(context);
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    void handle(Message request) {
        int operation = request.what;
        int session = request.arg2;
        Messenger reply = request.replyTo;
        worker.post(() -> {
            if (closed || reply == null) return;
            switch (operation) {
                case WiperMaintenanceProtocol.WATCH:
                    watch(reply, session);
                    break;
                case WiperMaintenanceProtocol.UNWATCH:
                    if (clients.unwatch(reply, session) && !clients.hasClients()) {
                        stopWatching();
                    }
                    break;
                case WiperMaintenanceProtocol.TOGGLE:
                    if (clients.isWatching(reply, session)) {
                        toggle();
                    }
                    break;
                default:
                    break;
            }
        });
    }

    private void watch(Messenger reply, int session) {
        clients.watch(reply, session);
        if (subscription == null) {
            subscription = vehicle.subscribe(
                    CanBusEventRouter.INTEREST_CONNECTION | CanBusEventRouter.INTEREST_VEHICLE_STATE,
                    new int[] {WiperMaintenanceCommand.KEY.stableId},
                    worker,
                    this::onVehicleEvent);
            refresh();
        }
        publish();
    }

    private void onVehicleEvent(CanBusEvent event) {
        if (closed || subscription == null) return;
        switch (event.kind) {
            case CONNECTION_LOST:
                observe(WiperMaintenanceProtocol.UNKNOWN);
                clearTarget();
                error = "Нет связи с автомобилем";
                break;
            case CONNECTION:
                refresh();
                break;
            case VEHICLE_STATE:
                observe(event.second);
                break;
            default:
                return;
        }
        publish();
    }

    private void refresh() {
        observe(vehicle.session(
                Collections.singleton(WiperMaintenanceCommand.KEY),
                session -> session.readVehicleState(WiperMaintenanceCommand.KEY)));
    }

    private void observe(Integer observed) {
        int nextPosition = WiperMaintenanceCommand.position(observed);
        if (nextPosition != position) {
            error = "";
        }
        position = nextPosition;
        if (position == target) {
            clearTarget();
        }
    }

    private void toggle() {
        if (pending() || position == WiperMaintenanceProtocol.UNKNOWN) {
            publish();
            return;
        }
        error = "";
        sending = true;
        publish();
        WiperColdService.toggleManually(context, result -> worker.post(() -> onToggleResult(result)));
    }

    private void onToggleResult(ActionResult result) {
        sending = false;
        if (closed || subscription == null) return;
        if (result.accepted) {
            target = result.action.endsWith(":on")
                    ? WiperMaintenanceProtocol.ON : WiperMaintenanceProtocol.OFF;
        }
        refresh();
        error = result.error;
        if (target != WiperMaintenanceProtocol.UNKNOWN) {
            worker.postDelayed(feedbackTimeout, FEEDBACK_TIMEOUT_MS);
        }
        publish();
    }

    private void finishWaiting() {
        refresh();
        if (target != WiperMaintenanceProtocol.UNKNOWN) {
            clearTarget();
            error = "Автомобиль не подтвердил переключение дворников";
        }
        publish();
    }

    private boolean pending() {
        return sending || target != WiperMaintenanceProtocol.UNKNOWN;
    }

    private void clearTarget() {
        target = WiperMaintenanceProtocol.UNKNOWN;
        worker.removeCallbacks(feedbackTimeout);
    }

    private void publish() {
        Bundle state = new Bundle();
        state.putInt(WiperMaintenanceProtocol.POSITION, position);
        state.putBoolean(WiperMaintenanceProtocol.PENDING, pending());
        state.putString(WiperMaintenanceProtocol.ERROR, error);
        if (!clients.publish(WiperMaintenanceProtocol.STATE, state)) {
            stopWatching();
        }
    }

    private void stopWatching() {
        clearTarget();
        if (subscription != null) {
            subscription.close();
            subscription = null;
        }
        clients.clear();
        position = WiperMaintenanceProtocol.UNKNOWN;
        error = "";
    }

    void close() {
        closed = true;
        worker.post(() -> {
            stopWatching();
            thread.quitSafely();
        });
    }
}
