package pl.skidam.automodpack_core.platforms;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import pl.skidam.automodpack_core.fs.BinaryRecordCache;

/** A shared sha1-keyed cache of resolved Modrinth and CurseForge lookups backed by a single binary index file ({@code platform-cache.bin}). */
public class PlatformCache extends BinaryRecordCache<PlatformCache.Record> {
	private static final int FORMAT_VERSION = 4;

	public PlatformCache(Path cacheFile) throws IOException {
		super(cacheFile, "platform");
		Path parent = this.cacheFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		syncFromDisk();
	}

	/** The cached records for the given sha1 digests, keyed by the normalized digest they were requested under, omitting the missing ones. */
	public Map<String, Record> getAll(Collection<String> sha1s) {
		Map<String, Record> records = new HashMap<>();
		for (String sha1 : sha1s) {
			if (sha1 == null || sha1.isBlank()) continue;
			String normalizedHash = sha1.toLowerCase(Locale.ROOT);
			synchronized (lock(normalizedHash)) {
				Record record = sanitize(readRecord(normalizedHash));
				if (record != null && (record.modrinth() != null || record.curseforge() != null)) {
					records.put(normalizedHash, record);
				}
			}
		}
		return records;
	}

	public void putModrinth(String sha1, ModrinthAPI info, String mainPageUrl) {
		if (sha1 == null || sha1.isBlank() || info == null || info.downloadUrl() == null) return;
		String normalizedHash = sha1.toLowerCase(Locale.ROOT);
		synchronized (lock(normalizedHash)) {
			Record record = readOrCreateRecord(normalizedHash);
			String page;
			if (mainPageUrl != null) {
				page = mainPageUrl;
			} else if (record.modrinth != null) {
				page = record.modrinth.mainPageUrl;
			} else {
				page = null;
			}
			record.modrinth = new ModrinthEntry(info, page);
			record.modrinthChecked = true;
			writeRecord(normalizedHash, record);
		}
	}

	/** Records that Modrinth answered with no listing for {@code sha1}, so later server scans do not re-query it. */
	public void putModrinthMiss(String sha1) {
		if (sha1 == null || sha1.isBlank()) return;
		String normalizedHash = sha1.toLowerCase(Locale.ROOT);
		synchronized (lock(normalizedHash)) {
			Record record = readOrCreateRecord(normalizedHash);
			if (record.modrinthChecked) return;
			record.modrinthChecked = true;
			writeRecord(normalizedHash, record);
		}
	}

	/** Whether Modrinth already answered for {@code sha1} (either a hit carrying an environment or a recorded miss). */
	public boolean isModrinthChecked(String sha1) {
		if (sha1 == null || sha1.isBlank()) return false;
		String normalizedHash = sha1.toLowerCase(Locale.ROOT);
		synchronized (lock(normalizedHash)) {
			Record record = readRecord(normalizedHash);
			if (record == null) return false;
			if (record.modrinth != null) return record.modrinth.environment != null;
			return record.modrinthChecked;
		}
	}

	public void putCurseForge(String sha1, CurseForgeAPI info) {
		if (sha1 == null || sha1.isBlank() || info == null) return;
		String normalizedHash = sha1.toLowerCase(Locale.ROOT);
		synchronized (lock(normalizedHash)) {
			Record record = readOrCreateRecord(normalizedHash);
			record.curseforge = new CurseForgeEntry(info);
			writeRecord(normalizedHash, record);
		}
	}

	public void evict(String sha1) {
		if (sha1 == null || sha1.isBlank()) return;
		String normalizedHash = sha1.toLowerCase(Locale.ROOT);
		synchronized (lock(normalizedHash)) {
			removeRecord(normalizedHash);
		}
	}

	private Record readOrCreateRecord(String normalizedHash) {
		Record record = sanitize(readRecord(normalizedHash));
		return record != null ? record : new Record(normalizedHash);
	}

	/** An unlisted CurseForge project has no usable public page: only the page goes, the rest of the entry stays. */
	private Record sanitize(Record record) {
		if (record != null && record.curseforge != null
				&& CurseForgeAPI.isPlaceholderProjectPage(record.curseforge.projectPageUrl)) {
			record.curseforge.projectPageUrl = null;
		}
		return record;
	}

	@Override
	protected int formatVersion() {
		return FORMAT_VERSION;
	}

	@Override
	protected void writeValue(DataOutputStream out, Record record) throws IOException {
		writeString(out, record.sha1);
		out.writeBoolean(record.modrinthChecked);
		out.writeBoolean(record.modrinth != null);
		if (record.modrinth != null) {
			writeString(out, record.modrinth.downloadUrl);
			writeString(out, record.modrinth.fileVersion);
			writeString(out, record.modrinth.fileName);
			out.writeLong(record.modrinth.fileSize);
			writeString(out, record.modrinth.mainPageUrl);
			writeString(out, record.modrinth.environment);
		}
		out.writeBoolean(record.curseforge != null);
		if (record.curseforge != null) {
			writeString(out, record.curseforge.downloadUrl);
			writeString(out, record.curseforge.fileVersion);
			writeString(out, record.curseforge.fileName);
			writeString(out, record.curseforge.fileSize);
			writeString(out, record.curseforge.projectPageUrl);
		}
	}

	@Override
	protected Record readValue(DataInputStream in) throws IOException {
		Record record = new Record(readString(in));
		record.modrinthChecked = in.readBoolean();
		if (in.readBoolean()) {
			ModrinthEntry m = new ModrinthEntry();
			m.downloadUrl = readString(in);
			m.fileVersion = readString(in);
			m.fileName = readString(in);
			m.fileSize = in.readLong();
			m.mainPageUrl = readString(in);
			m.environment = readString(in);
			record.modrinth = m;
		}
		if (in.readBoolean()) {
			CurseForgeEntry c = new CurseForgeEntry();
			c.downloadUrl = readString(in);
			c.fileVersion = readString(in);
			c.fileName = readString(in);
			c.fileSize = readString(in);
			c.projectPageUrl = readString(in);
			record.curseforge = c;
		}
		return record;
	}

	@Override
	protected boolean belongsTo(Record record, String key) {
		return key.equals(record.sha1);
	}

	public static final class Record {
		/**
		 * The Modrinth version environments that mean clients never load the file. {@code server_only} is not one of them:
		 * it stays usable in Singleplayer, so a client can carry it and the jar is never auto-excluded for it.
		 */
		private static final Set<String> CLIENT_UNSUPPORTED_MODRINTH = Set.of("dedicated_server_only");

		private String sha1;
		private boolean modrinthChecked;
		private ModrinthEntry modrinth;
		private CurseForgeEntry curseforge;

		private Record() {}

		private Record(String sha1) {
			this.sha1 = sha1;
		}

		public ModrinthEntry modrinth() {
			return modrinth;
		}

		public CurseForgeEntry curseforge() {
			return curseforge;
		}

		/** Why a client does not run this file, or null to keep it in the pack: the Modrinth version environment decides whenever it is filled. */
		public String clientExclusionReason() {
			String environment = modrinth == null ? null : modrinth.environment;
			if (environment == null || environment.isBlank()) return null;
			String declared = environment.trim().toLowerCase(Locale.ROOT);
			return CLIENT_UNSUPPORTED_MODRINTH.contains(declared) ? "modrinth environment " + declared : null;
		}
	}

	public static final class ModrinthEntry {
		private String downloadUrl;
		private String fileVersion;
		private String fileName;
		private long fileSize;
		private String mainPageUrl;
		private String environment;

		private ModrinthEntry() {}

		private ModrinthEntry(ModrinthAPI info, String mainPageUrl) {
			downloadUrl = info.downloadUrl();
			fileVersion = info.fileVersion();
			fileName = info.fileName();
			fileSize = info.fileSize();
			this.mainPageUrl = mainPageUrl;
			environment = info.environment();
		}

		public String downloadUrl() {
			return downloadUrl;
		}

		public String fileVersion() {
			return fileVersion;
		}

		public String fileName() {
			return fileName;
		}

		public String mainPageUrl() {
			return mainPageUrl;
		}
	}

	public static final class CurseForgeEntry {
		private String downloadUrl;
		private String fileVersion;
		private String fileName;
		private String fileSize;
		private String projectPageUrl;

		private CurseForgeEntry() {}

		private CurseForgeEntry(CurseForgeAPI info) {
			downloadUrl = info.downloadUrl();
			fileVersion = info.fileVersion();
			fileName = info.fileName();
			fileSize = info.fileSize();
			projectPageUrl = info.projectPageUrl();
		}

		public String downloadUrl() {
			return downloadUrl;
		}

		public String fileVersion() {
			return fileVersion;
		}

		public String fileName() {
			return fileName;
		}

		public String projectPageUrl() {
			return projectPageUrl;
		}
	}
}
