package pl.skidam.automodpack_core.loader;

/** The running loader's own reading of versions and version ranges, so a verdict here is the one the loader gives. */
@FunctionalInterface
public interface VersionRules {
	/**
	 * Whether {@code version} of {@code modId} satisfies {@code range}. The id matters because a loader accepts
	 * neighbouring versions of the game and of itself.
	 *
	 * @throws IllegalArgumentException when the loader cannot read the range
	 */
	boolean satisfies(String modId, String version, String range);
}
