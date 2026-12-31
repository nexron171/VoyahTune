package ru.voyahtune.contracts;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import ru.voyahtune.agent.HookRegistry;
import ru.voyahtune.agent.modules.GpsTimeModule;
import ru.voyahtune.agent.runtime.MethodAccess;
import ru.voyahtune.agent.runtime.ModuleRuntime;

public final class GpsTimeModuleTest {
    public static final class Gps {}
    public static final class Worker {
        private final Object requester;
        Worker(Object requester) { this.requester = requester; }
    }

    public static final class Processor {
        int requests;
        long accepted;

        public void requestGPSTime() { requests++; }

        public boolean onWorkerGotTime(long timestamp, Worker worker) {
            accepted = timestamp;
            return false;
        }
    }

    public static void main(String[] args) throws Throwable {
        String prefix = "com.qinggan.autotimeservice.";
        Map<String, Class<?>> types = Map.of(
                prefix + "GPS_SNTPTimeProcessor", Processor.class,
                prefix + "GPS_SNTPTimeProcessor$3", Processor.class,
                prefix + "TimeWorker", Worker.class,
                prefix + "GPSTimeRequester", Gps.class);
        MethodAccess methods = new MethodAccess(name -> {
            if (!types.containsKey(name)) throw new ClassNotFoundException(name);
            return types.get(name);
        });
        FixtureHookBackend backend = new FixtureHookBackend(false);
        ModuleRuntime runtime = new ModuleRuntime("code", new ManualScheduler(),
                id -> new GpsTimeModule(methods, new HookRegistry(backend)));
        Processor processor = new Processor();
        Method request = Processor.class.getDeclaredMethod("requestGPSTime");
        Method result = Processor.class.getDeclaredMethod("onWorkerGotTime", long.class, Worker.class);
        Worker gps = new Worker(new Gps());
        Worker network = new Worker(new Object());
        runtime.apply("code", 1, List.of("gps-time"), Map.of());
        backend.invoke(request, processor);
        if (processor.requests != 0) throw new AssertionError("GPS request ran");
        Object retry = backend.invoke(result, processor, 11L, gps);
        if (!Boolean.FALSE.equals(retry) || processor.accepted != 0)
            throw new AssertionError("Pending GPS result accepted or retried");
        backend.invoke(result, processor, 22L, network);
        if (processor.accepted != 22L) throw new AssertionError("Network result lost");
        runtime.apply("code", 2, List.of(), Map.of());
        backend.invoke(request, processor);
        backend.invoke(result, processor, 33L, gps);
        if (processor.requests != 1 || processor.accepted != 33L)
            throw new AssertionError("OEM behavior was not restored");
        backend.accept = target -> !target.equals(request);
        runtime.apply("code", 3, List.of("gps-time"), Map.of());
        if (runtime.snapshot().phase != ModuleRuntime.Phase.FAILED)
            throw new AssertionError("Partial filter reported as active");
        backend.invoke(result, processor, 44L, gps);
        if (processor.accepted != 44L) throw new AssertionError("Partial install retained filter");
        runtime.close();
    }
}
