package brs.gui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Drops the exception AWT throws on X11 when the desktop's system tray goes away.
 * <p>
 * When the tray host disappears (e.g. GNOME reloading its tray extension on screen lock),
 * the JDK tries to remove the tray icon on the event dispatch thread, finds the tray no
 * longer supported and throws an {@link UnsupportedOperationException} from
 * {@code sun.awt.X11.XTrayIconPeer}. Nothing in the node can catch it at the call site, and
 * it is harmless: the GUI tracks the tray's availability itself. Every other exception goes
 * to the handler that was installed before.
 */
final class TrayLossFilter implements Thread.UncaughtExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(TrayLossFilter.class);
    private static final String X11_TRAY_ICON_PEER = "sun.awt.X11.XTrayIconPeer";

    private final Thread.UncaughtExceptionHandler delegate;

    TrayLossFilter(Thread.UncaughtExceptionHandler delegate) {
        this.delegate = delegate;
    }

    /** Wraps the current default uncaught exception handler. */
    static void install() {
        Thread.setDefaultUncaughtExceptionHandler(new TrayLossFilter(Thread.getDefaultUncaughtExceptionHandler()));
    }

    static boolean isTrayLoss(Throwable e) {
        if (!(e instanceof UnsupportedOperationException)) {
            return false;
        }
        for (StackTraceElement frame : e.getStackTrace()) {
            if (frame.getClassName().startsWith(X11_TRAY_ICON_PEER)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void uncaughtException(Thread thread, Throwable e) {
        if (isTrayLoss(e)) {
            LOGGER.debug("Ignored AWT exception after the system tray went away: {}", e.getMessage());
            return;
        }
        if (delegate != null) {
            delegate.uncaughtException(thread, e);
            return;
        }
        // same output as the JVM's own handling when no default handler is set
        System.err.print("Exception in thread \"" + thread.getName() + "\" ");
        e.printStackTrace(System.err);
    }
}
