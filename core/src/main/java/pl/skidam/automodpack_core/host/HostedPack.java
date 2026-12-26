package pl.skidam.automodpack_core.host;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.host.ModpackExecutor.HostingBinder;
import pl.skidam.automodpack_core.host.PackOutcomes.CommittedOutcome;
import pl.skidam.automodpack_core.modpack.PackAbsence;
import pl.skidam.automodpack_core.modpack.generation.GenerationHosting;
import pl.skidam.automodpack_core.modpack.generation.GenerationStore;
import pl.skidam.automodpack_core.platforms.PlatformSourceLookup;

/**
 * The pack this host serves: binds a committed one under {@code fallback-downloads}, mirrors it to the export folder, and
 * asks the platforms again while files wait for their answer.
 */
final class HostedPack {
	private static final Logger LOGGER = LogManager.getLogger(HostedPack.class);
	// Receipt: a pack is one or two bulk requests per platform, far under Modrinth's 300 a minute, and players wait at most this long past an outage.
	private static final long PLATFORM_RECHECK_SECONDS = 60;

	private final GenerationStore generationStore;
	private final HostingBinder hostingBinder;
	private final Supplier<ServerConfigJsons.ServerConfigFieldsV3> config;
	private final PlatformSourceLookup platformSourceLookup;
	private final HttpExporter httpExporter;
	private final OperationLocks locks;
	private final ThreadPoolExecutor recheckExecutor;
	private final AtomicBoolean platformRecheckPending = new AtomicBoolean();
	private volatile PackAbsence absence;
	/** The content token of the pack this host serves, whole or in part; null while it serves none. */
	private volatile String boundToken;

	HostedPack(ModpackExecutor.Deps deps, HttpExporter httpExporter, OperationLocks locks) {
		this.generationStore = Objects.requireNonNull(deps.generationStore());
		this.hostingBinder = Objects.requireNonNull(deps.hostingBinder());
		this.config = Objects.requireNonNull(deps.config());
		this.platformSourceLookup = Objects.requireNonNull(deps.platformSourceLookup());
		this.recheckExecutor = Objects.requireNonNull(deps.creationExecutor());
		this.httpExporter = httpExporter;
		this.locks = locks;
	}

	/** Why this host serves no pack, or null when it serves one; see {@link ModpackExecutor#packAbsence}. */
	PackAbsence absence() {
		return absence;
	}

	void absent(PackAbsence verdict) {
		absence = verdict;
	}

	/**
	 * Binds the committed generation inside the caller's lease. A failed swap is reported on the commit, never as a
	 * rejection of durable state; binding also clears the pack absence.
	 */
	<R> R bindCommitted(R result, ServerConfigJsons.ServerConfigFieldsV3 serverConfig) {
		if (!(result instanceof CommittedOutcome committed)) return result;
		absence = null;
		R bound = result;
		try {
			bind(committed.hosting(), serverConfig, false);
		} catch (Exception e) {
			LOGGER.error("The generation committed, but the hosting swap failed", e);
			@SuppressWarnings("unchecked")
			R failed = (R) committed.with(committed.commit().unserved(e));
			bound = failed;
		}
		autoExportHttp(committed.hosting(), serverConfig);
		return bound;
	}

	/**
	 * Binds what {@code fallback-downloads} lets this host serve, and returns how many files wait for a platform to
	 * answer. A pack it cannot offer whole never replaces another one, unless {@code force} says the admin asked for it.
	 */
	int bind(GenerationHosting hosting, ServerConfigJsons.ServerConfigFieldsV3 serverConfig, boolean force)
			throws Exception {
		FallbackPolicy policy = fallbackPolicy(hosting, serverConfig);
		boolean waiting = !policy.unverified().isEmpty();
		if (waiting) schedulePlatformRecheck();
		if (policy.problem() != null) {
			String retry = waiting ? ". The host checks again every " + PLATFORM_RECHECK_SECONDS + " seconds" : "";
			boolean replaces = boundToken != null && !boundToken.equals(hosting.catalogue().contentToken());
			if (replaces && !force) {
				throw new RefusedPackException("Players keep the previous pack: " + policy.problem() + retry);
			}
			LOGGER.error("Players will miss files of this pack: {}{}", policy.problem(), retry);
		}
		hostingBinder.bind(hosting.withoutObjects(policy.withheld()));
		boundToken = hosting.catalogue() == null ? "" : hosting.catalogue().contentToken();
		return policy.unverified().size();
	}

	private static final class RefusedPackException extends IOException {
		private RefusedPackException(String message) {
			super(message);
		}
	}

	private FallbackPolicy fallbackPolicy(
			GenerationHosting hosting,
			ServerConfigJsons.ServerConfigFieldsV3 serverConfig) throws IOException {
		if (serverConfig == null || serverConfig.fallbackDownloads) return FallbackPolicy.SERVE_ALL;
		return FallbackPolicy.resolve(hosting, platformSourceLookup);
	}

	private void schedulePlatformRecheck() {
		if (!platformRecheckPending.compareAndSet(false, true)) return;
		CompletableFuture.delayedExecutor(PLATFORM_RECHECK_SECONDS, TimeUnit.SECONDS, recheckExecutor)
				.execute(this::recheckPlatforms);
	}

	/** Serves the published generation in full once the platforms answer; the round trip runs before the lease, so an outage never blocks a publish. */
	void recheckPlatforms() {
		platformRecheckPending.set(false);
		ServerConfigJsons.ServerConfigFieldsV3 serverConfig = config.get();
		try {
			if (!fallbackPolicy(generationStore.hosting(), serverConfig).unverified().isEmpty()) {
				schedulePlatformRecheck();
				return;
			}
			try (OperationLocks.Lease operation = locks.acquire(OperationLocks.Operation.SCAN)) {
				if (recheckExecutor.isShutdown()) return;
				GenerationHosting hosting = generationStore.hosting();
				bind(hosting, serverConfig, false);
				LOGGER.info("The platforms answer again; this host now serves the published modpack");
				autoExportHttp(hosting, serverConfig);
			}
		} catch (RefusedPackException e) {
			LOGGER.error(e.getMessage());
		} catch (Exception e) {
			LOGGER.warn("Could not check the platform files again; trying later", e);
			schedulePlatformRecheck();
		}
	}

	/** Copies the committed snapshot to the static mirror; failures are logged, never fail the publication. */
	private void autoExportHttp(GenerationHosting hosting, ServerConfigJsons.ServerConfigFieldsV3 serverConfig) {
		String directory = serverConfig == null || serverConfig.exportHttpDirectory == null ? ""
				: serverConfig.exportHttpDirectory.trim();
		if (directory.isEmpty()) return;
		try {
			HttpExporter.Result result = httpExporter.export(Path.of(directory), false, serverConfig, hosting);
			if (result instanceof HttpExporter.Result.Exported exported) {
				LOGGER.info(exported.receipt(directory));
			} else if (result instanceof HttpExporter.Result.Refused refused) {
				LOGGER.warn(
						"Refused to export the HTTP contract tree to {}: {}", directory, refused.refusal().detail());
			}
		} catch (Exception e) {
			LOGGER.error("Failed to export the HTTP contract tree to {}", directory, e);
		}
	}
}
