package ru.big.town.restoremode.quickactions;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import ru.big.town.common.QuickActionsProtocol;
import ru.big.town.restoremode.R;
import ru.big.town.restoremode.settings.ui.style.SettingsDesign;

import java.util.List;

/** Wheel-driven quick-actions overlay drawn above whatever application is on the driver display. */
public final class QuickActionsActivity extends AppCompatActivity {
    private static final String TAG = "QuickActions";
    private static final String NATIVE_PACKAGE = "ru.big.town.anative";
    private static final String NATIVE_SERVICE = "ru.big.town.anative.SetModesService";
    private static final long IDLE_TIMEOUT_MS = 9000L;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private Messenger nativeService;
    private boolean bindingRequested;
    private boolean modeReported;

    private QuickActionsMenu menu;
    private LinearLayout itemsView;
    private TextView hintView;

    private final Runnable idleTimeout = this::close;

    private final Messenger client =
            new Messenger(
                    new Handler(Looper.getMainLooper()) {
                        @Override
                        public void handleMessage(Message message) {
                            if (message.what != QuickActionsProtocol.NAVIGATE) {
                                return;
                            }
                            Bundle data = message.getData();
                            handleStep(data == null ? null : data.getString(QuickActionsProtocol.STEP));
                        }
                    });

    private final ServiceConnection connection =
            new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder binder) {
                    nativeService = new Messenger(binder);
                    reportMode(true);
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    nativeService = null;
                    modeReported = false;
                }

                @Override
                public void onBindingDied(ComponentName name) {
                    onServiceDisconnected(name);
                }

                @Override
                public void onNullBinding(ComponentName name) {
                    onServiceDisconnected(name);
                }
            };

    @Override
    protected void onCreate(@Nullable Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_quick_actions);
        SettingsDesign.styleTree(findViewById(R.id.quickActionsRoot));

        menu = new QuickActionsMenu(QuickActionStore.load(
                getSharedPreferences("DrivePreferences", MODE_PRIVATE)));

        hintView = findViewById(R.id.quickActionsHint);
        itemsView = findViewById(R.id.quickActionsItems);

        findViewById(R.id.quickActionsRoot).setOnClickListener(view -> close());
        findViewById(R.id.quickActionsPanel).setOnClickListener(view -> {});

        try {
            bindingRequested =
                    bindService(
                            new Intent().setClassName(NATIVE_PACKAGE, NATIVE_SERVICE),
                            connection,
                            Context.BIND_AUTO_CREATE);
        } catch (RuntimeException failure) {
            Log.w(TAG, "Native service is unavailable", failure);
            bindingRequested = false;
        }
        render();
        resetIdleTimeout();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        menu = new QuickActionsMenu(QuickActionStore.load(
                getSharedPreferences("DrivePreferences", MODE_PRIVATE)));
        render();
        resetIdleTimeout();
    }

    private void reportMode(boolean open) {
        if (nativeService == null || modeReported == open) {
            return;
        }
        Message message = Message.obtain(null, QuickActionsProtocol.MODE);
        message.replyTo = client;
        message.getData().putBoolean(QuickActionsProtocol.OPEN, open);
        try {
            nativeService.send(message);
            modeReported = open;
        } catch (RemoteException failure) {
            nativeService = null;
            Log.w(TAG, "Mode report failed", failure);
        }
    }

    private void handleStep(String step) {
        if (step == null || menu == null) {
            return;
        }
        resetIdleTimeout();
        switch (step) {
            case QuickActionsProtocol.STEP_PREVIOUS:
                menu.move(-1);
                render();
                break;
            case QuickActionsProtocol.STEP_NEXT:
                menu.move(1);
                render();
                break;
            case QuickActionsProtocol.STEP_BACK:
                if (menu.ascend()) {
                    render();
                } else {
                    close();
                }
                break;
            case QuickActionsProtocol.STEP_ENTER:
                enter();
                break;
            case QuickActionsProtocol.STEP_CLOSE:
                close();
                break;
            default:
                break;
        }
    }

    private void enter() {
        if (menu.descend()) {
            render();
            return;
        }
        String action = menu.highlightedAction();
        if (action == null) {
            return;
        }
        execute(action);
    }

    private void execute(String action) {
        if (nativeService != null) {
            Message message = Message.obtain(null, QuickActionsProtocol.EXECUTE);
            message.getData().putString(QuickActionsProtocol.EXECUTE_ACTION, action);
            try {
                nativeService.send(message);
            } catch (RemoteException failure) {
                Log.w(TAG, "Execute failed: " + action, failure);
            }
        } else {
            Log.w(TAG, "Execute skipped, Native is unavailable: " + action);
        }
        close();
    }

    private void render() {
        List<QuickActionsMenu.Entry> entries = menu.entries();
        hintView.setText(menu.positionText() + " · Громкость — выбор, следующий трек — вход, предыдущий — назад");
        itemsView.removeAllViews();
        for (int position = 0; position < entries.size(); position++) {
            itemsView.addView(itemView(entries.get(position), position == menu.index(), position));
        }
        scrollToSelection();
    }

    private View itemView(QuickActionsMenu.Entry entry, boolean selected, int position) {
        TextView row = new TextView(this);
        row.setText(
                entry.label
                        + (entry.group ? "  ›" : entry.action != null && entry.action.contains(",") ? "  →" : ""));
        row.setTextSize(selected ? 32f : 28f);
        row.setMaxLines(2);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(
                SettingsDesign.dp(itemsView, 22),
                SettingsDesign.dp(itemsView, 14),
                SettingsDesign.dp(itemsView, 22),
                SettingsDesign.dp(itemsView, 14));
        row.setTextColor(
                getColor(selected ? R.color.settings_accent : R.color.settings_text));
        row.setBackgroundResource(selected ? R.drawable.settings_card : 0);
        row.setTag("quickActions.item:" + position);
        row.setOnClickListener(
                view -> {
                    menu.highlight(position);
                    enter();
                });
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = SettingsDesign.dp(itemsView, 6);
        row.setLayoutParams(params);
        return row;
    }

    private void scrollToSelection() {
        ScrollView scroll = findViewById(R.id.quickActionsScroll);
        View selected = itemsView.getChildAt(menu.index());
        if (scroll == null || selected == null) {
            return;
        }
        scroll.post(
                () ->
                        scroll.smoothScrollTo(
                                0,
                                Math.max(
                                        0,
                                        selected.getTop()
                                                - (scroll.getHeight() - selected.getHeight()) / 2)));
    }

    private void resetIdleTimeout() {
        handler.removeCallbacks(idleTimeout);
        handler.postDelayed(idleTimeout, IDLE_TIMEOUT_MS);
    }

    private void close() {
        handler.removeCallbacks(idleTimeout);
        reportMode(false);
        finish();
    }

    @Override
    public void onBackPressed() {
        close();
    }

    @Override
    protected void onStop() {
        handler.removeCallbacks(idleTimeout);
        reportMode(false);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(idleTimeout);
        reportMode(false);
        if (bindingRequested) {
            try {
                unbindService(connection);
            } catch (RuntimeException failure) {
                Log.w(TAG, "unbind", failure);
            }
            bindingRequested = false;
        }
        super.onDestroy();
    }
}
