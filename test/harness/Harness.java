import java.lang.reflect.*;
import java.util.*;

public class Harness {
    static List<String> calls = Collections.synchronizedList(new ArrayList<>());
    static Object registered;
    static Class<?> c(String n) throws Exception { return Class.forName(n); }

    static Object proxy(String iface, InvocationHandler h) throws Exception {
        return Proxy.newProxyInstance(Harness.class.getClassLoader(), new Class<?>[]{ c(iface) }, h);
    }

    static List<String> eventsSince(int start, String prefix) {
        List<String> out = new ArrayList<>();
        synchronized (calls) {
            for (int i = start; i < calls.size(); i++) {
                if (calls.get(i).startsWith(prefix)) out.add(calls.get(i));
            }
        }
        return out;
    }

    static void check(String name, boolean cond) {
        if (!cond) throw new AssertionError("FAILED: " + name);
    }

    public static void main(String[] a) throws Exception {
        Object tmService = proxy("de.audi.atip.interapp.combi.bap.audio.CombiBAPServiceTerminalMode", (p, m, args) -> {
            calls.add("cluster." + m.getName() + Arrays.toString(args)); return null; });
        Object ref = proxy("org.osgi.framework.ServiceReference", (p, m, args) -> m.getName().equals("toString") ? "ref" : null);
        Object tracker = proxy("de.audi.app.terminalmode.osgi.IServiceTracker", (p, m, args) -> {
            calls.add("tracker." + m.getName()); return null; });
        Object sm = proxy("de.audi.app.terminalmode.osgi.IServiceManager", (p, m, args) -> {
            switch (m.getName()) {
                case "createServiceTracker":
                    calls.add("createServiceTracker(" + ((Class<?>) args[0]).getName() + ", " + args[1].getClass().getName() + ")");
                    return tracker;
                case "registerService":
                    registered = args[1];
                    calls.add("registerService(" + ((Class<?>) args[0]).getName() + ", " + args[1].getClass().getName() + ")");
                    return proxy("org.osgi.framework.ServiceRegistration", (pp, mm, aa) -> null);
                case "unregisterService": calls.add("unregisterService"); return null;
                case "getServiceReferences":
                    calls.add("getServiceReferences(" + ((Class<?>) args[0]).getName() + ")");
                    Object arr = Array.newInstance(c("org.osgi.framework.ServiceReference"), 1);
                    Array.set(arr, 0, ref); return arr;
                case "getService": return tmService;
                case "releaseService": calls.add("releaseService"); return null;
            }
            return null;
        });
        Object player = proxy("de.audi.app.terminalmode.smartphone.IPlayerModificationListener", (p, m, args) -> {
            calls.add("carplay." + m.getName() + Arrays.toString(args)); return null; });
        Object logger = proxy("de.audi.app.terminalmode.ITerminalLogger", (p, m, args) -> null);
        Object props = proxy("de.audi.app.terminalmode.smartphone.ISmartphoneProperties", (p, m, args) -> null);

        Class<?> hook = c("de.audi.app.terminalmode.hmi.TMSkipOverJokerkey");
        System.out.println("hook loaded from: " + hook.getProtectionDomain().getCodeSource().getLocation());
        Object h = hook.getConstructor(c("de.audi.app.terminalmode.ITerminalLogger"), c("de.audi.app.terminalmode.osgi.IServiceManager"),
                c("de.audi.app.terminalmode.smartphone.ISmartphoneProperties"), c("de.audi.app.terminalmode.smartphone.IPlayerModificationListener"))
                .newInstance(logger, sm, props, player);
        hook.getMethod("init").invoke(h);
        check("handler registered", registered != null);
        Method skip = registered.getClass().getMethod("skip", int.class);

        // 1. Single press -> immediate skipResult, forward ~500ms later
        int mark = calls.size();
        calls.add("--- cluster sends single skip(1), forward expected ~500ms later");
        skip.invoke(registered, 1);
        check("single press acks immediately", eventsSince(mark, "cluster.skipResult").equals(Arrays.asList("cluster.skipResult[true]")));
        check("single press waits before skipping", eventsSince(mark, "carplay.").isEmpty());
        calls.add("    (immediately after single skip(1) returned)");
        Thread.sleep(650);
        check("single press fires 1x forward", eventsSince(mark, "carplay.").equals(
                Arrays.asList("carplay.skipButton[true, false]", "carplay.skipButton[true, true]")));

        // 2. Double press (350ms apart) -> immediate 1x backward, no stale forward
        mark = calls.size();
        calls.add("--- cluster sends double skip(1) 350ms apart, backward expected immediately on 2nd press");
        skip.invoke(registered, 1);
        Thread.sleep(350);
        skip.invoke(registered, 1);
        check("double press fires 1x backward immediately", eventsSince(mark, "carplay.").equals(
                Arrays.asList("carplay.skipButton[false, false]", "carplay.skipButton[false, true]")));
        check("double press acks both presses", eventsSince(mark, "cluster.skipResult").equals(
                Arrays.asList("cluster.skipResult[true]", "cluster.skipResult[true]")));
        Thread.sleep(650);
        check("double press produces no stale forward", eventsSince(mark, "carplay.").size() == 2);

        // 3. Triple press (200ms, 200ms) -> 3rd press ignored by 500ms backward cooldown
        mark = calls.size();
        calls.add("--- cluster sends triple skip(1) (200ms, 200ms), 3rd ignored by 500ms cooldown");
        skip.invoke(registered, 1);
        Thread.sleep(200);
        skip.invoke(registered, 1);
        Thread.sleep(200);
        skip.invoke(registered, 1);
        Thread.sleep(650);
        check("triple press only fires 1x backward", eventsSince(mark, "carplay.").equals(
                Arrays.asList("carplay.skipButton[false, false]", "carplay.skipButton[false, true]")));
        check("triple press acks all 3 presses", eventsSince(mark, "cluster.skipResult").size() == 3);

        // 4. Press after cooldown expires -> normal forward skip resumes
        mark = calls.size();
        calls.add("--- cluster sends skip(0) after cooldown, forward expected ~500ms later");
        skip.invoke(registered, 0);
        Thread.sleep(650);
        check("post-cooldown skip(0) fires 1x forward", eventsSince(mark, "carplay.").equals(
                Arrays.asList("carplay.skipButton[true, false]", "carplay.skipButton[true, true]")));

        // 5. Multi-step forward and direct backward execute immediately
        mark = calls.size();
        calls.add("--- cluster sends skip(3) and skip(-1)");
        skip.invoke(registered, 3);
        skip.invoke(registered, -1);
        check("skip(3) + skip(-1) execute immediately", eventsSince(mark, "carplay.").equals(Arrays.asList(
                "carplay.skipButton[true, false]", "carplay.skipButton[true, true]",
                "carplay.skipButton[true, false]", "carplay.skipButton[true, true]",
                "carplay.skipButton[true, false]", "carplay.skipButton[true, true]",
                "carplay.skipButton[false, false]", "carplay.skipButton[false, true]")));

        // 6. switchSource cancels pending forward skip
        mark = calls.size();
        calls.add("--- cluster sends skip(1) then switchSource, pending forward cancelled");
        skip.invoke(registered, 1);
        Thread.sleep(100);
        registered.getClass().getMethod("switchSource", int.class, int.class, int.class).invoke(registered, 1, 2, 3);
        Thread.sleep(650);
        check("switchSource cancels pending skip", eventsSince(mark, "carplay.").isEmpty());
        check("switchSource reports failure", eventsSince(mark, "cluster.switchSourceResult").equals(
                Arrays.asList("cluster.switchSourceResult[1]")));

        // 7. Other BAP listener methods + startSeek cancels pending forward skip
        calls.add("--- cluster sends cancelSeek, setActiveSourceState, setPreferredList, setVolume");
        registered.getClass().getMethod("cancelSeek").invoke(registered);
        registered.getClass().getMethod("setActiveSourceState", int.class, int.class).invoke(registered, 2, 0);
        registered.getClass().getMethod("setPreferredList", int.class).invoke(registered, 3);
        registered.getClass().getMethod("setVolume", int.class, int.class).invoke(registered, 1, 1);

        mark = calls.size();
        calls.add("--- cluster sends skip(1) then startSeek(0), pending forward cancelled and seek stopped ~200ms later");
        skip.invoke(registered, 1);
        Thread.sleep(100);
        registered.getClass().getMethod("startSeek", int.class).invoke(registered, 0);
        calls.add("    (immediately after startSeek returned)");
        Thread.sleep(650);
        check("startSeek cancels pending skip", eventsSince(mark, "carplay.").isEmpty());
        check("startSeek reports seek stopped", eventsSince(mark, "cluster.updateSeekStatus").equals(
                Arrays.asList("cluster.updateSeekStatus[false]")));

        // 8. deinit() cancels pending forward skip
        mark = calls.size();
        calls.add("--- cluster sends skip(1) then deinit() 100ms later, pending forward cancelled");
        skip.invoke(registered, 1);
        Thread.sleep(100);
        hook.getMethod("deinit").invoke(h);
        Thread.sleep(650);
        check("deinit cancels pending skip", eventsSince(mark, "carplay.").isEmpty());
        check("deinit unregisters service", eventsSince(mark, "unregisterService").size() == 1);

        // 9. Post-deinit skip(1) does not skip and reports failure
        mark = calls.size();
        calls.add("--- cluster sends skip(1) after deinit(), must not skip and reports false");
        skip.invoke(registered, 1);
        Thread.sleep(650);
        check("post-deinit skip does not fire carplay", eventsSince(mark, "carplay.").isEmpty());
        check("post-deinit skip reports false", eventsSince(mark, "cluster.skipResult").equals(
                Arrays.asList("cluster.skipResult[false]")));

        for (String s : calls) System.out.println(s);
        System.out.println("ALL HARNESS ASSERTIONS PASSED");
    }
}
