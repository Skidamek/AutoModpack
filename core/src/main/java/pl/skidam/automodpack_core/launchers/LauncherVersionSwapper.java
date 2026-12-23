package pl.skidam.automodpack_core.launchers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.JsonObject;

import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.ModpackJsons;

/**
 * The launcher-metadata half of a modpack switch: which launcher instance this game directory belongs to, which
 * version axes (Minecraft version, modloader type, modloader version) its metadata still needs to switch, and the
 * writes that converge it onto the target pack. Only fabric/forge/neoforge are switchable targets.
 */
public class LauncherVersionSwapper {
	private static final Logger LOGGER = LogManager.getLogger(LauncherVersionSwapper.class);

	/** The version axes a launcher instance can switch. */
	public enum Axis {
		/** The Minecraft version the launcher launches. */
		GAME_VERSION,
		/** Which modloader the instance runs (fabric/forge/neoforge). */
		LOADER_TYPE,
		/** The modloader version within the current modloader. */
		LOADER_VERSION
	}

	/**
	 * The launcher-metadata consequence of one target pack: the axes to write, or {@code refusedReason} when the
	 * switch must refuse loudly before any content is staged. A {@code manual} plan is one this launcher cannot
	 * apply itself: the pack still syncs, and the player must set the versions in the launcher by hand. An empty
	 * plan is a no-op.
	 */
	public record SwitchPlan(EnumSet<Axis> axes, boolean manual, String refusedReason) {
		public SwitchPlan {
			axes = axes == null ? EnumSet.noneOf(Axis.class) : EnumSet.copyOf(axes);
		}

		public boolean required() {
			return !axes.isEmpty();
		}

		public boolean refused() {
			return refusedReason != null;
		}
	}

	/** The versions a launcher instance is switched to; any of them may be blank, which leaves that part as it stands. */
	public record Versions(String loader, String loaderVersion, String mcVersion) {
		/** What a pack advertises, or null when it advertises nothing and syncs as files only. */
		public static Versions advertisedBy(ModpackJsons.ModpackContentFields pack) {
			return of(pack.loader, pack.loaderVersion, pack.mcVersion);
		}

		/** Each part {@code first} leaves blank taken from {@code fallback}, a loader version only for its own loader; null when neither names any. */
		public static Versions merge(Versions first, Versions fallback) {
			if (first == null || fallback == null) return first == null ? fallback : first;
			String loader = blank(first.loader) ? fallback.loader : first.loader;
			boolean sameLoader = loader != null && loader.equalsIgnoreCase(fallback.loader);
			return of(
					loader, blank(first.loaderVersion) && sameLoader ? fallback.loaderVersion : first.loaderVersion,
					blank(first.mcVersion) ? fallback.mcVersion : first.mcVersion);
		}

		/** The {@code key=value} words {@link #decode} reads back; blank parts are left out. */
		public String encode() {
			StringBuilder words = new StringBuilder();
			if (!blank(loader)) words.append(" loader=").append(loader);
			if (!blank(loaderVersion)) words.append(" loaderVersion=").append(loaderVersion);
			if (!blank(mcVersion)) words.append(" mcVersion=").append(mcVersion);
			return words.toString().strip();
		}

		/** Reads {@link #encode} back, skipping words it does not know; null when no part survives. */
		public static Versions decode(String encoded) {
			Map<String, String> parts = new HashMap<>();
			for (String word : encoded == null ? new String[0] : encoded.strip().split("\\s+")) {
				int separator = word.indexOf('=');
				if (separator > 0) parts.put(word.substring(0, separator), word.substring(separator + 1));
			}
			return of(parts.get("loader"), parts.get("loaderVersion"), parts.get("mcVersion"));
		}

		/** The axes that differ between this and {@code target}. */
		public EnumSet<Axis> axesTo(Versions target) {
			EnumSet<Axis> axes = EnumSet.noneOf(Axis.class);
			if (mcVersion != null && !mcVersion.equals(target.mcVersion)) axes.add(Axis.GAME_VERSION);
			if (loader == null || !loader.equalsIgnoreCase(target.loader)) {
				axes.add(Axis.LOADER_TYPE);
			} else if (!Objects.equals(loaderVersion, target.loaderVersion)) {
				axes.add(Axis.LOADER_VERSION);
			}
			return axes;
		}

		public static Versions of(String loader, String loaderVersion, String mcVersion) {
			if (blank(loader) && blank(loaderVersion) && blank(mcVersion)) return null;
			return new Versions(loader, loaderVersion, mcVersion);
		}
	}

	/** A launcher switch already planned: the axes it writes and the versions it writes them to. */
	public record Switch(EnumSet<Axis> axes, Versions versions) {
		public Switch {
			axes = EnumSet.copyOf(axes);
		}

		/** What {@code current} becomes once this switch is made. */
		public Versions over(Versions current) {
			boolean type = axes.contains(Axis.LOADER_TYPE);
			return new Versions(
					type ? versions.loader() : current.loader(),
					type || axes.contains(Axis.LOADER_VERSION) ? versions.loaderVersion() : current.loaderVersion(),
					axes.contains(Axis.GAME_VERSION) ? versions.mcVersion() : current.mcVersion());
		}
	}

	/** What a switch is planned against: the instance's metadata, or what it will say once an owed switch is made. */
	@FunctionalInterface
	public interface SwitchTarget {
		EnumSet<Axis> requiredAxes(String targetLoader, String targetLoaderVersion, String targetMcVersion)
				throws IOException;
	}

	/** Modloaders a launcher instance can be switched to; quilt and vanilla packs are refused. */
	static final Set<String> SWITCHABLE_LOADERS = Set.of("fabric", "forge", "neoforge");

	/** The Prism meta uid of the Minecraft component, and the loader uids MultiMC reads for every loader it may run. */
	static final String MC_UID = "net.minecraft";
	static final Map<String, String> LOADER_UIDS = Map.of(
			"fabric", "net.fabricmc.fabric-loader", "quilt", "org.quiltmc.quilt-loader", "forge", "net.minecraftforge",
			"neoforge", "net.neoforged");

	/** Whether the AutoModpack jar the next boot runs carries an impl for a loader and Minecraft version. */
	@FunctionalInterface
	public interface Coverage {
		boolean covers(String loader, String mcVersion) throws IOException;
	}

	/**
	 * Decides what launcher-metadata work the target pack demands of this client. The axes come from the detected
	 * launcher's own records; without launcher metadata (vanilla launcher and other unmanaged clients), or with
	 * version syncing disabled, only the fatal axes are compared, and the pack goes manual: the player sets the
	 * versions in the launcher by hand. A pack that publishes no version metadata at all is files-only: no switch
	 * and no refusal. A Minecraft version or loader type this jar carries no impl for refuses, manual or not: the
	 * next boot would crash before AutoModpack could undo the switch.
	 */
	public static SwitchPlan planSwitch(
			String serverLoader,
			String serverLoaderVersion,
			String serverMcVersion,
			boolean syncVersions,
			String clientLoader,
			String clientMcVersion,
			SwitchTarget instance,
			BiPredicate<String, String> versionKnown,
			Coverage coverage) {
		SwitchPlan plan = launcherPlan(
				serverLoader, serverLoaderVersion, serverMcVersion, syncVersions, clientLoader, clientMcVersion,
				instance, versionKnown);
		if (plan.refused() || !plan.axes().contains(Axis.GAME_VERSION) && !plan.axes().contains(Axis.LOADER_TYPE)) {
			return plan;
		}
		String loader = (blank(serverLoader) ? clientLoader : serverLoader).toLowerCase(Locale.ROOT);
		String mcVersion = blank(serverMcVersion) ? clientMcVersion : serverMcVersion;
		try {
			if (coverage.covers(loader, mcVersion)) return plan;
		} catch (IOException e) {
			return new SwitchPlan(EnumSet.noneOf(Axis.class), false, e.getMessage());
		}
		return new SwitchPlan(
				EnumSet.noneOf(Axis.class), false,
				"This AutoModpack build cannot start Minecraft " + mcVersion + " on " + loader
						+ ", so this switch refuses rather than leave a game that crashes on launch; update AutoModpack first");
	}

	private static SwitchPlan launcherPlan(
			String serverLoader,
			String serverLoaderVersion,
			String serverMcVersion,
			boolean syncVersions,
			String clientLoader,
			String clientMcVersion,
			SwitchTarget instance,
			BiPredicate<String, String> versionKnown) {
		if (blank(serverLoader) && blank(serverLoaderVersion) && blank(serverMcVersion)) {
			// The pack publishes no version metadata (advertise-versions-to-sync: false): the pack syncs as files and
			// the launcher's own versions stand. The unsupported-loader refusal below needs a named loader to judge.
			return new SwitchPlan(EnumSet.noneOf(Axis.class), false, null);
		}
		if (instance == null) {
			// Launchers without metadata manage their own loader, so a bare loader-version bump is theirs to handle
			// (the established behavior). A version/loader-type change cannot be applied here either, but the pack
			// may still sync: the plan goes manual, and the player sets the versions in the launcher by hand.
			EnumSet<Axis> axes = fatalAxes(serverLoader, serverMcVersion, clientLoader, clientMcVersion);
			if (axes.isEmpty()) return new SwitchPlan(EnumSet.noneOf(Axis.class), false, null);
			return new SwitchPlan(axes, true, null);
		}
		if (serverLoader == null || !SWITCHABLE_LOADERS.contains(serverLoader.toLowerCase(Locale.ROOT))) {
			return new SwitchPlan(
					EnumSet.noneOf(Axis.class), false,
					"This pack uses the unsupported modloader '" + serverLoader + "'");
		}
		EnumSet<Axis> axes;
		try {
			// The adapters compare version strings, so an unpublished loader version reads as blank; its axes drop below.
			axes = instance.requiredAxes(
					serverLoader, serverLoaderVersion == null ? "" : serverLoaderVersion, serverMcVersion);
		} catch (IOException e) {
			return new SwitchPlan(EnumSet.noneOf(Axis.class), false, e.getMessage());
		}
		if (axes.isEmpty()) return new SwitchPlan(EnumSet.noneOf(Axis.class), false, null);
		if (!syncVersions) {
			// Disabled version syncing behaves like a launcher without metadata: a loader-version bump is the
			// launcher's own business, while a game version or loader type change cannot be applied here and goes
			// manual so the player sets it by hand instead of running the pack on the wrong versions.
			EnumSet<Axis> fatalAxes = EnumSet.copyOf(axes);
			fatalAxes.retainAll(EnumSet.of(Axis.GAME_VERSION, Axis.LOADER_TYPE));
			if (fatalAxes.isEmpty()) return new SwitchPlan(EnumSet.noneOf(Axis.class), false, null);
			return new SwitchPlan(fatalAxes, true, null);
		}
		if (serverLoaderVersion == null || serverLoaderVersion.isBlank()) {
			axes.remove(Axis.LOADER_TYPE);
			axes.remove(Axis.LOADER_VERSION);
			if (axes.isEmpty()) return new SwitchPlan(EnumSet.noneOf(Axis.class), false, null);
		}
		String loaderUid = LOADER_UIDS.get(serverLoader.toLowerCase(Locale.ROOT));
		Iterator<Axis> iterator = axes.iterator();
		while (iterator.hasNext()) {
			Axis axis = iterator.next();
			String uid = axis == Axis.GAME_VERSION ? MC_UID : loaderUid;
			String version = axis == Axis.GAME_VERSION ? serverMcVersion : serverLoaderVersion;
			if (versionKnown.test(uid, version)) continue;
			if (axis == Axis.GAME_VERSION) {
				return new SwitchPlan(
						axes, false, "meta.prismlauncher.org does not know " + uid + " " + version
								+ ", so this switch refuses rather than write a Minecraft version that may not exist");
			}
			LOGGER.warn("Skipping launcher {} switch; meta.prismlauncher.org does not know {} {}", axis, uid, version);
			iterator.remove();
		}
		if (axes.isEmpty()) return new SwitchPlan(EnumSet.noneOf(Axis.class), false, null);
		return new SwitchPlan(axes, false, null);
	}

	/**
	 * Writes the planned axes through the launcher metadata of the instance around {@code gameDirectory}; returns only once
	 * the metadata converged to the target, and whether a record had to change for it.
	 */
	public static boolean apply(Switch launcherSwitch, Path gameDirectory) throws IOException {
		Versions target = launcherSwitch.versions();
		return writableAdapter(gameDirectory)
				.apply(launcherSwitch.axes(), target.loader(), target.loaderVersion(), target.mcVersion());
	}

	/** Throws unless the instance around {@code gameDirectory} holds launcher metadata this switch can be written to and read back. */
	public static void requireWritable(Switch launcherSwitch, Path gameDirectory) throws IOException {
		Versions target = launcherSwitch.versions();
		writableAdapter(gameDirectory).requiredAxes(target.loader(), target.loaderVersion(), target.mcVersion());
	}

	private static LauncherAdapter writableAdapter(Path gameDirectory) throws IOException {
		LauncherAdapter adapter = detect(gameDirectory);
		if (adapter == null) throw new IOException("No supported launcher metadata found for the version switch");
		return adapter;
	}

	public static Versions currentVersions(Path gameDirectory) {
		LauncherAdapter adapter = detect(gameDirectory);
		if (adapter == null) return null;
		try {
			return adapter.currentVersions();
		} catch (IOException e) {
			LOGGER.warn("Failed to read launcher versions for {}", gameDirectory, e);
			return null;
		}
	}

	public static LauncherAdapter detect(Path gameDirectory) {
		Path instance = gameDirectory.toAbsolutePath().normalize().getParent();
		if (instance == null) return null;
		List<LauncherAdapter> adapters = List.of(
				new MultiMCMeta(instance.resolve("mmc-pack.json")), new PandoraMeta(instance.resolve("info_v1.json")));
		for (LauncherAdapter adapter : adapters) {
			if (adapter.detected()) return adapter;
		}
		return null;
	}

	/** The axes that leave the pack unbootable on the running game: a different Minecraft version or modloader type. */
	static EnumSet<Axis> fatalAxes(
			String targetLoader,
			String targetMcVersion,
			String runningLoader,
			String runningMcVersion) {
		EnumSet<Axis> axes = EnumSet.noneOf(Axis.class);
		if (differs(targetMcVersion, runningMcVersion)) axes.add(Axis.GAME_VERSION);
		if (differsIgnoreCase(targetLoader, runningLoader)) axes.add(Axis.LOADER_TYPE);
		return axes;
	}

	private static boolean differs(String target, String current) {
		return target != null && !target.isBlank() && !target.equals(current);
	}

	private static boolean blank(String value) {
		return value == null || value.isBlank();
	}

	private static boolean differsIgnoreCase(String target, String current) {
		return target != null && !target.isBlank() && !target.equalsIgnoreCase(current);
	}

	static JsonObject readJsonStrict(Path path) throws IOException {
		if (!Files.exists(path)) return null;
		if (!Files.isRegularFile(path)) throw new IOException("Launcher metadata is not a regular file: " + path);
		try {
			return ConfigTools.parse(Files.readString(path, StandardCharsets.UTF_8), JsonObject.class);
		} catch (RuntimeException e) {
			throw new IOException("Invalid launcher metadata JSON: " + path, e);
		}
	}
}
