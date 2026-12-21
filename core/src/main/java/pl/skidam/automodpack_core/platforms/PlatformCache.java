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

import pl.skidam.automodpack_core.fs.BinaryRecordCache;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup.Availability;

/** A shared sha1-keyed cache of resolved Modrinth and CurseForge lookups backed by a single binary index file ({@code platform-cache.bin}). */
public class PlatformCache extends BinaryRecordCache<PlatformCache.Record> {
	private static final int FORMAT_VERSION = 5;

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
			ModrinthEntry previous = record.modrinth;
			String page;
			if (mainPageUrl != null) {
				page = mainPageUrl;
			} else if (previous != null) {
				page = previous.mainPageUrl;
			} else {
				page = null;
			}
			ModrinthEntry entry = new ModrinthEntry(info, page);
			if ((entry.environment == null || entry.environment.isBlank()) && previous != null
					&& previous.environment != null && !previous.environment.isBlank()) {
				entry.environment = previous.environment;
			}
			record.modrinth = entry;
			writeRecord(normalizedHash, record);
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

	/** Remembers what the platforms last said about each file, for when they cannot be asked. */
	void putAvailability(Map<String, Availability> verdicts) {
		verdicts.forEach((sha1, availability) -> {
			synchronized (lock(sha1)) {
				Record record = readOrCreateRecord(sha1);
				if (record.availability == availability) return;
				record.availability = availability;
				writeRecord(sha1, record);
			}
		});
	}

	/** The last known availability of the given normalized digests, omitting files no platform ever answered about. */
	Map<String, Availability> availability(Collection<String> sha1s) {
		Map<String, Availability> known = new HashMap<>();
		for (String sha1 : sha1s) {
			synchronized (lock(sha1)) {
				Record record = sanitize(readRecord(sha1));
				Availability availability = record == null ? null : record.lastAvailability();
				if (availability != null) known.put(sha1, availability);
			}
		}
		return known;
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
			out.writeInt(record.curseforge.fileId);
		}
		writeString(out, record.availability == null ? null : record.availability.name());
	}

	@Override
	protected Record readValue(DataInputStream in) throws IOException {
		Record record = new Record(readString(in));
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
			c.fileId = in.readInt();
			record.curseforge = c;
		}
		String availability = readString(in);
		if (availability != null) record.availability = Availability.valueOf(availability);
		return record;
	}

	@Override
	protected boolean belongsTo(Record record, String key) {
		return key.equals(record.sha1);
	}

	public static final class Record {
		private String sha1;
		private ModrinthEntry modrinth;
		private CurseForgeEntry curseforge;
		private Availability availability;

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

		/** A file nobody classified yet still counts as a platform's when a lookup once found it there. */
		private Availability lastAvailability() {
			if (availability != null) return availability;
			if (modrinth != null && modrinth.downloadUrl != null) return Availability.DOWNLOAD;
			if (curseforge == null) return null;
			if (curseforge.downloadUrl != null) return Availability.DOWNLOAD;
			return curseforge.browserDownloadUrl() != null ? Availability.BROWSER : null;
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

		public long fileSize() {
			return fileSize;
		}

		public String mainPageUrl() {
			return mainPageUrl;
		}

		public String environment() {
			return environment;
		}
	}

	public static final class CurseForgeEntry {
		private String downloadUrl;
		private String fileVersion;
		private String fileName;
		private String fileSize;
		private String projectPageUrl;
		private int fileId;

		private CurseForgeEntry() {}

		private CurseForgeEntry(CurseForgeAPI info) {
			downloadUrl = info.downloadUrl();
			fileVersion = info.fileVersion();
			fileName = info.fileName();
			fileSize = info.fileSize();
			projectPageUrl = info.projectPageUrl();
			fileId = info.fileId();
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

		public String fileSize() {
			return fileSize;
		}

		public String projectPageUrl() {
			return projectPageUrl;
		}

		/** See {@link CurseForgeAPI#browserDownloadUrl()}. */
		public String browserDownloadUrl() {
			return CurseForgeAPI.browserDownloadUrl(projectPageUrl, fileId);
		}
	}
}
