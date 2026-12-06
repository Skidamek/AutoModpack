package pl.skidam.automodpack_core.modpack.host;

import java.util.List;

/** Where one host command's output goes: plain text, a tone, and optional hover or click-to-copy metadata. */
public interface ReplySink {
	enum Tone {
		GREEN, YELLOW, RED, WHITE, GRAY, PLAIN
	}

	/** One renderable piece of a message; {@code copyValue} makes the text click-to-copy when the sink supports it. */
	record Segment(String text, Tone tone, String hover, String copyValue) {
		public Segment {
			if (text == null) throw new IllegalArgumentException("Reply segment text is required");
			if (tone == null) throw new IllegalArgumentException("Reply segment tone is required");
		}

		public static Segment text(String text, Tone tone) {
			return new Segment(text, tone, null, null);
		}

		public static Segment hover(String text, Tone tone, String hover) {
			return new Segment(text, tone, hover, null);
		}

		public static Segment copyable(String text, Tone tone, String copyValue) {
			return new Segment(text, tone, null, copyValue);
		}
	}

	void send(List<Segment> message, boolean broadcast);

	default void line(String text, Tone tone, boolean broadcast) {
		send(List.of(Segment.text(text, tone)), broadcast);
	}
}
