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

	private final ModrinthSha512Cache modrinthSha512Cache;

	public PlatformCache(Path cacheFile) throws IOException {
		this(cacheFile, null);
	}

	public PlatformCache(Path cacheFile, ModrinthSha512Cache modrinthSha512Cache) throws IOException {
		super(cacheFile, "platform");
		this.modrinthSha512Cache = modrinthSha512Cache;
		Path parent = this.cacheFile.getParent();
		if (parent != null) Files.createDirectories(parent);
		syncFromDisk();
	}

	public String modrinthSha512(String sha1) {
		return modrinthSha512Cache == null ? null : modrinthSha512Cache.get(sha1);
	}

	public void putModrinthSha512(String sha1, String sha512) {
		if (modrinthSha512Cache != null) modrinthSha512Cache.put(sha1, sha512);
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
			String page = mainPageUrl != null || previous == null ? mainPageUrl : previous.mainPageUrl;
			String environment = info.environment();
			// An answer that names no environment never erases one a richer answer gave.
			if ((environment == null || environment.isBlank()) && previous != null && previous.environment != null
					&& !previous.environment.isBlank()) {
				environment = previous.environment;
			}
			ModrinthEntry entry = new ModrinthEntry(
					info.downloadUrl(), info.fileVersion(), info.fileName(), info.fileSize(), page, environment);
			writeRecord(normalizedHash, new Record(normalizedHash, entry, record.curseforge, record.availability));
		}
	}

	public void putCurseForge(String sha1, CurseForgeAPI info) {
		if (sha1 == null || sha1.isBlank() || info == null) return;
		String normalizedHash = sha1.toLowerCase(Locale.ROOT);
		synchronized (lock(normalizedHash)) {
			Record record = readOrCreateRecord(normalizedHash);
			CurseForgeEntry entry = new CurseForgeEntry(
					info.downloadUrl(), info.fileVersion(), info.fileName(), info.fileSize(), info.projectPageUrl(),
					info.fileId());
			writeRecord(normalizedHash, new Record(normalizedHash, record.modrinth, entry, record.availability));
		}
	}

	/** Remembers what the platforms last said about each file, for when they cannot be asked. */
	void putAvailability(Map<String, Availability> verdicts) {
		verdicts.forEach((sha1, availability) -> {
			synchronized (lock(sha1)) {
				Record record = readOrCreateRecord(sha1);
				if (record.availability == availability) return;
				writeRecord(sha1, new Record(sha1, record.modrinth, record.curseforge, availability));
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
		if (modrinthSha512Cache != null) modrinthSha512Cache.remove(normalizedHash);
	}

	private Record readOrCreateRecord(String normalizedHash) {
		Record record = sanitize(readRecord(normalizedHash));
		return record != null ? record : new Record(normalizedHash, null, null, null);
	}

	/** An unlisted CurseForge project has no usable public page: only the page goes, the rest of the entry stays. */
	private Record sanitize(Record record) {
		if (record == null || record.curseforge == null
				|| !CurseForgeAPI.isPlaceholderProjectPage(record.curseforge.projectPageUrl)) {
			return record;
		}
		CurseForgeEntry listed = record.curseforge;
		return new Record(
				record.sha1, record.modrinth,
				new CurseForgeEntry(
						listed.downloadUrl, listed.fileVersion, listed.fileName, listed.fileSize, null, listed.fileId),
				record.availability);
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
		// Arguments evaluate left to right, so each entry reads its fields in the order writeValue wrote them.
		String sha1 = readString(in);
		ModrinthEntry modrinth = in.readBoolean()
				? new ModrinthEntry(
						readString(in), readString(in), readString(in), in.readLong(), readString(in), readString(in))
				: null;
		CurseForgeEntry curseforge = in.readBoolean()
				? new CurseForgeEntry(
						readString(in), readString(in), readString(in), readString(in), readString(in), in.readInt())
				: null;
		String availability = readString(in);
		return new Record(sha1, modrinth, curseforge, availability == null ? null : Availability.valueOf(availability));
	}

	@Override
	protected boolean belongsTo(Record record, String key) {
		return key.equals(record.sha1);
	}

	public record Record(String sha1, ModrinthEntry modrinth, CurseForgeEntry curseforge, Availability availability) {
		/** A file nobody classified yet still counts as a platform's when a lookup once found it there. */
		private Availability lastAvailability() {
			if (availability != null) return availability;
			if (modrinth != null && modrinth.downloadUrl != null) return Availability.DOWNLOAD;
			if (curseforge == null) return null;
			if (curseforge.downloadUrl != null) return Availability.DOWNLOAD;
			return curseforge.browserDownloadUrl() != null ? Availability.BROWSER : null;
		}
	}

	public record ModrinthEntry(
			String downloadUrl,
			String fileVersion,
			String fileName,
			long fileSize,
			String mainPageUrl,
			String environment) {}

	public record CurseForgeEntry(
			String downloadUrl,
			String fileVersion,
			String fileName,
			String fileSize,
			String projectPageUrl,
			int fileId) {
		/** See {@link CurseForgeAPI#browserDownloadUrl()}. */
		public String browserDownloadUrl() {
			return CurseForgeAPI.browserDownloadUrl(projectPageUrl, fileId);
		}
	}
}
