package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import pl.skidam.automodpack_core.modpack.group.LogicalPath;
import pl.skidam.automodpack_core.utils.FileIntegrity;
import pl.skidam.automodpack_core.utils.FileTrees;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.cache.FileCache;

/** A validated, per-operation view of one editable overlay and its tombstones. */
public record ClientOverlaySnapshot(Map<String, UpdatePlan.FileState> files, String digest) {

	public ClientOverlaySnapshot {
		files = Map.copyOf(files);
		if (!HashUtils.isCanonicalSha1(digest)) throw new IllegalArgumentException("Overlay digest is invalid");
	}

	public static ClientOverlaySnapshot capture(ClientStorage storage, String modpackId, FileCache cache) throws IOException {
		Path root = storage.overlayDirectory(modpackId);
		var overlayState = storage.readOverlayState(modpackId);
		Map<String, UpdatePlan.FileState> files = new TreeMap<>();
		if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
			if (FileTrees.isRedirectingLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Client overlay root is not a directory: " + root);
			List<Path> ordered = new ArrayList<>();
			FileCache.walkTree(root, new FileCache.TreeVisitor() {
				@Override
				public void regularFile(Path file, FileCache.StatSnapshot snapshot) {
					ordered.add(file);
				}

				@Override
				public void other(Path path, FileCache.StatSnapshot snapshot) throws IOException {
					// A junction is a directory to Java and the walk would descend into its target; refuse before that.
					if (FileTrees.isRedirectingLink(path)) throw new IOException("Client overlay contains a symbolic link: " + path);
				}
			});
			ordered.sort(Comparator.naturalOrder());
			for (Path path : ordered) {
				String relative = LogicalPath.normalize(root.relativize(path).toString());
				String hash = FileIntegrity.identityHash(path, cache);
				if (hash == null) throw new IOException("Cannot hash client overlay file: " + path);
				files.put(relative, new UpdatePlan.FileState(hash, Files.size(path), true));
			}
		}
		for (String deletedPath : overlayState.deletedPaths) files.put(LogicalPath.normalize(deletedPath), new UpdatePlan.FileState(null, -1, false));
		return of(files);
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
