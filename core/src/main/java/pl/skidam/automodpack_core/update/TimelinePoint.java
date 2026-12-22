package pl.skidam.automodpack_core.update;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import pl.skidam.automodpack_core.update.ClientStateJournal.Kind;
import pl.skidam.automodpack_core.update.ClientStateJournal.Snapshot;
import pl.skidam.automodpack_core.update.StateHistory.SnapshotView;
import pl.skidam.automodpack_core.update.StateHistory.TimelineState;

/**
 * One row of the timeline screen. {@code made} is what the event that made this state changed; when nothing before it is
 * kept ({@code start}), it is instead everything the state holds, as added. {@code goingBack} is what returning to it
 * would change now. {@code beforeInstall} marks the state a pack was first installed over. The timeline is one line
 * without branches: a change made after going back is its newest point, and {@code wentBackTo} is then the event of the
 * point it started from, or null when that is simply the point below.
 */
public record TimelinePoint(
		TimelineState state,
		boolean start,
		boolean beforeInstall,
		InstanceChanges made,
		InstanceChanges goingBack,
		Snapshot wentBackTo) {
	/** The snapshot whose event made this state, which says when and why. */
	public Snapshot event() {
		return state.origin().snapshot();
	}

	/** The newest snapshot of this state, the one to go back to. */
	public SnapshotView view() {
		return state.latest();
	}

	/** Every point of the timeline, newest first. */
	static List<TimelinePoint> read(ClientStorage storage) throws IOException {
		List<SnapshotView> views = StateHistory.views(storage);
		InstanceChanges.Reader changes = new InstanceChanges.Reader(storage);
		List<TimelinePoint> points = new ArrayList<>();
		List<TimelineState> states = StateHistory.states(views);
		for (int row = 0; row < states.size(); row++) {
			TimelineState state = states.get(row);
			TimelineState below = row + 1 < states.size() ? states.get(row + 1) : null;
			SnapshotView origin = state.origin();
			Snapshot event = origin.snapshot();
			boolean start = origin == views.get(0) || event.replaced() != null;
			points.add(
					new TimelinePoint(
							state, start, event.kind() == Kind.LIVE && cameBeforeInstall(views, event),
							changes.read(
									start ? StateHistory.diff(null, event.tree(), Map.of(), false) : origin.diffs()),
							changes.read(state.latest().restoreDiff()),
							start ? null : wentBackTo(views, states, origin, below)));
		}
		return List.copyOf(points);
	}

	private static Snapshot wentBackTo(
			List<SnapshotView> views,
			List<TimelineState> states,
			SnapshotView origin,
			TimelineState below) {
		int before = views.indexOf(origin) - 1;
		while (before > 0 && views.get(before).unchanged()) before--;
		SnapshotView started = views.get(before);
		if (started.snapshot().kind() != Kind.RESTORE || below.views().contains(started)) return null;
		for (TimelineState state : states) {
			if (state.views().contains(started)) return state.origin().snapshot();
		}
		return null;
	}

	/** An apply records the state it found and the one it made under the same transaction. */
	private static boolean cameBeforeInstall(List<SnapshotView> views, Snapshot event) {
		for (SnapshotView view : views) {
			Snapshot other = view.snapshot();
			if (other.kind() == Kind.INSTALL && other.transactionId().equals(event.transactionId())) return true;
		}
		return false;
	}
}
