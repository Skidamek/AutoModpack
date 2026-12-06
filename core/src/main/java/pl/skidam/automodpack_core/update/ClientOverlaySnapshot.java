package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import pl.skidam.automodpack_core.config.ClientStorageJsons;
import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.utils.HashUtils;

/** A validated, per-operation view of one editable overlay and its tombstones, every file a CAS reference in {@code state.json}. */
public record ClientOverlaySnapshot(Map<String, UpdatePlan.FileState> files, String digest) {

	public ClientOverlaySnapshot {
		files = Map.copyOf(files);
		if (!HashUtils.isCanonicalSha1(digest)) throw new IllegalArgumentException("Overlay digest is invalid");
	}

	public static ClientOverlaySnapshot capture(ClientStorage storage, String modpackId) throws IOException {
		Map<String, UpdatePlan.FileState> files = new TreeMap<>();
		for (var entry : storage.readOverlayFiles(modpackId).entrySet())
			files.put(entry.getKey(), new UpdatePlan.FileState(entry.getValue().sha1, entry.getValue().size, true));
		for (String deletedPath : storage.readOverlayState(modpackId).deletedPaths) files.put(LogicalPath.normalize(deletedPath), new UpdatePlan.FileState(null, -1, false));
		return of(files);
	}

	/** The root of every overlay ref's bytes; unreadable state refuses collection instead of dropping overlay bytes. */
	static GcRoot root(ClientStorage storage) {
		return retained -> {
			for (var pack : storage.stateFiles().read().overlayFiles.entrySet())
				for (ClientStorageJsons.ClientFileRefFields ref : pack.getValue().values()) retained.optional(ref.sha1, ref.size, "client overlay");
		};
	}

	public static ClientOverlaySnapshot of(Map<String, UpdatePlan.FileState> files) {
		Map<String, UpdatePlan.FileState> ordered = new TreeMap<>(files);
		return new ClientOverlaySnapshot(ordered, digest(ordered));
	}

	private static String digest(Map<String, UpdatePlan.FileState> files) {
		MessageDigest digest = HashUtils.newSha1Digest();
		for (Map.Entry<String, UpdatePlan.FileState> entry : files.entrySet())
			if (entry.getValue() != null && !entry.getValue().regularFile())
				digest.update(("D\0" + LogicalPath.normalize(entry.getKey()) + "\n").getBytes(StandardCharsets.UTF_8));
		for (Map.Entry<String, UpdatePlan.FileState> entry : files.entrySet()) {
			UpdatePlan.FileState state = entry.getValue();
			if (state == null || !state.regularFile()) continue;
			String relative = LogicalPath.normalize(entry.getKey());
			digest.update((relative + "\0" + state.size() + "\0" + state.sha1().toLowerCase(Locale.ROOT) + "\n").getBytes(StandardCharsets.UTF_8));
		}
		return HexFormat.of().formatHex(digest.digest());
	}
}
