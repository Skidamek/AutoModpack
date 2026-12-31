package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.utils.SemanticVersion;

/**
 * Checks the top-level {@code requires} list on a head's raw JSON tree before any class is bound, so a newer pack
 * containing unknown enum values still reports a clean "needs a newer AutoModpack" error instead of failing Gson binding.
 */
public final class HeadRequires {
	/** Features understood by this build. No feature exists yet. */
	public static final Set<String> KNOWN_FEATURES = Set.of();

	private HeadRequires() {}

	/** Validates {@code requires} on the raw JSON tree before binding any class. */
	public static void check(JsonObject document) throws IOException {
		if (document == null || !document.has("requires") || document.get("requires").isJsonNull()) return;
		JsonElement element = document.get("requires");
		if (!element.isJsonArray()) {
			throw new IOException("Head document requires field must be an array of strings");
		}
		JsonArray array = element.getAsJsonArray();
		Set<String> unknown = new LinkedHashSet<>();
		for (JsonElement entry : array) {
			if (!entry.isJsonPrimitive() || !entry.getAsJsonPrimitive().isString()) {
				throw new IOException("Head document requires entry must be a string");
			}
			String feature = entry.getAsString();
			if (feature.isBlank()) {
				throw new IOException("Head document requires entry must not be blank");
			}
			if (!KNOWN_FEATURES.contains(feature)) unknown.add(feature);
		}
		if (unknown.isEmpty()) return;
		throw new HeadRequirementsException(
				new ArrayList<>(unknown), stringField(document, "automodpackVersion"),
				stringField(document, "modpackName"));
	}

	/** True only when {@code serverVersion} parses and is strictly newer than {@code ourVersion}. */
	public static boolean isNewer(String serverVersion, String ourVersion) {
		if (serverVersion == null || serverVersion.isBlank() || ourVersion == null || ourVersion.isBlank()) {
			return false;
		}
		try {
			SemanticVersion server = SemanticVersion.parse(serverVersion);
			SemanticVersion local = SemanticVersion.parse(ourVersion);
			return server.compareTo(local) > 0;
		} catch (RuntimeException unparseable) {
			return false;
		}
	}

	private static String stringField(JsonObject document, String policyKey) {
		JsonElement policyElement = document.get("policy");
		if (policyElement == null || !policyElement.isJsonObject()) return "";
		JsonElement value = policyElement.getAsJsonObject().get(policyKey);
		if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) return "";
		return value.getAsString();
	}
}
