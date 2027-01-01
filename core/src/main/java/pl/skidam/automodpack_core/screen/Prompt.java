package pl.skidam.automodpack_core.screen;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A standard dialog as data: every title, paragraph, action and gate that the client renders lives here, so wording
 * and argument binding are covered by core tests instead of the Minecraft adapter.
 *
 * <p>
 * The record is deliberately UI free. Tones and effects name intent; the adapter maps them to Minecraft
 * colours and widgets. {@link #closeAnswer()} is always one of the action answers, never a validating or destructive
 * one, so pressing Esc can only take the safe path.
 * </p>
 */
public record Prompt(
		Kind kind,
		Line title,
		Tone titleTone,
		List<Line> headers,
		List<Paragraph> body,
		List<Paragraph> stack,
		List<Paragraph> fieldHint,
		List<List<Action>> rows,
		Field field,
		Box box,
		boolean holdsLogin,
		int enabledAfterSeconds,
		String closeAnswer,
		Line copyText,
		boolean fullWidth,
		Set<String> parentAnswers,
		ReturnTarget returnTarget) {

	public Prompt {
		Objects.requireNonNull(kind, "kind");
		Objects.requireNonNull(title, "title");
		Objects.requireNonNull(titleTone, "title tone");
		headers = List.copyOf(Objects.requireNonNull(headers, "headers"));
		body = List.copyOf(Objects.requireNonNull(body, "body"));
		stack = List.copyOf(Objects.requireNonNull(stack, "stack"));
		fieldHint = List.copyOf(Objects.requireNonNull(fieldHint, "field hint"));
		rows = Objects.requireNonNull(rows, "rows").stream().map(List::copyOf).toList();
		if (rows.stream().anyMatch(List::isEmpty)) throw new IllegalArgumentException("Prompt action row is empty");
		if (Objects.requireNonNull(closeAnswer, "close answer").isBlank()) {
			throw new IllegalArgumentException("Prompt close answer is blank");
		}
		if (enabledAfterSeconds < 0) throw new IllegalArgumentException("Prompt countdown is negative");
		parentAnswers = Set.copyOf(Objects.requireNonNull(parentAnswers, "parent answers"));
		Objects.requireNonNull(returnTarget, "return target");
		if (field != null && box != null) throw new IllegalArgumentException("A prompt has a field or a box, not both");
		Set<String> answerIds = rows.stream()
				.flatMap(List::stream)
				.filter(action -> action.effect() == Effect.ANSWER)
				.map(Action::answer)
				.collect(Collectors.toSet());
		if (!answerIds.contains(closeAnswer)) {
			throw new IllegalArgumentException("Prompt close answer " + closeAnswer + " is not an answer action");
		}
		for (String parentAnswer : parentAnswers) {
			if (!answerIds.contains(parentAnswer)) {
				throw new IllegalArgumentException("Prompt parent answer " + parentAnswer + " is not an answer action");
			}
		}
	}

	/** What the adapter is showing; a rich screen may specialise on this without reading the prompt text. */
	public enum Kind {
		OFFER, ORIGIN_CHANGE, DETACHED_JOIN, FAILURE, PIN_MISMATCH, VALIDATION, SKIP, CROSS_VERSION, RESTART, TEXT
	}

	/** The adapter maps a tone to a colour; core never depends on the game palette. */
	public enum Tone {
		NORMAL, MUTED, WARNING, DANGER, CRITICAL, SUCCESS
	}

	public enum Effect {
		ANSWER, COPY, OPEN_LOGS, OPEN_URI
	}

	public enum ReturnTarget {
		CURRENT, MULTIPLAYER, LOGIN
	}

	public enum Match {
		FINGERPRINT, PHRASE
	}

	/** A line is plain translated text, a literal, Markdown, or several lines joined without spacing. */
	public sealed interface Line permits Text, Literal, Markdown, Segments {}

	/** A language key with its format arguments; an argument may itself be a {@link Line} that resolves first. */
	public record Text(String key, List<Object> args) implements Line {
		public Text {
			if (Objects.requireNonNull(key, "key").isBlank()) {
				throw new IllegalArgumentException("Prompt text key is blank");
			}
			args = List.copyOf(Objects.requireNonNull(args, "args"));
		}

		public static Text of(String key, Object... args) {
			return new Text(key, List.of(args));
		}
	}

	public record Literal(String value) implements Line {
		public Literal {
			Objects.requireNonNull(value, "value");
		}
	}

	/** Server-written Markdown, such as patch notes; the renderer styles it and wraps it into its own lines. */
	public record Markdown(String source) implements Line {
		public Markdown {
			Objects.requireNonNull(source, "source");
		}
	}

	public record Segments(List<Line> parts) implements Line {
		public Segments {
			parts = List.copyOf(Objects.requireNonNull(parts, "parts"));
			if (parts.isEmpty()) throw new IllegalArgumentException("Prompt segment list is empty");
		}
	}

	/** One body paragraph; {@code newBlock} asks the renderer for a blank line before it. */
	public record Paragraph(Line line, Tone tone, boolean newBlock) {
		public Paragraph {
			Objects.requireNonNull(line, "line");
			Objects.requireNonNull(tone, "tone");
		}

		public static Paragraph block(Line line, Tone tone) {
			return new Paragraph(line, tone, true);
		}

		public static Paragraph line(Line line, Tone tone) {
			return new Paragraph(line, tone, false);
		}
	}

	public record Action(Line label, String answer, Effect effect, String value, boolean bold) {
		public Action {
			Objects.requireNonNull(label, "label");
			Objects.requireNonNull(answer, "answer");
			Objects.requireNonNull(effect, "effect");
			Objects.requireNonNull(value, "value");
		}

		public static Action answer(Line label, String answer) {
			return new Action(label, answer, Effect.ANSWER, "", false);
		}

		public static Action copy(Line label) {
			return new Action(label, "", Effect.COPY, "", false);
		}

		public static Action openLogs(Line label) {
			return new Action(label, "", Effect.OPEN_LOGS, "", false);
		}

		public static Action openUri(Line label, String uri) {
			return new Action(label, "", Effect.OPEN_URI, uri, false);
		}

		public Action withBold() {
			return new Action(label, answer, effect, value, true);
		}
	}

	/** The accepting action, always the last button: the read countdown and the text field guard it. */
	public Action primary() {
		List<Action> last = rows.get(rows.size() - 1);
		return last.get(last.size() - 1);
	}

	/** A text field gate; the adapter checks it before accepting the primary answer. The empty field shows {@code placeholder}. */
	public record Field(Line label, Line placeholder, Line expected, Match match, Text failure) {
		public Field {
			Objects.requireNonNull(label, "label");
			Objects.requireNonNull(placeholder, "placeholder");
			Objects.requireNonNull(expected, "expected");
			Objects.requireNonNull(match, "match");
			Objects.requireNonNull(failure, "failure");
		}
	}

	/** A checkbox over the buttons; while it is ticked, the primary action answers {@code tickedAnswer} instead of its own. */
	public record Box(Text label, String tickedAnswer) {
		public Box {
			Objects.requireNonNull(label, "label");
			Objects.requireNonNull(tickedAnswer, "ticked answer");
		}
	}

	/** Every translated key this prompt renders, including keys embedded as arguments. */
	public List<Text> texts() {
		List<Text> texts = new ArrayList<>();
		collect(title, texts);
		headers.forEach(header -> collect(header, texts));
		Stream.of(body, stack, fieldHint).flatMap(List::stream).forEach(paragraph -> collect(paragraph.line(), texts));
		rows.stream().flatMap(List::stream).forEach(action -> collect(action.label(), texts));
		if (copyText != null) collect(copyText, texts);
		if (box != null) collect(box.label(), texts);
		if (field != null) {
			collect(field.label(), texts);
			collect(field.placeholder(), texts);
			collect(field.expected(), texts);
			collect(field.failure(), texts);
		}
		return List.copyOf(texts);
	}

	private static void collect(Line line, List<Text> texts) {
		if (line instanceof Text text) {
			texts.add(text);
			for (Object arg : text.args()) {
				if (arg instanceof Line nested) collect(nested, texts);
			}
			return;
		}
		if (line instanceof Segments segments) {
			for (Line part : segments.parts()) collect(part, texts);
		}
	}
}
