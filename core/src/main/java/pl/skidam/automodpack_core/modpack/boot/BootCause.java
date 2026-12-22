package pl.skidam.automodpack_core.modpack.boot;

import java.util.List;

/**
 * One reason a client with some set of groups does not start cleanly. {@code group} ships the mod {@code modId} that
 * declares the broken rule, and {@code found} is what that client has of the mod {@code otherId} the rule is about.
 */
record BootCause(
		Kind kind,
		String group,
		String modId,
		String modVersion,
		String nestedIn,
		String otherId,
		List<String> ranges,
		List<Found> found) {
	enum Kind {
		/** The required mod is missing or has the wrong version. */
		REQUIRED,
		/** An optional mod is there in a version the mod refuses. */
		OPTIONAL,
		/** A mod it declares itself incompatible with is there. */
		INCOMPATIBLE,
		/** The loader refuses to read the override file; {@code otherId} says why. */
		BROKEN_OVERRIDES,
		/** The override file names a mod that is not there, which NeoForge shows a warning screen for on every launch. */
		UNKNOWN_OVERRIDE_TARGET
	}

	/** One version of the other mod; a null group is the client itself: the game, the loader or AutoModpack. */
	record Found(String group, String modId, String version) {}

	/** Causes with one identity are one line for the admin, whatever else the clients that hit them have installed. */
	record Identity(
			Kind kind,
			String group,
			String modId,
			String modVersion,
			String otherId,
			List<String> ranges,
			List<Found> found) {}

	Identity identity() {
		// What else a client has decides nothing about a missing mod, but it names the other side of a conflict.
		return new Identity(kind, group, modId, modVersion, otherId, ranges, kind == Kind.REQUIRED ? List.of() : found);
	}

	boolean stopsTheGame() {
		return kind != Kind.UNKNOWN_OVERRIDE_TARGET;
	}
}
