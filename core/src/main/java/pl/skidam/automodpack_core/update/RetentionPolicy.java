package pl.skidam.automodpack_core.update;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The one pure selection rule for locally retained pack generations. Automatic maintenance keeps the active generation,
 * the newest generation, and a bounded window of the newest generations so a player can roll back to a recent version.
 * Manual compaction keeps only the active and newest generations. Generations referenced by kept timeline snapshots
 * are always kept.
 */
public final class RetentionPolicy {
	public enum Mode {
		AUTOMATIC, MANUAL_COMPACT
	}

	/** Product choice: the rollback window the UI shows, not a measured limit. */
	public static final int DEFAULT_ROLLBACK_GENERATIONS = 5;

	private final Mode mode;
	private final int rollbackGenerations;

	public RetentionPolicy(Mode mode) {
		this(mode, mode == Mode.AUTOMATIC ? DEFAULT_ROLLBACK_GENERATIONS : 1);
	}

	public RetentionPolicy(Mode mode, int rollbackGenerations) {
		this.mode = Objects.requireNonNull(mode, "mode");
		if (rollbackGenerations < 1) {
			throw new IllegalArgumentException("Retention rollback window must be positive");
		}
		this.rollbackGenerations = rollbackGenerations;
	}

	public static RetentionPolicy of(Mode mode) {
		return new RetentionPolicy(mode);
	}

	public static RetentionPolicy automatic() {
		return new RetentionPolicy(Mode.AUTOMATIC, DEFAULT_ROLLBACK_GENERATIONS);
	}

	public static RetentionPolicy automatic(int rollbackGenerations) {
		return new RetentionPolicy(Mode.AUTOMATIC, rollbackGenerations);
	}

	public static RetentionPolicy manualCompact() {
		return new RetentionPolicy(Mode.MANUAL_COMPACT, 1);
	}

	public Mode mode() {
		return mode;
	}

	public int rollbackGenerations() {
		return rollbackGenerations;
	}

	/** One generation's local identity: pack, content token, and policy document hash. */
	public record GenerationKey(String modpackId, String contentToken, String policySha1) {
		public GenerationKey {
			modpackId = ModpackId.requireValid(modpackId);
			if (!HashUtils.isCanonicalSha1(contentToken)) {
				throw new IllegalArgumentException("Retention generation content token is invalid");
			}
			if (!HashUtils.isCanonicalSha1(policySha1)) {
				throw new IllegalArgumentException("Retention generation policy hash is invalid");
			}
		}

		/** Whether this key names the active pointer: an active pointer without a known policy matches by token. */
		public boolean matchesActive(String activeModpackId, String activeContentToken, String activePolicySha1) {
			if (activeModpackId == null || activeContentToken == null) return false;
			if (!modpackId.equals(activeModpackId) || !contentToken.equals(activeContentToken)) return false;
			return activePolicySha1 == null || activePolicySha1.isBlank() || policySha1.equals(activePolicySha1);
		}
	}

	/**
	 * Selects the generation keys this policy retains per pack. {@code oldestToNewest} is ordered by publish time with the
	 * newest generation last; an absent active pointer still leaves the newest window intact. Generations whose content
	 * token appears in {@code keptTimelineTokens} stay retained too.
	 */
	public <T> List<T> select(
			String activeModpackId,
			String activeContentToken,
			String activePolicySha1,
			Set<String> keptTimelineTokens,
			List<T> oldestToNewest,
			Function<T, GenerationKey> keyOf) {
		Objects.requireNonNull(keptTimelineTokens, "keptTimelineTokens");
		Objects.requireNonNull(oldestToNewest, "generations");
		Objects.requireNonNull(keyOf, "key");
		if (oldestToNewest.isEmpty()) return List.of();
		int keepNewest = Math.min(oldestToNewest.size(), window());
		Set<Integer> retained = new HashSet<>();
		for (int index = oldestToNewest.size() - keepNewest; index < oldestToNewest.size(); index++) {
			retained.add(index);
		}
		for (int index = 0; index < oldestToNewest.size(); index++) {
			GenerationKey key = keyOf.apply(oldestToNewest.get(index));
			if (key != null && (key.matchesActive(activeModpackId, activeContentToken, activePolicySha1)
					|| keptTimelineTokens.contains(key.contentToken()))) {
				retained.add(index);
			}
		}
		List<T> selected = new ArrayList<>(retained.size());
		for (int index = 0; index < oldestToNewest.size(); index++) {
			if (retained.contains(index)) selected.add(oldestToNewest.get(index));
		}
		return List.copyOf(selected);
	}

	/** Whether one generation outside a full selection list stays inside this policy's window. */
	public boolean retainsNewestRank(int newestRankFromZero) {
		return newestRankFromZero >= 0 && newestRankFromZero < window();
	}

	public boolean keepsNewestOnly() {
		return mode == Mode.MANUAL_COMPACT;
	}

	private int window() {
		return mode == Mode.MANUAL_COMPACT ? 1 : rollbackGenerations;
	}
}
