package ru.big.town.anative;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import ru.big.town.common.ScenarioProtocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Predicate;

/** Runs event-driven scenarios in Native independently of the RestoreMode UI. */
final class ScenarioEngine {
    private static final String TAG = "$$$ ScenarioEngine $$$";

    /** Антидребезг повторного запуска одного сценария. */
    private static final long MIN_RUN_INTERVAL_MS = 5_000L;

    private final ScenarioEnvironment environment;
    private final ScenarioTriggerHistory triggerHistory = ScenarioTriggerHistory.inMemory();
    private final ScenarioRunner runner;
    private final HandlerThread thread;
    private final Handler handler;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService conditionExecutor =
            Executors.newSingleThreadExecutor(
                    runnable -> {
                        Thread worker = new Thread(runnable, "ScenarioConditions");
                        worker.setDaemon(true);
                        return worker;
                    });

    private volatile List<ScenarioDefinition> scenarios = Collections.emptyList();
    private ScenarioEnvironment.Subscription lightSubscription;
    private volatile boolean closed;

    /* Поля ниже читаются и пишутся только на handler движка. */
    private final Set<String> running = new HashSet<>();
    private final Map<String, Long> lastRunElapsed = new HashMap<>();
    private boolean gearSnapshotSeen;
    private boolean doorSnapshotSeen;
    private int previousDoorMask;
    private String lastDriveMode;
    private TemperatureSnapshot temperatures = TemperatureSnapshot.EMPTY;
    private TemperatureSnapshot lastCompleteTemperatures = TemperatureSnapshot.EMPTY;
    private int lastSpeedKmh = -1;
    private ScenarioPolicy.LightState lastLight = ScenarioPolicy.LightState.HOLD;

    private final ScenarioEnvironment.Subscription gearSubscription;
    private final ScenarioEnvironment.Subscription doorSubscription;
    private final ScenarioEnvironment.Subscription cabinTemperatureSubscription;
    private final ScenarioEnvironment.Subscription ambientTemperatureSubscription;
    private final ScenarioEnvironment.Subscription driveModeSubscription;
    private final ScenarioEnvironment.Subscription speedSubscription;

    ScenarioEngine(SetModesService service) {
        this(ScenarioEnvironment.oem(service));
    }

    ScenarioEngine(ScenarioEnvironment environment) {
        this.environment = environment;
        this.runner = new ScenarioRunner();
        thread = new HandlerThread("ScenarioEngine");
        thread.start();
        handler = new Handler(thread.getLooper());
        gearSubscription = environment.gear(handler, this::onGear);
        doorSubscription = environment.doors(handler, this::onDoors);
        cabinTemperatureSubscription =
                environment.cabinTemperature(handler, this::onCabinTemperature);
        ambientTemperatureSubscription =
                environment.ambientTemperature(handler, this::onAmbientTemperature);
        driveModeSubscription = environment.driveMode(handler, this::onDriveMode);
        speedSubscription = environment.speed(handler, this::onSpeed);
    }

    void close() {
        closed = true;
        runner.close();
        main.removeCallbacksAndMessages(null);
        handler.removeCallbacksAndMessages(null);
        gearSubscription.close();
        doorSubscription.close();
        cabinTemperatureSubscription.close();
        ambientTemperatureSubscription.close();
        driveModeSubscription.close();
        speedSubscription.close();
        stopLightListening();
        conditionExecutor.shutdownNow();
        thread.quitSafely();
    }

    /** Полный снимок определений из RestoreMode. Пустая строка выключает все сценарии. */
    void reload(String json) {
        List<ScenarioDefinition> parsed = ScenarioDefinition.parse(json);
        scenarios = parsed;
        updateLightListening();
        Log.i(TAG, "Загружено сценариев: " + parsed.size());
    }

    /** Нужен ли движку уровень датчика освещённости (хотя бы одному включённому сценарию). */
    boolean usesLightLevel() {
        for (ScenarioDefinition scenario : scenarios) {
            if (scenario.enabled && scenario.usesLight()) return true;
        }
        return false;
    }

    /** Запуск вручную: плитка на главном экране или голосовая команда. */
    boolean runNow(String id) {
        return runNow(id, environment::execute);
    }

    boolean runNow(String id, ScenarioRunner.Actions actions) {
        if (id == null) return false;
        for (ScenarioDefinition scenario : scenarios) {
            if (!scenario.id.equals(id)) continue;
            if (!scenario.enabled) return false;
            if (!scenario.hasSteps()) {
                toast("В сценарии «" + scenario.name + "» нет действий");
                Log.w(TAG, "Сценарий " + id + " выключен или пуст");
                return false;
            }
            handler.post(() -> start(scenario, "manual", false, actions));
            return true;
        }
        Log.w(TAG, "Сценарий не найден: " + id);
        toast("Сценарий не найден");
        return false;
    }

    boolean testRun(String id) {
        if (id == null) return false;
        for (ScenarioDefinition scenario : scenarios) {
            if (!scenario.id.equals(id)) continue;
            if (!scenario.hasSteps()) {
                Log.w(TAG, "Сценарий " + id + " пуст");
                toast("В сценарии «" + scenario.name + "» нет действий");
                return false;
            }
            handler.post(() -> evaluateAndRun(scenario, "тест", true));
            return true;
        }
        Log.w(TAG, "Сценарий не найден: " + id);
        toast("Сценарий не найден");
        return false;
    }

    // --- Триггеры ---

    private void onGear(int gearValue) {
        if (!gearSnapshotSeen) {
            // Первое событие — снимок при подписке; сценарий должен реагировать только на смену.
            gearSnapshotSeen = true;
            return;
        }
        for (ScenarioDefinition scenario : enabledScenarios()) {
            if (acceptTriggers(
                    scenario, trigger -> ScenarioPolicy.matchesGear(trigger, gearValue))) {
                evaluateAndRun(scenario, "селектор " + gearValue);
            }
        }
    }

    private void onDoors(int doorMask) {
        int previous = previousDoorMask;
        previousDoorMask = doorMask;
        if (!doorSnapshotSeen) {
            doorSnapshotSeen = true;
            return;
        }
        for (ScenarioDefinition scenario : enabledScenarios()) {
            if (acceptTriggers(
                    scenario, trigger -> ScenarioPolicy.matchesDoor(trigger, previous, doorMask))) {
                evaluateAndRun(scenario, "двери " + doorMask);
            }
        }
    }

    private void onCabinTemperature(Integer temperature, boolean replay) {
        onTemperatures(new TemperatureSnapshot(temperature, temperatures.ambientTemperatureCelsius),
                replay, "температура в салоне");
    }

    private void onAmbientTemperature(Integer temperature, boolean replay) {
        onTemperatures(new TemperatureSnapshot(temperatures.cabinTemperatureCelsius, temperature),
                replay, "уличная температура");
    }

    private void onTemperatures(TemperatureSnapshot current, boolean replay, String reason) {
        if (closed) return;
        TemperatureSnapshot previous = temperatures;
        TemperatureSnapshot previousComplete = lastCompleteTemperatures;
        temperatures = current;
        if (current.hasBothTemperatures()) lastCompleteTemperatures = current;
        if (replay) return;
        for (ScenarioDefinition scenario : enabledScenarios()) {
            boolean usesAmbient = ScenarioPolicy.hasCondition(
                    scenario, ScenarioProtocol.CONDITION_TEMP_OUT);
            if (acceptTriggers(
                    scenario,
                    trigger -> usesAmbient
                            ? ScenarioPolicy.matchesTemperaturePair(
                                    scenario, trigger, previousComplete, current)
                            : ScenarioPolicy.matchesCabinTemperature(
                                    trigger, previous.cabinTemperatureCelsius,
                                    current.cabinTemperatureCelsius))) {
                evaluateAndRun(scenario, reason);
            }
        }
    }

    private void onDriveMode(String mode) {
        String previous = lastDriveMode;
        lastDriveMode = mode;
        for (ScenarioDefinition scenario : enabledScenarios()) {
            if (acceptTriggers(
                    scenario,
                    trigger -> ScenarioPolicy.matchesDriveMode(trigger, previous, mode))) {
                evaluateAndRun(scenario, "режим движения " + mode);
            }
        }
    }

    private void onSpeed(int speedKmh) {
        int previous = lastSpeedKmh;
        lastSpeedKmh = speedKmh;
        if (closed || speedKmh == previous) return;
        for (ScenarioDefinition scenario : enabledScenarios()) {
            if (acceptTriggers(
                    scenario,
                    trigger -> ScenarioPolicy.matchesSpeed(trigger, previous, speedKmh))) {
                evaluateAndRun(scenario, "скорость " + speedKmh + " км/ч");
            }
        }
    }

    private void onLightLevel(int level) {
        handler.post(
                () -> {
                    ScenarioPolicy.LightState state = ScenarioPolicy.lightState(level);
                    ScenarioPolicy.LightState previous = lastLight;
                    lastLight = state;
                    if (state == ScenarioPolicy.LightState.HOLD || state == previous) return;
                    for (ScenarioDefinition scenario : enabledScenarios()) {
                        if (acceptTriggers(
                                scenario,
                                trigger -> ScenarioPolicy.matchesLight(trigger, previous, state))) {
                            evaluateAndRun(scenario, "освещённость " + state);
                        }
                    }
                });
    }

    private boolean acceptTriggers(
            ScenarioDefinition scenario, Predicate<ScenarioDefinition.Trigger> matches) {
        boolean accepted = false;
        for (ScenarioDefinition.Trigger trigger : scenario.triggers) {
            // Consume every matching rule, even when another rule already permits this event.
            if (matches.test(trigger)
                    && environment.acceptTrigger(scenario.id, trigger, triggerHistory)) {
                accepted = true;
            }
        }
        return accepted;
    }

    // --- Проверка условий и запуск ---

    private void evaluateAndRun(ScenarioDefinition scenario, String reason) {
        evaluateAndRun(scenario, reason, false);
    }

    private void evaluateAndRun(ScenarioDefinition scenario, String reason, boolean test) {
        if (running.contains(scenario.id)) {
            if (test) toast("Сценарий «" + scenario.name + "» уже выполняется");
            return;
        }
        ScenarioRunner.Actions actions =
                test ? environment::execute : environment.triggeredActions();
        if (scenario.conditions.isEmpty()) {
            start(scenario, reason, test, actions);
            return;
        }
        TemperatureSnapshot eventTemperatures = temperatures;
        conditionExecutor.execute(
                () -> {
                    ScenarioPolicy.Snapshot snapshot =
                            environment.snapshot(scenario, eventTemperatures);
                    String failure = ScenarioPolicy.firstFailingCondition(scenario, snapshot);
                    handler.post(
                            () -> {
                                if (failure == null) {
                                    start(scenario, reason, test, actions);
                                } else {
                                    Log.i(
                                            TAG,
                                            "«"
                                                    + scenario.name
                                                    + "» ("
                                                    + reason
                                                    + "): условия не выполнены — "
                                                    + failure);
                                    toast(
                                            "Сценарий «"
                                                    + scenario.name
                                                    + "» не запущен: "
                                                    + failure);
                                }
                            });
                });
    }

    private void toast(String text) {
        toast(text, true);
    }

    private void toast(String text, boolean error) {
        main.post(
                () -> {
                    if (!closed) environment.notifyUser(text, error);
                });
    }

    /** Только handler движка: держит running/lastRunElapsed без блокировок. */
    private void start(
            ScenarioDefinition scenario,
            String reason,
            boolean test,
            ScenarioRunner.Actions actions) {
        if (closed) return;
        if (running.contains(scenario.id)) {
            if (test || "manual".equals(reason))
                toast("Сценарий «" + scenario.name + "» уже выполняется");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        Long last = lastRunElapsed.get(scenario.id);
        if (!test && last != null && now - last < MIN_RUN_INTERVAL_MS) return;
        running.add(scenario.id);
        lastRunElapsed.put(scenario.id, now);
        Log.i(TAG, "Запуск «" + scenario.name + "»: " + reason);
        runner.run(
                scenario,
                actions,
                (id, accepted, total) ->
                        handler.post(
                                () -> {
                                    running.remove(id);
                                    toast(
                                            ActionNoticeText.scenario(
                                                    scenario.name, accepted, total));
                                }));
    }

    private List<ScenarioDefinition> enabledScenarios() {
        List<ScenarioDefinition> result = new ArrayList<>();
        for (ScenarioDefinition scenario : scenarios) {
            if (scenario.enabled && scenario.hasSteps()) result.add(scenario);
        }
        return result;
    }

    private void updateLightListening() {
        boolean needed = usesLightLevel();
        if (needed && lightSubscription == null) {
            lightSubscription = environment.light(this::onLightLevel);
        } else if (!needed && lightSubscription != null) {
            stopLightListening();
        }
    }

    private void stopLightListening() {
        if (lightSubscription == null) return;
        lightSubscription.close();
        lightSubscription = null;
        handler.post(() -> lastLight = ScenarioPolicy.LightState.HOLD);
    }
}
