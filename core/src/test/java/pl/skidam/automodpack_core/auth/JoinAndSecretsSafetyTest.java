package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.client.JoinOutcome;
import pl.skidam.automodpack_core.client.JoinPrompts;
import pl.skidam.automodpack_core.client.JoinSession;
import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.env.Environment;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.loader.LoaderServices;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.modpack.SelectionIntent;
import pl.skidam.automodpack_core.net.ModpackConnectionMode;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The login offer always answers, and a stopped secrets store never revives its refresher daemon. */
class JoinAndSecretsSafetyTest {
	private static final long AWAIT_SECONDS = 10;

	@TempDir
	Path temporaryDirectory;

	private Environment previousEnvironment;
	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;

	@BeforeEach
	void setUp() {
		previousEnvironment = TestEnvironment.swap("fabric", "1.20.1", "test", "0.16.0");
		previousConfig = ServerConfigStore.installed();
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
		if (LoaderServices.modpackLoaderOrNull() == null) {
			LoaderServices.installModpackLoader(TestEnvironment.noopLoader());
		}
	}

	@AfterEach
	void tearDown() {
		ServerConfigStore.install(previousConfig);
		TestEnvironment.restore(previousEnvironment);
	}

	@Test
	void aThrowingVersionSyncAnswersTheOfferInsteadOfHanging() throws Exception {
		ClientStorage storage = ClientStorage.open(temporaryDirectory.resolve("world"));
		AtomicReference<Runnable> offerSync = new AtomicReference<>();
		JoinPrompts prompts = new JoinPrompts() {
			@Override
			public boolean hasScreen() {
				return true;
			}

			@Override
			public void modpackOffer(String origin, Runnable syncModpack, Runnable joinWithout, Runnable cancel) {
				offerSync.set(syncModpack);
			}

			@Override
			public void repairSelection(
					GenerationJsons.HeadDocumentFields fields,
					SelectionIntent savedSelection,
					Consumer<SelectionIntent> selectionAction,
					Runnable cancelAction) {}

			@Override
			public void multiplayer() {}

			@Override
			public void disconnect() {}
		};
		JoinSession session = new JoinSession(storage, LoaderServices.modpackLoaderOrNull(), prompts);
		CompletableFuture<JoinOutcome> result = session
				.reconcile(connection(), new Secrets.Secret("join-test-secret", 1_700_000_000L), false, () -> {
					throw new IllegalStateException("version sync exploded");
				});

		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
		while (offerSync.get() == null && System.nanoTime() < deadline) Thread.sleep(10);
		assertNotNull(offerSync.get(), "the offer prompt was never shown");
		offerSync.get().run();

		ExecutionException error = assertThrows(
				ExecutionException.class, () -> result.get(AWAIT_SECONDS, TimeUnit.SECONDS));
		assertEquals("version sync exploded", error.getCause().getMessage());
	}

	@Test
	void stopPreventsSavesAndRevokesFromRevivingTheRefresher() throws Exception {
		Path file = temporaryDirectory.resolve("secrets.json");
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(file);
		try {
			store.stopRefresher();
			String player = UUID.randomUUID().toString();
			store.save(player, new Secrets.Secret("after-stop", now()), "alice");

			String afterSave = "external-after-save";
			Map<String, SecretsStore.IssuedSecret> document = new HashMap<>();
			document.put(SecretsStore.hash("after-stop"), new SecretsStore.IssuedSecret(player, now(), "alice"));
			document.put(
					SecretsStore.hash(afterSave),
					new SecretsStore.IssuedSecret(UUID.randomUUID().toString(), now(), "bob"));
			writeExternalSecrets(file, document);
			Thread.sleep(1_500);
			assertNull(store.bySecret(afterSave), "a save after stop must not revive the refresher");

			store.removeByPlayer(player);
			assertNull(store.bySecret("after-stop"), "revoking removes the secret while the refresher stays stopped");

			String afterRevoke = "external-after-revoke";
			document.remove(SecretsStore.hash("after-stop"));
			document.put(
					SecretsStore.hash(afterRevoke),
					new SecretsStore.IssuedSecret(UUID.randomUUID().toString(), now(), "carol"));
			writeExternalSecrets(file, document);
			Thread.sleep(1_500);
			assertNull(store.bySecret(afterRevoke), "a revoke after stop must not revive the refresher");

			store.startRefresher();
			awaitSecret(store, afterRevoke, "carol");
		} finally {
			store.stopRefresher();
		}
	}

	private static void writeExternalSecrets(Path file, Map<String, SecretsStore.IssuedSecret> secrets)
			throws IOException {
		SecretsStore.SecretsFields fields = new SecretsStore.SecretsFields();
		fields.secrets = new HashMap<>(secrets);
		Files.writeString(file, ConfigTools.GSON.toJson(fields), StandardCharsets.UTF_8);
	}

	private static void awaitSecret(SecretsStore.SecretsCache store, String secret, String name)
			throws InterruptedException {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(AWAIT_SECONDS);
		while (System.nanoTime() < deadline) {
			SecretsStore.IssuedSecret issued = store.bySecret(secret);
			if (issued != null) {
				assertEquals(name, issued.name());
				return;
			}
			Thread.sleep(25);
		}
		throw new AssertionError("the shared document refresh never published " + secret);
	}

	private static long now() {
		return System.currentTimeMillis() / 1000;
	}

	private static ConnectionJsons.ConnectionInfo connection() {
		return new ConnectionJsons.ConnectionInfo(
				InetSocketAddress.createUnresolved("origin.example", 25565),
				new InetSocketAddress(InetAddress.getLoopbackAddress(), 25566), ModpackConnectionMode.MAGIC, null);
	}
}
