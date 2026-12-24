package pl.skidam.automodpack_core.screen;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A standard dialog as data: every title, paragraph, action and gate that the client renders lives here, so wording
 * and argument binding are covered by core tests instead of the Minecraft adapter.
 *
 * <p>
 * The record is deliberately UI free. Tones, roles and effects name intent; the adapter maps them to Minecraft
 * colours and widgets. {@link #closeAnswer()} is always one of the action answers, never a validating or destructive
 * one, so pressing Esc can only take the safe path.
 * </p>
 */
public record Prompt(
		Kind kind,
		Line title,
		Tone titleTone,
		List<Header> headers,
		List<Paragraph> body,
		List<Paragraph> stack,
		List<Paragraph> fieldHint,
		List<ActionRow> rows,
		Field field,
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
		rows = List.copyOf(Objects.requireNonNull(rows, "rows"));
		if (Objects.requireNonNull(closeAnswer, "close answer").isBlank()) {
			throw new IllegalArgumentException("Prompt close answer is blank");
		}
		if (enabledAfterSeconds < 0) throw new IllegalArgumentException("Prompt countdown is negative");
		parentAnswers = Set.copyOf(Objects.requireNonNull(parentAnswers, "parent answers"));
		Objects.requireNonNull(returnTarget, "return target");
		Set<String> answerIds = new HashSet<>();
		for (ActionRow row : rows) {
			for (Action action : row.actions()) {
				if (action.effect() == Effect.ANSWER) answerIds.add(action.answer());
			}
		}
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

	public enum Role {
		PRIMARY, SECONDARY, OPTIONAL
	}

	public enum RowKind {
		FOOTER, AUXILIARY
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

	public record Header(Line line, Tone tone, boolean bold) {
		public Header {
			Objects.requireNonNull(line, "line");
			Objects.requireNonNull(tone, "tone");
		}
	}

	public record Action(Line label, Role role, String answer, Effect effect, String value, boolean bold) {
		public Action {
			Objects.requireNonNull(label, "label");
			Objects.requireNonNull(role, "role");
			Objects.requireNonNull(effect, "effect");
			if (answer == null) answer = "";
			if (value == null) value = "";
		}

		public static Action answer(Line label, Role role, String answer) {
			return new Action(label, role, answer, Effect.ANSWER, "", false);
		}

		public static Action copy(Line label) {
			return new Action(label, Role.OPTIONAL, "", Effect.COPY, "", false);
		}

		public static Action openLogs(Line label) {
			return new Action(label, Role.OPTIONAL, "", Effect.OPEN_LOGS, "", false);
		}

		public static Action openUri(Line label, String uri) {
			return new Action(label, Role.OPTIONAL, "", Effect.OPEN_URI, Objects.requireNonNull(uri, "uri"), false);
		}

		public Action withBold() {
			return new Action(label, role, answer, effect, value, true);
		}
	}

	public record ActionRow(RowKind kind, List<Action> actions) {
		public ActionRow {
			Objects.requireNonNull(kind, "kind");
			actions = List.copyOf(Objects.requireNonNull(actions, "actions"));
			if (actions.isEmpty()) throw new IllegalArgumentException("Prompt action row is empty");
		}

		public static ActionRow footer(Action... actions) {
			return new ActionRow(RowKind.FOOTER, List.of(actions));
		}

		public static ActionRow auxiliary(Action... actions) {
			return new ActionRow(RowKind.AUXILIARY, List.of(actions));
		}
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

	/** Every translated key this prompt renders, including keys embedded as arguments. */
	public List<Text> texts() {
		List<Text> texts = new ArrayList<>();
		collect(title, texts);
		for (Header header : headers) collect(header.line(), texts);
		for (Paragraph paragraph : body) collect(paragraph.line(), texts);
		for (Paragraph paragraph : stack) collect(paragraph.line(), texts);
		for (Paragraph paragraph : fieldHint) collect(paragraph.line(), texts);
		for (ActionRow row : rows) {
			for (Action action : row.actions()) collect(action.label(), texts);
		}
		if (copyText != null) collect(copyText, texts);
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
