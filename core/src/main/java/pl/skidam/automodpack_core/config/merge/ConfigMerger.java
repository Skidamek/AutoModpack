package pl.skidam.automodpack_core.config.merge;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.tomledit.ConfigPath;
import pl.skidam.tomledit.Document;
import pl.skidam.tomledit.ParseResult;
import pl.skidam.tomledit.TomlEdit;
import pl.skidam.tomledit.TomlValue;

/**
 * Pure, deterministic 3-way partial-config merger and reverter for {@link MergeFormat}.
 *
 * <p>
 * Every format shares one state machine:
 * <ul>
 * <li>Editable keys/list items ({@code editable = true}) apply as defaults; if the player changes or removes a value
 * AutoModpack applied, their edit wins and never snaps back.</li>
 * <li>Enforced keys/list items ({@code editable = false}) are ensured on every sync while leaving every untouched key
 * in the player's file intact.</li>
 * <li>Reverting (or removing a key from the server's merge file) restores the player's pre-pack value for untouched
 * keys and removes only list entries AutoModpack injected.</li>
 * </ul>
 */
public final class ConfigMerger {
	private ConfigMerger() {}

	/** One contributing merge file layer and whether its keys are player-overridable. */
	public record Layer(byte[] patchBytes, boolean editable) {
		public Layer {
			Objects.requireNonNull(patchBytes, "patchBytes");
		}
	}

	/** Result of applying merge layers to a live config file. */
	public record ApplyResult(boolean changed, byte[] mergedBytes, MergeReceipt nextReceipt) {}

	/** Result of reverting all AutoModpack-managed keys from a live config file. */
	public record RevertResult(boolean changed, byte[] revertedBytes, boolean deleteFile) {}

	public static ApplyResult apply(
			MergeFormat format,
			byte[] liveBytes,
			List<Layer> layers,
			MergeReceipt previousReceipt) throws IOException {
		Objects.requireNonNull(format, "format");
		Objects.requireNonNull(layers, "layers");
		boolean fileExisted = liveBytes != null;
		MergeReceipt prior = previousReceipt == null ? new MergeReceipt() : previousReceipt.copy();
		if (prior.scalars == null) prior.scalars = new LinkedHashMap<>();
		if (prior.lists == null) prior.lists = new LinkedHashMap<>();

		FormatDoc doc = openDoc(format, liveBytes);
		MergedTarget target = composeTarget(doc, layers);

		MergeReceipt next = new MergeReceipt();
		next.createdFile = previousReceipt != null ? prior.createdFile : !fileExisted;
		boolean mutated = false;

		// 1. Revert scalar keys that were previously managed by this pack but are no longer in the target.
		for (var entry : prior.scalars.entrySet()) {
			String key = entry.getKey();
			if (target.scalars.containsKey(key)) continue;
			if (revertScalar(doc, key, entry.getValue())) mutated = true;
		}

		// 2. Revert list keys that were previously managed by this pack but are no longer in the target.
		for (var entry : prior.lists.entrySet()) {
			String key = entry.getKey();
			if (target.lists.containsKey(key)) continue;
			if (revertList(doc, key, entry.getValue())) mutated = true;
		}

		// 3. Apply target scalar keys.
		for (var entry : target.scalars.entrySet()) {
			String key = entry.getKey();
			ScalarTarget desired = entry.getValue();
			MergeReceipt.ScalarEntry prev = prior.scalars.get(key);
			String live = doc.getScalar(key);
			boolean livePresent = live != null;

			if (prev == null) {
				// First time this pack manages this key.
				boolean hadPrev = livePresent;
				String prevVal = live;
				if (!livePresent || !Objects.equals(live, desired.value)) {
					doc.setScalar(key, desired.value);
					mutated = true;
				}
				next.scalars.put(key, new MergeReceipt.ScalarEntry(hadPrev, prevVal, desired.value, false));
			} else if (!desired.editable) {
				// Enforced: always converge to server's value while keeping the player's original pre-pack value.
				if (!Objects.equals(live, desired.value)) {
					doc.setScalar(key, desired.value);
					mutated = true;
				}
				next.scalars
						.put(key, new MergeReceipt.ScalarEntry(prev.hadPrevious, prev.previous, desired.value, false));
			} else {
				// Editable: player edits win.
				boolean overridden = prev.userOverridden || !Objects.equals(live, prev.applied);
				if (overridden) {
					next.scalars.put(
							key, new MergeReceipt.ScalarEntry(prev.hadPrevious, prev.previous, prev.applied, true));
				} else {
					if (!Objects.equals(live, desired.value)) {
						doc.setScalar(key, desired.value);
						mutated = true;
					}
					next.scalars.put(
							key, new MergeReceipt.ScalarEntry(prev.hadPrevious, prev.previous, desired.value, false));
				}
			}
		}

		// 4. Apply target list keys.
		for (var entry : target.lists.entrySet()) {
			String key = entry.getKey();
			ListTarget desired = entry.getValue();
			MergeReceipt.ListEntry prev = prior.lists.get(key);
			List<String> liveList = doc.getList(key);
			boolean hadPrev = prev != null ? prev.hadPrevious : liveList != null;
			List<String> working = liveList == null ? new ArrayList<>() : new ArrayList<>(liveList);

			Set<String> prevApplied = prev == null || prev.applied == null ? Set.of() : prev.applied;
			Set<String> prevRemoved = prev == null || prev.userRemoved == null ? Set.of() : prev.userRemoved;

			Set<String> nextApplied = new LinkedHashSet<>();
			Set<String> nextRemoved = new LinkedHashSet<>();

			// Remove items we previously injected that the server no longer requests.
			for (String item : prevApplied) {
				if (!desired.contains(item)) {
					working.remove(item);
				}
			}

			// Detect items we previously injected that the player removed while the server still wants them.
			for (String item : prevApplied) {
				if (!desired.contains(item)) continue;
				boolean editableItem = desired.isEditable(item);
				if (editableItem && !working.contains(item)) {
					nextRemoved.add(item);
				}
			}
			// Carry forward still-relevant user removals for editable items.
			for (String item : prevRemoved) {
				if (desired.contains(item) && desired.isEditable(item)) {
					nextRemoved.add(item);
				}
			}

			// Ensure each desired item is present unless the player removed an editable item.
			List<String> toPrepend = new ArrayList<>();
			for (var itemEntry : desired.before.entrySet()) {
				String item = itemEntry.getKey();
				boolean editableItem = itemEntry.getValue();
				if (editableItem && nextRemoved.contains(item)) continue;
				if (!working.contains(item)) {
					toPrepend.add(item);
					nextApplied.add(item);
				} else if (prevApplied.contains(item)) {
					nextApplied.add(item);
				}
			}
			if (!toPrepend.isEmpty()) {
				working.addAll(0, toPrepend);
			}
			for (var itemEntry : desired.after.entrySet()) {
				String item = itemEntry.getKey();
				boolean editableItem = itemEntry.getValue();
				if (editableItem && nextRemoved.contains(item)) continue;
				if (!working.contains(item)) {
					working.add(item);
					nextApplied.add(item);
				} else if (prevApplied.contains(item)) {
					nextApplied.add(item);
				}
			}

			if (liveList == null || !working.equals(liveList)) {
				doc.setList(key, working);
				mutated = true;
			}
			if (!nextApplied.isEmpty() || !nextRemoved.isEmpty()) {
				next.lists.put(key, new MergeReceipt.ListEntry(hadPrev, nextApplied, nextRemoved));
			}
		}

		if (!mutated && fileExisted) {
			return new ApplyResult(false, liveBytes, next);
		}
		byte[] output = doc.serialize();
		boolean changed = !fileExisted || !Arrays.equals(liveBytes, output);
		return new ApplyResult(changed, output, next);
	}

	public static RevertResult revert(MergeFormat format, byte[] liveBytes, MergeReceipt previousReceipt)
			throws IOException {
		Objects.requireNonNull(format, "format");
		if (liveBytes == null || previousReceipt == null || previousReceipt.isEmpty()) {
			return new RevertResult(false, liveBytes, false);
		}
		FormatDoc doc = openDoc(format, liveBytes);
		boolean mutated = false;
		if (previousReceipt.scalars != null) {
			for (var entry : previousReceipt.scalars.entrySet()) {
				if (revertScalar(doc, entry.getKey(), entry.getValue())) mutated = true;
			}
		}
		if (previousReceipt.lists != null) {
			for (var entry : previousReceipt.lists.entrySet()) {
				if (revertList(doc, entry.getKey(), entry.getValue())) mutated = true;
			}
		}
		if (previousReceipt.createdFile && doc.isEmpty()) {
			return new RevertResult(true, null, true);
		}
		if (!mutated) {
			return new RevertResult(false, liveBytes, false);
		}
		byte[] output = doc.serialize();
		boolean changed = !Arrays.equals(liveBytes, output);
		return new RevertResult(changed, output, false);
	}

	private static boolean revertScalar(FormatDoc doc, String key, MergeReceipt.ScalarEntry prev) {
		if (prev == null || prev.userOverridden) return false;
		String live = doc.getScalar(key);
		if (!Objects.equals(live, prev.applied)) return false;
		if (prev.hadPrevious && prev.previous != null) {
			if (Objects.equals(live, prev.previous)) return false;
			doc.setScalar(key, prev.previous);
		} else {
			doc.removeKey(key);
		}
		return true;
	}

	private static boolean revertList(FormatDoc doc, String key, MergeReceipt.ListEntry prev) {
		if (prev == null || prev.applied == null || prev.applied.isEmpty()) return false;
		List<String> live = doc.getList(key);
		if (live == null) return false;
		List<String> updated = new ArrayList<>(live);
		boolean removedAny = false;
		for (String item : prev.applied) {
			if (updated.remove(item)) removedAny = true;
		}
		if (!removedAny) return false;
		if (updated.isEmpty() && !prev.hadPrevious) {
			doc.removeKey(key);
		} else {
			doc.setList(key, updated);
		}
		return true;
	}

	private record ScalarTarget(String value, boolean editable) {}

	private static final class ListTarget {
		/** Items to prepend before existing player entries -> editable (false if any layer enforces). */
		final Map<String, Boolean> before = new LinkedHashMap<>();
		/** Items to append after existing player entries -> editable (false if any layer enforces). */
		final Map<String, Boolean> after = new LinkedHashMap<>();

		boolean contains(String item) {
			return before.containsKey(item) || after.containsKey(item);
		}

		boolean isEditable(String item) {
			boolean editable = true;
			if (before.containsKey(item)) editable = before.get(item);
			if (after.containsKey(item)) editable = editable && after.get(item);
			return editable;
		}
	}

	private record ParsedSplice(List<String> before, List<String> after) {}

	private static final class MergedTarget {
		final Map<String, ScalarTarget> scalars = new LinkedHashMap<>();
		final Map<String, ListTarget> lists = new LinkedHashMap<>();
	}

	private static MergedTarget composeTarget(FormatDoc doc, List<Layer> layers) throws IOException {
		MergedTarget target = new MergedTarget();
		for (Layer layer : layers) {
			ParsedPatch parsed = doc.parsePatch(layer.patchBytes());
			for (var entry : parsed.scalars.entrySet()) {
				// Full replacement supersedes any earlier splice on the same key.
				target.lists.remove(entry.getKey());
				ScalarTarget existing = target.scalars.get(entry.getKey());
				boolean editable = existing == null ? layer.editable() : (existing.editable() && layer.editable());
				target.scalars.put(entry.getKey(), new ScalarTarget(entry.getValue(), editable));
			}
			for (var entry : parsed.lists.entrySet()) {
				String key = entry.getKey();
				ParsedSplice splice = entry.getValue();
				ScalarTarget priorReplace = target.scalars.get(key);
				if (priorReplace != null) {
					// Splicing onto an earlier full-list replacement composes into one replaced list.
					List<String> base = doc.parseListValue(priorReplace.value);
					if (base != null) {
						List<String> combined = new ArrayList<>();
						for (String item : splice.before()) {
							if (!base.contains(item) && !combined.contains(item)) combined.add(item);
						}
						combined.addAll(base);
						for (String item : splice.after()) {
							if (!combined.contains(item)) combined.add(item);
						}
						boolean editable = priorReplace.editable() && layer.editable();
						target.scalars.put(key, new ScalarTarget(doc.formatListValue(combined), editable));
						continue;
					}
				}
				ListTarget list = target.lists.computeIfAbsent(key, k -> new ListTarget());
				for (String item : splice.before()) {
					Boolean existing = list.before.get(item);
					list.before.put(item, existing == null ? layer.editable() : (existing && layer.editable()));
				}
				for (String item : splice.after()) {
					Boolean existing = list.after.get(item);
					list.after.put(item, existing == null ? layer.editable() : (existing && layer.editable()));
				}
			}
		}
		return target;
	}

	private static final class ParsedPatch {
		final Map<String, String> scalars = new LinkedHashMap<>();
		final Map<String, ParsedSplice> lists = new LinkedHashMap<>();
	}

	private static ParsedSplice splitOnSpread(List<String> items, String spreadToken) {
		int idx = items.indexOf(spreadToken);
		if (idx < 0) return null;
		List<String> before = new ArrayList<>();
		List<String> after = new ArrayList<>();
		for (int i = 0; i < items.size(); i++) {
			String item = items.get(i);
			if (spreadToken.equals(item)) continue;
			if (i < idx) before.add(item);
			else after.add(item);
		}
		return new ParsedSplice(before, after);
	}

	private interface FormatDoc {
		ParsedPatch parsePatch(byte[] patchBytes) throws IOException;

		String getScalar(String key);

		void setScalar(String key, String value);

		List<String> getList(String key);

		void setList(String key, List<String> values);

		default List<String> parseListValue(String encodedScalar) {
			return null;
		}

		default String formatListValue(List<String> items) {
			throw new UnsupportedOperationException();
		}

		void removeKey(String key);

		boolean isEmpty();

		byte[] serialize();
	}

	private static FormatDoc openDoc(MergeFormat format, byte[] liveBytes) throws IOException {
		return switch (format) {
			case OPTIONS_TXT -> new LineKeyValueDoc(liveBytes, ':', true);
			case PROPERTIES -> new LineKeyValueDoc(liveBytes, '=', false);
			case JSON -> new JsonDoc(liveBytes);
			case TOML -> new TomlDoc(liveBytes);
		};
	}

	// --- Key-value line format (options.txt ':' and *.properties '=') ---

	private static final class LineKeyValueDoc implements FormatDoc {
		private final char separator;
		private final boolean jsonLists;
		private final String lineEnding;
		private final boolean trailingNewline;
		private final List<Line> lines = new ArrayList<>();

		private static final class Line {
			String key;
			String value;
			String raw;
			boolean deleted;

			Line(String key, String value, String raw) {
				this.key = key;
				this.value = value;
				this.raw = raw;
			}
		}

		LineKeyValueDoc(byte[] liveBytes, char separator, boolean jsonLists) {
			this.separator = separator;
			this.jsonLists = jsonLists;
			if (liveBytes == null || liveBytes.length == 0) {
				this.lineEnding = "\n";
				this.trailingNewline = true;
				return;
			}
			String text = new String(liveBytes, StandardCharsets.UTF_8);
			this.lineEnding = text.contains("\r\n") ? "\r\n" : "\n";
			this.trailingNewline = text.endsWith("\n");
			parseIntoLines(text, this.lines, separator);
		}

		private static void parseIntoLines(String text, List<Line> out, char separator) {
			int start = 0;
			int len = text.length();
			while (start < len) {
				int nl = text.indexOf('\n', start);
				int end = nl < 0 ? len : nl;
				int contentEnd = end > start && text.charAt(end - 1) == '\r' ? end - 1 : end;
				String raw = text.substring(start, contentEnd);
				String trimmed = raw.trim();
				if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
					out.add(new Line(null, null, raw));
				} else {
					int sepIdx = raw.indexOf(separator);
					if (sepIdx <= 0) {
						out.add(new Line(null, null, raw));
					} else {
						String key = raw.substring(0, sepIdx).trim();
						String value = raw.substring(sepIdx + 1);
						out.add(new Line(key, value, raw));
					}
				}
				start = nl < 0 ? len : nl + 1;
			}
		}

		@Override
		public ParsedPatch parsePatch(byte[] patchBytes) {
			ParsedPatch patch = new ParsedPatch();
			String text = new String(patchBytes, StandardCharsets.UTF_8);
			List<Line> patchLines = new ArrayList<>();
			parseIntoLines(text, patchLines, separator);
			for (Line line : patchLines) {
				if (line.key == null) continue;
				List<String> list = jsonLists ? tryParseJsonStringList(line.value) : null;
				ParsedSplice splice = list == null ? null : splitOnSpread(list, "...");
				if (splice != null) {
					patch.lists.put(line.key, splice);
				} else {
					patch.scalars.put(line.key, list == null ? line.value : formatListValue(list));
				}
			}
			return patch;
		}

		@Override
		public List<String> parseListValue(String encodedScalar) {
			return jsonLists ? tryParseJsonStringList(encodedScalar) : null;
		}

		@Override
		public String formatListValue(List<String> items) {
			JsonArray array = new JsonArray();
			for (String v : items) array.add(v);
			return ConfigTools.COMPACT.toJson(array);
		}

		private Line findLine(String key) {
			for (int i = lines.size() - 1; i >= 0; i--) {
				Line line = lines.get(i);
				if (!line.deleted && key.equals(line.key)) return line;
			}
			return null;
		}

		@Override
		public String getScalar(String key) {
			Line line = findLine(key);
			return line == null ? null : line.value;
		}

		@Override
		public void setScalar(String key, String value) {
			Line line = findLine(key);
			String rendered = key + separator + value;
			if (line != null) {
				line.value = value;
				line.raw = rendered;
			} else {
				lines.add(new Line(key, value, rendered));
			}
		}

		@Override
		public List<String> getList(String key) {
			if (!jsonLists) return null;
			Line line = findLine(key);
			if (line == null) return null;
			return tryParseJsonStringList(line.value);
		}

		@Override
		public void setList(String key, List<String> values) {
			JsonArray array = new JsonArray();
			for (String v : values) array.add(v);
			setScalar(key, ConfigTools.COMPACT.toJson(array));
		}

		@Override
		public void removeKey(String key) {
			for (Line line : lines) {
				if (!line.deleted && key.equals(line.key)) {
					line.deleted = true;
				}
			}
		}

		@Override
		public boolean isEmpty() {
			for (Line line : lines) {
				if (!line.deleted && !line.raw.trim().isEmpty()) return false;
			}
			return true;
		}

		@Override
		public byte[] serialize() {
			StringBuilder sb = new StringBuilder();
			boolean first = true;
			for (Line line : lines) {
				if (line.deleted) continue;
				if (!first) sb.append(lineEnding);
				sb.append(line.raw);
				first = false;
			}
			if (!first && trailingNewline) sb.append(lineEnding);
			return sb.toString().getBytes(StandardCharsets.UTF_8);
		}

		private static List<String> tryParseJsonStringList(String rawValue) {
			if (rawValue == null) return null;
			String trimmed = rawValue.trim();
			if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) return null;
			try {
				JsonElement parsed = JsonParser.parseString(trimmed);
				if (!parsed.isJsonArray()) return null;
				JsonArray arr = parsed.getAsJsonArray();
				List<String> items = new ArrayList<>(arr.size());
				for (JsonElement elem : arr) {
					if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) return null;
					items.add(elem.getAsString());
				}
				return items;
			} catch (JsonParseException e) {
				return null;
			}
		}
	}

	// --- JSON format (*.json) ---

	private static final class JsonDoc implements FormatDoc {
		private final JsonObject root;

		JsonDoc(byte[] liveBytes) throws IOException {
			if (liveBytes == null || liveBytes.length == 0) {
				this.root = new JsonObject();
				return;
			}
			String text = new String(liveBytes, StandardCharsets.UTF_8).trim();
			if (text.isEmpty()) {
				this.root = new JsonObject();
				return;
			}
			try {
				JsonElement parsed = JsonParser.parseString(text);
				if (!parsed.isJsonObject()) {
					throw new IOException("Expected a JSON object for merge target");
				}
				this.root = parsed.getAsJsonObject();
			} catch (JsonParseException e) {
				throw new IOException("Malformed JSON in merge target", e);
			}
		}

		@Override
		public ParsedPatch parsePatch(byte[] patchBytes) throws IOException {
			String text = new String(patchBytes, StandardCharsets.UTF_8).trim();
			if (text.isEmpty()) return new ParsedPatch();
			JsonElement parsed;
			try {
				parsed = JsonParser.parseString(text);
			} catch (JsonParseException e) {
				throw new IOException("Malformed JSON in merge patch", e);
			}
			if (!parsed.isJsonObject()) {
				throw new IOException("Expected a JSON object in merge patch");
			}
			ParsedPatch patch = new ParsedPatch();
			collect("", parsed.getAsJsonObject(), patch);
			return patch;
		}

		private static void collect(String prefix, JsonObject obj, ParsedPatch out) {
			for (var entry : obj.entrySet()) {
				String pointer = appendPointer(prefix, entry.getKey());
				JsonElement val = entry.getValue();
				if (val.isJsonObject()) {
					collect(pointer, val.getAsJsonObject(), out);
				} else if (val.isJsonArray() && isPrimitiveArray(val.getAsJsonArray())) {
					List<String> items = new ArrayList<>();
					for (JsonElement elem : val.getAsJsonArray()) {
						items.add(ConfigTools.COMPACT.toJson(elem));
					}
					ParsedSplice splice = splitOnSpread(items, "\"...\"");
					if (splice != null) {
						out.lists.put(pointer, splice);
					} else {
						out.scalars.put(pointer, ConfigTools.COMPACT.toJson(val));
					}
				} else {
					out.scalars.put(pointer, ConfigTools.COMPACT.toJson(val));
				}
			}
		}

		private static boolean isPrimitiveArray(JsonArray arr) {
			for (JsonElement elem : arr) {
				if (!elem.isJsonPrimitive()) return false;
			}
			return true;
		}

		private JsonElement readAt(String pointer) {
			List<String> segs = splitPointer(pointer);
			JsonObject cur = root;
			for (int i = 0; i < segs.size() - 1; i++) {
				JsonElement next = cur.get(segs.get(i));
				if (next == null || !next.isJsonObject()) return null;
				cur = next.getAsJsonObject();
			}
			return cur.get(segs.get(segs.size() - 1));
		}

		private void writeAt(String pointer, JsonElement value) {
			List<String> segs = splitPointer(pointer);
			JsonObject cur = root;
			for (int i = 0; i < segs.size() - 1; i++) {
				String seg = segs.get(i);
				JsonElement next = cur.get(seg);
				if (next == null || !next.isJsonObject()) {
					JsonObject created = new JsonObject();
					cur.add(seg, created);
					cur = created;
				} else {
					cur = next.getAsJsonObject();
				}
			}
			cur.add(segs.get(segs.size() - 1), value);
		}

		@Override
		public String getScalar(String key) {
			JsonElement elem = readAt(key);
			return elem == null ? null : ConfigTools.COMPACT.toJson(elem);
		}

		@Override
		public void setScalar(String key, String value) {
			writeAt(key, JsonParser.parseString(value));
		}

		@Override
		public List<String> getList(String key) {
			JsonElement elem = readAt(key);
			if (elem == null || !elem.isJsonArray() || !isPrimitiveArray(elem.getAsJsonArray())) return null;
			List<String> items = new ArrayList<>();
			for (JsonElement item : elem.getAsJsonArray()) {
				items.add(ConfigTools.COMPACT.toJson(item));
			}
			return items;
		}

		@Override
		public void setList(String key, List<String> values) {
			JsonArray arr = new JsonArray();
			for (String v : values) arr.add(JsonParser.parseString(v));
			writeAt(key, arr);
		}

		@Override
		public List<String> parseListValue(String encodedScalar) {
			try {
				JsonElement parsed = JsonParser.parseString(encodedScalar);
				if (!parsed.isJsonArray() || !isPrimitiveArray(parsed.getAsJsonArray())) return null;
				List<String> items = new ArrayList<>();
				for (JsonElement item : parsed.getAsJsonArray()) items.add(ConfigTools.COMPACT.toJson(item));
				return items;
			} catch (JsonParseException e) {
				return null;
			}
		}

		@Override
		public String formatListValue(List<String> items) {
			JsonArray arr = new JsonArray();
			for (String v : items) arr.add(JsonParser.parseString(v));
			return ConfigTools.COMPACT.toJson(arr);
		}

		@Override
		public void removeKey(String key) {
			List<String> segs = splitPointer(key);
			removeRecursive(root, segs, 0);
		}

		private static void removeRecursive(JsonObject obj, List<String> segs, int depth) {
			String seg = segs.get(depth);
			if (depth == segs.size() - 1) {
				obj.remove(seg);
				return;
			}
			JsonElement child = obj.get(seg);
			if (child == null || !child.isJsonObject()) return;
			JsonObject childObj = child.getAsJsonObject();
			removeRecursive(childObj, segs, depth + 1);
			if (childObj.size() == 0) obj.remove(seg);
		}

		@Override
		public boolean isEmpty() {
			return root.size() == 0;
		}

		@Override
		public byte[] serialize() {
			return (ConfigTools.GSON.toJson(root) + "\n").getBytes(StandardCharsets.UTF_8);
		}
	}

	// --- TOML format (*.toml) via bundled comment-preserving toml-edit ---

	private static final class TomlDoc implements FormatDoc {
		private final Document doc;

		TomlDoc(byte[] liveBytes) throws IOException {
			byte[] source = liveBytes == null ? new byte[0] : liveBytes;
			ParseResult parsed = TomlEdit.parse(source);
			if (!parsed.isOk()) {
				throw new IOException("Malformed TOML in merge target: " + parsed.error());
			}
			this.doc = parsed.document();
		}

		@Override
		public ParsedPatch parsePatch(byte[] patchBytes) throws IOException {
			ParseResult parsed = TomlEdit.parse(patchBytes);
			if (!parsed.isOk()) {
				throw new IOException("Malformed TOML in merge patch: " + parsed.error());
			}
			ParsedPatch patch = new ParsedPatch();
			collect("", parsed.document().tree(), patch);
			return patch;
		}

		private static void collect(String prefix, TomlValue.Table table, ParsedPatch out) {
			for (var entry : table.members().entrySet()) {
				String pointer = appendPointer(prefix, entry.getKey());
				TomlValue val = entry.getValue();
				if (val instanceof TomlValue.Table nested) {
					collect(pointer, nested, out);
				} else if (val instanceof TomlValue.Array arr && isScalarArray(arr)) {
					List<String> items = new ArrayList<>();
					for (TomlValue elem : arr.elements()) {
						items.add(encodeTomlValue(elem));
					}
					ParsedSplice splice = splitOnSpread(items, "\"...\"");
					if (splice != null) {
						out.lists.put(pointer, splice);
					} else {
						out.scalars.put(pointer, encodeTomlValue(val));
					}
				} else {
					out.scalars.put(pointer, encodeTomlValue(val));
				}
			}
		}

		private static boolean isScalarArray(TomlValue.Array arr) {
			for (TomlValue elem : arr.elements()) {
				if (elem instanceof TomlValue.Table || elem instanceof TomlValue.Array) return false;
			}
			return true;
		}

		private TomlValue readAt(String pointer) {
			List<String> segs = splitPointer(pointer);
			TomlValue.Table cur = doc.tree();
			for (int i = 0; i < segs.size() - 1; i++) {
				TomlValue next = cur.get(segs.get(i));
				if (!(next instanceof TomlValue.Table nested)) return null;
				cur = nested;
			}
			return cur.get(segs.get(segs.size() - 1));
		}

		private void ensureParentTables(List<String> segs) {
			ConfigPath path = ConfigPath.root();
			TomlValue.Table cur = doc.tree();
			for (int i = 0; i < segs.size() - 1; i++) {
				String seg = segs.get(i);
				TomlValue next = cur.get(seg);
				if (!(next instanceof TomlValue.Table nested)) {
					if (next != null) doc.remove(path.appended(seg));
					doc.insertMember(path, seg, TomlValue.table(), null);
					cur = doc.tree();
					for (int j = 0; j <= i; j++) cur = (TomlValue.Table) cur.get(segs.get(j));
				} else {
					cur = nested;
				}
				path = path.appended(seg);
			}
		}

		private static ConfigPath toConfigPath(List<String> segs) {
			ConfigPath path = ConfigPath.root();
			for (String seg : segs) path = path.appended(seg);
			return path;
		}

		@Override
		public String getScalar(String key) {
			TomlValue val = readAt(key);
			return val == null ? null : encodeTomlValue(val);
		}

		@Override
		public void setScalar(String key, String value) {
			TomlValue decoded = decodeTomlValue(value);
			List<String> segs = splitPointer(key);
			ensureParentTables(segs);
			ConfigPath path = toConfigPath(segs);
			if (readAt(key) != null) {
				doc.set(path, decoded);
			} else {
				doc.insertMember(path.parent(), segs.get(segs.size() - 1), decoded, null);
			}
		}

		@Override
		public List<String> getList(String key) {
			TomlValue val = readAt(key);
			if (!(val instanceof TomlValue.Array arr) || !isScalarArray(arr)) return null;
			List<String> items = new ArrayList<>();
			for (TomlValue elem : arr.elements()) {
				items.add(encodeTomlValue(elem));
			}
			return items;
		}

		@Override
		public void setList(String key, List<String> values) {
			List<String> segs = splitPointer(key);
			ensureParentTables(segs);
			ConfigPath path = toConfigPath(segs);
			TomlValue existing = readAt(key);
			if (existing instanceof TomlValue.Array existingArr && isScalarArray(existingArr)) {
				List<String> current = new ArrayList<>();
				for (TomlValue elem : existingArr.elements()) current.add(encodeTomlValue(elem));
				// Remove elements no longer in values (back-to-front to keep indices stable).
				for (int i = current.size() - 1; i >= 0; i--) {
					if (!values.contains(current.get(i))) {
						doc.arrayRemove(path, i);
						current.remove(i);
					}
				}
				// Insert missing elements at their target positions in values (preserving existing elements and comments).
				for (int i = 0; i < values.size(); i++) {
					String v = values.get(i);
					if (i < current.size() && current.get(i).equals(v)) continue;
					if (!current.contains(v)) {
						int insertAt = Math.min(i, current.size());
						doc.arrayInsert(path, insertAt, decodeTomlValue(v));
						current.add(insertAt, v);
					}
				}
			} else {
				TomlValue.Array arr = TomlValue.array();
				for (String v : values) arr.add(decodeTomlValue(v));
				if (existing != null) {
					doc.set(path, arr);
				} else {
					doc.insertMember(path.parent(), segs.get(segs.size() - 1), arr, null);
				}
			}
		}

		@Override
		public List<String> parseListValue(String encodedScalar) {
			TomlValue val = decodeTomlValue(encodedScalar);
			if (!(val instanceof TomlValue.Array arr) || !isScalarArray(arr)) return null;
			List<String> items = new ArrayList<>();
			for (TomlValue elem : arr.elements()) items.add(encodeTomlValue(elem));
			return items;
		}

		@Override
		public String formatListValue(List<String> items) {
			TomlValue.Array arr = TomlValue.array();
			for (String v : items) arr.add(decodeTomlValue(v));
			return encodeTomlValue(arr);
		}

		@Override
		public void removeKey(String key) {
			if (readAt(key) == null) return;
			List<String> segs = splitPointer(key);
			doc.remove(toConfigPath(segs));
			// Clean up empty parent tables created for this key.
			for (int i = segs.size() - 2; i >= 0; i--) {
				List<String> parentSegs = segs.subList(0, i + 1);
				TomlValue parentVal = readAt(joinPointer(parentSegs));
				if (parentVal instanceof TomlValue.Table t && t.isEmpty()) {
					doc.remove(toConfigPath(parentSegs));
				} else {
					break;
				}
			}
		}

		@Override
		public boolean isEmpty() {
			return doc.tree().isEmpty();
		}

		@Override
		public byte[] serialize() {
			return doc.text();
		}

		private static String encodeTomlValue(TomlValue value) {
			TomlValue.Table wrapper = TomlValue.table().put("v", value);
			String canonical = new String(TomlEdit.canonical(wrapper), StandardCharsets.UTF_8).trim();
			int eq = canonical.indexOf('=');
			return eq < 0 ? canonical : canonical.substring(eq + 1).trim();
		}

		private static TomlValue decodeTomlValue(String encoded) {
			ParseResult parsed = TomlEdit.parse(("v = " + encoded + "\n").getBytes(StandardCharsets.UTF_8));
			if (!parsed.isOk()) {
				throw new IllegalArgumentException("Invalid encoded TOML value: " + encoded);
			}
			return parsed.document().tree().get("v");
		}
	}

	// --- RFC 6901 JSON Pointer helpers for collision-free nested keys ---

	private static String appendPointer(String prefix, String segment) {
		String escaped = segment.replace("~", "~0").replace("/", "~1");
		return prefix + "/" + escaped;
	}

	private static String joinPointer(List<String> segments) {
		StringBuilder sb = new StringBuilder();
		for (String seg : segments) {
			sb.append('/').append(seg.replace("~", "~0").replace("/", "~1"));
		}
		return sb.toString();
	}

	private static List<String> splitPointer(String pointer) {
		if (pointer == null || !pointer.startsWith("/")) {
			return List.of(pointer == null ? "" : pointer);
		}
		String[] raw = pointer.substring(1).split("/", -1);
		List<String> result = new ArrayList<>(raw.length);
		for (String part : raw) {
			result.add(part.replace("~1", "/").replace("~0", "~"));
		}
		return result;
	}
}
