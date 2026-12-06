package pl.skidam.automodpack_core.modpack.group;

import java.util.List;

/** Raised when a selection cannot resolve; the partial view still renders so the player can fix it. */
public class SelectionResolutionException extends IllegalArgumentException {
	private final List<String> errors;
	private final ResolvedSelection resolution;

	SelectionResolutionException(List<String> errors) {
		this(errors, null);
	}

	SelectionResolutionException(List<String> errors, ResolvedSelection resolution) {
		super(String.join("; ", errors));
		this.errors = List.copyOf(errors);
		this.resolution = resolution;
	}

	public List<String> errors() {
		return errors;
	}

	/** The partial selection that failed to settle, as far as it resolved. */
	public GroupSelection selection() {
		return resolution;
	}

	ResolvedSelection resolution() {
		return resolution;
	}
}
