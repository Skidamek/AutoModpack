package pl.skidam.automodpack_core.update;

import java.util.List;
import java.util.Objects;

import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.update.UpdatePlan.NestedCopy;

/** What the active pointer will name: the generation, the selection it was committed under, its generated bundle, and how its detachment moves. */
public record ActivePointer(PackDocument document, SelectionIntent applied, NestedCopy bundle, Detachment detachment) {
	/** KEEP: the pack stays detached only if the pointer already names it detached. DETACHED: an explicit detach (decline, rollback, restore). ATTACHED: an explicit sync. */
	public enum Detachment {
		KEEP, DETACHED, ATTACHED
	}

	public ActivePointer {
		Objects.requireNonNull(document, "installed document");
		Objects.requireNonNull(detachment, "detachment");
	}

	/** applied is null only for the pre-split shape, whose selection readers take from the selection store. */
	public ActivePointer(PackDocument document, SelectionIntent applied) {
		this(document, applied, null, Detachment.KEEP);
	}

	/** A committed generation with the at most one generated bundle its plan produced. */
	public static ActivePointer committed(
			PackDocument document,
			SelectionIntent applied,
			List<NestedCopy> generatedCopies,
			Detachment detachment) {
		if (generatedCopies.size() > 1) {
			throw new IllegalArgumentException("A generation holds at most one generated bundle");
		}
		return new ActivePointer(
				document, Objects.requireNonNull(applied, "applied selection"),
				generatedCopies.isEmpty() ? null : generatedCopies.get(0), detachment);
	}
}
