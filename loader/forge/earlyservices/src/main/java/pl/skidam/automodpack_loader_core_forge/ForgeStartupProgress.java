package pl.skidam.automodpack_loader_core_forge;

import net.minecraftforge.fml.loading.progress.ProgressMeter;
import net.minecraftforge.fml.loading.progress.StartupNotificationManager;

import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.loader.PreloadProgress;

/**
 * Bridges {@link PreloadProgress} onto Forge 1.20.1+'s early loading screen. Kept in its own class so Forge
 * 1.18.2 and 1.19.2 (which lack {@code StartupNotificationManager}) never link it.
 */
final class ForgeStartupProgress implements PreloadProgress, AutoCloseable {
	private static final String BAR_NAME = "[AutoModpack]";
	private ProgressMeter meter;

	private ForgeStartupProgress() {
		this.meter = StartupNotificationManager.prependProgressBar(BAR_NAME, 0);
	}

	static ForgeStartupProgress open() {
		ForgeStartupProgress progress = new ForgeStartupProgress();
		LoaderServices.installPreloadProgress(progress);
		return progress;
	}

	@Override
	public synchronized void stage(String label) {
		if (meter == null) return;
		if (meter.steps() != 0) {
			meter.complete();
			meter = StartupNotificationManager.prependProgressBar(BAR_NAME, 0);
		}
		meter.label(label);
	}

	@Override
	public synchronized void progress(String label, int completed, int total) {
		if (meter == null) return;
		if (total <= 0) {
			stage(label);
			return;
		}
		if (meter.steps() != total) {
			meter.complete();
			meter = StartupNotificationManager.prependProgressBar(BAR_NAME, total);
		}
		meter.setAbsolute(Math.max(0, Math.min(completed, total)));
		meter.label(label);
	}

	@Override
	public synchronized void close() {
		LoaderServices.installPreloadProgress(null);
		if (meter != null) {
			meter.complete();
			meter = null;
		}
	}
}
