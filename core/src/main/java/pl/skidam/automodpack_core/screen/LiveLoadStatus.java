package pl.skidam.automodpack_core.screen;

/**
 * Whether Hotwire participated in an in-game apply, for the post-update summary screen. {@link Kind#UNAVAILABLE} never
 * mentions Hotwire on screen.
 */
public record LiveLoadStatus(Kind kind, String detail) {
	public enum Kind {
		UNAVAILABLE, LOADED, LOADED_WITH_OTHER_CHANGES, NOT_ACCEPTED, BLOCKED
	}

	public static final LiveLoadStatus UNAVAILABLE = new LiveLoadStatus(Kind.UNAVAILABLE, "");

	public LiveLoadStatus {
		kind = kind == null ? Kind.UNAVAILABLE : kind;
		detail = detail == null ? "" : detail.trim();
	}

	public static LiveLoadStatus loaded() {
		return new LiveLoadStatus(Kind.LOADED, "");
	}

	public static LiveLoadStatus loadedWithOtherChanges() {
		return new LiveLoadStatus(Kind.LOADED_WITH_OTHER_CHANGES, "");
	}

	public static LiveLoadStatus notAccepted() {
		return new LiveLoadStatus(Kind.NOT_ACCEPTED, "");
	}

	public static LiveLoadStatus blocked(String detail) {
		return new LiveLoadStatus(Kind.BLOCKED, detail);
	}
}
