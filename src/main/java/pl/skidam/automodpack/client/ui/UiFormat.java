package pl.skidam.automodpack.client.ui;

import java.text.DateFormat;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.List;
import java.util.Locale;

import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack_core.text.L10n;
import pl.skidam.automodpack_core.utils.ByteFormat;
import pl.skidam.automodpack_core.utils.PluralCategory;

public final class UiFormat {
	private static final DateTimeFormatter HISTORY_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)
			.withZone(ZoneId.systemDefault());

	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
			.withZone(ZoneId.systemDefault());

	private UiFormat() {}

	public static String formatSize(long bytes) {
		return ByteFormat.formatSize(bytes);
	}

	/** Translates the CLDR plural category of the count, {@code keyBase.one/few/many/other}, falling back to {@code keyBase.other}; the count is the first format argument. */
	public static MutableComponent plural(long count, String keyBase, Object... extraArgs) {
		Object[] args = new Object[extraArgs.length + 1];
		args[0] = count;
		System.arraycopy(extraArgs, 0, args, 1, extraArgs.length);
		return VersionedText.text(pluralKey(count, keyBase), args);
	}

	/** Adds "3 mods" to {@code parts}, unless there are none. */
	public static void addCount(List<String> parts, int count, String keyBase) {
		if (count > 0) parts.add(plural(count, keyBase).getString());
	}

	/** The key for {@code count}, for a sentence that does not say the number itself. */
	public static String pluralKey(long count, String keyBase) {
		String key = keyBase + "." + PluralCategory.select(VersionedText.languageCode(), count).keySuffix();
		return L10n.has(VersionedText.languageCode(), key) ? key : keyBase + ".other";
	}

	public static String formatInstant(Instant instant) {
		return HISTORY_TIME.format(instant);
	}

	public static String formatTime(Instant instant) {
		return TIME.format(instant);
	}

	public static String formatDayTime(Instant instant) {
		return formatDay(instant) + " " + formatTime(instant);
	}

	/** Today, yesterday, or the date the way the game's language writes it. */
	public static String formatDay(Instant instant) {
		LocalDate day = LocalDate.ofInstant(instant, ZoneId.systemDefault());
		LocalDate today = LocalDate.now();
		if (day.equals(today)) return VersionedText.str("automodpack.day.today");
		if (day.equals(today.minusDays(1))) return VersionedText.str("automodpack.day.yesterday");
		return DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(dateLocale()).format(day);
	}

	/** Java has no dates for some game languages, such as Pirate Speak; those get English ones. */
	private static Locale dateLocale() {
		Locale locale = Locale.forLanguageTag(VersionedText.languageCode().replace('_', '-'));
		for (Locale known : DateFormat.getAvailableLocales()) {
			if (known.equals(locale)) return locale;
		}
		return Locale.ENGLISH;
	}

	/** The last path segment, for labels that sit beside a path tooltip. */
	public static String leafName(String path) {
		int separator = path.lastIndexOf('/');
		return separator < 0 ? path : path.substring(separator + 1);
	}
}
