package pl.skidam.automodpack_core.screen;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** Read-and-act view for the manual browser-download screen when a host omits CurseForge opt-out files. */
public interface ManualDownloadView {

	record Item(String logicalPath, String fileName, String sha1, long size, String downloadUrl) {
		public Item {
			logicalPath = Objects.requireNonNull(logicalPath, "logicalPath");
			fileName = Objects.requireNonNull(fileName, "fileName");
			sha1 = Objects.requireNonNull(sha1, "sha1");
			downloadUrl = Objects.requireNonNull(downloadUrl, "downloadUrl");
			if (size < 0) throw new IllegalArgumentException("Negative manual download file size");
		}
	}

	List<Item> items();

	boolean isResolved(String sha1);

	int resolvedCount();

	int totalCount();

	Path watchDirectory();

	/** False while the OS refuses to list the watched folder, so only offered files can arrive. */
	boolean watchReadable();

	/** Checks files the player hands over directly, such as ones dropped on the window. */
	void offer(Collection<Path> files);

	void openItemUrl(Item item);

	void openAllUrls();

	/** True when the system could not open a link the player last asked for, so the links must be handed over instead. */
	boolean linksFailed();

	void openWatchDirectory();

	/** True once the update behind this view ended without these files. */
	boolean isCancelled();
}
