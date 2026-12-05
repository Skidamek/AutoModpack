package pl.skidam.automodpack.client.ui.screen;

import java.io.IOException;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;

import pl.skidam.automodpack.client.audio.AudioManager;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.client.ModpackSync;
import pl.skidam.automodpack_core.client.WaitingMusic;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * One screen's waiting-track playback, start to stop: the refresh runs off the player thread, the generation token
 * cancels a superseded refresh, and the route lives exactly as long as the play that opened it. The screen names the
 * action and renders {@link MusicState}; it holds no async state of its own.
 */
final class WaitingMusicPlayer {
	private static final Logger LOGGER = LogManager.getLogger(WaitingMusicPlayer.class);

	private final ClientStorage storage;
	private WaitingMusicListen listen;
	private int generation;
	private boolean busy;
	private boolean fetching;
	private boolean refreshFailed;

	WaitingMusicPlayer(ClientStorage storage) {
		this.storage = storage;
	}

	record MusicState(boolean playing, boolean busy, boolean fetching, boolean refreshFailed) {}

	MusicState state() {
		return new MusicState(AudioManager.isMusicPlaying(), busy, fetching, refreshFailed);
	}

	/** Opens the pack's route and plays what it advertises; a press while one is already starting does nothing. */
	void play(InstalledPacks.Pack pack) {
		if (busy) return;
		release();
		busy = true;
		fetching = true;
		int started = ++generation;
		ScreenManager.background(() -> {
			WaitingMusicListen opened = openWaitingMusic(pack);
			Minecraft.getInstance().execute(() -> {
				if (started != generation) {
					opened.close();
					return;
				}
				listen = opened;
				refreshFailed = opened instanceof WaitingMusicListen.NotYetStored;
				if (opened instanceof WaitingMusicListen.Refreshed refreshed) WaitingMusic.start(refreshed.transport(), storage, refreshed.sha1());
				else WaitingMusic.bundled(storage, ((WaitingMusicListen.NotYetStored) opened).sha1());
				AudioManager.playMusic();
				busy = false;
				fetching = false;
			});
		});
	}

	/** The preview's stop: playback ends and stays a preview, so the remembered preference is untouched. */
	void stop() {
		release();
	}

	/** Leaving the screen releases the route and the audio without touching the remembered preference. */
	void close() {
		release();
	}

	private void release() {
		generation++;
		AudioManager.stopMusic();
		WaitingMusic.endRun();
		if (listen != null) {
			listen.close();
			listen = null;
		}
		busy = false;
		fetching = false;
		refreshFailed = false;
	}

	private WaitingMusicListen openWaitingMusic(InstalledPacks.Pack pack) {
		ModpackSync.Fetched fetched;
		try {
			ModpackSync sync = new ModpackSync(storage, LoaderServices.modpackLoader());
			ModpackSync.Route.Stored route = sync.storedRoute(pack.modpackId(), false).orElseThrow(() -> new IOException("Saved modpack connection is unavailable"));
			fetched = sync.fetch(route);
		} catch (Exception e) {
			LOGGER.warn("Could not refresh waiting music from the server; playing the stored track or the bundled track", e);
			return new WaitingMusicListen.NotYetStored(pack.record().waitingMusicSha1());
		}
		PackTransport transport = fetched.transport();
		if (transport == null) {
			fetched.close();
			LOGGER.warn("The connection to {} answered without a transfer route; playing the stored track or the bundled track", pack.modpackId());
			return new WaitingMusicListen.NotYetStored(pack.record().waitingMusicSha1());
		}
		return new WaitingMusicListen.Refreshed(fetched, transport, fetched.fields().waitingMusicSha1);
	}

	sealed interface WaitingMusicListen extends AutoCloseable {
		@Override
		void close();

		record Refreshed(ModpackSync.Fetched fetched, PackTransport transport, String sha1) implements WaitingMusicListen {
			@Override
			public void close() {
				fetched.close();
			}
		}

		record NotYetStored(String sha1) implements WaitingMusicListen {
			@Override
			public void close() {}
		}
	}
}
