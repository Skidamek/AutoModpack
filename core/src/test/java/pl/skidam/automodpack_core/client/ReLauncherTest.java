package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.PreloadProgress;
import pl.skidam.automodpack_core.utils.PlatformUtils.OperatingSystem;

class ReLauncherTest {

	@Test
	void preloadRestartWindowOpensOnDesktopEvenWhenGameJvmIsHeadless() {
		assertTrue(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.WINDOWS, null, null, null));
		assertTrue(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.MACOS, null, null, null));
		assertTrue(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.LINUX, ":0", null, null));
		assertTrue(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.LINUX, null, "wayland-0", null));
	}

	@Test
	void preloadRestartWindowSkipsHeadlessLinuxAndAutotests() {
		assertFalse(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.LINUX, null, null, null));
		assertFalse(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.LINUX, "  ", "", null));
		assertFalse(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.WINDOWS, null, null, "test-token"));
		assertFalse(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.MACOS, null, null, "test-token"));
		assertFalse(ReLauncher.shouldOpenPreloadWindow(OperatingSystem.LINUX, ":0", null, "test-token"));
	}

	@Test
	void preloadProgressInstallsAndResetsToNoop() {
		assertSame(PreloadProgress.NOOP, LoaderServices.preloadProgress());
		List<String> events = new ArrayList<>();
		PreloadProgress sink = new PreloadProgress() {
			@Override
			public void stage(String label) {
				events.add("stage:" + label);
			}

			@Override
			public void progress(String label, int completed, int total) {
				events.add("progress:" + label + ":" + completed + "/" + total);
			}
		};
		LoaderServices.installPreloadProgress(sink);
		try {
			LoaderServices.preloadProgress().stage("Checking for updates...");
			LoaderServices.preloadProgress().progress("Downloading 2 / 5", 2, 5);
			assertEquals(List.of("stage:Checking for updates...", "progress:Downloading 2 / 5:2/5"), events);
		} finally {
			LoaderServices.installPreloadProgress(null);
		}
		assertSame(PreloadProgress.NOOP, LoaderServices.preloadProgress());
	}
}
