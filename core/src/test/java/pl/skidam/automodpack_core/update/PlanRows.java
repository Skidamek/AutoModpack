package pl.skidam.automodpack_core.update;

import java.util.Comparator;
import java.util.List;

import pl.skidam.automodpack_core.update.UpdatePlan.Content;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.OperationType;
import pl.skidam.automodpack_core.update.UpdatePlan.PreservationProof;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;

/** Old row-shaped builders for test plans; they compile to the one durable FileEdit shape. */
public final class PlanRows {
	private PlanRows() {}

	public static List<FileEdit> preservations(UpdatePlan plan) {
		return plan.files()
				.stream()
				.filter(
						file -> file.preservation() != null
								&& (!file.landed() || file.preservation() == PreservationProof.PLAYER_CONSENT))
				.sorted(
						Comparator.comparingInt((FileEdit file) -> file.root().ordinal())
								.thenComparing(FileEdit::relativePath))
				.toList();
	}

	public static List<FileEdit> baselineCaptures(UpdatePlan plan) {
		return plan.files()
				.stream()
				.filter(file -> file.root() == Root.GAME_DIR && file.hasWork())
				.sorted(
						Comparator.comparingInt((FileEdit file) -> file.root().ordinal())
								.thenComparing(FileEdit::relativePath))
				.toList();
	}

	public static FileEdit operation(
			Root root,
			String relativePath,
			OperationType type,
			String hash,
			long size,
			String expectedExistingHash) {
		return operation(root, "", relativePath, type, hash, size, expectedExistingHash);
	}

	public static FileEdit operation(
			Root root,
			String overlayPackId,
			String relativePath,
			OperationType type,
			String hash,
			long size,
			String expectedExistingHash) {
		Content before = expectedExistingHash == null ? null : new Content(expectedExistingHash, -1);
		if (type == OperationType.DELETE) {
			return new FileEdit(
					root, overlayPackId, relativePath, before, null,
					expectedExistingHash == null ? Boolean.FALSE : null, null, null, null);
		}
		return new FileEdit(
				root, overlayPackId, relativePath, before, new Content(hash, size),
				expectedExistingHash == null ? Boolean.TRUE : null, null, null, null);
	}

	public static FileEdit projected(Root root, String relativePath, boolean present, String hash, long size) {
		return projected(root, "", relativePath, present, hash, size);
	}

	public static FileEdit projected(
			Root root,
			String overlayPackId,
			String relativePath,
			boolean present,
			String hash,
			long size) {
		Content content = present ? new Content(hash, size) : null;
		return new FileEdit(root, overlayPackId, relativePath, content, content, Boolean.TRUE, null, null, null);
	}

	public static FileEdit preservation(Root root, String relativePath, String hash, long size) {
		return preservation(root, relativePath, hash, size, PreservationProof.ACTIVE_LEDGER);
	}

	public static FileEdit preservation(
			Root root,
			String relativePath,
			String hash,
			long size,
			PreservationProof proof) {
		return new FileEdit(root, relativePath, new Content(hash, size), null, Boolean.TRUE, proof, null, null);
	}

	public static FileEdit baseline(Root root, String relativePath, String hash, long size, boolean absent) {
		return absent ? new FileEdit(root, relativePath, null, null, Boolean.TRUE, null, null, null)
				: new FileEdit(
						root, relativePath, new Content(hash, size), new Content(hash, size), Boolean.TRUE, null, null,
						null);
	}
}
