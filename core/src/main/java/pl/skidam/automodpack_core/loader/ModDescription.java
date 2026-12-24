package pl.skidam.automodpack_core.loader;

import java.util.List;
import java.util.zip.ZipFile;

/**
 * How a mod jar introduces itself. Whoever made the jar wrote all of it, so none of it proves anything. Texts are empty
 * and {@code environment} is {@link ModEnvironment#UNKNOWN} where the jar says nothing.
 */
public record ModDescription(
		String name,
		String version,
		List<String> authors,
		ModEnvironment environment,
		List<String> needs,
		String text) {
	public ModDescription {
		authors = List.copyOf(authors);
		needs = List.copyOf(needs);
	}

	/** Null when the archive does not describe a mod. */
	public static ModDescription read(ZipFile zip) {
		return FileInspection.describe(zip);
	}
}
