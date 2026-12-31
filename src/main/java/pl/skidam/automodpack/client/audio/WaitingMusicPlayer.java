package pl.skidam.automodpack.client.audio;

import java.util.Locale;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.minecraft.client.Minecraft;

import pl.skidam.automodpack.client.ui.versioned.VersionedScreen;
import pl.skidam.automodpack_core.client.InstalledPacks;
import pl.skidam.automodpack_core.client.ModpackSync;
import pl.skidam.automodpack_core.client.WaitingMusic;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.protocol.PackTransport;
import pl.skidam.automodpack_core.update.ClientStorage;

/**
 * One screen's waiting-track playback, start to stop: the refresh runs off the player thread, the generation token
 * cancels a superseded refresh, and the route lives exactly as long as the play that opened it. The screen names the
 * action and renders {@link MusicState}; it holds no async state of its own.
 */
public final class WaitingMusicPlayer {
	private static final Logger LOGGER = LogManager.getLogger(WaitingMusicPlayer.class);

	private final Supplier<ClientStorage> storage;
	private WaitingMusicListen listen;
	private int generation;
	private boolean busy;
	private boolean fetching;
	private boolean refreshFailed;

	public WaitingMusicPlayer(Supplier<ClientStorage> storage) {
		this.storage = storage;
	}

	public record MusicState(boolean playing, boolean busy, boolean fetching, boolean refreshFailed) {}

	public MusicState state() {
		return new MusicState(AudioManager.isMusicPlaying(), busy, fetching, refreshFailed);
	}

	/** Opens the pack's route and plays what it advertises; a press while one is already starting does nothing. */
	public void play(InstalledPacks.Pack pack) {
		if (busy) return;
		stop();
		busy = true;
		fetching = true;
		int started = ++generation;
		VersionedScreen.backgroundTask(() -> {
			try {
				ClientStorage opened = storage.get();
				WaitingMusicListen listen = openWaitingMusic(opened, pack);
				Minecraft.getInstance().execute(() -> startOnClient(started, listen, opened));
			} catch (Throwable failure) {
				LOGGER.warn("Could not start waiting music; the screen keeps its state", failure);
				Minecraft.getInstance().execute(() -> {
					if (started != generation) return;
					busy = false;
					fetching = false;
					refreshFailed = true;
				});
			}
		});
	}

	/** Takes the opened route on the client thread; a failure still clears the busy state instead of freezing the button. */
	private void startOnClient(int started, WaitingMusicListen listen, ClientStorage opened) {
		try {
			if (started != generation) {
				closeOffThread(listen);
				return;
			}
			this.listen = listen;
			refreshFailed = listen instanceof WaitingMusicListen.NotYetStored;
			if (listen instanceof WaitingMusicListen.Refreshed refreshed) {
				WaitingMusic.start(refreshed.transport(), opened, refreshed.sha1(), refreshed.sha512());
			} else {
				WaitingMusic.bundled(opened, ((WaitingMusicListen.NotYetStored) listen).sha1());
			}
			AudioManager.playMusic();
		} catch (Throwable failure) {
			LOGGER.warn("Could not start waiting music; the screen keeps its state", failure);
			if (this.listen == listen) this.listen = null;
			closeOffThread(listen);
			refreshFailed = true;
		} finally {
			if (started == generation) {
				busy = false;
				fetching = false;
			}
		}
	}

	/** Ends the audio and its route, also when the screen is left; it was a preview, so the remembered preference stays. */
	public void stop() {
		generation++;
		AudioManager.stopMusic();
		WaitingMusic.endRun();
		WaitingMusicListen released = listen;
		listen = null;
		closeOffThread(released);
		busy = false;
		fetching = false;
		refreshFailed = false;
	}

	/** Closing a route can touch the network, so it never runs on the Minecraft render thread. */
	private static void closeOffThread(WaitingMusicListen listen) {
		if (listen == null) return;
		VersionedScreen.backgroundTask(listen::close);
	}

	private WaitingMusicListen openWaitingMusic(ClientStorage storage, InstalledPacks.Pack pack) {
		ModpackSync.Fetched fetched;
		try {
			ModpackSync sync = new ModpackSync(storage, LoaderServices.modpackLoader());
			fetched = sync.fetchStored(pack.modpackId(), false);
		} catch (Exception e) {
			LOGGER.warn(
					"Could not refresh waiting music from the server; playing the stored track or the bundled track",
					e);
			return new WaitingMusicListen.NotYetStored(pack.record().waitingMusicSha1());
		}
		PackTransport transport = fetched.transport();
		if (transport == null) {
			fetched.close();
			LOGGER.warn(
					"The connection to {} answered without a transfer route; playing the stored track or the bundled track",
					pack.modpackId());
			return new WaitingMusicListen.NotYetStored(pack.record().waitingMusicSha1());
		}
		String musicSha1 = fetched.fields().waitingMusicSha1;
		String musicSha512 = fetched.fields().sha512 == null || musicSha1 == null ? null
				: fetched.fields().sha512.get(musicSha1.trim().toLowerCase(Locale.ROOT));
		return new WaitingMusicListen.Refreshed(fetched, transport, musicSha1, musicSha512);
	}

	sealed interface WaitingMusicListen extends AutoCloseable {
		@Override
		void close();

		record Refreshed(ModpackSync.Fetched fetched, PackTransport transport, String sha1, String sha512)
				implements WaitingMusicListen {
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
