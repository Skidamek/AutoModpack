package pl.skidam.automodpack.client;

import java.util.Optional;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import pl.skidam.automodpack.client.ui.*;
import pl.skidam.automodpack.client.ui.screen.*;
import pl.skidam.automodpack.client.ui.versioned.VersionedText;
import pl.skidam.automodpack.client.ui.versioned.VersionedToasts;
import pl.skidam.automodpack_core.client.Changelogs;
import pl.skidam.automodpack_core.client.ModpackUpdater;
import pl.skidam.automodpack_core.client.SessionUpdateState;
import pl.skidam.automodpack_core.client.UpdateType;
import pl.skidam.automodpack_core.config.GenerationJsons;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;
import pl.skidam.automodpack_core.protocol.CertificatePinMismatchException;
import pl.skidam.automodpack_core.screen.DownloadView;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.HistoryViewRequest;
import pl.skidam.automodpack_core.screen.PreviewPayload;
import pl.skidam.automodpack_core.screen.ReviewPayload;
import pl.skidam.automodpack_core.screen.ScreenService;
import pl.skidam.automodpack_core.utils.Throwables;

public class ScreenImpl implements ScreenService {
	private static final Logger LOGGER = LogManager.getLogger(ScreenImpl.class);
	private static Screen interactiveParent;
	// A Preparing/Download screen owns the player's attention from the moment one is asked for until a real screen shows again; the loading transition delays that swap, so this flag and not the live screen says when a flow is transient.
	private static boolean transientAttention;
	private static final AtomicLong WAIT_GENERATION = new AtomicLong();
	private static volatile boolean waitSuccessorCommitted;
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
	public void download(DownloadView download, String modpackName) {
		download(download, modpackName, null);
	}

	@Override
	public void download(DownloadView download, String modpackName, Runnable onCancel) {
		long token = beginWait();
		executeOnClient(() -> {
			if (!waitIsCurrent(token)) return;
			showDownload(download, modpackName, onCancel);
		});
	}

	@Override
	public void changelog(Changelogs changelogs) {
		commitSuccessor();
		executeOnClient(() -> setScreen(new ChangelogScreen(returnTarget(flowParent()), changelogs)));
	}

	@Override
	public void restart(UpdateType updateType, Changelogs changelogs) {
		commitSuccessor();
		executeOnClient(() -> setScreen(MessageScreen.restart(updateType, changelogs)));
	}

	@Override
	public void completeWithoutRestart() {
		commitSuccessor();
		executeOnClient(ScreenImpl::multiplayer);
	}

	@Override
	public void welcome(ReviewPayload payload) {
		commitSuccessor();
		executeOnClient(() -> setScreen(new PackConfirmScreen(payload)));
	}

	@Override
	public boolean preview(PreviewPayload payload) {
		commitSuccessor();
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
		commitSuccessor();
		executeOnClient(() -> setScreen(new ContentHistoryScreen(returnTarget(flowParent()), request)));
	}

	@Override
	public void failure(FailureRequest request) {
		commitSuccessor();
		executeOnClient(() -> {
			Screen parent = switch (request.returnDestination()) {
				case CURRENT_SCREEN -> returnTarget(flowParent());
				case MULTIPLAYER -> multiplayerScreen();
			};
			CertificatePinMismatchException mismatch = Throwables.findCause(request.cause(), CertificatePinMismatchException.class);
			if (mismatch != null) {
				setScreen(MessageScreen.pinMismatch(parent, mismatch.getOrigin(), mismatch.getExpectedFingerprint(), mismatch.getPresentedFingerprint()));
				return;
			}
			setScreen(MessageScreen.error(parent, request));
		});
	}

	@Override
	public void validation(String fingerprint, String origin, Runnable validated, Runnable canceled) {
		commitSuccessor();
		executeOnClient(() -> setScreen(new FingerprintVerificationScreen(multiplayerScreen(), fingerprint, origin, validated, canceled)));
	}

	@Override
	public void originChange(String modpackName, String approvedOrigins, String newOrigin, Runnable allowed, Runnable refused) {
		commitSuccessor();
		executeOnClient(() -> setScreen(MessageScreen.originChange(modpackName, approvedOrigins, newOrigin, allowed, refused)));
	}

	@Override
	public void detachedJoin(String modpackName, boolean headMatchesActive, Runnable continueJoin, Runnable syncNow) {
		commitSuccessor();
		executeOnClient(() -> setScreen(MessageScreen.detachedJoin(getScreen(), modpackName, headMatchesActive, continueJoin, syncNow)));
	}

	@Override
	public void modpackOffer(Runnable syncModpack, Runnable joinWithout, Runnable cancel) {
		commitSuccessor();
		executeOnClient(() -> setScreen(MessageScreen.offer(getScreen(), syncModpack, joinWithout, cancel)));
	}

	@Override
	public void waiting() {
		waiting(null);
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
		long token = beginWait();
		executeOnClient(() -> {
			if (!waitIsCurrent(token)) return;
			setScreen(new DownloadScreen(null, "", () -> {
				if (onCancel != null) onCancel.run();
				restoreIfWaiting();
			}));
		});
	}

	@Override
	public void restore() {
		if (successorCommitted()) return;
		supersedeWait();
		executeOnClient(ScreenImpl::restoreIfWaiting);
	}

	@Override
	public void discardReturnTarget() {
		executeOnClient(() -> interactiveParent = null);
	}

	@Override
	public boolean hasScreen() {
		return getScreen() != null;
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

	private static long beginWait() {
		waitSuccessorCommitted = false;
		return WAIT_GENERATION.incrementAndGet();
	}

	private static boolean waitIsCurrent(long token) {
		return WAIT_GENERATION.get() == token;
	}

	private static void supersedeWait() {
		WAIT_GENERATION.incrementAndGet();
	}

	private static void commitSuccessor() {
		supersedeWait();
		waitSuccessorCommitted = true;
	}

	private static boolean successorCommitted() {
		return waitSuccessorCommitted;
	}

	private static Screen getScreen() {
		/*? if >=26.2 {*/
		return Minecraft.getInstance().gui.screen();
		/*?} else {*/
		/*return Minecraft.getInstance().screen;
		*//*?}*/
	}

	public static void setScreen(Screen screen) {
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

	private static boolean isTransient(Screen screen) {
		return screen instanceof DownloadScreen;
	}

	private static Screen multiplayerScreen() {
		return new JoinMultiplayerScreen(new TitleScreen());
	}

	/** Leaves a wait/download episode for the remembered parent; no-op when a successor already replaced it. */
	private static void restoreIfWaiting() {
		if (successorCommitted()) return;
		supersedeWait();
		if (!transientAttention && !isTransient(getScreen())) return;
		if (interactiveParent != null && !isReturnTarget(interactiveParent)) LOGGER.error("Refused to restore unrestorable screen {}", interactiveParent.getClass().getSimpleName());
		setScreen(returnTarget(interactiveParent));
	}
}
