package pl.skidam.automodpack_core.modpack.boot;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import pl.skidam.automodpack_core.loader.DeclaredMod;
import pl.skidam.automodpack_core.loader.ModRequirement;
import pl.skidam.cstedit.ParseResult;
import pl.skidam.cstedit.Value;
import pl.skidam.tomledit.TomlDocument;
import pl.skidam.tomledit.TomlEdit;

/** The rules a loader's override file changes, read the way that loader reads it: a file it would refuse is refused here. */
final class DependencyOverrides {
	static final String FABRIC_FILE = "config/fabric_loader_dependencies.json";
	static final String NEOFORGE_FILE = "config/fml.toml";
	static final DependencyOverrides NONE = new DependencyOverrides(Map.of(), Set.of());

	private static final Map<String, ModRequirement.Kind> FABRIC_KINDS = Map
			.of("depends", ModRequirement.Kind.REQUIRED, "breaks", ModRequirement.Kind.INCOMPATIBLE);
	/** Kinds Fabric reads that never stop the game. */
	private static final Set<String> FABRIC_SOFT_KINDS = Set.of("recommends", "suggests", "conflicts");

	/** Replaces, removes or adds the requirements of one kind; {@code kind} null means every kind. */
	private record Change(char operation, ModRequirement.Kind kind, List<ModRequirement> requirements) {}

	private final Map<String, List<Change>> changes;
	private final Set<String> warnedTargets;

	private DependencyOverrides(Map<String, List<Change>> changes, Set<String> warnedTargets) {
		this.changes = changes;
		this.warnedTargets = warnedTargets;
	}

	/** Reads the override file of a loader; {@link IOException} names what the loader would refuse to start over. */
	static DependencyOverrides parse(boolean fabric, byte[] content) throws IOException {
		return fabric ? fabric(content) : neoforge(content);
	}

	/** The mods this file changes that the loader warns every player about when they are not installed. */
	Set<String> warnedTargets() {
		return warnedTargets;
	}

	List<ModRequirement> apply(DeclaredMod mod) {
		List<Change> modChanges = changes.get(mod.id());
		if (modChanges == null) return mod.requirements();
		List<ModRequirement> requirements = new ArrayList<>(mod.requirements());
		for (Change change : modChanges) {
			switch (change.operation()) {
				case '=' -> {
					requirements.removeIf(requirement -> requirement.kind() == change.kind());
					requirements.addAll(change.requirements());
				}
				case '-' -> requirements.removeIf(
						requirement -> (change.kind() == null || requirement.kind() == change.kind())
								&& change.requirements()
										.stream()
										.anyMatch(removed -> removed.modId().equals(requirement.modId())));
				default -> requirements.addAll(change.requirements());
			}
		}
		return requirements;
	}

	private static DependencyOverrides fabric(byte[] content) throws IOException {
		Map<String, List<Change>> changes = new LinkedHashMap<>();
		try (JsonReader reader = new JsonReader(
				new InputStreamReader(new ByteArrayInputStream(content), StandardCharsets.UTF_8))) {
			reader.beginObject();
			if (!reader.nextName().equals("version")) throw new IOException("its first key has to be \"version\"");
			if (reader.peek() != JsonToken.NUMBER || reader.nextInt() != 1) {
				throw new IOException("its \"version\" has to be 1");
			}
			while (reader.hasNext()) {
				String key = reader.nextName();
				if (!key.equals("overrides")) throw new IOException("it has an unknown key \"" + key + "\"");
				reader.beginObject();
				while (reader.hasNext()) {
					String modId = reader.nextName();
					changes.put(modId, fabricChanges(reader));
				}
				reader.endObject();
			}
			reader.endObject();
		} catch (IllegalStateException | NumberFormatException e) {
			throw new IOException(e.getMessage(), e);
		}
		return new DependencyOverrides(changes, Set.of());
	}

	private static List<Change> fabricChanges(JsonReader reader) throws IOException {
		Map<String, Map<Character, List<ModRequirement>>> byKind = new LinkedHashMap<>();
		reader.beginObject();
		while (reader.hasNext()) {
			String key = reader.nextName();
			char operation = key.startsWith("+") || key.startsWith("-") ? key.charAt(0) : '=';
			String kindName = operation == '=' ? key : key.substring(1);
			ModRequirement.Kind kind = FABRIC_KINDS.get(kindName);
			if (kind == null && !FABRIC_SOFT_KINDS.contains(kindName)) {
				throw new IOException("\"" + kindName + "\" is not a dependency kind");
			}
			List<ModRequirement> requirements = fabricRequirements(reader, kind);
			if (kind != null) {
				byKind.computeIfAbsent(kindName, ignored -> new LinkedHashMap<>()).put(operation, requirements);
			}
		}
		reader.endObject();
		List<Change> changes = new ArrayList<>();
		for (var entry : byKind.entrySet()) {
			ModRequirement.Kind kind = FABRIC_KINDS.get(entry.getKey());
			Map<Character, List<ModRequirement>> operations = entry.getValue();
			// A replacement makes Fabric ignore the additions and removals of the same kind.
			for (char operation : operations.containsKey('=') ? new char[]{'='} : new char[]{'-', '+'}) {
				if (operations.containsKey(operation)) {
					changes.add(new Change(operation, kind, operations.get(operation)));
				}
			}
		}
		return changes;
	}

	private static List<ModRequirement> fabricRequirements(JsonReader reader, ModRequirement.Kind kind)
			throws IOException {
		List<ModRequirement> requirements = new ArrayList<>();
		reader.beginObject();
		while (reader.hasNext()) {
			String modId = reader.nextName();
			List<String> ranges = new ArrayList<>();
			if (reader.peek() == JsonToken.BEGIN_ARRAY) {
				reader.beginArray();
				while (reader.hasNext()) ranges.add(fabricRange(reader, modId));
				reader.endArray();
			} else {
				ranges.add(fabricRange(reader, modId));
			}
			requirements.add(new ModRequirement(kind, modId, ranges));
		}
		reader.endObject();
		return requirements;
	}

	private static String fabricRange(JsonReader reader, String modId) throws IOException {
		if (reader.peek() != JsonToken.STRING) throw new IOException("the version of \"" + modId + "\" is not text");
		return reader.nextString();
	}

	private static DependencyOverrides neoforge(byte[] content) throws IOException {
		ParseResult<TomlDocument> parsed = TomlEdit.parse(content);
		if (!parsed.isOk()) throw new IOException(String.valueOf(parsed.error()));
		Value.Obj overrides = parsed.document().tree().getObject("dependencyOverrides").orElse(null);
		if (overrides == null) return NONE;
		Map<String, List<Change>> changes = new LinkedHashMap<>();
		for (var entry : overrides.members().entrySet()) {
			List<ModRequirement> removed = new ArrayList<>();
			for (Value value : entry.getValue() instanceof Value.Arr list ? list.elements()
					: List.of(entry.getValue())) {
				// "+dep" only changes the load order, and FML skips a value with neither sign.
				if (value instanceof Value.Str text && text.value().startsWith("-")) {
					removed.add(new ModRequirement(null, text.value().substring(1), List.of()));
				}
			}
			changes.put(entry.getKey(), List.of(new Change('-', null, removed)));
		}
		return new DependencyOverrides(changes, Set.copyOf(new HashSet<>(changes.keySet())));
	}
}
