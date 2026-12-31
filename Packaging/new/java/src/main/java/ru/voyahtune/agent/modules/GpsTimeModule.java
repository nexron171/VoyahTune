package ru.voyahtune.agent.modules;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import ru.voyahtune.agent.HookRegistry;
import ru.voyahtune.agent.runtime.MethodAccess;
import ru.voyahtune.agent.runtime.ModuleRuntime;
import ru.voyahtune.agent.runtime.ModuleScope;

public final class GpsTimeModule implements ModuleRuntime.Module {
    private static final String PACKAGE = "com.qinggan.autotimeservice.";
    private static final String PROCESSOR = PACKAGE + "GPS_SNTPTimeProcessor";
    private static final String WORKER = PACKAGE + "TimeWorker";

    private final MethodAccess methods;
    private final HookRegistry hooks;
    private Method request;
    private Method result;
    private Field requester;
    private Class<?> gps;

    public GpsTimeModule(MethodAccess methods, HookRegistry hooks) {
        this.methods = methods;
        this.hooks = hooks;
    }

    @Override
    public void prepare(Map<String, String> configuration) throws ReflectiveOperationException {
        request = methods.require(PROCESSOR, "requestGPSTime");
        result = methods.require(PROCESSOR + "$3", "onWorkerGotTime", "long", WORKER);
        requester = methods.type(WORKER).getDeclaredField("requester");
        gps = methods.type(PACKAGE + "GPSTimeRequester");
        if (request.getReturnType() != void.class || result.getReturnType() != boolean.class
                || !requester.getType().isAssignableFrom(gps)) {
            throw new NoSuchMethodException("Unsupported Qinggan time source contract");
        }
        requester.setAccessible(true);
    }

    @Override
    public void install(ModuleScope scope, Map<String, String> configuration) throws Exception {
        // A GPS worker queued before activation can still win the shared SNTP request.
        scope.own(hooks.install("gps-time", result, scope.callback(invocation -> {
            Object worker = invocation.arguments()[1];
            if (worker != null && gps.isInstance(requester.get(worker))) return false;
            return invocation.proceed();
        })));
        scope.own(hooks.install("gps-time", request, scope.callback(invocation -> null)));
    }

    @Override
    public void configure(ModuleScope scope, Map<String, String> configuration) {}
}
