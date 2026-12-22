package pl.skidam.automodpack_core.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.auth.ConnectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * The durable per-pack launch-apply state: whether an automatic launch apply may write jars the platform lookup did not
 * verify, and whether an apply the player has not been shown is still to be announced. Both live on the pack's
 * connection record, keyed by modpack identity; this class is the only place that gives them meaning.
 */
public final class LaunchApplyState {
	private static final Logger LOGGER = LogManager.getLogger(LaunchApplyState.class);

	private LaunchApplyState() {}

	/**
	 * Trust lasts this long past the last update this computer committed, so a pack silent for that long (a dead server,
	 * a lapsed domain) cannot later push unverified jars into a launch unseen. Receipt: an expired gTLD name returns to
	 * registration about 80 days after expiry (up to 45 days auto-renew grace, 30 days redemption, 5 days pending
	 * delete), so the lease runs out before a takeover of a domain that expired with the last update can serve a pack.
	 */
	static final Duration TRUST_LEASE = Duration.ofDays(90);

	/**
	 * Stored absence reads as refused, and an unreadable record refuses too: an automatic apply never guesses a yes. A
	 * lapsed lease untrusts the pack here, where every trust decision reads it.
	 */
	public static boolean allowsUnverifiedLaunchWrites(ClientStorage storage, String modpackId) {
		try {
			ConnectionJsons.ConnectionRecordFields fields = ConnectionStore.read(storage, modpackId);
			if (fields.allowUnverifiedLaunchWrites != Boolean.TRUE) return false;
			if (!leaseLapsed(fields)) return true;
			ConnectionStore.update(storage, modpackId, latest -> untrustIfLapsed(latest, modpackId));
			return false;
		} catch (IOException e) {
			LOGGER.warn(
					"The launch-consent record of {} is unreadable or could not be updated; unverified jars stay refused for launch applies",
					modpackId, e);
			return false;
		}
	}

	/** The player's answer, written where the dialog was confirmed or where the pack settings changed it. */
	public static void setAllowsUnverifiedLaunchWrites(ClientStorage storage, String modpackId, boolean allowed) {
		try {
			ModpackId.requireValid(modpackId);
			ConnectionStore.update(storage, modpackId, fields -> {
				fields.allowUnverifiedLaunchWrites = allowed ? Boolean.TRUE : Boolean.FALSE;
				if (allowed) fields.trustedUntilMillis = leaseEnd();
			});
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The launch-consent record of {} could not be saved", modpackId, e);
		}
	}

	/**
	 * Every committed update renews the trust lease, except one that lands after the lease ran out: a commit that never
	 * read trust (a join commit with no unverified jar) must not carry a lapsed trust into the next launch.
	 */
	static void renewTrustLease(ClientStorage storage, String modpackId) {
		try {
			ConnectionStore.update(storage, modpackId, fields -> {
				if (!untrustIfLapsed(fields, modpackId)) fields.trustedUntilMillis = leaseEnd();
			});
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The trust lease of {} could not be renewed", modpackId, e);
		}
	}

	private static boolean untrustIfLapsed(ConnectionJsons.ConnectionRecordFields fields, String modpackId) {
		if (fields.allowUnverifiedLaunchWrites != Boolean.TRUE || !leaseLapsed(fields)) return false;
		LOGGER.warn(
				"Untrusting modpack {}: no update in {} days; unverified jars wait for the in-game warning again",
				modpackId, TRUST_LEASE.toDays());
		fields.allowUnverifiedLaunchWrites = Boolean.FALSE;
		return true;
	}

	/** Records written before the lease carry no end and never lapse until an update stamps them. */
	private static boolean leaseLapsed(ConnectionJsons.ConnectionRecordFields fields) {
		return fields.trustedUntilMillis != null && System.currentTimeMillis() > fields.trustedUntilMillis;
	}

	private static long leaseEnd() {
		return System.currentTimeMillis() + TRUST_LEASE.toMillis();
	}

	/**
	 * Marks that a launch apply changed this pack and which optional groups it brought. Durable, because the apply may
	 * relaunch the game before the player can be told.
	 */
	static void recordUnseenApply(ClientStorage storage, String modpackId, Set<String> newGroups) {
		try {
			ModpackId.requireValid(modpackId);
			ConnectionStore.update(storage, modpackId, fields -> {
				fields.unseenLaunchApply = Boolean.TRUE;
				fields.unseenLaunchGroups = withAll(fields.unseenLaunchGroups, newGroups);
			});
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The launch-apply receipt of {} could not be saved", modpackId, e);
		}
	}

	/** Consumes the receipt, so the notice fires once, and returns the groups to name; null when there was none, it already went, or the record is unreadable. */
	static Set<String> takeUnseenApply(ClientStorage storage, String modpackId) {
		try {
			ConnectionJsons.ConnectionRecordFields fields = ConnectionStore.read(storage, modpackId);
			if (fields.unseenLaunchApply != Boolean.TRUE) return null;
			ConnectionStore.update(storage, modpackId, record -> {
				record.unseenLaunchApply = null;
				record.unseenLaunchGroups = null;
			});
			return fields.unseenLaunchGroups == null ? Set.of() : Set.copyOf(fields.unseenLaunchGroups);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The launch-apply receipt of {} could not be read", modpackId, e);
			return null;
		}
	}

	/** Adds optional groups an update brought to the ones the player has yet to see. */
	static void recordNewGroups(ClientStorage storage, String modpackId, Set<String> newGroups) {
		try {
			ConnectionStore
					.update(storage, modpackId, fields -> fields.newGroups = withAll(fields.newGroups, newGroups));
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The new groups of {} could not be saved", modpackId, e);
		}
	}

	private static List<String> withAll(List<String> groups, Set<String> added) {
		Set<String> all = new TreeSet<>(added);
		if (groups != null) all.addAll(groups);
		return all.isEmpty() ? null : List.copyOf(all);
	}

	/** Optional groups updates brought that the player has yet to look at. */
	static Set<String> newGroups(ClientStorage storage, String modpackId) {
		try {
			List<String> groups = ConnectionStore.read(storage, modpackId).newGroups;
			return groups == null ? Set.of() : Set.copyOf(groups);
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The new groups of {} could not be read", modpackId, e);
			return Set.of();
		}
	}

	static void markGroupSeen(ClientStorage storage, String modpackId, String groupId) {
		try {
			ConnectionStore.update(storage, modpackId, fields -> {
				if (fields.newGroups == null) return;
				List<String> unseen = fields.newGroups.stream().filter(id -> !id.equals(groupId)).toList();
				fields.newGroups = unseen.isEmpty() ? null : unseen;
			});
		} catch (IOException | RuntimeException e) {
			LOGGER.warn("The new groups of {} could not be updated", modpackId, e);
		}
	}

	/** Persists the standard mods fingerprint an apply left behind, so a later launch can tell it is unchanged. */
	static void recordStandardModsFingerprint(ClientStorage storage) {
		try {
			storage.writeStandardModsFingerprint(standardModsFingerprint(storage));
		} catch (IOException e) {
			LOGGER.debug("Could not persist standard mods fingerprint", e);
		}
	}

	static String standardModsFingerprint(ClientStorage storage) throws IOException {
		Path modsDir = storage.modsDirectory();
		if (!Files.isDirectory(modsDir, LinkOption.NOFOLLOW_LINKS)) return HashUtils.sha1("empty");
		StringBuilder sb = new StringBuilder();
		try (var stream = Files.list(modsDir)) {
			for (Path path : stream.sorted().toList()) {
				if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
				var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
				sb.append(path.getFileName())
						.append('\0')
						.append(attrs.size())
						.append('\0')
						.append(attrs.lastModifiedTime().toMillis())
						.append('\n');
			}
		}
		return HashUtils.sha1(sb.toString());
	}
}
