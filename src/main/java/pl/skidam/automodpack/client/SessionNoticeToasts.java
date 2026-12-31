package pl.skidam.automodpack.client;

import net.minecraft.network.chat.MutableComponent;

import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.versioned.VersionedToasts;
import pl.skidam.automodpack_core.client.SessionNotices;
import pl.skidam.automodpack_core.screen.ScreenManager;

/** Shows the session's pending notices to the player the moment a screen exists to show them on. */
public final class SessionNoticeToasts {
	private SessionNoticeToasts() {}

	public static void announcePending() {
		for (SessionNotices.Notice notice : SessionNotices.take()) {
			VersionedToasts.add(title(notice), description(notice));
		}
		SessionNotices.PendingPrompt pending = SessionNotices.takePrompt();
		if (pending != null) {
			ScreenManager.show(pending.prompt()).thenAccept(pending.onAnswer());
		}
	}

	private static MutableComponent title(SessionNotices.Notice notice) {
		return notice.translated() ? VersionedText.text(notice.title()) : VersionedText.literal(notice.title());
	}

	private static MutableComponent description(SessionNotices.Notice notice) {
		if (!notice.translated()) return VersionedText.literal(notice.message());
		return VersionedText.text(notice.message(), notice.args().toArray());
	}
}
