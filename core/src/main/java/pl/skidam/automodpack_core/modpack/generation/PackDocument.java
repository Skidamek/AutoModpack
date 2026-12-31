package pl.skidam.automodpack_core.modpack.generation;

import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.modpack.group.GroupManifestValidator;
import pl.skidam.automodpack_core.utils.HashUtils;

/** One served generation: its policy document, its content token, its ledger projection, waiting track, and optional SHA-512 map. */
public record PackDocument(
		GroupManifest manifest,
		String contentToken,
		String policySha1,
		Instant createdAt,
		OwnershipLedger ownershipLedger,
		String waitingMusicSha1,
		Map<String, String> sha512) {
	public PackDocument(GroupManifest manifest, String contentToken, String policySha1, Instant createdAt,
			OwnershipLedger ownershipLedger, String waitingMusicSha1) {
		this(manifest, contentToken, policySha1, createdAt, ownershipLedger, waitingMusicSha1, Map.of());
	}

	public PackDocument {
		Objects.requireNonNull(manifest, "manifest");
		Objects.requireNonNull(contentToken, "content token");
		Objects.requireNonNull(policySha1, "policy document hash");
		createdAt = Objects.requireNonNull(createdAt, "createdAt");
		Objects.requireNonNull(ownershipLedger, "ownership ledger");
		waitingMusicSha1 = waitingMusicSha1 == null ? "" : waitingMusicSha1.trim().toLowerCase(Locale.ROOT);
		sha512 = sha512 == null || sha512.isEmpty() ? Map.of() : Map.copyOf(sha512);
		if (!ContentTree.fromManifest(manifest).token().equals(contentToken)) {
			throw new IllegalArgumentException("Content token does not match the policy document's files");
		}
		if (!manifest.modpackId().equals(ownershipLedger.modpackId())) {
			throw new IllegalArgumentException("Ledger modpack ID does not match the policy document");
		}
	}

	/** The head's expected SHA-512 for {@code sha1}, or null when the head carried no map (rc.12 or older server). */
	public String expectedSha512(String sha1) {
		if (sha512.isEmpty() || !HashUtils.isSha1(sha1)) return null;
		return sha512.get(HashUtils.normalizeSha1(sha1));
	}

	public static PackDocument create(
			GroupManifest manifest,
			String policySha1,
			Instant createdAt,
			OwnershipLedger parentLedger) {
		OwnershipLedger base = parentLedger == null ? OwnershipLedger.empty(manifest.modpackId()) : parentLedger;
		return new PackDocument(
				manifest, ContentTree.fromManifest(manifest).token(), policySha1, createdAt,
				OwnershipLedger.materialize(base, manifest), "", Map.of());
	}

	public static PackDocument fromFields(GenerationJsons.HeadDocumentFields fields) {
		if (fields == null) throw new IllegalArgumentException("Head document is missing");
		Instant createdAt;
		try {
			createdAt = Instant.parse(fields.createdAt);
		} catch (DateTimeParseException | NullPointerException e) {
			throw new IllegalArgumentException("Head document is missing its creation timestamp", e);
		}
		Map<String, String> validated;
		try {
			validated = HeadSha512.validateMap(fields);
		} catch (IOException invalid) {
			throw new IllegalArgumentException("Head document has an invalid sha512 map", invalid);
		}
		return new PackDocument(
				GroupManifestValidator.validate(fields.policy), fields.contentToken, fields.policySha1, createdAt,
				OwnershipLedger.fromFields(fields.ownershipLedger), fields.waitingMusicSha1,
				validated == null ? Map.of() : validated);
	}
}
