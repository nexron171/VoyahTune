package ru.big.town.anative;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, manifest = Config.NONE, application = Application.class)
public class ScenarioTemperatureEngineTest {
    private static final String AMBIENT_CONDITION = "[{\"type\":\"tempOut\",\"value\":0,\"op\":\"le\"}]";

    private static String scenarioWithConditions(String conditions) {
        return "[{\"id\":\"climate\",\"name\":\"Climate\",\"enabled\":true,"
                + "\"triggers\":[{\"type\":\"tempIn\",\"value\":\"10\",\"edge\":\"le\",\"firstOnly\":true}],"
                + "\"conditions\":" + conditions + ","
                + "\"steps\":[{\"type\":\"action\",\"value\":\"drive:SPORT\"}]}]";
    }

    @Test
    public void ambientChangeCanCompleteTheScenarioAfterCabinCrossesItsThreshold() throws Exception {
        assertCompletesOnSecondTemperature(true);
    }

    @Test
    public void cabinChangeCanCompleteTheScenarioAfterAmbientCrossesItsThreshold() throws Exception {
        assertCompletesOnSecondTemperature(false);
    }

    @Test
    public void roundedMeasurementsOnlyPublishWhenTheWholeDegreeChanges() {
        Handler handler = new Handler(Looper.getMainLooper());
        TemperatureSignal signal = new TemperatureSignal(handler, null);
        List<Integer> observed = new ArrayList<>();
        ScenarioEnvironment.Subscription subscription =
                signal.subscribe(handler, (value, replay) -> observed.add(value));
        try {
            shadowOf(Looper.getMainLooper()).idle();
            signal.accept(TemperatureSnapshot.roundCabinTemperature(19.5), false);
            signal.accept(TemperatureSnapshot.roundCabinTemperature(20), false);
            signal.accept(TemperatureSnapshot.roundCabinTemperature(20.5), false);
            signal.accept(TemperatureSnapshot.roundCabinTemperature(-0.5), false);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(Arrays.asList(null, 20, 21, 0), observed);
        } finally {
            subscription.close();
        }
    }

    @Test
    public void cabinThresholdRunsWithoutAnAmbientObservation() throws Exception {
        TestEnvironment environment = new TestEnvironment();
        ScenarioEngine engine = new ScenarioEngine(environment);
        try {
            engine.reload(scenarioWithConditions("[]"));
            shadowOf(Looper.getMainLooper()).idle();
            environment.cabin.accept(12, false);
            environment.awaitEvents();
            assertNull(environment.actions.poll());

            environment.cabin.accept(8, false);
            assertEquals("drive:SPORT", environment.actions.poll(5, TimeUnit.SECONDS));
        } finally {
            engine.close();
        }
    }

    @Test
    public void firstValidAmbientObservationCanCompleteTheScenario() throws Exception {
        TestEnvironment environment = new TestEnvironment();
        ScenarioEngine engine = new ScenarioEngine(environment);
        try {
            engine.reload(scenarioWithConditions(AMBIENT_CONDITION));
            shadowOf(Looper.getMainLooper()).idle();
            environment.cabin.accept(8, true);
            environment.ambient.accept(TemperatureSnapshot.normalizeAmbientTemperature(-9999), false);
            environment.awaitEvents();
            assertNull(environment.actions.poll());

            environment.ambient.accept(TemperatureSnapshot.normalizeAmbientTemperature(-3), false);
            assertEquals("drive:SPORT", environment.actions.poll(5, TimeUnit.SECONDS));
        } finally {
            engine.close();
        }
    }

    @Test
    public void ambientObservationRecoveringWithinTheSameRangeDoesNotFire() throws Exception {
        TestEnvironment environment = new TestEnvironment();
        ScenarioEngine engine = new ScenarioEngine(environment);
        try {
            engine.reload(scenarioWithConditions(AMBIENT_CONDITION));
            shadowOf(Looper.getMainLooper()).idle();
            environment.cabin.accept(8, true);
            environment.ambient.accept(-3, true);
            environment.ambient.accept(null, true);
            environment.ambient.accept(-4, false);
            environment.awaitEvents();
            assertEquals(0, environment.triggerEvents);

            environment.ambient.accept(2, false);
            environment.ambient.accept(-3, false);
            assertEquals("drive:SPORT", environment.actions.poll(5, TimeUnit.SECONDS));
        } finally {
            engine.close();
        }
    }

    private void assertCompletesOnSecondTemperature(boolean cabinFirst) throws Exception {
        TestEnvironment environment = new TestEnvironment();
        ScenarioEngine engine = new ScenarioEngine(environment);
        try {
            engine.reload(scenarioWithConditions(AMBIENT_CONDITION));
            shadowOf(Looper.getMainLooper()).idle();
            environment.cabin.accept(12, true);
            environment.ambient.accept(2, true);
            if (cabinFirst) environment.cabin.accept(8, false);
            else environment.ambient.accept(-3, false);
            environment.awaitEvents();
            assertNull(environment.actions.poll());

            if (cabinFirst) environment.ambient.accept(-3, false);
            else environment.cabin.accept(8, false);
            assertEquals("drive:SPORT", environment.actions.poll(5, TimeUnit.SECONDS));
        } finally {
            engine.close();
        }
    }

    private static final class TestEnvironment implements ScenarioEnvironment {
        final Handler sourceHandler = new Handler(Looper.getMainLooper());
        final TemperatureSignal cabin = new TemperatureSignal(sourceHandler, null);
        final TemperatureSignal ambient = new TemperatureSignal(sourceHandler, null);
        final BlockingQueue<String> actions = new LinkedBlockingQueue<>();
        int triggerEvents;
        private Handler engineHandler;

        void awaitEvents() throws InterruptedException {
            CountDownLatch processed = new CountDownLatch(1);
            engineHandler.post(processed::countDown);
            assertTrue(processed.await(5, TimeUnit.SECONDS));
        }

        @Override
        public Subscription cabinTemperature(Handler handler, TemperatureSignal.Listener listener) {
            engineHandler = handler;
            return cabin.subscribe(handler, listener);
        }

        @Override
        public Subscription ambientTemperature(Handler handler, TemperatureSignal.Listener listener) {
            return ambient.subscribe(handler, listener);
        }

        @Override
        public Subscription gear(Handler handler, IntConsumer listener) {
            return () -> {};
        }

        @Override
        public Subscription doors(Handler handler, IntConsumer listener) {
            return () -> {};
        }

        @Override
        public Subscription driveMode(Handler handler, Consumer<String> listener) {
            return () -> {};
        }

        @Override
        public Subscription speed(Handler handler, IntConsumer listener) {
            return () -> {};
        }

        @Override
        public Subscription light(IntConsumer listener) {
            return () -> {};
        }

        @Override
        public ScenarioPolicy.Snapshot snapshot(
                ScenarioDefinition scenario, TemperatureSnapshot temperatures) {
            return new ScenarioPolicy.Snapshot(-1, temperatures, -1, null, 0, 1, -1);
        }

        @Override
        public boolean acceptTrigger(
                String scenarioId, ScenarioDefinition.Trigger trigger, ScenarioTriggerHistory history) {
            triggerEvents++;
            return ScenarioEnvironment.super.acceptTrigger(scenarioId, trigger, history);
        }

        @Override
        public void execute(String action, ScenarioActionExecutor.Completion completion) {
            actions.add(action);
            completion.onFinished(true, null);
        }

        @Override
        public void notifyUser(String text) {}
    }
}
