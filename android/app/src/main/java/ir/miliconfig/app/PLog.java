package ir.miliconfig.app;

/**
 * Tiny logging facade used by the PURE (JVM-testable) networking classes.
 *
 * The default sink is null (silent) so DohClient/LocalProxy stay free of any
 * android.* import and compile on a plain JVM for the self-tests. On Android,
 * MainActivity installs a sink that forwards to android.util.Log.
 * Never log hosts, URLs or request content — only categories and counters.
 */
public final class PLog {

    public interface Sink {
        void info(String tag, String msg);

        void warn(String tag, String msg);
    }

    /** Installed once from MainActivity (android.util.Log backed). */
    public static volatile Sink sink = null;

    private PLog() {
    }

    public static void i(String tag, String msg) {
        Sink s = sink;
        if (s != null) {
            try {
                s.info(tag, msg);
            } catch (Throwable ignore) {
            }
        }
    }

    public static void w(String tag, String msg) {
        Sink s = sink;
        if (s != null) {
            try {
                s.warn(tag, msg);
            } catch (Throwable ignore) {
            }
        }
    }
}
