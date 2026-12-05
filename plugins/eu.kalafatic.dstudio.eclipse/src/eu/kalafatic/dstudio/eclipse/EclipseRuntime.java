package eu.kalafatic.dstudio.eclipse;

import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.Platform;
import org.osgi.framework.Bundle;

/**
 * Starts the Eclipse Resources + JDT Core services for headless EVO-Studio runtimes and
 * opens the workspace before JDT's lazy activator needs it.
 *
 * <p>In the desktop product the Workbench already starts these services; this class is
 * idempotent and only fills the gap in the headless server application. The JDT workspace
 * used headlessly is a dedicated instance area under the EVO-Studio configuration
 * directory, so it never conflicts with the user's desktop workspace.</p>
 */
public final class EclipseRuntime {

    private static final Object LOCK = new Object();
    private static volatile boolean started;

    private EclipseRuntime() {
    }

    /** Ensures Resources and JDT Core are running (idempotent, lazy). */
    public static void ensureStarted() {
        if (started) {
            return;
        }
        synchronized (LOCK) {
            if (started) {
                return;
            }
            try {
                ensureInstanceLocation();
                startBundle("org.eclipse.core.resources");
                ResourcesPlugin.getWorkspace().getRoot();
                startBundle("org.eclipse.core.jobs");
                startBundle("org.eclipse.jdt.core");
                started = true;
            } catch (Exception e) {
                throw new IllegalStateException("Eclipse workspace services are unavailable: "
                        + e.getMessage(), e);
            }
        }
    }

    /** True when the Eclipse Workbench is running (desktop mode). */
    public static boolean workbenchAvailable() {
        try {
            return PlatformUIHolder.workbenchRunning();
        } catch (Throwable e) {
            return false;
        }
    }

    private static void startBundle(String symbolicName) throws Exception {
        Bundle bundle = Platform.getBundle(symbolicName);
        if (bundle == null) {
            throw new IllegalStateException("Bundle not installed: " + symbolicName);
        }
        if (bundle.getState() != Bundle.ACTIVE && bundle.getState() != Bundle.STARTING) {
            bundle.start(Bundle.START_TRANSIENT);
        }
    }

    private static void ensureInstanceLocation() {
        try {
            var location = org.eclipse.core.runtime.Platform.getInstanceLocation();
            if (location != null && !location.isSet()) {
                String home = System.getProperty("dstudio.config.dir",
                        System.getProperty("user.home", ".") + "/.dstudio");
                java.net.URL url = java.nio.file.Path.of(home, "eclipse-workspace")
                        .toUri().toURL();
                location.set(url, false);
                new java.io.File(url.getFile()).mkdirs();
            }
        } catch (Exception e) {
            // ResourcesPlugin reports the definitive error if the location remains unset.
        }
    }

    /** Isolated to keep the optional UI dependency out of the headless code path. */
    private static final class PlatformUIHolder {
        static boolean workbenchRunning() {
            try {
                return org.eclipse.ui.PlatformUI.getWorkbench() != null
                        && org.eclipse.ui.PlatformUI.getWorkbench()
                                .getWorkbenchWindowCount() >= 0;
            } catch (IllegalStateException e) {
                return false;
            }
        }
    }
}
