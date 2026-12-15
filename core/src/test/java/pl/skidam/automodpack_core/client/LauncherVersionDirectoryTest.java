package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.launchers.LauncherVersionDirectory;
import pl.skidam.automodpack_core.launchers.PrismMeta;
import pl.skidam.automodpack_core.launchers.PrismMetaDirectory;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.modpack.generation.SelectedModpackTarget;
import pl.skidam.automodpack_core.modpack.generation.TestPacks;
import pl.skidam.automodpack_core.protocol.HttpClientPool;
import pl.skidam.automodpack_core.storage.TestDataRoot;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.update.ExistingMods;
import pl.skidam.automodpack_core.update.UpdateJournal;
import pl.skidam.automodpack_core.update.UpdateTransaction;

/** The launcher version directory: one HTTP lookup per component version per session, fail-closed outage and cancel. */
class LauncherVersionDirectoryTest {
	private static final String BASE_URL = "https://meta.test/v1/";
	private static final String PACK = "abc1234";
	private static final String MC_UID = "net.minecraft";
	private static final String FABRIC_UID = "net.fabricmc.fabric-loader";
	private static Environment previousEnvironment;

	@TempDir
	Path temporaryDirectory;

	@BeforeAll
	static void installEnvironment() {
		previousEnvironment = TestEnvironment.swap(
				EnvironmentType.CLIENT, ModPlatform.FABRIC, "fabric", "1.20.1", "0.16.0", "test",
				TestEnvironment.outerJar());
		Environment installed = Environment.current();
		Environment.restore(
				new Environment(
						installed.side(), installed.platform(), installed.loader(), installed.mcVersion(),
						installed.loaderVersion(), installed.modVersion(), installed.development(),
						installed.thisModJar(), installed.runsBeforeModsDiscovery(),
						System.currentTimeMillis() - 6_000));
	}

	@AfterAll
	static void restoreEnvironment() {
		TestEnvironment.restore(previousEnvironment);
	}

	private static final class ScriptedClient implements PrismMeta.Client {
		private final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();
		private final Function<String, LauncherVersionDirectory.Availability> script;

		ScriptedClient(Function<String, LauncherVersionDirectory.Availability> script) {
			this.script = script;
		}

		@Override
		public LauncherVersionDirectory.Availability check(
				String url,
				Duration deadline,
				HttpClientPool.CancelHandle cancellation) {
			calls.computeIfAbsent(url, ignored -> new AtomicInteger()).incrementAndGet();
			return script.apply(url);
		}

		int calls(String componentUid, String version) {
			AtomicInteger count = calls.get(versionUrl(componentUid, version));
			return count == null ? 0 : count.get();
		}

		int totalCalls() {
			return calls.values().stream().mapToInt(AtomicInteger::get).sum();
		}
	}

	private static String versionUrl(String uid, String version) {
		return BASE_URL + uid + "/" + version + ".json";
	}

	private static void writeLauncherMeta(ClientStorage storage) throws IOException {
		Path mmcPack = storage.gameDirectory().toAbsolutePath().getParent().resolve("mmc-pack.json");
		Files.writeString(
				mmcPack,
				"{\"formatVersion\":1,\"components\":[{\"uid\":\"net.minecraft\",\"version\":\"1.20.1\"},"
						+ "{\"uid\":\"net.fabricmc.fabric-loader\",\"version\":\"0.16.0\","
						+ "\"cachedVersion\":\"0.16.0\"}]}",
				StandardCharsets.UTF_8);
	}

	private SelectedModpackTarget target(ClientStorage storage) throws Exception {
		return TestPacks.generation(
				storage, PACK, "fabric", "0.16.5", "1.21.1", Map.of("config/shared.toml", "shared bytes"), Set.of(),
				null, TestPacks.CREATED);
	}

	private ClientStorage storage(String name) throws Exception {
		ClientStorage storage = TestDataRoot
				.openWithMods(temporaryDirectory.resolve("game-" + name), temporaryDirectory.resolve("data-" + name));
		writeLauncherMeta(storage);
		return storage;
	}

	@Test
	void previewReselectReplanAndBootHitEachComponentVersionOncePerSession() throws Exception {
		ScriptedClient client = new ScriptedClient(url -> LauncherVersionDirectory.KNOWN);
		PrismMetaDirectory directory = new PrismMetaDirectory(BASE_URL, client, Duration.ofSeconds(1));
		ClientStorage storage = storage("apply");
		SelectedModpackTarget target = target(storage);
		ModpackApply apply = ModpackApply
				.open(target, storage, null, null, null, false, TestEnvironment.noopLoader(), directory);
		try {
			ModpackApply.Prepared preview = apply.planUpdate(null, ExistingMods.NONE, false, false);
			assertFalse(preview.plan().restartReasons().isEmpty(), "the switch is planned");
			assertEquals(1, client.calls(MC_UID, "1.21.1"));
			assertEquals(1, client.calls(FABRIC_UID, "0.16.5"));

			apply.reselectTarget(SelectionIntent.ofEnabled(Set.of("main")));
			ModpackApply.Prepared reselected = apply.planUpdate(null, ExistingMods.NONE, false, false);
			assertFalse(reselected.plan().restartReasons().isEmpty());

			// Changing a mutable plan input after the review makes the commit rebuild the plan (the replan path).
			storage.clientConfig().commit(config -> config.withPinnedModIds(List.of("pinned-mod")));
			apply.apply(apply.consent(reselected, ModpackApply.Consent.APPROVE));
			assertEquals(1, client.calls(MC_UID, "1.21.1"), "preview, reselect and replan never repeat the lookup");
			assertEquals(1, client.calls(FABRIC_UID, "0.16.5"));

			ClientStorage bootStorage = storage("boot");
			SelectedModpackTarget bootTarget = target(bootStorage);
			ApplyPlan.PreparedPlan bootPlan = TestApplyPath.plan(
					bootStorage, bootTarget, ExistingMods.NONE, TestEnvironment.noopLoader(), "fabric",
					bootStorage.identity().files, bootStorage.identity().mods, false, directory);
			UpdateTransaction transaction = UpdateTransaction
					.create(bootPlan.plan(), bootTarget, bootPlan.overlayDigest(), bootPlan.plannedAgainst());
			new UpdateJournal(bootStorage).write(transaction);
			bootStorage.clientConfig().commit(config -> config.withPinnedModIds(List.of("boot-pinned")));
			new BootRecovery(bootStorage, TestEnvironment.noopLoader(), directory).recover();
			assertFalse(
					Files.exists(bootStorage.transactionFile()),
					"boot recovery rebuilt and settled the pending update");

			assertEquals(1, client.calls(MC_UID, "1.21.1"), "boot recovery reuses the session answer");
			assertEquals(1, client.calls(FABRIC_UID, "0.16.5"));
			assertEquals(2, client.totalCalls());
		} finally {
			apply.close();
		}
	}

	@Test
	void directoriesKeepSeparateMemosAndCancelStopsCachedAnswers() {
		AtomicInteger lookups = new AtomicInteger();
		PrismMeta.Client client = (url, deadline, cancellation) -> {
			lookups.incrementAndGet();
			return LauncherVersionDirectory.KNOWN;
		};
		PrismMetaDirectory first = new PrismMetaDirectory(BASE_URL, client, Duration.ofSeconds(1));
		PrismMetaDirectory second = new PrismMetaDirectory(BASE_URL, client, Duration.ofSeconds(1));
		assertInstanceOf(LauncherVersionDirectory.Known.class, first.lookup(MC_UID, "1.21.1"));
		assertInstanceOf(LauncherVersionDirectory.Known.class, first.lookup(MC_UID, "1.21.1"));
		assertEquals(1, lookups.get());
		assertInstanceOf(LauncherVersionDirectory.Known.class, second.lookup(MC_UID, "1.21.1"));
		assertEquals(2, lookups.get(), "separate session directories must not share a process-wide memo");
		first.cancel();
		assertInstanceOf(LauncherVersionDirectory.Unavailable.class, first.lookup(MC_UID, "1.21.1"));
		assertEquals(2, lookups.get());
	}

	@Test
	void concurrentLookupsCoalesceAndDefinitiveAnswersAreMemoized() throws Exception {
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicInteger calls = new AtomicInteger();
		PrismMeta.Client blocking = (url, deadline, cancellation) -> {
			calls.incrementAndGet();
			entered.countDown();
			try {
				release.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return LauncherVersionDirectory.UNAVAILABLE;
			}
			return LauncherVersionDirectory.KNOWN;
		};
		PrismMetaDirectory directory = new PrismMetaDirectory(BASE_URL, blocking, Duration.ofSeconds(1));
		ExecutorService executor = Executors.newFixedThreadPool(2);
		try {
			Future<LauncherVersionDirectory.Availability> first = executor
					.submit(() -> directory.lookup(MC_UID, "1.21.1"));
			assertTrue(entered.await(5, TimeUnit.SECONDS));
			Future<LauncherVersionDirectory.Availability> second = executor
					.submit(() -> directory.lookup(MC_UID, "1.21.1"));
			Thread.sleep(100);
			assertEquals(1, calls.get(), "the second caller joins the in-flight lookup instead of starting another");
			release.countDown();
			assertInstanceOf(LauncherVersionDirectory.Known.class, first.get(2, TimeUnit.SECONDS));
			assertInstanceOf(LauncherVersionDirectory.Known.class, second.get(2, TimeUnit.SECONDS));
			assertInstanceOf(LauncherVersionDirectory.Known.class, directory.lookup(MC_UID, "1.21.1"));
			assertEquals(1, calls.get());
		} finally {
			executor.shutdownNow();
		}

		AtomicInteger unknownCalls = new AtomicInteger();
		PrismMetaDirectory unknownDirectory = new PrismMetaDirectory(BASE_URL, (url, deadline, cancellation) -> {
			unknownCalls.incrementAndGet();
			return LauncherVersionDirectory.UNKNOWN;
		}, Duration.ofSeconds(1));
		assertInstanceOf(LauncherVersionDirectory.Unknown.class, unknownDirectory.lookup(MC_UID, "9.9.9"));
		assertInstanceOf(LauncherVersionDirectory.Unknown.class, unknownDirectory.lookup(MC_UID, "9.9.9"));
		assertEquals(1, unknownCalls.get(), "a definitive miss is memoized for the session");
	}

	@Test
	void anOutageFailsClosedFastAndRetriesCleanlyOnceRecovered() throws Exception {
		AtomicInteger scriptedCalls = new AtomicInteger();
		PrismMetaDirectory scripted = new PrismMetaDirectory(
				BASE_URL,
				(url, deadline, cancellation) -> scriptedCalls.incrementAndGet() == 1
						? LauncherVersionDirectory.UNAVAILABLE
						: LauncherVersionDirectory.KNOWN,
				Duration.ofMillis(150));
		assertInstanceOf(LauncherVersionDirectory.Unavailable.class, scripted.lookup(MC_UID, "1.21.1"));
		assertInstanceOf(LauncherVersionDirectory.Known.class, scripted.lookup(MC_UID, "1.21.1"));
		assertInstanceOf(LauncherVersionDirectory.Known.class, scripted.lookup(MC_UID, "1.21.1"));
		assertEquals(2, scriptedCalls.get(), "Unavailable is not cached, so recovery retries once and then memoizes");

		AtomicBoolean healthy = new AtomicBoolean(false);
		AtomicInteger requests = new AtomicInteger();
		CountDownLatch received = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "prism-meta-outage-test");
			thread.setDaemon(true);
			return thread;
		}));
		server.createContext("/v1", exchange -> {
			requests.incrementAndGet();
			received.countDown();
			if (!healthy.get()) {
				try {
					Thread.sleep(5_000);
				} catch (InterruptedException ignored) {
					Thread.currentThread().interrupt();
				}
			}
			try {
				exchange.sendResponseHeaders(healthy.get() ? 200 : 500, -1);
			} catch (IOException closed) {
				// The cancelled first request may close before the handler wakes.
			}
			exchange.close();
		});
		server.start();
		try {
			String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
			PrismMetaDirectory directory = new PrismMetaDirectory(baseUrl, Duration.ofMillis(250));
			long start = System.nanoTime();
			LauncherVersionDirectory.Availability unavailable = directory.lookup(MC_UID, "1.21.1");
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			assertInstanceOf(LauncherVersionDirectory.Unavailable.class, unavailable);
			assertTrue(elapsedMillis < 2_000, "the outage returned at the short deadline: " + elapsedMillis + " ms");
			assertTrue(received.await(1, TimeUnit.SECONDS));
			healthy.set(true);
			start = System.nanoTime();
			LauncherVersionDirectory.Availability recovered = directory.lookup(MC_UID, "1.21.1");
			assertInstanceOf(LauncherVersionDirectory.Known.class, recovered);
			assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2_000);
			assertEquals(2, requests.get(), "the recovered session retried the failed lookup instead of caching it");
		} finally {
			server.stop(0);
		}
	}

	@Test
	void cancelAbortsInFlightHttpLookupImmediately() throws Exception {
		CountDownLatch received = new CountDownLatch(1);
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.setExecutor(Executors.newCachedThreadPool(runnable -> {
			Thread thread = new Thread(runnable, "prism-meta-cancel-test");
			thread.setDaemon(true);
			return thread;
		}));
		server.createContext("/v1", exchange -> {
			received.countDown();
			try {
				Thread.sleep(10_000);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			exchange.close();
		});
		server.start();
		PrismMetaDirectory directory = new PrismMetaDirectory(
				"http://127.0.0.1:" + server.getAddress().getPort() + "/v1", Duration.ofSeconds(10));
		ExecutorService executor = Executors.newSingleThreadExecutor();
		try {
			Future<LauncherVersionDirectory.Availability> lookup = executor
					.submit(() -> directory.lookup(MC_UID, "1.21.1"));
			assertTrue(received.await(5, TimeUnit.SECONDS), "the meta request must be in flight before cancel");
			long start = System.nanoTime();
			directory.cancel();
			LauncherVersionDirectory.Availability answer = lookup.get(2, TimeUnit.SECONDS);
			long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
			assertInstanceOf(LauncherVersionDirectory.Unavailable.class, answer);
			assertTrue(elapsedMillis < 2_000, "cancel closes the body without waiting out the 10 s deadline");
			assertInstanceOf(LauncherVersionDirectory.Unavailable.class, directory.lookup(MC_UID, "1.21.1"));
		} finally {
			executor.shutdownNow();
			server.stop(0);
		}
	}

	@Test
	void modpackCancelPropagatesToTheLauncherDirectorySession() {
		AtomicBoolean cancelled = new AtomicBoolean();
		LauncherVersionDirectory directory = new LauncherVersionDirectory() {
			@Override
			public Availability lookup(String componentUid, String version) {
				return KNOWN;
			}

			@Override
			public void cancel() {
				cancelled.set(true);
			}
		};
		ClientStorage storage;
		try {
			storage = storage("cancel-wiring");
		} catch (Exception e) {
			throw new AssertionError(e);
		}
		try (ModpackApply cancelledApply = ModpackApply
				.open(null, storage, null, null, null, false, TestEnvironment.noopLoader(), directory)) {
			assertTrue(cancelledApply.cancelFromPlayer());
			assertTrue(cancelled.get());
		}
	}

	@Test
	void bootSkipsLookupWhenAnOwedSwitchAlreadyVouchesForTheVersion() throws Exception {
		ClientStorage storage = storage("vouch");
		SelectedModpackTarget target = target(storage);
		ScriptedClient planned = new ScriptedClient(url -> LauncherVersionDirectory.KNOWN);
		PrismMetaDirectory plannedDirectory = new PrismMetaDirectory(BASE_URL, planned, Duration.ofSeconds(1));
		ApplyPlan.PreparedPlan first = TestApplyPath.plan(
				storage, target, ExistingMods.NONE, TestEnvironment.noopLoader(), "fabric", storage.identity().files,
				storage.identity().mods, false, plannedDirectory);
		UpdateTransaction transaction = UpdateTransaction
				.create(first.plan(), target, first.overlayDigest(), first.plannedAgainst());
		UpdateJournal journal = new UpdateJournal(storage);
		journal.write(transaction);
		journal.advance(transaction, UpdateTransaction.Phase.PREPARING);
		assertEquals(2, planned.totalCalls());

		ScriptedClient fresh = new ScriptedClient(url -> LauncherVersionDirectory.KNOWN);
		PrismMetaDirectory freshDirectory = new PrismMetaDirectory(BASE_URL, fresh, Duration.ofSeconds(1));
		ApplyPlan.PreparedPlan replanned = TestApplyPath.plan(
				storage, target, ExistingMods.NONE, TestEnvironment.noopLoader(), "fabric", storage.identity().files,
				storage.identity().mods, false, freshDirectory);
		assertFalse(replanned.plan().restartReasons().isEmpty());
		assertEquals(0, fresh.totalCalls(), "an owed switch that vouches for the version needs no launcher meta call");
	}
}
