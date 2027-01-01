package pl.skidam.automodpack_core.protocol;

import java.io.IOException;

/** Thrown when a verified head moves {@code journalHead} backwards or drops the {@code sha512} map the client already saw. */
public final class HeadMovedBackwardsException extends IOException {
	private final String modpackId;
	private final String modpackName;
	private final String key;
	private final long previousJournalHead;
	private final long newJournalHead;
	private final boolean previousHadSha512;
	private final boolean newHasSha512;
	private final boolean followable;

	public HeadMovedBackwardsException(String modpackId, String modpackName, String key, long previousJournalHead,
			long newJournalHead, boolean previousHadSha512, boolean newHasSha512, boolean followable) {
		super(message(modpackName, previousJournalHead, newJournalHead, previousHadSha512 && !newHasSha512));
		this.modpackId = modpackId == null ? "" : modpackId;
		this.modpackName = modpackName == null ? "" : modpackName;
		this.key = key == null ? "" : key;
		this.previousJournalHead = previousJournalHead;
		this.newJournalHead = newJournalHead;
		this.previousHadSha512 = previousHadSha512;
		this.newHasSha512 = newHasSha512;
		this.followable = followable;
	}

	private static String message(String name, long previous, long next, boolean lostSha512) {
		String label = name == null || name.isBlank() ? "Modpack" : name;
		if (next < previous && lostSha512) {
			return label + " moved backwards from #" + previous + " to #" + next + " and dropped SHA-512 verification";
		}
		if (lostSha512) return label + " dropped SHA-512 verification that a previous version had";
		return label + " moved backwards from #" + previous + " to #" + next;
	}

	public String modpackId() {
		return modpackId;
	}

	public String modpackName() {
		return modpackName;
	}

	public String key() {
		return key;
	}

	public long previousJournalHead() {
		return previousJournalHead;
	}

	public long newJournalHead() {
		return newJournalHead;
	}

	public boolean previousHadSha512() {
		return previousHadSha512;
	}

	public boolean newHasSha512() {
		return newHasSha512;
	}

	/** Whether the player may choose to always follow such a move: an older version that its signer vouched for. */
	public boolean followable() {
		return followable;
	}

	public boolean lostSha512() {
		return previousHadSha512 && !newHasSha512;
	}
}
