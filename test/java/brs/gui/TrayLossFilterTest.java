package brs.gui;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class TrayLossFilterTest {

    private final Thread thread = new Thread(() -> { }, "AWT-EventQueue-0");
    private Thread.UncaughtExceptionHandler previousDefault;

    @BeforeEach
    void rememberDefault() {
        previousDefault = Thread.getDefaultUncaughtExceptionHandler();
    }

    @AfterEach
    void restoreDefault() {
        Thread.setDefaultUncaughtExceptionHandler(previousDefault);
    }

    /** What the JDK throws on X11 when the tray host goes away. */
    private static UnsupportedOperationException trayLoss() {
        UnsupportedOperationException e = new UnsupportedOperationException(
                "The system tray is not supported on the current platform.");
        e.setStackTrace(new StackTraceElement[] {
                new StackTraceElement("java.awt.SystemTray", "getSystemTray", "SystemTray.java", 180),
                new StackTraceElement("sun.awt.X11.XTrayIconPeer$4$1", "run", "XTrayIconPeer.java", 223),
                new StackTraceElement("java.awt.event.InvocationEvent", "dispatch", "InvocationEvent.java", 318),
        });
        return e;
    }

    @Test
    void isTrayLoss_GivenX11TrayPeerException_ReturnsTrue() {
        assertTrue(TrayLossFilter.isTrayLoss(trayLoss()));
    }

    @Test
    void isTrayLoss_GivenUnsupportedOperationElsewhere_ReturnsFalse() {
        assertFalse(TrayLossFilter.isTrayLoss(new UnsupportedOperationException("other")));
    }

    @Test
    void isTrayLoss_GivenOtherExceptionFromTrayPeer_ReturnsFalse() {
        IllegalStateException e = new IllegalStateException("real bug");
        e.setStackTrace(trayLoss().getStackTrace());

        assertFalse(TrayLossFilter.isTrayLoss(e));
    }

    @Test
    void uncaughtException_GivenTrayLoss_DoesNotReachDelegate() {
        // Arrange
        Thread.UncaughtExceptionHandler delegate = mock(Thread.UncaughtExceptionHandler.class);

        // Act
        new TrayLossFilter(delegate).uncaughtException(thread, trayLoss());

        // Assert
        verify(delegate, never()).uncaughtException(any(), any());
    }

    @Test
    void uncaughtException_GivenOtherException_PassesItToDelegate() {
        // Arrange
        Thread.UncaughtExceptionHandler delegate = mock(Thread.UncaughtExceptionHandler.class);
        RuntimeException e = new RuntimeException("real bug");

        // Act
        new TrayLossFilter(delegate).uncaughtException(thread, e);

        // Assert
        verify(delegate).uncaughtException(thread, e);
    }

    @Test
    void uncaughtException_GivenOtherExceptionAndNoDelegate_PrintsLikeTheJvm() {
        // Arrange
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));

        // Act
        try {
            new TrayLossFilter(null).uncaughtException(thread, new RuntimeException("real bug"));
        } finally {
            System.setErr(originalErr);
        }

        // Assert
        String output = err.toString(StandardCharsets.UTF_8);
        assertTrue(output.startsWith("Exception in thread \"AWT-EventQueue-0\" java.lang.RuntimeException: real bug"),
                output);
    }

    @Test
    void install_GivenExistingDefault_WrapsIt() {
        // Arrange
        Thread.UncaughtExceptionHandler existing = mock(Thread.UncaughtExceptionHandler.class);
        Thread.setDefaultUncaughtExceptionHandler(existing);
        RuntimeException e = new RuntimeException("real bug");

        // Act
        TrayLossFilter.install();
        Thread.getDefaultUncaughtExceptionHandler().uncaughtException(thread, e);

        // Assert
        assertInstanceOf(TrayLossFilter.class, Thread.getDefaultUncaughtExceptionHandler());
        verify(existing).uncaughtException(thread, e);
    }

    @Test
    void install_GivenNoDefault_InstallsFilter() {
        // Arrange
        Thread.setDefaultUncaughtExceptionHandler(null);

        // Act
        TrayLossFilter.install();

        // Assert
        assertInstanceOf(TrayLossFilter.class, Thread.getDefaultUncaughtExceptionHandler());
        assertSame(TrayLossFilter.class, Thread.getDefaultUncaughtExceptionHandler().getClass());
    }
}
