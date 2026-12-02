package ru.big.town.anative;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.service.media.MediaBrowserService;
import android.util.Log;
import android.widget.Toast;

import ru.big.town.common.SteeringMediaSettings;

import java.util.Iterator;
import java.util.List;

/** Starts the configured media service after a steering press without taking over the display. */
final class SteeringMediaPlayback {
    private static final String TAG = "SteeringMediaPlayback";
    private static final long CONNECTION_TIMEOUT_MS = 5_000L;
    private static final long CONNECTION_WINDOW_MS = 10_000L;
    private static final long PLAYBACK_TIMEOUT_MS = 10_000L;

    private static Request pending;
    private static long playbackGeneration;

    private SteeringMediaPlayback() {}

    static synchronized long generation() {
        return playbackGeneration;
    }

    static synchronized boolean allowOrDeferWakePlayback(long expectedGeneration, Runnable retry) {
        if (playbackGeneration != expectedGeneration) {
            return false;
        }
        if (pending == null) {
            return true;
        }
        pending.wakePlaybackRetry = retry;
        return false;
    }

    static synchronized void cancelPending() {
        Request request = pending;
        if (request != null) {
            request.handler.post(request::closeConnection);
            complete(request, false);
        }
    }

    static synchronized void cancelPendingUnlessPackage(String packageName) {
        if (pending != null && !pending.packageName.equals(packageName)) {
            cancelPending();
        }
    }

    static boolean request(Context context, String packageName) {
        if (packageName.equals(context.getPackageName()) || !musicIdle(context)) {
            return false;
        }
        List<ResolveInfo> services = SteeringMediaSettings.accessibleBrowserServices(
                context.getPackageManager(), packageName);
        if (services.isEmpty()) {
            Log.i(TAG, "No accessible media browser service for " + packageName);
            return false;
        }
        return enqueue(context.getApplicationContext(), packageName, services);
    }

    static boolean isCurrentSession(MediaController controller) {
        PlaybackState state = controller.getPlaybackState();
        // A missing state can still belong to the current source, unlike an explicitly empty session.
        return state == null || state.getState() != PlaybackState.STATE_NONE;
    }

    static String selectedPackage(Context context) {
        return context.getSharedPreferences("NativePrefs", Context.MODE_PRIVATE)
                .getString(SteeringMediaSettings.PLAYER_PACKAGE, SteeringMediaSettings.DISABLED);
    }

    private static boolean musicIdle(Context context) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        return audio != null && !audio.isMusicActive();
    }

    private static synchronized boolean enqueue(
            Context context, String packageName, List<ResolveInfo> services) {
        if (!packageName.equals(selectedPackage(context))) {
            return false;
        }
        Request previous = pending;
        if (previous != null && previous.packageName.equals(packageName)) {
            return true;
        }
        Request request = new Request(context, packageName, services);
        if (!request.handler.post(() -> {
            if (previous != null) {
                previous.closeConnection();
            }
            request.connectNext();
        })) {
            return false;
        }
        if (previous != null) {
            request.wakePlaybackRetry = previous.wakePlaybackRetry;
        }
        pending = request;
        return true;
    }

    private static synchronized boolean isPending(Request request) {
        return pending == request;
    }

    private static synchronized void complete(Request request, boolean playing) {
        if (pending != request) {
            return;
        }
        pending = null;
        if (playing) {
            playbackGeneration++;
        } else if (request.wakePlaybackRetry != null) {
            request.handler.post(request.wakePlaybackRetry);
        }
    }

    private static final class Request {
        private final Context context;
        private final String packageName;
        private final Iterator<ResolveInfo> services;
        private final Handler handler;
        private final long connectionDeadline = SystemClock.elapsedRealtime() + CONNECTION_WINDOW_MS;
        private Runnable wakePlaybackRetry;
        private Connection connection;

        Request(Context context, String packageName, List<ResolveInfo> services) {
            this.context = context;
            this.packageName = packageName;
            this.services = services.iterator();
            handler = new Handler(context.getMainLooper());
        }

        void connectNext() {
            closeConnection();
            if (!stillSelected()) {
                complete(this, false);
                return;
            }
            long remaining = connectionDeadline - SystemClock.elapsedRealtime();
            if (!services.hasNext() || remaining <= 0) {
                fail();
                return;
            }

            ComponentName component = new ComponentName(packageName, services.next().serviceInfo.name);
            try {
                connection = new Connection(this, component);
                connection.connect(Math.min(remaining, CONNECTION_TIMEOUT_MS));
            } catch (RuntimeException failure) {
                Log.w(TAG, "Could not connect to " + component.flattenToShortString(), failure);
                handler.post(this::connectNext);
            }
        }

        boolean stillSelected() {
            return isPending(this) && packageName.equals(selectedPackage(context));
        }

        boolean canPlay() {
            if (!stillSelected() || !musicIdle(context)) {
                return false;
            }
            MediaSessionManager manager = context.getSystemService(MediaSessionManager.class);
            List<MediaController> controllers = manager == null ? null : manager.getActiveSessions(null);
            return controllers != null && controllers.stream()
                    .filter(controller -> !packageName.equals(controller.getPackageName()))
                    .noneMatch(SteeringMediaPlayback::isCurrentSession);
        }

        void fail() {
            boolean notify = stillSelected();
            finish(false);
            if (notify) {
                Log.i(TAG, "Playback not started: " + packageName);
                Toast.makeText(context, "Не удалось запустить выбранный плеер", Toast.LENGTH_SHORT).show();
            }
        }

        void finish(boolean playing) {
            closeConnection();
            complete(this, playing);
        }

        void closeConnection() {
            Connection previous = connection;
            connection = null;
            if (previous != null) {
                previous.close();
            }
        }
    }

    private static final class Connection extends MediaBrowser.ConnectionCallback {
        private final Request request;
        private final ComponentName component;
        private final MediaBrowser browser;
        private final Runnable connectionTimeout = this::onConnectionFailed;
        private final Runnable playbackTimeout = this::failPlayback;
        private final MediaController.Callback playbackCallback = new MediaController.Callback() {
            @Override
            public void onPlaybackStateChanged(PlaybackState state) {
                if (!isCurrent() || state == null) {
                    return;
                }
                if (state.getState() == PlaybackState.STATE_PLAYING
                        && SystemClock.elapsedRealtime() < playbackDeadline) {
                    request.finish(true);
                } else if (state.getState() == PlaybackState.STATE_ERROR) {
                    failPlayback();
                }
            }

            @Override
            public void onSessionDestroyed() {
                failPlayback();
            }
        };
        private MediaController controller;
        private long playbackDeadline;

        Connection(Request request, ComponentName component) {
            this.request = request;
            this.component = component;
            Bundle hints = new Bundle();
            hints.putBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT, true);
            browser = new MediaBrowser(request.context, component, this, hints);
        }

        void connect(long timeout) {
            request.handler.postDelayed(connectionTimeout, timeout);
            browser.connect();
        }

        @Override
        public void onConnected() {
            if (!isCurrent() || playbackDeadline != 0L) {
                return;
            }
            request.handler.removeCallbacks(connectionTimeout);
            if (SystemClock.elapsedRealtime() >= request.connectionDeadline) {
                request.fail();
                return;
            }

            try {
                controller = new MediaController(request.context, browser.getSessionToken());
                if (!request.packageName.equals(controller.getPackageName())) {
                    onConnectionFailed();
                    return;
                }
                PlaybackState state = controller.getPlaybackState();
                if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                    request.finish(true);
                    return;
                }
                if (!request.canPlay()) {
                    request.finish(false);
                    return;
                }

                controller.registerCallback(playbackCallback, request.handler);
                playbackDeadline = SystemClock.elapsedRealtime() + PLAYBACK_TIMEOUT_MS;
                request.handler.postDelayed(playbackTimeout, PLAYBACK_TIMEOUT_MS);
                if (!MediaControlRouter.isActiveState(state)) {
                    MediaController.TransportControls controls = controller.getTransportControls();
                    controls.prepare();
                    controls.play();
                    Log.i(TAG, "Requested play from " + component.flattenToShortString());
                }
                PlaybackState updated = controller.getPlaybackState();
                if (updated != null && updated.getState() == PlaybackState.STATE_PLAYING) {
                    playbackCallback.onPlaybackStateChanged(updated);
                }
            } catch (RuntimeException failure) {
                Log.w(TAG, "Cannot start playback in " + component.flattenToShortString(), failure);
                onConnectionFailed();
            }
        }

        @Override
        public void onConnectionFailed() {
            if (!isCurrent()) {
                return;
            }
            Log.i(TAG, "Media browser unavailable: " + component.flattenToShortString());
            if (playbackDeadline == 0L) {
                request.connectNext();
            } else {
                request.fail();
            }
        }

        @Override
        public void onConnectionSuspended() {
            onConnectionFailed();
        }

        private boolean isCurrent() {
            return request.connection == this && request.stillSelected();
        }

        private void failPlayback() {
            if (isCurrent()) {
                request.fail();
            }
        }

        void close() {
            request.handler.removeCallbacks(connectionTimeout);
            request.handler.removeCallbacks(playbackTimeout);
            if (controller != null) {
                try {
                    controller.unregisterCallback(playbackCallback);
                } catch (RuntimeException failure) {
                    Log.w(TAG, "Could not release controller for " + component.flattenToShortString(), failure);
                }
            }
            try {
                browser.disconnect();
            } catch (RuntimeException failure) {
                Log.w(TAG, "Could not disconnect from " + component.flattenToShortString(), failure);
            }
        }
    }
}
