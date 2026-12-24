package pl.skidam.automodpack_core.host;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.modpack.ClientPlatform;
import pl.skidam.automodpack_core.modpack.GroupSelectionMode;
import pl.skidam.automodpack_core.modpack.ModpackJsons.CompleteModpackContentFields.CategoryFields;
import pl.skidam.automodpack_core.modpack.group.GroupManifest;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.netty.ActivityTracker;

/** What the Server screen and the server say to each other, as JSON on one play channel. */
public final class ServerScreenJsons {
	/** The screen version a client names while joining; the server offers its screen only to a client with the same one. */
	public static final byte VERSION = 1;
	/** A serverbound payload is at most 32767 bytes in vanilla. */
	public static final int MAX_REQUEST_BYTES = 32767;
	/** A clientbound payload is at most 1 MiB in vanilla. */
	public static final int MAX_REPLY_BYTES = 1048576;
	/** Notes of this length fit a request even when JSON escapes every character as six bytes. */
	public static final int MAX_NOTES = 2000;
	/** The {@link Reply#id} of the reply that opens the screen, which answers no request. */
	public static final int OPEN = 0;

	private ServerScreenJsons() {}

	public enum Action {
		STATE,
		PREVIEW,
		PUBLISH,
		REVERT,
		HISTORY,
		VERSION,
		/** Replaces the current version's patch notes. */
		NOTES,
		/** Measures the published versions' files and what keeping the newest {@link Request#seq} would delete. */
		STORAGE,
		CLEANUP,
		GROUPS,
		/** One group with its files, or every file of the pack without a {@link Request#group}. */
		GROUP,
		IMPORT,
		RELOAD,
		START,
		STOP,
		RESTART,
		SHARE
	}

	public enum Result {
		OK,
		NO_CHANGES,
		/** The pack is not what the reviewed preview showed; nothing was changed. */
		CHANGED,
		/** Another modpack operation is running; nothing was changed. */
		BUSY,
		/** The player may not manage this server. */
		DENIED,
		FAILED
	}

	public static final class Request {
		public int id;
		public Action action;
		/** The version to preview, open or go back to; 0 previews the next version. For storage, how many versions to keep. */
		public long seq;
		/** What the preview the player confirmed was made from. */
		public String guard;
		public String notes;
		public HostCommands.Notice notice;
		public String group;
		public String packId;
		public boolean share;
		/** How far back the activity in the answered state reaches; half an hour when absent. */
		public ActivityTracker.Range range;
	}

	public static final class Reply {
		public int id;
		public Result result;
		public String detail;
		public State state;
		public Preview preview;
		public History history;
		public Version version;
		public Storage storage;
		public List<Group> groups;
		/** The categories those groups are sorted into. */
		public Map<String, CategoryFields> categories;
		public GroupDetail group;
		/** The folders an import could add as groups. */
		public List<String> newFolders;
		/** The groups an import added. */
		public List<String> imported;
		/** Whether a reloaded setting waits for the host to restart. */
		public boolean restartNeeded;

		/** Refuses an answer the screens cannot draw, so a broken server costs one answer and not the game. */
		public Reply validated() {
			Objects.requireNonNull(result, "result");
			if (state != null) state.validate();
			if (preview != null) {
				preview.changes = preview.changes.validated();
				if (preview.groupNames != null) preview.groupNames = Map.copyOf(preview.groupNames);
				for (Problem problem : preview.problems) {
					Objects.requireNonNull(problem.headline, "problem");
					problem.lines = List.copyOf(problem.lines);
				}
			}
			if (history != null) {
				for (Entry entry : history.entries) {
					Instant.parse(entry.createdAt);
					Objects.requireNonNull(entry.notes, "notes");
				}
			}
			if (version != null) {
				version.changes = version.changes.validated();
				if (version.restore != null) version.restore = version.restore.validated();
			}
			if (groups != null) {
				groupManifest();
				newFolders = List.copyOf(newFolders);
			}
			if (group != null) {
				group.files = group.files.validated();
				if (group.rules != null) group.rules.validate();
				group.groupNames = Map.copyOf(group.groupNames);
			}
			if (imported != null) imported = List.copyOf(imported);
			return this;
		}

		/** The listed groups as the group screens read them, without their files. */
		public GroupManifest groupManifest() {
			Map<String, GroupManifest.Category> sections = new LinkedHashMap<>();
			categories.forEach(
					(id, category) -> sections
							.put(id, new GroupManifest.Category(category.name, category.description, category.pick)));
			Map<String, GroupManifest.Group> members = new LinkedHashMap<>();
			for (Group entry : groups) {
				Set<ClientPlatform> platforms = entry.platforms.stream()
						.map(ClientPlatform::parse)
						.collect(Collectors.toSet());
				members.put(
						Objects.requireNonNull(entry.id, "group"),
						new GroupManifest.Group(
								entry.name, entry.description, entry.category, entry.selection, entry.requires,
								platforms, Map.of(), entry.conflicts));
			}
			return new GroupManifest(null, null, null, null, null, null, sections, members);
		}
	}

	public static final class State {
		/** What the screen offers right now; the server still checks every request by itself. */
		public Set<Action> allowed = new LinkedHashSet<>();
		/** The kind of absence and its English wording, when nothing is served. */
		public String absence;
		public String absenceDetail;
		public boolean running;
		/** Whether something outside this server serves the files, so it has nothing to start or stop. */
		public boolean external;
		public boolean busy;
		/** The pack's id when the pack has no name. */
		public String packName;
		public boolean unnamed;
		public String createdAt;
		public int files;
		public long bytes;
		public List<String> leftOut = new ArrayList<>();
		/** Null when players have nothing to join for. */
		public String fingerprint;
		/** Only for the player whose world this is. */
		public Sharing sharing;
		public long requests;
		public long sentBytes;
		public long refusedRequests;
		/** The server's clock, which every time in the activity is measured against. */
		public long now;
		public long rangeMillis;
		/** When the current version was published, or 0 when this server did not publish it. */
		public long publishedMillis;
		/** Bytes per second right now. */
		public long speed;
		/** Bytes per second over the range, oldest first. */
		public long[] speeds = {};
		public List<Download> downloads = new ArrayList<>();

		private void validate() {
			allowed.remove(null);
			leftOut = List.copyOf(leftOut);
			downloads = List.copyOf(downloads);
			for (Download download : downloads) download.transfers = List.copyOf(download.transfers);
			if (!downloads.isEmpty() && (rangeMillis <= 0 || speeds.length == 0)) {
				throw new IllegalArgumentException("downloads without a time range");
			}
			if (packName != null) Instant.parse(createdAt);
			if (fingerprint != null) NetUtils.normalizeFingerprint(fingerprint);
			if (sharing != null) {
				Objects.requireNonNull(sharing.packId, "shared pack");
				Objects.requireNonNull(sharing.packName, "shared pack name");
			}
		}
	}

	public static final class Sharing {
		public String packId;
		public String packName;
		public boolean shared;
	}

	public static final class Download {
		/** Null when the server does not know who is downloading. */
		public String player;
		/** The file on its way right now, or null. */
		public String file;
		public long bytes;
		public long lastMillis;
		/** When the player last asked for the pack's current version, or 0. */
		public long checkedMillis;
		/** Whether the player has not asked since the current version was published. */
		public boolean behind;
		/** The downloads in the range, oldest first. */
		public List<Transfer> transfers = new ArrayList<>();
	}

	public static final class Transfer {
		public long start;
		public long end;
		public long bytes;
	}

	public static final class Preview {
		public String guard;
		public int added;
		public int modified;
		public int removed;
		public ChangeSet changes;
		public int hiddenChanges;
		public Map<String, String> groupNames;
		/** Whether publishing without notes uses the ones waiting in the patch notes file. */
		public boolean notesFromFile;
		public List<Problem> problems = new ArrayList<>();
		/** Why publishing this would be refused, or null. */
		public String refusal;
	}

	public static final class Problem {
		public String headline;
		public List<String> lines;
		public boolean byDefault;
	}

	public static final class History {
		public long currentSeq;
		/** What changing the notes or deleting old files is guarded with. */
		public String guard;
		/** Whether changing the notes to nothing takes them from patch-notes.md. */
		public boolean notesFromFile;
		/** Oldest first. */
		public List<Entry> entries = new ArrayList<>();
	}

	public static final class Entry {
		public long seq;
		public String createdAt;
		public String notes;
		public int added;
		public int changed;
		public int removed;
		public boolean restorable;
	}

	public static final class Storage {
		public long files;
		public long bytes;
		public long deletedFiles;
		public long deletedBytes;
		public int lostVersions;
	}

	public static final class Group {
		public String id;
		public String name;
		public String description;
		public String category;
		public Set<String> requires;
		public Set<String> conflicts;
		public Set<String> platforms;
		public GroupSelectionMode selection;
		public boolean published;
		public int files;
		public long bytes;
		public boolean missingFolder;
	}

	public static final class GroupDetail {
		/** What server.toml says about the group, or null when it does not name it. */
		public GroupRules rules;
		/** Whether players still get the group although server.toml no longer names it. */
		public boolean undeclared;
		public ChangeSet files;
		public int hiddenFiles;
		public Map<String, String> groupNames;
	}

	/** Which files a group is made of, and what players may do with them; the pack's own rules are part of the group's. */
	public static final class GroupRules {
		public boolean leavesOutServerMods;
		public Set<String> fromServer = Set.of();
		public Set<String> exclude = Set.of();
		public Set<String> editable = Set.of();
		public Set<String> merge = Set.of();

		private void validate() {
			fromServer = Set.copyOf(fromServer);
			exclude = Set.copyOf(exclude);
			editable = Set.copyOf(editable);
			merge = Set.copyOf(merge);
		}
	}

	public static final class Version {
		public String notes;
		public ChangeSet changes;
		public int hiddenChanges;
		/** What going back to this version changes, or null when that is not possible. */
		public ChangeSet restore;
		public int hiddenRestore;
	}
}
