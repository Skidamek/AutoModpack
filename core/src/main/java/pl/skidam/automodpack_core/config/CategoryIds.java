package pl.skidam.automodpack_core.config;

import java.util.Locale;
import java.util.Set;

import pl.skidam.automodpack_core.utils.OsPaths;

/**
 * Category IDs for documents that were written while categories were named, not identified: a slug of the player-facing
 * name, unique within the document and legal as a group ID.
 */
final class CategoryIds {
	/** Matches the category display-name cap and the group ID cap in {@code GroupManifestValidator}. */
	private static final int MAX_LENGTH = 64;

	private CategoryIds() {}

	static String slugify(String rawName, Set<String> usedIds) {
		String lower = rawName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-").replaceAll("^[-_]+|[-_]+$", "");
		String base = lower.isEmpty() ? "category" : lower;
		if (!Character.isLetterOrDigit(base.charAt(0))) base = "c-" + base;
		if (OsPaths.isReservedWindowsDeviceName(base)) base = "c-" + base;
		if (base.length() > MAX_LENGTH) base = base.substring(0, MAX_LENGTH);
		String candidate = base;
		for (int suffix = 2; usedIds.contains(candidate) || OsPaths.isReservedWindowsDeviceName(candidate); suffix++) {
			String tag = "-" + suffix;
			int maxBase = Math.max(1, MAX_LENGTH - tag.length());
			candidate = (base.length() > maxBase ? base.substring(0, maxBase) : base) + tag;
		}
		usedIds.add(candidate);
		return candidate;
	}
}
