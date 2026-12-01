package ru.big.town.anative;

import android.os.Handler;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/** Serializes the initial observation with subsequent updates from the same source. */
final class TemperatureSignal {
    interface Listener {
        void onTemperature(Integer temperatureCelsius, boolean replay);
    }

    private final Handler sourceHandler;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private Integer temperatureCelsius;

    TemperatureSignal(Handler sourceHandler, Integer initialTemperatureCelsius) {
        this.sourceHandler = sourceHandler;
        temperatureCelsius = initialTemperatureCelsius;
    }

    ScenarioEnvironment.Subscription subscribe(Handler handler, Listener listener) {
        AtomicBoolean active = new AtomicBoolean(true);
        Listener delivery = (value, replay) -> handler.post(() -> {
            if (active.get()) listener.onTemperature(value, replay);
        });
        sourceHandler.post(() -> {
            if (!active.get()) return;
            listeners.add(delivery);
            if (active.get()) delivery.onTemperature(temperatureCelsius, true);
            else listeners.remove(delivery);
        });
        return () -> {
            active.set(false);
            listeners.remove(delivery);
        };
    }

    void accept(Integer value, boolean replay) {
        if (Objects.equals(temperatureCelsius, value)) return;
        temperatureCelsius = value;
        for (Listener listener : listeners) listener.onTemperature(value, replay);
    }

    void clearListeners() {
        listeners.clear();
    }
}
