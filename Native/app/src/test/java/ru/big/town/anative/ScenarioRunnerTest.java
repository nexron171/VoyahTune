package ru.big.town.anative;

import static org.junit.Assert.*;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class ScenarioRunnerTest {
    private static final class Queue implements ScenarioRunner.Scheduler {
        final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        final List<Long> delays = new ArrayList<>();

        public void post(Runnable task, long delay) {
            tasks.add(task);
            delays.add(delay);
        }

        public void clear() {
            tasks.clear();
        }

        void drain() {
            while (!tasks.isEmpty()) tasks.remove().run();
        }
    }

    private ScenarioDefinition scenario() {
        return new ScenarioDefinition(
                "winter",
                "Зима",
                true,
                true,
                Collections.emptyList(),
                Collections.emptyList(),
                Arrays.asList(
                        new ScenarioDefinition.Step("action", "wheel_heat:on", 0),
                        new ScenarioDefinition.Step("pause", "", 3),
                        new ScenarioDefinition.Step("action", "drive:SPORT", 0)));
    }

    @Test
    public void failedStepsContinueAndDuplicateCallbacksDoNotInflateCounts() {
        Queue queue = new Queue();
        List<String> calls = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        ScenarioRunner runner = new ScenarioRunner(queue, text -> {});
        runner.run(
                scenario(),
                (action, completion) -> {
                    calls.add(action);
                    completion.onFinished(action.startsWith("wheel"), "Ошибка отправки");
                    completion.onFinished(true, null);
                },
                (id, accepted, total) ->
                        notices.add(ActionNoticeText.scenario("Зима", accepted, total)));
        queue.drain();
        assertEquals(Arrays.asList("wheel_heat:on", "drive:SPORT"), calls);
        assertEquals(
                Collections.singletonList("Сценарий «Зима»: выполнено 1 из 2 действий"), notices);
        assertTrue(queue.delays.contains(3000L));
    }

    @Test
    public void parkedScenarioCannotSendDelayedLightStepsEvenAfterDriveBegins() {
        HeadlightWakePolicy wake = HeadlightSelectionController.WAKE;
        wake.sleep();
        long cycle = wake.beginWake(100);
        long triggerTrip = wake.trip();
        Queue queue = new Queue();
        List<ScenarioDefinition.Step> steps = new ArrayList<>();
        steps.add(new ScenarioDefinition.Step("pause", "", 1));
        for (String action :
                Arrays.asList(
                        "headlights:off",
                        "headlights:on",
                        "headlights:parking",
                        "headlights:auto",
                        "toggle_headlights",
                        "toggle_headlights_auto",
                        "toggle_headlights_parking_auto",
                        "auto_light:on",
                        "rear_fog:toggle")) {
            steps.add(new ScenarioDefinition.Step("action", action, 0));
        }
        ScenarioDefinition scenario =
                new ScenarioDefinition(
                        "night",
                        "Ночь",
                        true,
                        true,
                        Collections.emptyList(),
                        Collections.emptyList(),
                        steps);
        ScenarioActionExecutor executor = new ScenarioActionExecutor(null);
        List<String> errors = new ArrayList<>();
        List<Integer> totals = new ArrayList<>();
        try {
            new ScenarioRunner(queue, text -> {})
                    .run(
                            scenario,
                            (action, complete) ->
                                    executor.executeTriggered(
                                            action,
                                            triggerTrip,
                                            (accepted, error) -> {
                                                errors.add(error);
                                                complete.onFinished(accepted, error);
                                            }),
                            (id, accepted, total) -> {
                                totals.add(accepted);
                                totals.add(total);
                            });
            assertEquals(
                    cycle,
                    wake.observeGear(CanBusEvent.gear(CanBusEvent.Origin.LIVE, 1, 1, 101, 3)));
            queue.drain();
            assertEquals(Arrays.asList(0, 9), totals);
            assertEquals(Collections.nCopies(9, "Свет пропущен до начала поездки"), errors);
        } finally {
            wake.sleep();
        }
    }

    @Test
    public void thrownActionIsCountedAndClosingCancelsPendingSteps() {
        Queue queue = new Queue();
        int[] counts = {-1, -1};
        ScenarioRunner runner = new ScenarioRunner(queue, text -> {});
        ScenarioRunner.Actions failing =
                (action, completion) -> {
                    throw new IllegalStateException("transport");
                };
        runner.run(
                scenario(),
                failing,
                (id, accepted, total) -> {
                    counts[0] = accepted;
                    counts[1] = total;
                });
        queue.drain();
        assertArrayEquals(new int[] {0, 2}, counts);
        counts[0] = -1;
        runner.run(scenario(), failing, (id, accepted, total) -> counts[0] = accepted);
        runner.close();
        queue.drain();
        assertEquals(-1, counts[0]);
    }
}
