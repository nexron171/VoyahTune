package ru.big.town.restoremode.widgets.wipers;

import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import ru.big.town.common.WiperMaintenanceProtocol;
import ru.big.town.restoremode.R;
import ru.big.town.restoremode.integration.GlobalVars;

public final class WiperMaintenanceWidgetDashboard {
    public static final String ID = "cardWiperMaintenance";
    public static final String VISIBLE = "showWiperMaintenance";

    private final Context context;
    private final Messenger client =
            new Messenger(new Handler(Looper.getMainLooper(), this::receive));
    private View view;
    private TextView badge;
    private Bundle state = new Bundle();
    private boolean watching;
    private boolean requested;
    private int session;

    public WiperMaintenanceWidgetDashboard(Context context) {
        this.context = context;
    }

    public View create(ViewGroup parent) {
        view = LayoutInflater.from(context).inflate(R.layout.tile_wiper_maintenance, parent, false);
        badge = view.findViewById(R.id.wiperMaintenanceBadge);
        view.setOnClickListener(clicked -> {
            if (watching && send(WiperMaintenanceProtocol.TOGGLE)) {
                requested = true;
            } else {
                disconnected();
            }
        });
        render();
        return view;
    }

    public void watch(boolean visible) {
        if (visible == watching) return;
        if (visible) {
            ++session;
            watching = send(WiperMaintenanceProtocol.WATCH);
        } else {
            send(WiperMaintenanceProtocol.UNWATCH);
            disconnected();
        }
    }

    public void disconnected() {
        watching = false;
        requested = false;
        ++session;
        state = new Bundle();
        render();
    }

    private boolean receive(Message response) {
        if (response.what != WiperMaintenanceProtocol.STATE) return false;
        if (watching && response.arg2 == session) {
            boolean wasPending = state.getBoolean(WiperMaintenanceProtocol.PENDING);
            state = new Bundle(response.getData());
            if (requested && wasPending && !state.getBoolean(WiperMaintenanceProtocol.PENDING)) {
                requested = false;
                String error = state.getString(WiperMaintenanceProtocol.ERROR, "");
                if (!error.isEmpty()) {
                    Toast.makeText(context, error, Toast.LENGTH_SHORT).show();
                }
            }
            render();
        }
        return true;
    }

    private boolean send(int operation) {
        Messenger service = GlobalVars.serviceMessenger;
        if (!GlobalVars.isBound || service == null) return false;
        Message request = Message.obtain(null, operation, 0, session);
        request.replyTo = client;
        try {
            service.send(request);
            return true;
        } catch (RemoteException unavailable) {
            return false;
        }
    }

    private void render() {
        if (view == null) return;
        int position =
                state.getInt(WiperMaintenanceProtocol.POSITION, WiperMaintenanceProtocol.UNKNOWN);
        boolean pending = state.getBoolean(WiperMaintenanceProtocol.PENDING);
        boolean available = position != WiperMaintenanceProtocol.UNKNOWN;
        boolean active = position == WiperMaintenanceProtocol.ON;
        String status;
        if (pending) {
            status = "переключение…";
        } else if (!available) {
            status = "нет данных";
        } else {
            status = active ? "активно" : "не активно";
        }
        badge.setText(status);
        badge.setBackgroundResource(active ? R.drawable.pill_active : R.drawable.pill_inactive);
        view.setEnabled(available && !pending);
    }

    public void resetView() {
        view = null;
        badge = null;
    }

    public void close() {
        watch(false);
        resetView();
    }
}
