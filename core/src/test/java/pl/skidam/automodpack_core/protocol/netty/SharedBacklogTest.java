package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Runs lanes against a simulated link in steps of 1 ms. */
class SharedBacklogTest {
	private static final int LANES = 5;

	private long millis;
	private long unsent;
	private long unconfirmed;

	/** {@code roundTrip} above 0 models a queue that holds bytes until the peer confirms them. */
	@ParameterizedTest
	@CsvSource({"200, 0", "1000, 0", "6000, 0", "15000, 0", "300, 150", "1000, 150", "6000, 100", "6000, 250",
			"1000, 300"})
	void lanesFillTheLinkEvenlyAndLeaveLittleQueued(long bytesPerMilli, int roundTrip) {
		SharedBacklog backlog = new SharedBacklog(() -> unsent + unconfirmed, () -> millis * 1_000_000 + 1);
		for (int lane = 0; lane < LANES; lane++) backlog.laneWaits();
		ArrayDeque<Long> inFlight = new ArrayDeque<>();
		long[] perLane = new long[LANES];
		long sent = 0;
		long worstWait = 0;
		int warmUp = 5000;
		int end = 15000;
		for (millis = 0; millis < end; millis++) {
			for (int lane = 0; lane < LANES; lane++) {
				if (millis % 20 != lane * 3) continue;
				backlog.sample();
				long granted = backlog.take(512 * 1024, 0);
				unsent += granted;
				if (millis >= warmUp) perLane[lane] += granted;
			}
			long out = Math.min(unsent, bytesPerMilli);
			unsent -= out;
			unconfirmed += out;
			inFlight.add(out);
			if (inFlight.size() > roundTrip) unconfirmed -= inFlight.remove();
			worstWait = Math.max(worstWait, unsent / bytesPerMilli);
			if (millis >= warmUp) sent += out;
		}
		double used = (double) sent / (bytesPerMilli * (end - warmUp));
		assertTrue(used > 0.9, "used " + used + " of the link");
		// On a very slow link even the smallest window, doubled once, takes longer than that.
		long allowed = Math.max(300, 2 * SharedBacklog.MIN_WINDOW_BYTES / bytesPerMilli);
		assertTrue(worstWait <= allowed, "a game packet waited " + worstWait + " ms");
		for (long lane : perLane) assertTrue(lane * LANES > sent / 2, "one lane starved");
	}
}
