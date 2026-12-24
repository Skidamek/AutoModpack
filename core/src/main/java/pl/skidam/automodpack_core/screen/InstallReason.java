package pl.skidam.automodpack_core.screen;

import java.util.regex.Pattern;

/**
 * The kick text for a player without AutoModpack. The disconnect screen cannot open links, so the address is short
 * enough to type, and the text names everything the player needs to pick the right instance.
 */
public final class InstallReason {
	private static final Pattern SCHEME = Pattern.compile("^https?://(www\\.)?", Pattern.CASE_INSENSITIVE);

	private InstallReason() {}

	/** {@code loader} is null when the server accepts any; a blank {@code link} is left out. */
	public static String of(String message, String minecraft, String loader, String link) {
		StringBuilder text = new StringBuilder(message == null ? "" : message.strip());
		if (!text.isEmpty()) text.append("\n\n");
		text.append("Minecraft ").append(minecraft);
		if (loader != null && !loader.isBlank()) text.append(" with ").append(VersionSwitchNotice.loaderName(loader));
		if (link != null && !link.isBlank()) text.append('\n').append(SCHEME.matcher(link.strip()).replaceFirst(""));
		return text.toString();
	}
}
