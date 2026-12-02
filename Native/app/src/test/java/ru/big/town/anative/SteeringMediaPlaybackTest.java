package ru.big.town.anative;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.media.AudioManager;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.media.MediaBrowserService;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowMediaController;
import org.robolectric.shadows.ShadowTransportControls;
import org.robolectric.util.ReflectionHelpers;

import ru.big.town.common.SteeringMediaSettings;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE, shadows = {
        SteeringMediaPlaybackTest.RecordingBrowser.class,
        SteeringMediaPlaybackTest.RecordingController.class,
        SteeringMediaPlaybackTest.RecordingTransport.class
})
@LooperMode(LooperMode.Mode.PAUSED)
public class SteeringMediaPlaybackTest {
    private static final String PLAYER = "test.music";
    private static final String CURRENT_PLAYER = "test.current";
    private Context context;

    @Before
    public void setUp() {
        context = RuntimeEnvironment.getApplication();
        SteeringMediaPlayback.cancelPending();
        shadowOf(Looper.getMainLooper()).idle();
        RecordingBrowser.connections.clear();
        RecordingController.observers.clear();
        RecordingTransport.commands.clear();
        advertiseService("First");
    }

    private void advertiseService(String service) {
        ResolveInfo result = new ResolveInfo();
        result.serviceInfo = new ServiceInfo();
        result.serviceInfo.name = PLAYER + "." + service;
        result.serviceInfo.packageName = PLAYER;
        result.serviceInfo.exported = true;
        shadowOf(context.getPackageManager()).addResolveInfoForIntent(
                new Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(PLAYER), result);
    }

    @Test
    public void playUsesStockRouteByDefault() {
        assertEquals(MediaControlRouter.ROUTE_NATIVE, pressPlay().route);
    }

    @Test
    public void playClaimsFallbackAfterSessionLossAndCoalescesRepeatedPresses() {
        configure(PLAYER);
        long wakeGeneration = SteeringMediaPlayback.generation();
        assertEquals(MediaControlRouter.ROUTE_DIRECT, pressPlay().route);
        assertEquals(MediaControlRouter.ROUTE_DIRECT, pressPlay().route);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(1, RecordingBrowser.connections.size());
        AtomicInteger wakeRetries = new AtomicInteger();
        assertFalse(SteeringMediaPlayback.allowOrDeferWakePlayback(wakeGeneration, wakeRetries::incrementAndGet));

        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(12));
        assertTrue(RecordingBrowser.connections.get(0).disconnected);
        assertEquals(1, wakeRetries.get());
        assertTrue(SteeringMediaPlayback.allowOrDeferWakePlayback(wakeGeneration, wakeRetries::incrementAndGet));
        assertEquals(MediaControlRouter.ROUTE_DIRECT, pressPlay().route);
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(2, RecordingBrowser.connections.size());
    }

    @Test
    public void playKeepsTheCurrentPausedOrBufferingSource() {
        configure(PLAYER);
        MediaSession emptySession = new MediaSession(context, "empty");
        MediaSession session = new MediaSession(context, "current");
        try {
            registerSession(emptySession, PlaybackState.STATE_NONE);
            MediaController controller = session.getController();
            shadowOf(controller).setPackageName(CURRENT_PLAYER);
            shadowOf(context.getSystemService(MediaSessionManager.class)).addController(controller);

            for (int state : new int[] {PlaybackState.STATE_PAUSED, PlaybackState.STATE_BUFFERING}) {
                setPlaybackState(controller, state);
                assertEquals(CURRENT_PLAYER, pressPlay().packageName);
            }
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(RecordingBrowser.connections.isEmpty());
        } finally {
            session.release();
            emptySession.release();
        }
    }

    @Test
    public void playKeepsStockRouteForMusicWithoutASessionOrForAnUnavailableApp() {
        configure(PLAYER);
        AudioManager audio = context.getSystemService(AudioManager.class);
        shadowOf(audio).setIsMusicActive(true);
        assertEquals(MediaControlRouter.ROUTE_NATIVE, pressPlay().route);

        shadowOf(audio).setIsMusicActive(false);
        configure("test.removed");
        assertEquals(MediaControlRouter.ROUTE_NATIVE, pressPlay().route);
    }

    @Test
    public void connectedServiceReceivesPlayWithoutOpeningAnActivity() {
        configure(PLAYER);
        long wakeGeneration = SteeringMediaPlayback.generation();
        assertEquals(PLAYER, pressPlay().packageName);
        shadowOf(Looper.getMainLooper()).idle();
        RecordingBrowser connection = RecordingBrowser.connections.get(0);
        assertTrue(connection.recent);
        MediaSession selected = playerSession();
        try {
            connection.connected(selected.getSessionToken());
            assertEquals(List.of("prepare", "play"), RecordingTransport.commands);
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity());
            assertFalse(connection.disconnected);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            assertFalse(connection.disconnected);

            RecordingController controller = RecordingController.observers.get(0);
            MediaController.Callback callback = controller.getCallbacks().get(0);
            callback.onPlaybackStateChanged(playbackState(PlaybackState.STATE_BUFFERING));
            registerSession(selected, PlaybackState.STATE_PAUSED);
            assertEquals(PLAYER, pressPlay().packageName);
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(connection.disconnected);
            AtomicInteger wakeRetries = new AtomicInteger();
            assertFalse(SteeringMediaPlayback.allowOrDeferWakePlayback(wakeGeneration, wakeRetries::incrementAndGet));
            callback.onPlaybackStateChanged(playbackState(PlaybackState.STATE_PLAYING));
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(connection.disconnected);
            assertTrue(controller.getCallbacks().isEmpty());
            assertFalse(SteeringMediaPlayback.allowOrDeferWakePlayback(wakeGeneration, wakeRetries::incrementAndGet));
            assertEquals(0, wakeRetries.get());
        } finally {
            selected.release();
        }
    }

    @Test
    public void refusalTriesTheNextServiceInTheSelectedApp() {
        advertiseService("Second");
        configure(PLAYER);
        pressPlay();
        shadowOf(Looper.getMainLooper()).idle();

        RecordingBrowser first = RecordingBrowser.connections.get(0);
        first.callback.onConnectionFailed();

        assertTrue(first.disconnected);
        assertEquals(2, RecordingBrowser.connections.size());
        assertFalse(first.component.equals(RecordingBrowser.connections.get(1).component));
    }

    @Test
    public void fallingAsleepInvalidatesALateConnection() {
        configure(PLAYER);
        pressPlay();
        shadowOf(Looper.getMainLooper()).idle();
        RecordingBrowser connection = RecordingBrowser.connections.get(0);
        SetModesService modes = Robolectric.buildService(SetModesService.class).get();
        ReflectionHelpers.callInstanceMethod(modes, "handleScreenOffFallback");

        MediaSession selected = playerSession();
        try {
            connection.connected(selected.getSessionToken());
            assertTrue(RecordingTransport.commands.isEmpty());
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(connection.disconnected);
        } finally {
            selected.release();
        }
    }

    @Test
    public void lateConnectionDoesNotTakeOverANewCurrentSourceOrAnOptOut() {
        configure(PLAYER);
        pressPlay();
        shadowOf(Looper.getMainLooper()).idle();
        MediaSession selected = playerSession();
        MediaSession current = new MediaSession(context, "current");
        try {
            registerSession(current, PlaybackState.STATE_PAUSED);
            RecordingBrowser.connections.get(0).connected(selected.getSessionToken());
            assertTrue(RecordingTransport.commands.isEmpty());
            assertTrue(RecordingBrowser.connections.get(0).disconnected);

            shadowOf(context.getSystemService(MediaSessionManager.class)).clearControllers();
            pressPlay();
            shadowOf(Looper.getMainLooper()).idle();
            configure(SteeringMediaSettings.DISABLED);
            RecordingBrowser.connections.get(1).connected(selected.getSessionToken());
            assertTrue(RecordingTransport.commands.isEmpty());
            shadowOf(Looper.getMainLooper()).idle();
            assertTrue(RecordingBrowser.connections.get(1).disconnected);
            assertEquals(MediaControlRouter.ROUTE_NATIVE, pressPlay().route);
        } finally {
            current.release();
            selected.release();
        }
    }

    private MediaSession playerSession() {
        return new MediaSession(new ContextWrapper(context) {
            @Override
            public String getPackageName() {
                return PLAYER;
            }
        }, "chosen");
    }

    private void registerSession(MediaSession session, int state) {
        MediaController controller = session.getController();
        setPlaybackState(controller, state);
        shadowOf(context.getSystemService(MediaSessionManager.class)).addController(controller);
    }

    private static void setPlaybackState(MediaController controller, int state) {
        shadowOf(controller).setPlaybackState(playbackState(state));
    }

    private static PlaybackState playbackState(int state) {
        return new PlaybackState.Builder()
                .setState(state, 1500L, 0f)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE)
                .build();
    }

    private void configure(String packageName) {
        new SetModesConfigReceiver().onReceive(context, new Intent("ru.big.town.anative.STEER_CONFIG")
                .putExtra(SteeringMediaSettings.PLAYER_PACKAGE, packageName));
    }

    private MediaControlRouter.Result pressPlay() {
        return MediaControlRouter.dispatch(context, MediaControlPolicy.Command.PLAY_PAUSE);
    }

    @Implements(MediaBrowser.class)
    public static class RecordingBrowser {
        private static final List<RecordingBrowser> connections = new ArrayList<>();
        private MediaBrowser.ConnectionCallback callback;
        private ComponentName component;
        private MediaSession.Token token;
        private boolean recent;
        private boolean disconnected;

        @Implementation
        protected void __constructor__(Context context, ComponentName component,
                MediaBrowser.ConnectionCallback callback, Bundle hints) {
            this.callback = callback;
            this.component = component;
            recent = hints.getBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT);
        }

        @Implementation
        protected void connect() {
            connections.add(this);
        }

        @Implementation
        protected MediaSession.Token getSessionToken() {
            return token;
        }

        @Implementation
        protected void disconnect() {
            disconnected = true;
        }

        private void connected(MediaSession.Token sessionToken) {
            token = sessionToken;
            callback.onConnected();
        }
    }

    @Implements(MediaController.class)
    public static class RecordingController extends ShadowMediaController {
        private static final List<RecordingController> observers = new ArrayList<>();

        @Override
        @Implementation
        protected void registerCallback(MediaController.Callback callback, Handler handler) {
            super.registerCallback(callback, handler);
            observers.add(this);
        }
    }

    @Implements(MediaController.TransportControls.class)
    public static class RecordingTransport extends ShadowTransportControls {
        private static final List<String> commands = new ArrayList<>();

        @Implementation
        protected void prepare() {
            commands.add("prepare");
        }

        @Override
        @Implementation
        protected void play() {
            commands.add("play");
        }
    }
}
