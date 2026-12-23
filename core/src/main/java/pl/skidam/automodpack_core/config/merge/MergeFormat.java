package pl.skidam.automodpack_core.config.merge;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import pl.skidam.cstedit.DocPath;
import pl.skidam.cstedit.Document;
import pl.skidam.cstedit.ParseResult;
import pl.skidam.cstedit.Value;
import pl.skidam.iniedit.IniEdit;
import pl.skidam.jsonedit.JsonDocument;
import pl.skidam.jsonedit.JsonEdit;
import pl.skidam.tomledit.TomlDocument;
import pl.skidam.tomledit.TomlEdit;

/**
 * How a merged config file is read. A JSON or TOML extension is binding: line files accept most broken TOML, so reading
 * one as lines would write settings its mod cannot parse. For any other name the content decides.
 */
public enum MergeFormat {
	/** JSON, JSONC, and JSON5. */
	JSON,
	/** TOML. */
	TOML,
	/** One {@code key=value} or {@code key:value} per line, such as INI, properties, and Minecraft's options.txt. */
	LINES;

	/** The contents of one config path, parsed in the format that fits all of them. */
	public record Opened(MergeFormat format, List<Document> documents) {}

	/**
	 * Parses every version of the config at {@code path} in the format its extension names. Without such an extension it
	 * is the first format that reads them all, trying {@code first} (may be null), then the one the extension suggests,
	 * then the rest from the strictest to the loosest.
	 *
	 * @throws IOException if no format reads them all, naming the problem in the likeliest format
	 */
	public static Opened open(String path, MergeFormat first, List<byte[]> contents) throws IOException {
		for (byte[] content : contents) {
			ParseResult<JsonDocument> json = JsonEdit.parse(content);
			if (json.isOk() && !(json.document().get(DocPath.root()) instanceof Value.Obj)) {
				throw new IOException(
						"only a file of named settings can be merged, and this one is a bare JSON list or value");
			}
		}
		MergeFormat suggested = suggestedBy(path);
		Set<MergeFormat> order = new LinkedHashSet<>();
		if (suggested == JSON || suggested == TOML) {
			order.add(suggested);
		} else {
			if (first != null) order.add(first);
			if (suggested != null) order.add(suggested);
			order.addAll(List.of(values()));
		}
		IOException problem = null;
		for (MergeFormat format : order) {
			try {
				return new Opened(format, format.parse(contents));
			} catch (IOException e) {
				if (problem == null) problem = e;
			}
		}
		if (first == null && suggested == null) {
			throw new IOException("it reads as neither JSON, TOML, nor one key=value setting per line");
		}
		throw problem;
	}

	private static MergeFormat suggestedBy(String path) {
		String name = path.toLowerCase(Locale.ROOT);
		return switch (name.substring(Math.max(0, name.lastIndexOf('.')))) {
			case ".json", ".jsonc", ".json5" -> JSON;
			case ".toml" -> TOML;
			case ".properties", ".ini", ".cfg", ".txt" -> LINES;
			default -> null;
		};
	}

	private List<Document> parse(List<byte[]> contents) throws IOException {
		if (this == LINES && !contents.isEmpty()) {
			// A partial file can be too short to show its separator, so all versions share one
			char likely = require(IniEdit.parse(contents.get(0))).separator();
			try {
				return parseLines(contents, likely);
			} catch (IOException e) {
				try {
					return parseLines(contents, likely == '=' ? ':' : '=');
				} catch (IOException ignored) {
					throw e;
				}
			}
		}
		List<Document> documents = new ArrayList<>();
		for (byte[] content : contents) {
			documents.add(this == JSON ? require(JsonEdit.parse(content)) : require(TomlEdit.parse(content)));
		}
		return documents;
	}

	private static List<Document> parseLines(List<byte[]> contents, char separator) throws IOException {
		List<Document> documents = new ArrayList<>();
		for (byte[] content : contents) {
			documents.add(require(IniEdit.parse(content, separator)));
		}
		return documents;
	}

	private static <D extends Document> D require(ParseResult<D> parsed) throws IOException {
		if (!parsed.isOk()) throw new IOException("line " + parsed.error().line() + ": " + parsed.error().message());
		return parsed.document();
	}

	/** Reads one value from its source text, or returns null when it is not valid in this format. */
	Value read(String source) {
		return switch (this) {
			case JSON -> {
				ParseResult<JsonDocument> parsed = JsonEdit.parse(source);
				yield parsed.isOk() ? parsed.document().get(DocPath.root()) : null;
			}
			case TOML -> {
				ParseResult<TomlDocument> parsed = TomlEdit.parse("v = " + source + "\n");
				yield parsed.isOk() ? parsed.document().tree().get("v") : null;
			}
			case LINES -> meaning(Value.str(source));
		};
	}

	/** Returns the value a document's own {@code value} stands for: line files spell lists as JSON text. */
	Value meaning(Value value) {
		if (this == LINES && value instanceof Value.Str text && text.value().startsWith("[")
				&& JSON.read(text.value()) instanceof Value.Arr list) {
			return list;
		}
		return value;
	}

	/** The format of the items inside this format's lists. */
	MergeFormat items() {
		return this == LINES ? JSON : this;
	}

	/** Returns the source text of every item in {@code list}, the source text of a list. */
	List<String> itemSources(String list) {
		boolean toml = this == TOML;
		Document holder = toml ? TomlEdit.parse("v = " + list + "\n").document() : JsonEdit.parse(list).document();
		DocPath at = toml ? DocPath.of("v") : DocPath.root();
		List<String> sources = new ArrayList<>();
		while (holder.has(at.appended(sources.size()))) sources.add(holder.source(at.appended(sources.size())));
		return sources;
	}
}
