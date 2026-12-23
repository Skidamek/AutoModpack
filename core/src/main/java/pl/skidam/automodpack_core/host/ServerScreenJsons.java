package pl.skidam.automodpack_core.host;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import pl.skidam.automodpack_core.change.ChangeSet;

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
		STATE, PREVIEW, PUBLISH, REVERT, HISTORY, VERSION, START, STOP, RESTART, SHARE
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

	public enum Source {
		GENERATED, INSTALLED, NONE
	}

	public static final class Request {
		public int id;
		public Action action;
		/** The version to preview, open or go back to; 0 previews the next version. */
		public long seq;
		/** What the preview the player confirmed was made from. */
		public String guard;
		public String notes;
		public HostCommands.Notice notice;
		public String packId;
		public boolean share;
	}

	public static final class Reply {
		public int id;
		public Result result;
		public String detail;
		public State state;
		public Preview preview;
		public History history;
		public Version version;
	}

	public static final class State {
		public Source source;
		/** The kind of absence and its English wording, when nothing is served. */
		public String absence;
		public String absenceDetail;
		/** Whether the host lives in a player's own world. */
		public boolean integrated;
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
		public String fingerprint;
		/** Only for the player whose world this is. */
		public Sharing sharing;
		public List<Download> downloads = new ArrayList<>();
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

	public static final class Version {
		public String notes;
		public ChangeSet changes;
		public int hiddenChanges;
		/** What going back to this version changes, or null when that is not possible. */
		public ChangeSet restore;
		public int hiddenRestore;
	}
}
