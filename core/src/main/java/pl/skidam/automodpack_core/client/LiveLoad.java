package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ClientConfigJsons.ClientConfigFieldsV3;
import pl.skidam.automodpack_core.fs.FileCache;
import pl.skidam.automodpack_core.loader.JarFacts;
import pl.skidam.automodpack_core.loader.LiveModService;
import pl.skidam.automodpack_core.loader.ModFileCache;
import pl.skidam.automodpack_core.loader.ModpackLoadSelection;
import pl.skidam.automodpack_core.screen.LiveLoadStatus;
import pl.skidam.automodpack_core.screen.Prompt;
import pl.skidam.automodpack_core.screen.Prompts;
import pl.skidam.automodpack_core.screen.ScreenManager;
import pl.skidam.automodpack_core.storage.ModpackPathPolicy;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.RestartDemand;
import pl.skidam.automodpack_core.update.UpdatePlan;
import pl.skidam.automodpack_core.update.UpdatePlan.FileEdit;
import pl.skidam.automodpack_core.update.UpdatePlan.Root;
import pl.skidam.automodpack_core.utils.WorkStatus;

/**
 * One mod change carried into the running game by a {@link LiveModService}. It is planned before the commit, while the
 * jars the game runs are still in place, and accepted between the commit's two stages: after every file outside the
 * projection (configs included) is written and before any projection jar changes. The service loads the arriving jars
 * from the object store and turns the leaving ones off, so a restart lands on the same files whatever it did.
 */
final class LiveLoad {
	private static final Logger LOGGER = LogManager.getLogger(LiveLoad.class);
	/** Not part of this change: no service, or the plan changes no pack mod without a relaunch. */
	static final LiveLoad NONE = new LiveLoad(null, List.of(), List.of(), Set.of(), false, false, false, "");

	private final LiveModService.Plan plan;
	private final List<RunningMods.Jar> after;
	private final List<RunningMods.Jar> turnedOff;
	private final Set<String> handledPaths;
	/** Whether mods go in, not only out; the wait screen says which. */
	private final boolean arriving;
	private final boolean alreadyLoaded;
	private final boolean promptDeclined;
	/** Why the service did not take the change, in Hotwire's own words; empty for our own refusals, which only log. */
	private String hotwireSays;
	private boolean refused;
	private boolean loaded;
	private boolean attempted;

	private LiveLoad(LiveModService.Plan plan, List<RunningMods.Jar> after, List<RunningMods.Jar> turnedOff,
			Set<String> handledPaths, boolean arriving, boolean alreadyLoaded, boolean promptDeclined,
			String hotwireSays) {
		this.plan = plan;
		this.after = List.copyOf(after);
		this.turnedOff = List.copyOf(turnedOff);
		this.handledPaths = Set.copyOf(handledPaths);
		this.arriving = arriving;
		this.alreadyLoaded = alreadyLoaded;
		this.promptDeclined = promptDeclined;
		this.hotwireSays = hotwireSays == null ? "" : hotwireSays;
	}

	private static LiveLoad refused(boolean promptDeclined, String hotwireSays) {
		LiveLoad load = new LiveLoad(null, List.of(), List.of(), Set.of(), false, false, promptDeclined, hotwireSays);
		load.refused = true;
		return load;
	}

	/** Whether the running game cannot take this change: the commit then leaves it to a restart. */
	boolean isRefused() {
		return refused;
	}

	/** Changed paths whose restart demand this load satisfies once applied. */
	Set<String> handledPaths() {
		return handledPaths;
	}

	/** Whether {@link #apply()} put every mod in or out. */
	boolean loaded() {
		return loaded;
	}

	/** Applies the planned change; blocks until it is done. True only when every mod went in or out. */
	boolean apply() {
		if (loaded) return true;
		if (refused) return false;
		if (alreadyLoaded) {
			loaded = true;
			return true;
		}
		if (plan == null || attempted) return false;
		attempted = true;
		try {
			WorkStatus.phase(arriving ? WorkStatus.Phase.LOADING_MODS : WorkStatus.Phase.UNLOADING_MODS);
			LiveModService.Result result = plan.accept();
			WorkStatus.phase(WorkStatus.Phase.APPLYING);
			LOGGER.info(
					"Hotwire {} the modpack's mods: {}", result.loaded() ? "loaded" : "did not load all of",
					result.message());
			if (result.loaded()) {
				RunningMods.loaded(after, turnedOff);
				loaded = true;
			} else {
				RunningMods.lose();
				hotwireSays = result.message();
			}
			return loaded;
		} catch (RuntimeException | LinkageError e) {
			LOGGER.error("Hotwire failed to load the modpack's mods", e);
			RunningMods.lose();
			return false;
		}
	}

	/** What the post-update summary says about this load, given the restart demand the rest of the change left. */
	LiveLoadStatus status(RestartDemand demand) {
		if (this == NONE) return LiveLoadStatus.UNAVAILABLE;
		if (loaded) {
			return demand == RestartDemand.NONE ? LiveLoadStatus.loaded() : LiveLoadStatus.loadedWithOtherChanges();
		}
		if (promptDeclined) return LiveLoadStatus.notAccepted();
		return LiveLoadStatus.blocked(hotwireSays);
	}

	/**
	 * The jars leaving, the mods this game turned off that come back, the jars arriving, why Hotwire cannot be asked,
	 * the pack jars the game runs once the change is in, and the projection mod paths the update writes.
	 */
	record ModChange(
			List<RunningMods.Jar> leaving,
			List<String> on,
			List<Path> jars,
			String refusal,
			List<RunningMods.Jar> after,
			Set<String> handledPaths) {
		ModChange {
			leaving = List.copyOf(leaving);
			on = List.copyOf(on);
			jars = List.copyOf(jars);
			refusal = refusal == null ? "" : refusal;
			after = List.copyOf(after);
			handledPaths = Set.copyOf(handledPaths);
		}

		List<String> off() {
			return leaving.stream().map(RunningMods.Jar::id).distinct().toList();
		}

		boolean empty() {
			return leaving.isEmpty() && on.isEmpty() && jars.isEmpty() && refusal.isEmpty();
		}

		static ModChange refuse(String why, Set<String> written) {
			return new ModChange(List.of(), List.of(), List.of(), why, List.of(), written);
		}
	}

	/** Reads a jar's facts: the content's SHA-1 and its best path; null when it cannot be read. */
	@FunctionalInterface
	interface Facts {
		JarFacts read(Path file, String sha1);
	}

	/** Whether {@code update} could go into the running game: a live mod service is installed and the plan allows it. */
	static boolean mayLoad(UpdatePlan update, LiveModService service) {
		return service != null && update != null && update.changesModsLive();
	}

	/** Plans the change with the service; called off the game thread, before the commit. */
	static LiveLoad plan(ClientStorage storage, UpdatePlan update, LiveModService service) {
		if (!mayLoad(update, service)) return NONE;
		FileCache cache = storage.identity().files;
		ModFileCache mods = storage.identity().mods;
		ModChange change = modChange(
				update, ProjectionLoader.projectionModHashes(storage, cache), RunningMods.currentOrNull(),
				storage::objectFile, storage::activePath, (file, sha1) -> {
					try {
						return mods.inspect(file, sha1, cache);
					} catch (IOException | RuntimeException e) {
						LOGGER.warn("Could not read {} for live loading", file, e);
						return null;
					}
				}, shadow(storage, cache, mods));
		if (RunningMods.isLost()) {
			LOGGER.info("Not loading this change live: an earlier live load did not finish, so what runs is unknown");
			return refused(false, "");
		}
		if (!change.refusal().isEmpty()) {
			LOGGER.info("Not loading this change live: {} cannot be read", change.refusal());
			return refused(false, "");
		}
		if (change.empty()) {
			LOGGER.info("The game already runs the mods this change leaves on disk");
			return new LiveLoad(null, change.after(), List.of(), change.handledPaths(), false, true, false, "");
		}
		LOGGER.info(
				"Planning the live load of {} jars, turning off {} and back on {}", change.jars().size(), change.off(),
				change.on());
		try {
			String unavailable = service.refusal();
			if (!unavailable.isEmpty()) {
				LOGGER.info("Hotwire cannot load this change live: {}", unavailable);
				return refused(false, unavailable);
			}
			LiveModService.OpeningPrompt prompt = service.openingPrompt();
			if (prompt != null && !acceptOpeningPrompt(prompt)) {
				LOGGER.info("Hotwire's opening prompt was not accepted; asking for a restart");
				return refused(true, "");
			}
			LiveModService.Plan made = service.plan(change.off(), change.on(), change.jars());
			if (!made.refusal().isEmpty()) {
				LOGGER.info("Hotwire cannot load this change live: {}", made.refusal());
				return refused(false, made.refusal());
			}
			return new LiveLoad(
					made, change.after(), change.leaving(), change.handledPaths(),
					!change.jars().isEmpty() || !change.on().isEmpty(), false, false, "");
		} catch (RuntimeException | LinkageError e) {
			LOGGER.warn("Hotwire could not plan the live load", e);
			return refused(false, "");
		}
	}

	/** Draws Hotwire's opening prompt in AutoModpack's own screen; only the player's accept action accepts it. */
	private static boolean acceptOpeningPrompt(LiveModService.OpeningPrompt prompt) {
		Prompt view = Prompts.hotwireOpening(prompt.title(), prompt.lines(), prompt.waitSeconds(), prompt.acceptText());
		CompletableFuture<String> answered = ScreenManager.show(view);
		try {
			String answer = answered.get();
			if (!Prompts.HOTWIRE_ACCEPT.equals(answer)) return false;
			prompt.accept().run();
			// Hotwire takes the answer on the game thread, so an empty task behind it marks when it has.
			ScreenManager.callOnClientThread(() -> null);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} catch (ExecutionException e) {
			LOGGER.warn("Hotwire's opening prompt failed", e.getCause());
			return false;
		} catch (RuntimeException e) {
			LOGGER.warn("Hotwire's opening prompt could not be handled", e);
			return false;
		}
	}

	/**
	 * What the game runs against the projection's mod jars once the update is in: {@code projected} is the projection
	 * on disk now and {@code running} the pack jars the game runs, or null to take the projection as running. Jars are
	 * matched by content, so a jar moved to another path changes nothing and a jar replaced by one with the same mod ID
	 * is an update: only IDs no arriving jar brings go off. A jar the standard mods folder shadows never runs, so it is
	 * left out. Standard {@code mods/} rows are left to the normal restart policy.
	 */
	static ModChange modChange(
			UpdatePlan update,
			Map<String, String> projected,
			List<RunningMods.Jar> running,
			Function<String, Path> objectFile,
			Function<String, Path> activePath,
			Facts facts,
			Shadow shadow) {
		Map<String, String> next = new LinkedHashMap<>(projected);
		Set<String> written = new LinkedHashSet<>();
		for (FileEdit edit : update.files()) {
			if (!ModpackPathPolicy.isModPath(edit.relativePath())) continue;
			if (edit.root() != Root.PROJECTION) continue;
			if (!edit.hasWork()) continue;
			written.add(edit.relativePath());
			if (edit.after() == null) {
				next.remove(edit.relativePath());
			} else {
				next.put(edit.relativePath(), edit.after().sha1());
			}
		}
		Set<String> unreadable = new HashSet<>();
		List<RunningMods.Jar> base = running;
		if (base == null) {
			base = new ArrayList<>();
			for (Map.Entry<String, String> jar : projected.entrySet()) {
				Path file = existing(objectFile.apply(jar.getValue()), activePath.apply(jar.getKey()));
				JarFacts read = file == null ? null : facts.read(file, jar.getValue());
				Set<String> ids = read == null ? Set.of() : read.ids();
				if (shadow.shadowed(jar.getKey(), jar.getValue(), ids)) continue;
				if (read == null) unreadable.add(jar.getValue());
				base.add(new RunningMods.Jar(jar.getKey(), jar.getValue(), read == null ? null : read.id(), ids));
			}
		}
		Set<String> nextBytes = new HashSet<>(next.values());
		Set<String> runningBytes = new HashSet<>();
		List<RunningMods.Jar> after = new ArrayList<>();
		List<RunningMods.Jar> leaving = new ArrayList<>();
		for (RunningMods.Jar jar : base) {
			runningBytes.add(jar.sha1());
			if (nextBytes.contains(jar.sha1())) {
				after.add(jar);
				continue;
			}
			if (unreadable.contains(jar.sha1())) return ModChange.refuse(jar.logicalPath(), written);
			if (jar.id() != null) leaving.add(jar);
		}
		Set<String> arriving = new LinkedHashSet<>();
		List<String> on = new ArrayList<>();
		List<Arrival> arrivals = new ArrayList<>();
		for (Map.Entry<String, String> jar : next.entrySet()) {
			String path = jar.getKey();
			String sha1 = jar.getValue();
			// The game runs these bytes already, wherever they sit now.
			if (!runningBytes.add(sha1)) continue;
			// A jar this update writes is only in the object store until the commit; the rest are on disk already.
			Path incoming = existing(objectFile.apply(sha1), written.contains(path) ? null : activePath.apply(path));
			JarFacts read = incoming == null ? null : facts.read(incoming, sha1);
			if (read == null) return ModChange.refuse(path, written);
			if (shadow.shadowed(path, sha1, read.ids())) continue;
			after.add(new RunningMods.Jar(path, sha1, read.id(), read.ids()));
			if (read.id() == null) continue;
			arriving.add(read.id());
			if (RunningMods.isTurnedOff(read.id(), sha1)) {
				on.add(read.id());
			} else {
				arrivals.add(new Arrival(incoming, read));
			}
		}
		leaving.removeIf(jar -> arriving.contains(jar.id()));
		return new ModChange(leaving, on, librariesFirst(arrivals), "", after, written);
	}

	private record Arrival(Path file, JarFacts facts) {}

	/**
	 * The jars in the order they can go in one by one, which is how the service judges and loads them: a jar follows
	 * every jar it needs, and every jar whose mod it only carries a nested copy of. A start weighs all copies at once and
	 * runs the newest, but live the copy that comes first stays, and the mod's own jar is then refused as already there.
	 */
	private static List<Path> librariesFirst(List<Arrival> arrivals) {
		Map<String, Arrival> owners = new HashMap<>();
		for (Arrival arrival : arrivals) {
			for (String id : arrival.facts().ids()) owners.putIfAbsent(id, arrival);
		}
		// A library no jar of its own brings comes from the jars that nest it.
		for (Arrival arrival : arrivals) {
			for (String id : nestedIds(arrival.facts(), new LinkedHashSet<>())) owners.putIfAbsent(id, arrival);
		}
		Set<Path> ordered = new LinkedHashSet<>();
		Set<Arrival> visited = new HashSet<>();
		for (Arrival arrival : arrivals) visit(arrival, owners, visited, ordered);
		return List.copyOf(ordered);
	}

	/** Two mods that need each other keep their given order: the second visit returns at once. */
	private static void visit(Arrival arrival, Map<String, Arrival> owners, Set<Arrival> visited, Set<Path> ordered) {
		if (!visited.add(arrival)) return;
		Set<String> first = nestedIds(arrival.facts(), new TreeSet<>());
		addNeeds(arrival.facts(), first);
		for (String id : first) {
			Arrival owner = owners.get(id);
			if (owner != null) visit(owner, owners, visited, ordered);
		}
		ordered.add(arrival.file());
	}

	private static Set<String> nestedIds(JarFacts jar, Set<String> into) {
		for (JarFacts nested : jar.nestedMods()) {
			into.addAll(nested.ids());
			nestedIds(nested, into);
		}
		return into;
	}

	private static void addNeeds(JarFacts jar, Set<String> into) {
		into.addAll(jar.deps());
		for (JarFacts nested : jar.nestedMods()) addNeeds(nested, into);
	}

	/**
	 * The boot's own rule for a pack jar that does not load: the standard mods folder already has its path, its bytes
	 * or a pinned mod with its id. Such a jar never ran and never will, so its leaving turns nothing off and its arrival
	 * adds nothing.
	 */
	private static Shadow shadow(ClientStorage storage, FileCache cache, ModFileCache mods) {
		ProjectionLoader.LiveMods live = ProjectionLoader.readLiveMods(storage, cache, mods);
		ClientConfigFieldsV3 config = storage.clientConfig().current();
		List<String> pinned = config == null || config.pinnedModIds == null ? List.of() : config.pinnedModIds;
		return (
				relativePath,
				sha1,
				ids) -> !ModpackLoadSelection
						.select(
								List.of(
										new ModpackLoadSelection.Jar(
												storage.activePath(relativePath), relativePath, sha1, false, ids)),
								live.paths(), live.hashes(), live.ids(), pinned)
						.excluded()
						.isEmpty();
	}

	/** Whether the boot leaves this pack jar unloaded because the standard mods folder already provides it. */
	@FunctionalInterface
	interface Shadow {
		boolean shadowed(String relativePath, String sha1, Set<String> ids);
	}

	private static Path existing(Path first, Path second) {
		if (first != null && Files.isRegularFile(first, LinkOption.NOFOLLOW_LINKS)) return first;
		if (second != null && Files.isRegularFile(second, LinkOption.NOFOLLOW_LINKS)) return second;
		return null;
	}
}
