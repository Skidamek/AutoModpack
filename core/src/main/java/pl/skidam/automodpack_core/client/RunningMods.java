package pl.skidam.automodpack_core.client;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The modpack jars this game process runs. The boot records what it loaded; a live load that went fully in moves the
 * record to the jars it put in; one that failed part way loses it until the next start. A live load is planned against
 * this record, not the files the last apply replaced, so a change the game never loaded, or one the player walked back
 * through the timeline, is still read right.
 */
final class RunningMods {
	/** A pack jar in the game: its content, its main id and all ids. */
	record Jar(String logicalPath, String sha1, String id, Set<String> ids) {
		Jar {
			ids = ids == null ? Set.of() : Set.copyOf(ids);
		}
	}

	private static volatile List<Jar> jars;
	/** Jars this game ran and a live load turned off, by main id; the process still has their code. */
	private static volatile Map<String, Jar> turnedOff = Map.of();
	private static volatile boolean lost;

	private RunningMods() {}

	/** The boot loaded these projection jars. */
	static void booted(List<Jar> loaded) {
		jars = List.copyOf(loaded);
		turnedOff = Map.of();
		lost = false;
	}

	/** A live load put the game on exactly these jars and turned {@code off} off. */
	static void loaded(List<Jar> now, List<Jar> off) {
		Map<String, Jar> parked = new HashMap<>(turnedOff);
		for (Jar jar : off) parked.put(jar.id(), jar);
		for (Jar jar : now) {
			if (jar.id() != null) parked.remove(jar.id());
		}
		turnedOff = Map.copyOf(parked);
		jars = List.copyOf(now);
	}

	/** Whether this game turned off exactly this jar, so it is turned back on instead of added again. */
	static boolean isTurnedOff(String id, String sha1) {
		Jar jar = turnedOff.get(id);
		return jar != null && jar.sha1().equals(sha1);
	}

	/** A live load went part way: what runs is unknown until the next start. */
	static void lose() {
		lost = true;
	}

	static boolean isLost() {
		return lost;
	}

	/** The pack jars the game runs; null when no boot recorded them (tests), and the files on disk stand in. */
	static List<Jar> currentOrNull() {
		return jars;
	}

	/** Test seam: one unit test stands in for several boots of the same process. */
	static void reset() {
		jars = null;
		turnedOff = Map.of();
		lost = false;
	}
}
