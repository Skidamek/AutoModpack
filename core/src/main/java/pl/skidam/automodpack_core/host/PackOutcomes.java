package pl.skidam.automodpack_core.host;

import java.util.List;
import java.util.Optional;

import pl.skidam.automodpack_core.change.GenerationDiff;
import pl.skidam.automodpack_core.export.LauncherPacks;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.Refusal;
import pl.skidam.automodpack_core.modpack.boot.BootReport;
import pl.skidam.automodpack_core.modpack.candidate.ExcludedCandidate;
import pl.skidam.automodpack_core.modpack.candidate.ModpackCandidate;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationPatchNotes;
import pl.skidam.automodpack_core.modpack.generation.JournalEntry;
import pl.skidam.automodpack_core.modpack.generation.PackDocument;
import pl.skidam.automodpack_core.utils.HashUtils;
import pl.skidam.automodpack_core.utils.Throwables;

/** What the {@link ModpackExecutor}'s operations answer: one sealed result per operation, and what a committed one carries. */
public final class PackOutcomes {
	/** Starts the guard of a first version, which names its files: every preview of one makes up a new pack id, so the usual guard never matches again. */
	static final String FIRST_VERSION = "first:";

	private PackOutcomes() {}

	public record CandidateSummary(int files, List<ExcludedCandidate> excluded) {
		public CandidateSummary {
			if (files < 0) throw new IllegalArgumentException("Negative generation summary count");
			excluded = List.copyOf(excluded);
		}

		public int exclusions() {
			return excluded.size();
		}

		static CandidateSummary from(ModpackCandidate candidate) {
			return new CandidateSummary(PackAbsences.fileCount(candidate.manifest()), candidate.exclusions());
		}
	}

	/**
	 * A scanned candidate. {@code contentToken} names its files alone and is what history and reverts record;
	 * {@code guardToken} names everything it would publish, so a guarded publication catches group and editable edits too.
	 */
	public record CandidateState(
			Optional<PackDocument> parent,
			String contentToken,
			String guardToken,
			GenerationDiff diff,
			CandidateSummary summary,
			BootReport boot,
			Optional<GenerationPatchNotes.Source> patchNotesSource) {
		public CandidateState {
			if (!HashUtils.isCanonicalSha1(contentToken)) {
				throw new IllegalArgumentException("Invalid candidate content token");
			}
			if (!HashUtils.isCanonicalSha1(guardToken)) {
				throw new IllegalArgumentException("Invalid candidate guard token");
			}
		}

		/** The guard for a player who reviews before publishing: it exists for the first version too. */
		String reviewGuard() {
			return parent.isPresent() ? guardToken : FIRST_VERSION + contentToken;
		}

		CandidateState withPatchNotesSource(GenerationPatchNotes.Source source) {
			return new CandidateState(parent, contentToken, guardToken, diff, summary, boot, Optional.of(source));
		}
	}

	/** The refusal every outcome shares; each result family stays a separate sealed type so a publication result cannot pass for a preview. */
	public record Rejected(Refusal refusal)
			implements PreviewResult, RevertResult, PublishResult, LoadResult, ReplaceNotesResult, PacksResult {
		static Rejected of(String detail) {
			return new Rejected(new Refusal(detail, null));
		}

		static Rejected of(Exception failure) {
			return new Rejected(new Refusal(Throwables.detail(failure), failure));
		}

		public String detail() {
			return refusal.detail();
		}

		public Throwable cause() {
			return refusal.cause();
		}
	}

	/**
	 * What every outcome that committed a generation carries. A failed live swap of its hosting view is reported here
	 * instead of failing the durable commit.
	 */
	public record Commit(
			PackDocument current,
			List<String> warnings,
			GenerationHosting hosting,
			Throwable hostingSwapFailure) {
		Commit(PackDocument current, GenerationHosting hosting, String... warnings) {
			this(current, List.of(warnings), hosting, null);
		}

		/** The same commit carrying its failed hosting swap; the swap failure never changes what was committed. */
		Commit unserved(Throwable failure) {
			return new Commit(current, warnings, hosting, failure);
		}

		private void requireContent(CandidateState state) {
			if (!current.contentToken().equals(state.contentToken())) {
				throw new IllegalArgumentException("Committed generation content does not match the candidate");
			}
		}
	}

	/** An outcome that committed a generation, whose hosting view the host must serve. */
	public interface CommittedOutcome {
		Commit commit();

		CommittedOutcome with(Commit commit);

		default PackDocument current() {
			return commit().current();
		}

		default GenerationHosting hosting() {
			return commit().hosting();
		}

		default Throwable hostingSwapFailure() {
			return commit().hostingSwapFailure();
		}
	}

	public sealed interface PreviewResult permits PreviewReady, Rejected {}

	/** A ready preview carrying the absence that would refuse its publication; an unpublishable candidate previews truthfully. */
	public record PreviewReady(CandidateState state, Optional<PackAbsence> absence) implements PreviewResult {
		public PreviewReady {
			if (state.patchNotesSource().isEmpty()) {
				throw new IllegalArgumentException("Preview result requires a resolved patch-note source");
			}
		}
	}

	public sealed interface RevertResult permits Reverted, Rejected {}

	public record Reverted(long targetSeq, Commit commit) implements RevertResult, CommittedOutcome {
		public Reverted {
			if (targetSeq < 1) throw new IllegalArgumentException("Invalid rollback target sequence");
		}

		@Override
		public Reverted with(Commit commit) {
			return new Reverted(targetSeq, commit);
		}
	}

	public sealed interface PublishResult permits Published, NoChanges, PublishResult.NothingToPublish, Rejected {

		/** A truthful scan that must not be published; a state, not a failure, so boot logs it and keeps running. */
		record NothingToPublish(PackAbsence absence) implements PublishResult {}
	}

	public record Published(CandidateState state, Commit commit) implements PublishResult, CommittedOutcome {
		public Published {
			commit.requireContent(state);
			if (state.patchNotesSource().isEmpty()) {
				throw new IllegalArgumentException("Published generation requires a resolved patch-note source");
			}
		}

		@Override
		public Published with(Commit commit) {
			return new Published(state, commit);
		}
	}

	public record NoChanges(CandidateState state, Commit commit) implements PublishResult, CommittedOutcome {
		public NoChanges {
			commit.requireContent(state);
			if (state.patchNotesSource().isPresent()) {
				throw new IllegalArgumentException("No-change result cannot resolve patch notes");
			}
		}

		@Override
		public NoChanges with(Commit commit) {
			return new NoChanges(state, commit);
		}
	}

	public sealed interface LoadResult permits Loaded, LoadResult.NothingPublished, Rejected {

		/** No generation was ever published, which is the same state a refused publication leaves behind. */
		record NothingPublished(PackAbsence absence) implements LoadResult {}
	}

	public record Loaded(Commit commit) implements LoadResult, CommittedOutcome {
		@Override
		public Loaded with(Commit commit) {
			return new Loaded(commit);
		}
	}

	public sealed interface PacksResult permits PacksExported, Rejected {}

	/** The written packs and the ids of the groups that are not in them. */
	public record PacksExported(LauncherPacks packs, List<String> leftOutGroups) implements PacksResult {}

	public sealed interface ReplaceNotesResult permits NotesReplaced, Rejected {}

	public record NotesReplaced(JournalEntry entry, Commit commit) implements ReplaceNotesResult, CommittedOutcome {
		public NotesReplaced {
			if (entry.notes().isBlank()) throw new IllegalArgumentException("Replaced patch notes are empty");
		}

		@Override
		public NotesReplaced with(Commit commit) {
			return new NotesReplaced(entry, commit);
		}
	}
}
