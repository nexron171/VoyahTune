package ru.big.town.anative;

import ru.big.town.common.ScenarioProtocol;

/** Android-free решение: сработал ли триггер и выполнены ли условия сценария. */
final class ScenarioPolicy {
    /** Снимок состояния автомобиля для проверки условий. */
    static final class Snapshot {
        final int gearValue;
        final int speedKmh;
        final int lightLevel; // 0..7 или -1
        final TemperatureSnapshot temperatures;
        final int socPercent; // 0..100 или -1
        final String driveMode; // ECO/COMFORT/SPORT/OUTING/INDIVIDUAL/SNOW или null
        final int minutesOfDay; // 0..1439
        final int dayOfWeek; // 1 = понедельник … 7 = воскресенье

        Snapshot(
                int lightLevel,
                TemperatureSnapshot temperatures,
                int socPercent,
                String driveMode,
                int minutesOfDay,
                int dayOfWeek,
                int gearValue) {
            this(
                    lightLevel,
                    temperatures,
                    socPercent,
                    driveMode,
                    minutesOfDay,
                    dayOfWeek,
                    gearValue,
                    -1);
        }

        Snapshot(
                int lightLevel,
                TemperatureSnapshot temperatures,
                int socPercent,
                String driveMode,
                int minutesOfDay,
                int dayOfWeek,
                int gearValue,
                int speedKmh) {
            this.speedKmh = speedKmh;
            this.temperatures = temperatures;
            this.gearValue = gearValue;
            this.lightLevel = lightLevel;
            this.socPercent = socPercent;
            this.driveMode = driveMode;
            this.minutesOfDay = minutesOfDay;
            this.dayOfWeek = dayOfWeek;
        }
    }

    /** Состояние освещённости с гистерезисом как у автосвета; HOLD — в зоне неопределённости. */
    enum LightState {
        DARK,
        BRIGHT,
        HOLD
    }

    private ScenarioPolicy() {}

    static LightState lightState(int level) {
        if (level < 0) return LightState.HOLD;
        if (level <= LightThresholds.DEFAULT_ON) return LightState.DARK;
        if (level > LightThresholds.DEFAULT_OFF) return LightState.BRIGHT;
        return LightState.HOLD;
    }

    static boolean matchesGear(ScenarioDefinition scenario, int value) {
        return scenario.triggers.stream().anyMatch(trigger -> matchesGear(trigger, value));
    }

    static boolean matchesDoor(ScenarioDefinition scenario, int mask) {
        return scenario.triggers.stream().anyMatch(trigger -> matchesDoor(trigger, mask));
    }

    static boolean matchesDriveMode(
            ScenarioDefinition scenario, String previous, String current) {
        return scenario.triggers.stream()
                .anyMatch(trigger -> matchesDriveMode(trigger, previous, current));
    }

    static boolean matchesLight(
            ScenarioDefinition scenario, LightState previous, LightState current) {
        return scenario.triggers.stream()
                .anyMatch(trigger -> matchesLight(trigger, previous, current));
    }

    static boolean matchesCabinTemperature(
            ScenarioDefinition.Trigger trigger, Integer previous, Integer current) {
        return previous != null
                && matchesCabinThreshold(trigger, current)
                && !matchesCabinThreshold(trigger, previous);
    }

    static boolean matchesTemperaturePair(
            ScenarioDefinition scenario, ScenarioDefinition.Trigger trigger,
            TemperatureSnapshot previous, TemperatureSnapshot current) {
        return matchesTemperatureRequirements(scenario, trigger, current)
                && !matchesTemperatureRequirements(scenario, trigger, previous);
    }

    private static boolean matchesTemperatureRequirements(
            ScenarioDefinition scenario, ScenarioDefinition.Trigger trigger,
            TemperatureSnapshot temperatures) {
        if (!temperatures.hasBothTemperatures()
                || !matchesCabinThreshold(trigger, temperatures.cabinTemperatureCelsius)) return false;
        for (ScenarioDefinition.Condition condition : scenario.conditions) {
            if (ScenarioProtocol.CONDITION_TEMP_IN.equals(condition.type)
                    && !matchesTemperatureCondition(condition, temperatures.cabinTemperatureCelsius)) {
                return false;
            }
            if (ScenarioProtocol.CONDITION_TEMP_OUT.equals(condition.type)
                    && !matchesTemperatureCondition(condition, temperatures.ambientTemperatureCelsius)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesCabinThreshold(ScenarioDefinition.Trigger trigger, Integer value) {
        return ScenarioProtocol.TRIGGER_TEMP_IN.equals(trigger.type)
                && trigger.threshold != null
                && value != null
                && ScenarioProtocol.compare(value, trigger.edge, trigger.threshold);
    }

    private static boolean matchesTemperatureCondition(
            ScenarioDefinition.Condition condition, Integer value) {
        return value != null && ScenarioProtocol.compare(value, condition.op, condition.value);
    }

    static boolean matchesSpeed(ScenarioDefinition.Trigger trigger, int previous, int current) {
        return ScenarioProtocol.TRIGGER_SPEED.equals(trigger.type)
                && trigger.threshold != null
                && previous >= 0
                && current >= 0
                && !ScenarioProtocol.compare(previous, trigger.edge, trigger.threshold)
                && ScenarioProtocol.compare(current, trigger.edge, trigger.threshold);
    }

    static boolean matchesGear(ScenarioDefinition.Trigger trigger, int value) {
        return ScenarioProtocol.TRIGGER_GEAR.equals(trigger.type)
                && java.util.Objects.equals(ScenarioProtocol.gearValue(trigger.value), value);
    }

    static boolean matchesDoor(ScenarioDefinition.Trigger trigger, int mask) {
        if (!ScenarioProtocol.TRIGGER_DOOR.equals(trigger.type)
                || (mask & CanBusEvent.DOOR_UNKNOWN) != 0) return false;
        int bit = DoorsStateController.bitFor(trigger.value);
        if (bit == 0) return false;
        boolean open = (mask & bit) != 0;
        return (open && ScenarioProtocol.EDGE_OPEN.equals(trigger.edge))
                || (!open && ScenarioProtocol.EDGE_CLOSE.equals(trigger.edge));
    }

    static boolean matchesDoor(ScenarioDefinition.Trigger trigger, int previous, int current) {
        if (!matchesDoor(trigger, current)) return false;
        if (!trigger.firstOnly) return true;
        return (previous & CanBusEvent.DOOR_UNKNOWN) == 0
                && ((previous ^ current) & DoorsStateController.bitFor(trigger.value)) != 0;
    }

    static boolean matchesDriveMode(
            ScenarioDefinition.Trigger trigger, String previous, String current) {
        return ScenarioProtocol.TRIGGER_DRIVE_MODE.equals(trigger.type)
                && ScenarioProtocol.validDriveMode(previous)
                && ScenarioProtocol.validDriveMode(current)
                && !current.equals(previous)
                && current.equals(trigger.value);
    }

    static boolean matchesLight(
            ScenarioDefinition.Trigger trigger, LightState previous, LightState current) {
        return ScenarioProtocol.TRIGGER_LIGHT.equals(trigger.type)
                && current != previous
                && ((current == LightState.DARK
                                && ScenarioProtocol.LIGHT_DARK.equals(trigger.value))
                        || (current == LightState.BRIGHT
                                && ScenarioProtocol.LIGHT_BRIGHT.equals(trigger.value)));
    }

    /** Все условия должны быть выполнены; неизвестное значение условия считается невыполненным. */
    static boolean conditionsMet(ScenarioDefinition scenario, Snapshot snapshot) {
        return firstFailingCondition(scenario, snapshot) == null;
    }

    static boolean hasCondition(ScenarioDefinition scenario, String conditionType) {
        for (ScenarioDefinition.Condition condition : scenario.conditions) {
            if (conditionType.equals(condition.type)) return true;
        }
        return false;
    }

    static String firstFailingCondition(ScenarioDefinition scenario, Snapshot snapshot) {
        for (ScenarioDefinition.Condition condition : scenario.conditions) {
            if (!conditionMet(condition, snapshot)) return describeFailure(condition, snapshot);
        }
        return null;
    }

    private static String describeFailure(
            ScenarioDefinition.Condition condition, Snapshot snapshot) {
        if (ScenarioProtocol.CONDITION_SPEED.equals(condition.type)) {
            return "скорость (нужно " + symbol(condition.op) + " " + condition.value + " км/ч, "
                    + current(snapshot.speedKmh, " км/ч") + ")";
        }
        if (ScenarioProtocol.CONDITION_GEAR.equals(condition.type)) {
            String currentGear = ScenarioProtocol.gearName(snapshot.gearValue);
            return "селектор (нужно "
                    + ScenarioProtocol.gearName(condition.value)
                    + ", "
                    + (currentGear == null ? "данных нет" : "сейчас " + currentGear)
                    + ")";
        }
        if (ScenarioProtocol.CONDITION_LIGHT.equals(condition.type)) {
            return "освещённость (нужно "
                    + symbol(condition.op)
                    + " "
                    + condition.value
                    + ", "
                    + current(snapshot.lightLevel, "")
                    + ")";
        }
        if (ScenarioProtocol.CONDITION_TEMP_IN.equals(condition.type)) {
            return describeTemperatureFailure(
                    "температура в салоне", condition, snapshot.temperatures.cabinTemperatureCelsius);
        }
        if (ScenarioProtocol.CONDITION_TEMP_OUT.equals(condition.type)) {
            return describeTemperatureFailure(
                    "уличная температура", condition, snapshot.temperatures.ambientTemperatureCelsius);
        }
        if (ScenarioProtocol.CONDITION_SOC.equals(condition.type)) {
            return "заряд (нужно "
                    + symbol(condition.op)
                    + " "
                    + condition.value
                    + " %, "
                    + current(snapshot.socPercent, " %")
                    + ")";
        }
        if (ScenarioProtocol.CONDITION_DRIVE_MODE.equals(condition.type)) {
            return "режим движения (нужно "
                    + condition.mode
                    + ", "
                    + (snapshot.driveMode == null ? "данных нет" : "сейчас " + snapshot.driveMode)
                    + ")";
        }
        if (ScenarioProtocol.CONDITION_TIME.equals(condition.type)) {
            return "время (нужно "
                    + condition.from
                    + "–"
                    + condition.to
                    + (condition.days == null || condition.days.trim().isEmpty()
                            ? ", ежедневно"
                            : ", дни " + condition.days)
                    + ", сейчас "
                    + clock(snapshot.minutesOfDay)
                    + ")";
        }
        return condition.type;
    }

    private static String current(int value, String unit) {
        return value < 0 ? "данных нет" : "сейчас " + value + unit;
    }

    private static String symbol(String operator) {
        if (ScenarioProtocol.OP_LE.equals(operator)) return "≤";
        if (ScenarioProtocol.OP_GE.equals(operator)) return "≥";
        return "=";
    }

    private static String describeTemperatureFailure(
            String label, ScenarioDefinition.Condition condition, Integer value) {
        String actual = value == null ? "данных нет" : "сейчас " + value + " °C";
        return label + " (нужно " + symbol(condition.op) + " " + condition.value + " °C, " + actual + ")";
    }

    private static String clock(int minutesOfDay) {
        if (minutesOfDay < 0) return "—";
        return String.format(
                java.util.Locale.ROOT, "%02d:%02d", minutesOfDay / 60, minutesOfDay % 60);
    }

    private static boolean conditionMet(ScenarioDefinition.Condition condition, Snapshot snapshot) {
        if (ScenarioProtocol.CONDITION_SPEED.equals(condition.type)) {
            return snapshot.speedKmh >= 0
                    && ScenarioProtocol.compare(snapshot.speedKmh, condition.op, condition.value);
        }
        if (ScenarioProtocol.CONDITION_GEAR.equals(condition.type)) {
            return ScenarioProtocol.gearName(snapshot.gearValue) != null
                    && ScenarioProtocol.OP_EQ.equals(condition.op)
                    && condition.value == snapshot.gearValue;
        }
        if (ScenarioProtocol.CONDITION_LIGHT.equals(condition.type)) {
            return snapshot.lightLevel >= 0
                    && ScenarioProtocol.compare(snapshot.lightLevel, condition.op, condition.value);
        }
        if (ScenarioProtocol.CONDITION_TEMP_IN.equals(condition.type)) {
            return matchesTemperatureCondition(condition, snapshot.temperatures.cabinTemperatureCelsius);
        }
        if (ScenarioProtocol.CONDITION_TEMP_OUT.equals(condition.type)) {
            return matchesTemperatureCondition(condition, snapshot.temperatures.ambientTemperatureCelsius);
        }
        if (ScenarioProtocol.CONDITION_SOC.equals(condition.type)) {
            return snapshot.socPercent >= 0
                    && ScenarioProtocol.compare(snapshot.socPercent, condition.op, condition.value);
        }
        if (ScenarioProtocol.CONDITION_DRIVE_MODE.equals(condition.type)) {
            return condition.mode.equals(snapshot.driveMode);
        }
        if (ScenarioProtocol.CONDITION_TIME.equals(condition.type)) {
            return timeMatches(condition, snapshot);
        }
        // Неизвестное условие не пропускаем: сценарий не должен выполняться частично.
        return false;
    }

    /** Интервал поддерживает переход через полночь; дни недели — CSV 1..7, пусто — каждый день. */
    static boolean timeMatches(ScenarioDefinition.Condition condition, Snapshot snapshot) {
        Integer from = ScenarioProtocol.parseClock(condition.from);
        Integer to = ScenarioProtocol.parseClock(condition.to);
        if (from == null || to == null) return false;
        if (!daysMatch(condition.days, snapshot.dayOfWeek)) return false;
        int now = snapshot.minutesOfDay;
        if (from <= to) return now >= from && now <= to;
        return now >= from || now <= to;
    }

    static boolean daysMatch(String days, int dayOfWeek) {
        if (days == null || days.trim().isEmpty()) return true;
        for (String part : days.split(",")) {
            try {
                if (Integer.parseInt(part.trim()) == dayOfWeek) return true;
            } catch (NumberFormatException ignored) {
                // Мусор в списке дней игнорируем, остальные значения продолжают действовать.
            }
        }
        return false;
    }
}
