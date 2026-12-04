package pl.skidam.automodpack_core.screen;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import pl.skidam.automodpack_core.client.SourceAvailability;
import pl.skidam.automodpack_core.modpack.group.SelectionIntent;

/**
 * The actions and live polls a review-backed screen may drive, bundled so the screen seam never names the update
 * engine. Every member is backed by the review flow that built the payload; polls answer the screen's questions in
 * screen vocabulary (is the review open, is it closed, is the source lookup still running) rather than in engine
 * states.
 */
public record ReviewConsent(Consumer<Boolean> setFirstInstallLocalModCleanup, Consumer<Boolean> setLocalModCleanup, BooleanSupplier localModArchive, Runnable startConfirmedUpdate,
		Consumer<SelectionIntent> reselectAndPreview, Consumer<Boolean> setLaunchWritesUnverified, Runnable cancelConfirmation, Runnable cancelFromPlayer, BooleanSupplier reviewActive,
		BooleanSupplier reviewClosed, Supplier<SourceAvailability> sourceAvailability) {}
