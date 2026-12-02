package pl.skidam.automodpack.client.ui.screen;

import java.util.List;

import pl.skidam.automodpack_core.update.ClientStorage;

/** Owns durable client preference changes requested by screens. */
final class ClientPreferences {
	private ClientPreferences() {}

	static void setMusicEnabled(boolean enabled) {
		ClientStorage.current().clientConfig().commit(current -> current.withPlayMusic(enabled));
	}

	static void setPinnedModIds(List<String> pinnedModIds) {
		ClientStorage.current().clientConfig().commit(current -> current.withPinnedModIds(pinnedModIds));
	}

	static boolean autoPruneStorage() {
		var current = ClientStorage.current().clientConfig().current();
		return current == null || current.autoPruneStorage;
	}

	static int autoPruneDays() {
		var current = ClientStorage.current().clientConfig().current();
		return current == null ? 30 : Math.max(0, current.autoPruneDays);
	}

	static void setAutoPruneStorage(boolean enabled) {
		ClientStorage.current().clientConfig().commit(current -> current.withAutoPruneStorage(enabled));
	}
}
