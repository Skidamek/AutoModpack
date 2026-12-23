package pl.skidam.automodpack.client;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
/*? if >=1.20.2 {*/
import net.minecraft.client.gui.screens.multiplayer.ServerReconfigScreen;
/*?}*/
import pl.skidam.automodpack.client.ui.LoadingTransition;
import pl.skidam.automodpack.client.ui.screen.ChangelogScreen;
import pl.skidam.automodpack.client.ui.screen.ContentHistoryScreen;
import pl.skidam.automodpack.client.ui.screen.DownloadScreen;
import pl.skidam.automodpack.client.ui.screen.GroupSelectionScreen;
import pl.skidam.automodpack.client.ui.screen.LoginGate;
import pl.skidam.automodpack.client.ui.screen.ManualDownloadScreen;
import pl.skidam.automodpack.client.ui.screen.MessageScreen;
import pl.skidam.automodpack.client.ui.screen.PackConfirmScreen;
import pl.skidam.automodpack.client.ui.screen.UpdatePreviewScreen;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.versioned.VersionedToasts;
import pl.skidam.automodpack_core.screen.Changelogs;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.client.SessionUpdateState;
import pl.skidam.automodpack_core.screen.UpdateType;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.LiveLoadStatus;
import pl.skidam.automodpack_core.screen.ManualDownloadView;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.screen.TransientAttention;

public class ScreenImpl implements ScreenService {
	private static final Logger LOGGER = LogManager.getLogger(ScreenImpl.class);
	private static final long WORLD_POLL_MILLIS = 50;
	private static Screen interactiveParent;
	private static Screen connectingScreen;
	// A Preparing/Download screen owns the player's attention from the moment one is asked for until a real screen shows again; the loading transition delays that swap, so this flag and not the live screen says when a flow is transient.
	private static boolean transientAttention;
	private static final TransientAttention ATTENTION = new TransientAttention();
	private static final LoadingTransition LOADING_TRANSITION = new LoadingTransition(ScreenImpl::executeOnClient);

	private static void executeOnClient(Runnable task) {
		Minecraft.getInstance().execute(task);
	}

	/** Quiet reminder that this session installed content the running game has not loaded; never replaces a screen. */
	public static void updatePendingRestartToast() {
		if (!SessionUpdateState.hasAppliedContentNotLoaded()) return;
		executeOnClient(() -> VersionedToasts.add(VersionedText.text("automodpack.restart.toast.title"), VersionedText.text("automodpack.restart.toast.description")));
	}

	@Override
	public void download(DownloadView download, String modpackName, Runnable onCancel) {
		long token = ATTENTION.beginEpisode();
		executeOnClient(() -> {
			if (!ATTENTION.isCurrent(token)) return;
			showDownload(download, modpackName, onCancel);
		});
	}

	@Override
	public void manualDownload(ManualDownloadView session, String modpackName, Runnable onCancel) {
		ATTENTION.commitSuccessor();
		executeOnClient(() -> setScreen(new ManualDownloadScreen(returnTarget(flowParent()), session, modpackName, onCancel)));
	}

	@Override
	public void changelog(Changelogs changelogs) {
		ATTENTION.commitSuccessor();
		executeOnClient(() -> setScreen(new ChangelogScreen(returnTarget(flowParent()), changelogs)));
	}

	@Override
	public void restart(UpdateType updateType, Changelogs changelogs) {
		restart(updateType, changelogs, LiveLoadStatus.UNAVAILABLE, null);
	}

	@Override
	public void restart(
			UpdateType updateType,
			Changelogs changelogs,
			LiveLoadStatus liveLoad,
			Runnable onContinue) {
		ATTENTION.commitSuccessor();
		executeOnClient(() -> setScreen(new MessageScreen.Restart(
				Prompts.restart(updateType, changelogs, liveLoad, onContinue != null), changelogs, onContinue)));
	}

	@Override
	public void completeWithoutRestart() {
		ATTENTION.commitSuccessor();
		executeOnClient(ScreenImpl::multiplayer);
	}

	@Override
	public void welcome(ReviewPayload payload) {
		ATTENTION.commitSuccessor();
		executeOnClient(() -> setScreen(new PackConfirmScreen(payload)));
	}

	@Override
	public boolean preview(PreviewPayload payload) {
		ATTENTION.commitSuccessor();
		executeOnClient(() -> {
			Screen parent = returnTarget(flowParent());
			if (payload.requiresUnverifiedGate()) {
				setScreen(new PackConfirmScreen(parent, payload));
				return;
			}
			setScreen(new UpdatePreviewScreen(parent, payload));
		});
		return true;
	}

	@Override
	public void history(HistoryViewRequest request) {
		ATTENTION.commitSuccessor();
		executeOnClient(() -> setScreen(new ContentHistoryScreen(returnTarget(flowParent()), request)));
	}

	@Override
	public CompletableFuture<String> show(Prompt prompt) {
		Objects.requireNonNull(prompt, "prompt");
		ATTENTION.commitSuccessor();
		CompletableFuture<String> answered = new CompletableFuture<>();
		if (Minecraft.getInstance().level != null) closeWithTheWorld(answered, prompt.closeAnswer());
		executeOnClient(() -> {
			// Its world closed first: the close answer already went out, and nobody waits for this prompt.
			if (answered.isDone()) return;
			Screen rawCurrent = getScreen();
			Screen parent = switch (prompt.returnTarget()) {
				case MULTIPLAYER -> multiplayerScreen();
				case LOGIN -> rawCurrent;
				case CURRENT -> returnTarget(flowParent());
			};
			Consumer<String> onAnswer = value -> {
				if (prompt.parentAnswers().contains(value)) setScreen(parent);
				answered.complete(value);
			};
			setScreen(MessageScreen.forPrompt(prompt, onAnswer));
		});
		return answered;
	}

	/**
	 * Leaving a world takes its prompt off the display unanswered, so whoever waits for it gets the close answer.
	 * Minecraft may drop the answering task too as it leaves, so it is queued again until one has run.
	 */
	private static void closeWithTheWorld(CompletableFuture<String> answered, String closeAnswer) {
		CompletableFuture.delayedExecutor(WORLD_POLL_MILLIS, TimeUnit.MILLISECONDS).execute(() -> {
			if (answered.isDone()) return;
			if (Minecraft.getInstance().level == null) executeOnClient(() -> answered.complete(closeAnswer));
			closeWithTheWorld(answered, closeAnswer);
		});
	}

	@Override
	public void clientThread(Runnable task) {
		executeOnClient(task);
	}

	@Override
	public Future<?> background(Runnable task) {
		return ModpackUpdater.executor().submit(task);
	}

	@Override
	public void waiting(Runnable onCancel) {
		long token = ATTENTION.beginEpisode();
		executeOnClient(() -> {
			if (!ATTENTION.isCurrent(token)) return;
			setScreen(new DownloadScreen(null, "", () -> {
				if (onCancel != null) onCancel.run();
				restoreIfWaiting();
			}));
		});
	}

	@Override
	public void restore() {
		if (ATTENTION.successorCommitted()) return;
		ATTENTION.supersede();
		executeOnClient(ScreenImpl::restoreIfWaiting);
	}

	@Override
	public void discardReturnTarget() {
		executeOnClient(() -> {
			interactiveParent = null;
			connectingScreen = null;
		});
	}

	/**
	 * Gives the display back to Minecraft's connecting screen once AutoModpack has answered and the server decides.
	 * Only that screen ticks a joining connection, so a kick that lands under one of ours would never be shown.
	 */
	public static void resumeConnecting() {
		executeOnClient(() -> {
			Screen connecting = connectingScreen;
			connectingScreen = null;
			if (connecting == null) return;
			LOADING_TRANSITION.complete(() -> {
				if (isTransient(getScreen()) || getScreen() instanceof LoginGate) setScreenNow(connecting);
			});
		});
	}

	@Override
	public Optional<String> getScreenKind() {
		Screen screen = getScreen();
		return Optional.ofNullable(screen).map(current -> current.getClass().getSimpleName());
	}

	public static Screen currentScreen() {
		return getScreen();
	}

	public static void multiplayer() {
		executeOnClient(() -> setScreen(multiplayerScreen()));
	}

	public static void repairSelection(GenerationJsons.HeadDocumentFields fields, SelectionIntent savedSelection, Consumer<SelectionIntent> selectionAction, Runnable cancelAction) {
		executeOnClient(() -> {
			GroupManifest manifest = PackDocument.fromFields(fields).manifest();
			setScreen(GroupSelectionScreen.repair(multiplayerScreen(), manifest, savedSelection, selectionAction, cancelAction));
		});
	}

	public static Screen getScreen() {
		/*? if >=26.2 {*/
		return Minecraft.getInstance().gui.screen();
		/*?} else {*/
		/*return Minecraft.getInstance().screen;
		*//*?}*/
	}

	public static void setScreen(Screen screen) {
		if (ticksJoiningConnection(getScreen())) connectingScreen = getScreen();
		// A live login screen must be replaced instantly, without the transition: the vanilla join proceeds under our screens.
		if (getScreen() instanceof ConnectScreen) {
			LOADING_TRANSITION.cancel();
			setScreenNow(screen);
			return;
		}
		if (isTransient(screen)) {
			beginTransientAttention();
			LOADING_TRANSITION.begin(() -> setScreenNow(screen));
			return;
		}
		LOADING_TRANSITION.complete(() -> setScreenNow(screen));
	}

	private static void setScreenNow(Screen screen) {
		if (isTransient(screen)) {
			beginTransientAttention();
		} else {
			interactiveParent = null;
			transientAttention = false;
		}
		/*? if >=26.2 {*/
		Minecraft.getInstance().gui.setScreen(screen);
		/*?} else {*/
		/*Minecraft.getInstance().setScreen(screen);
		*//*?}*/
	}

	/** Starts a transient episode: the busy screen owns the display and a restorable hub under it is remembered as the place to return to. */
	private static void beginTransientAttention() {
		if (!transientAttention) {
			Screen current = getScreen();
			interactiveParent = isReturnTarget(current) ? current : null;
		}
		transientAttention = true;
	}

	/** Where a flow that borrowed the display returns to: the remembered screen during a transient episode, else the screen that is up. */
	private static Screen flowParent() {
		return transientAttention ? interactiveParent : getScreen();
	}

	/** A captured screen may be shown again only if it can still honor its buttons. Login gates, the connecting screen, and wait overlays cannot. */
	private static boolean isReturnTarget(Screen screen) {
		return screen != null && !(screen instanceof ConnectScreen) && !(screen instanceof LoginGate) && !isTransient(screen);
	}

	/** Succession door: unrestorable screens land on the multiplayer hub. */
	private static Screen returnTarget(Screen parent) {
		return isReturnTarget(parent) ? parent : multiplayerScreen();
	}

	private static void showDownload(DownloadView download, String modpackName, Runnable onCancel) {
		Runnable cancel = () -> {
			if (onCancel != null) onCancel.run();
			restoreIfWaiting();
		};
		if (getScreen() instanceof DownloadScreen waiting) {
			waiting.attach(download, modpackName, cancel);
			return;
		}
		setScreen(new DownloadScreen(download, modpackName, cancel));
	}

	private static boolean ticksJoiningConnection(Screen screen) {
		/*? if >=1.20.2 {*/
		if (screen instanceof ServerReconfigScreen) return true;
		/*?}*/
		return screen instanceof ConnectScreen;
	}

	private static boolean isTransient(Screen screen) {
		return screen instanceof DownloadScreen;
	}

	private static Screen multiplayerScreen() {
		return new JoinMultiplayerScreen(new TitleScreen());
	}

	/** Leaves a wait/download episode for the remembered parent; no-op when a successor already replaced it. */
	private static void restoreIfWaiting() {
		if (ATTENTION.successorCommitted()) return;
		ATTENTION.supersede();
		if (!transientAttention && !isTransient(getScreen())) return;
		if (interactiveParent != null && !isReturnTarget(interactiveParent)) LOGGER.error("Refused to restore unrestorable screen {}", interactiveParent.getClass().getSimpleName());
		setScreen(returnTarget(interactiveParent));
	}
}
