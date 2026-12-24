package pl.skidam.automodpack_core.client;

import java.util.function.Consumer;

import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.screen.FailureRequest;
import pl.skidam.automodpack_core.screen.ScreenManager;

/**
 * The player-facing half of a join: exactly one callback of every prompt is the answer, and the flow owns what each
 * answer means. The Minecraft adapter implements this over screens; the self-check decorator keeps the early ladder
 * silent and only speaks once repair or an update becomes real work.
 */
public interface JoinPrompts {

	default boolean hasScreen() {
		return ScreenManager.hasScreen();
	}

	default void modpackOffer(String origin, Runnable syncModpack, Runnable joinWithout, Runnable cancel) {
		ScreenManager.modpackOffer(origin, syncModpack, joinWithout, cancel);
	}

	default void originChange(
			String modpackName,
			String approvedOrigins,
			String newOrigin,
			Runnable allowed,
			Runnable refused) {
		ScreenManager.originChange(modpackName, approvedOrigins, newOrigin, allowed, refused);
	}

	default void detachedJoin(String modpackName, boolean headMatchesActive, Runnable continueJoin, Runnable syncNow) {
		ScreenManager.detachedJoin(modpackName, headMatchesActive, continueJoin, syncNow);
	}

	void repairSelection(
			GenerationJsons.HeadDocumentFields fields,
			SelectionIntent savedSelection,
			Consumer<SelectionIntent> selectionAction,
			Runnable cancelAction);

	default void waiting(Runnable onCancel) {
		ScreenManager.waiting(onCancel);
	}

	default void failure(FailureRequest request) {
		ScreenManager.failure(request);
	}

	void multiplayer();

	void disconnect();

	/** Suppresses failure screens until a prompt or a disconnect proves the self-check found real work to do. */
	default JoinPrompts silentUntilWork() {
		JoinPrompts delegate = this;
		return new JoinPrompts() {
			private volatile boolean realWork;

			private void work() {
				realWork = true;
			}

			@Override
			public boolean hasScreen() {
				return delegate.hasScreen();
			}

			@Override
			public void modpackOffer(String origin, Runnable syncModpack, Runnable joinWithout, Runnable cancel) {
				work();
				delegate.modpackOffer(origin, syncModpack, joinWithout, cancel);
			}

			@Override
			public void originChange(
					String modpackName,
					String approvedOrigins,
					String newOrigin,
					Runnable allowed,
					Runnable refused) {
				work();
				delegate.originChange(modpackName, approvedOrigins, newOrigin, allowed, refused);
			}

			@Override
			public void detachedJoin(
					String modpackName,
					boolean headMatchesActive,
					Runnable continueJoin,
					Runnable syncNow) {
				work();
				delegate.detachedJoin(modpackName, headMatchesActive, continueJoin, syncNow);
			}

			@Override
			public void repairSelection(
					GenerationJsons.HeadDocumentFields fields,
					SelectionIntent savedSelection,
					Consumer<SelectionIntent> selectionAction,
					Runnable cancelAction) {
				work();
				delegate.repairSelection(fields, savedSelection, selectionAction, cancelAction);
			}

			@Override
			public void waiting(Runnable onCancel) {
				work();
				delegate.waiting(onCancel);
			}

			@Override
			public void failure(FailureRequest request) {
				if (realWork) delegate.failure(request);
			}

			@Override
			public void multiplayer() {
				work();
				delegate.multiplayer();
			}

			@Override
			public void disconnect() {
				work();
				delegate.disconnect();
			}
		};
	}
}
