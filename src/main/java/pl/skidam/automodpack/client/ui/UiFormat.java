package pl.skidam.automodpack.client.ui;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.text.L10n;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.PluralCategory;

public final class UiFormat {
	private static final DateTimeFormatter HISTORY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
			.withZone(ZoneId.systemDefault());

	private UiFormat() {}

	public static String formatSize(long bytes) {
		return ByteFormat.formatSize(bytes);
	}

	/** Translates the CLDR plural category of the count, {@code keyBase.one/few/many/other}, falling back to {@code keyBase.other}; the count is the first format argument. */
	public static MutableComponent plural(long count, String keyBase, Object... extraArgs) {
		String key = keyBase + "." + PluralCategory.select(activeLanguage(), count).keySuffix();
		if (!L10n.has(activeLanguage(), key)) key = keyBase + ".other";
		Object[] args = new Object[extraArgs.length + 1];
		args[0] = count;
		System.arraycopy(extraArgs, 0, args, 1, extraArgs.length);
		return VersionedText.text(key, args);
	}

	private static String activeLanguage() {
		return Minecraft.getInstance().options.languageCode;
	}

	public static String formatInstant(Instant instant) {
		return HISTORY_TIME.format(instant);
	}

	/** The last path segment, for labels that sit beside a path tooltip. */
	public static String leafName(String path) {
		int separator = path.lastIndexOf('/');
		return separator < 0 ? path : path.substring(separator + 1);
	}
}
