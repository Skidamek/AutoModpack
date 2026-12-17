package pl.skidam.automodpack_core.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** An unreadable secret file retries every tick and recovers without the file changing; the IO failure logs once. */
class SecretRefreshRetryTest {
	private ServerConfigJsons.ServerConfigFieldsV3 previousConfig;

	@BeforeEach
	void installConfig() {
		previousConfig = ServerConfigStore.installed();
		ServerConfigStore.install(new ServerConfigJsons.ServerConfigFieldsV3());
	}

	@AfterEach
	void resetProvisioningSecret() {
		ProvisioningSecretStore.reset();
		ServerConfigStore.install(previousConfig);
	}

	@Test
	void provisioningSecretRetriesATransientReadFailureWithoutAFileChange() throws Exception {
		Path file = StoragePaths.PROVISIONING_SECRET_FILE;
		ProvisioningSecretStore.reset();
		Files.deleteIfExists(file);
		Files.createDirectories(file.getParent());
		try {
			String first = ProvisioningSecretStore.ensure();
			String second = Secrets.generateSecret().secret();
			Files.writeString(file, second + "\n", StandardCharsets.UTF_8);
			Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(2)));
			FileStamp stamp = FileStamp.read(file, LinkOption.NOFOLLOW_LINKS);
			assumeTrue(
					file.getFileSystem().supportedFileAttributeViews().contains("posix"),
					"requires POSIX file permissions");
			Set<PosixFilePermission> readable = Files.getPosixFilePermissions(file);
			try {
				Files.setPosixFilePermissions(file, Set.of());
				assertUnreadable(file);
				try (LogCapture logs = LogCapture.attach(ProvisioningSecretStore.class)) {
					synchronized (ProvisioningSecretStore.class) {
						ProvisioningSecretStore.refresh();
						ProvisioningSecretStore.refresh();
						ProvisioningSecretStore.refresh();
						assertNull(ProvisioningSecretStore.get());
						assertEquals(
								1, logs.errors().size(), () -> "one error per IO failure streak: " + logs.errors());
						Files.setPosixFilePermissions(file, readable);
						assertEquals(stamp, FileStamp.read(file, LinkOption.NOFOLLOW_LINKS));
						ProvisioningSecretStore.refresh();
						assertEquals(
								second, ProvisioningSecretStore.get(),
								"the next tick retries an IO read failure and recovers once the file is readable");
					}
				}
			} finally {
				Files.setPosixFilePermissions(file, readable);
			}
		} finally {
			ProvisioningSecretStore.reset();
			Files.deleteIfExists(file);
		}
	}

	@Test
	void hostSecretsRefreshRetriesATransientReadFailureWithoutAFileChange(@TempDir Path directory) throws Exception {
		Path file = directory.resolve("secrets.json");
		SecretsStore.SecretsCache store = new SecretsStore.SecretsCache(file);
		Set<PosixFilePermission> readable = null;
		try {
			store.stopRefresher();
			String first = "first-host-secret";
			String second = "second-host-secret";
			store.save(UUID.randomUUID().toString(), new Secrets.Secret(first, now()), "alice");
			assertNotNull(store.bySecret(first));
			writeHostSecrets(file, second);
			Files.setLastModifiedTime(file, FileTime.from(Instant.now().plusSeconds(2)));
			FileStamp stamp = FileStamp.read(file);
			assumeTrue(
					file.getFileSystem().supportedFileAttributeViews().contains("posix"),
					"requires POSIX file permissions");
			readable = Files.getPosixFilePermissions(file);
			Files.setPosixFilePermissions(file, Set.of());
			assertUnreadable(file);
			try (LogCapture logs = LogCapture.attach(SecretsStore.class)) {
				store.refresh();
				store.refresh();
				store.refresh();
				assertNull(store.bySecret(first));
				assertEquals(1, logs.errors().size(), () -> "one error per IO failure streak: " + logs.errors());
				Files.setPosixFilePermissions(file, readable);
				assertEquals(stamp, FileStamp.read(file));
				store.refresh();
				assertNotNull(
						store.bySecret(second),
						"the next tick retries an IO read failure and recovers once the file is readable");
			}
		} finally {
			if (readable != null) Files.setPosixFilePermissions(file, readable);
			store.stopRefresher();
		}
	}

	private static void assertUnreadable(Path file) throws IOException {
		boolean unreadable;
		try (var ignored = Files.newByteChannel(file)) {
			unreadable = false;
		} catch (AccessDeniedException expected) {
			unreadable = true;
		}
		assumeTrue(unreadable, "this uid can still read a mode-000 file");
	}

	private static void writeHostSecrets(Path file, String secret) throws IOException {
		SecretsStore.SecretsFields fields = new SecretsStore.SecretsFields();
		fields.secrets = Map.of(
				SecretsStore.hash(secret), new SecretsStore.IssuedSecret(UUID.randomUUID().toString(), now(), "bob"));
		Files.writeString(file, ConfigTools.GSON.toJson(fields), StandardCharsets.UTF_8);
	}

	private static long now() {
		return System.currentTimeMillis() / 1000;
	}

	private static final class LogCapture extends AbstractAppender implements AutoCloseable {
		private final List<String> errors = new CopyOnWriteArrayList<>();
		private final Logger logger;

		private LogCapture(Logger logger) {
			super("secret-refresh-capture", null, null, true, null);
			this.logger = logger;
		}

		static LogCapture attach(Class<?> type) {
			LoggerContext context = (LoggerContext) LogManager.getContext(false);
			Logger logger = context.getLogger(type.getName());
			LogCapture capture = new LogCapture(logger);
			capture.start();
			logger.addAppender(capture);
			return capture;
		}

		@Override
		public void append(LogEvent event) {
			if (event.getLevel().intLevel() <= Level.ERROR.intLevel()) {
				errors.add(event.getMessage().getFormattedMessage());
			}
		}

		List<String> errors() {
			return List.copyOf(errors);
		}

		@Override
		public void close() {
			logger.removeAppender(this);
			stop();
		}
	}
}
