package pl.skidam.automodpack_core.loader;

import java.util.List;

/**
 * One rule a mod's metadata declares about another mod, as far as it can stop a client from starting. {@code ranges}
 * are the raw version ranges in the loader's own syntax, of which one has to match; none means any version.
 */
public record ModRequirement(Kind kind, String modId, List<String> ranges) {
	public enum Kind {
		/** The other mod has to be there in a matching version. */
		REQUIRED,
		/** The other mod may be absent, but a version outside the range stops the game. */
		OPTIONAL,
		/** The other mod must not be there in a matching version. */
		INCOMPATIBLE
	}

	public ModRequirement {
		ranges = ranges == null ? List.of() : List.copyOf(ranges);
	}
}
