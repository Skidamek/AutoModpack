package pl.skidam.automodpack_core.loader;

/**
 * Optional launch-time progress sink implemented by loaders that display an early loading screen
 * (Forge 1.20.1+ and NeoForge). Loaders without one leave the default no-op installed.
 */
public interface PreloadProgress {
	PreloadProgress NOOP = new PreloadProgress() {
	};

	/** Updates the displayed status text for an indeterminate phase (checking, applying, restarting). */
	default void stage(String label) {}

	/** Updates the displayed status text and determinate progress ({@code completed} of {@code total}). */
	default void progress(String label, int completed, int total) {}
}
