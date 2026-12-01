package ru.big.town.anative;

/** Last known cabin and ambient temperatures in whole degrees Celsius. */
final class TemperatureSnapshot {
    static final TemperatureSnapshot EMPTY = new TemperatureSnapshot(null, null);

    final Integer cabinTemperatureCelsius;
    final Integer ambientTemperatureCelsius;

    TemperatureSnapshot(Integer cabinTemperatureCelsius, Integer ambientTemperatureCelsius) {
        this.cabinTemperatureCelsius = cabinTemperatureCelsius;
        this.ambientTemperatureCelsius = ambientTemperatureCelsius;
    }

    static Integer roundCabinTemperature(double temperature) {
        return Double.isFinite(temperature) ? (int) Math.round(temperature) : null;
    }

    static Integer normalizeAmbientTemperature(int temperature) {
        return temperature == CanBusEventHub.AIR_TEMPERATURE_INVALID
                || temperature == Integer.MIN_VALUE ? null : temperature;
    }

    boolean hasBothTemperatures() {
        return cabinTemperatureCelsius != null && ambientTemperatureCelsius != null;
    }
}
