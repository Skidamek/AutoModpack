package pl.skidam.automodpack_core.client;

import java.util.Set;

import pl.skidam.automodpack_core.update.ExistingMods;

/** What the player ticked on the review screens of one session. The screens write it, the committing thread reads it. */
final class ReviewAnswers {
	private volatile boolean firstInstall;
	private volatile Set<String> existingModPaths = Set.of();
	private volatile ExistingMods existingMods = ExistingMods.NONE;
	private volatile boolean archiveLocalMods;
	/** Null while the player did not touch it, which keeps what this pack already has. */
	private volatile Boolean launchWritesUnverified;

	/** A first install starts from keeping the mods that are already here. */
	void beginFirstInstall(Set<String> existingModPaths) {
		firstInstall = true;
		this.existingModPaths = Set.copyOf(existingModPaths);
		existingMods = ExistingMods.keep();
		launchWritesUnverified = null;
	}

	/** A new preview starts untouched; a first install keeps the answers of its welcome. */
	void beginPreview() {
		archiveLocalMods = false;
		if (!firstInstall) launchWritesUnverified = null;
	}

	boolean firstInstall() {
		return firstInstall;
	}

	/** The mods that were here before the first install. */
	Set<String> existingModPaths() {
		return existingModPaths;
	}

	void archiveExistingMods(boolean archive) {
		existingMods = archive ? ExistingMods.archive(existingModPaths) : ExistingMods.keep();
	}

	ExistingMods existingMods() {
		return existingMods;
	}

	void archiveLocalMods(boolean archive) {
		archiveLocalMods = archive;
	}

	boolean archiveLocalMods() {
		return archiveLocalMods;
	}

	void launchWritesUnverified(boolean allowed) {
		launchWritesUnverified = allowed;
	}

	Boolean launchWritesUnverified() {
		return launchWritesUnverified;
	}

	ModpackApply.Consent consent() {
		return new ModpackApply.Consent(archiveLocalMods, launchWritesUnverified);
	}
}
