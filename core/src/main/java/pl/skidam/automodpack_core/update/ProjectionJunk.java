package pl.skidam.automodpack_core.update;

import java.util.Locale;
import java.util.Set;

/** OS and file-browser litter that is never pack content unless the pack ships that exact path; removed best effort. */
final class ProjectionJunk {
	private static final Set<String> NAMES = Set.of(".ds_store", "thumbs.db", "ehthumbs.db", "ehthumbs_vista.db", "desktop.ini", ".directory");
	private ProjectionJunk() {}

	static boolean isJunk(String relativePath) {
		String name = relativePath.substring(relativePath.lastIndexOf('/') + 1);
		return NAMES.contains(name.toLowerCase(Locale.ROOT)) || name.startsWith("._") || name.startsWith(".nfs");
	}
}
