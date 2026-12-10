package pl.skidam.automodpack_core.modpack.candidate;

import java.nio.file.Path;

public final class SourceChangedException extends CandidateBuildException {
	public SourceChangedException(Path source) {
		super("Source changed while being snapshotted: " + source);
	}
}
