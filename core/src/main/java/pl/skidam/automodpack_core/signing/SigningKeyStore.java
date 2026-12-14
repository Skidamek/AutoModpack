package pl.skidam.automodpack_core.signing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import pl.skidam.automodpack_core.fs.DurableFiles;
import pl.skidam.automodpack_core.fs.FileLocks;

/**
 * The host's pack-signing identity in one owner-only text file. An absent file becomes a fresh identity; a file that
 * cannot be read, parsed or pass the signer's self-test is never replaced, because a new key is a new identity every
 * player has to trust again. The first {@link #signer} loads the file and every later call returns that signer.
 */
public final class SigningKeyStore {
	private static final Logger LOGGER = LogManager.getLogger(SigningKeyStore.class);
	static final String HEADER = "automodpack-signing-key v1";
	private static final String SUITE = "suite";
	private static final String CLASSICAL = "classical";
	private static final String PQ_SEED = "pq-seed";
	private static final List<String> FIELDS = List.of(SUITE, CLASSICAL, PQ_SEED);

	private final Path file;
	private HybridSigner signer;

	public SigningKeyStore(Path file) {
		this.file = file;
	}

	public Path file() {
		return file;
	}

	/** The identity in {@link #file}, created on first use when absent; throws with the cause when the file exists but is unusable. */
	public synchronized HybridSigner signer() {
		if (signer == null) signer = loadOrCreate(file);
		return signer;
	}

	/** The identity's fingerprint when it is loaded or its file exists, loading it; null when no identity exists yet. Never creates one. */
	public synchronized String existingFingerprint() {
		if (signer == null && !Files.exists(file)) return null;
		return signer().fingerprint();
	}

	private static HybridSigner loadOrCreate(Path file) {
		Path lock = file.resolveSibling(file.getFileName() + ".lock");
		try {
			// The credentials folder may be shared, so two hosts creating at once must end with one identity.
			return FileLocks.withLock(lock, () -> {
				try {
					return loadOrCreateLocked(file);
				} catch (GeneralSecurityException e) {
					throw new IOException(e.getMessage(), e);
				}
			});
		} catch (IOException | RuntimeException e) {
			throw new IllegalStateException(
					"The AutoModpack signing key " + file
							+ " is unusable; restore it from a backup, or delete it to create a new identity that every player must trust again",
					e);
		}
	}

	private static HybridSigner loadOrCreateLocked(Path file) throws IOException, GeneralSecurityException {
		HybridSigner loaded = read(file);
		if (loaded != null) {
			LOGGER.info("AutoModpack signing key fingerprint: {}", loaded.fingerprint());
			return loaded;
		}
		HybridSigner created = HybridSigner.generate();
		DurableFiles.writeAtomicPrivate(file, encode(created).getBytes(StandardCharsets.UTF_8));
		LOGGER.warn(
				"Created the AutoModpack signing key {} with fingerprint {}. Back up {}: losing it gives this server a new identity every player must trust again",
				file, created.fingerprint(), file);
		LOGGER.info(
				"To let players connect without a verification prompt, share /automodpack invite <address> or a bootstrap file from /automodpack host bootstrap pin <address>");
		return created;
	}

	/** The signer stored in {@code file}, or null when the file does not exist. */
	static HybridSigner read(Path file) throws IOException, GeneralSecurityException {
		String text;
		try {
			text = Files.readString(file, StandardCharsets.UTF_8);
		} catch (NoSuchFileException absent) {
			return null;
		}
		return decode(text);
	}

	static String encode(HybridSigner signer) {
		Base64.Encoder base64 = Base64.getEncoder();
		return HEADER + "\n" + SUITE + "=" + signer.publicKey().suite() + "\n" + CLASSICAL + "="
				+ base64.encodeToString(signer.classicalPkcs8()) + "\n" + PQ_SEED + "="
				+ base64.encodeToString(signer.pqSeed()) + "\n";
	}

	/** Parses the exact format {@link #encode} writes; CRLF line ends are accepted, any other deviation is refused. */
	static HybridSigner decode(String text) throws GeneralSecurityException {
		String[] lines = text.replace("\r\n", "\n").split("\n", -1);
		int end = lines.length;
		if (end > 0 && lines[end - 1].isEmpty()) end--;
		if (end == 0 || !lines[0].equals(HEADER)) {
			throw new GeneralSecurityException("the file does not start with '" + HEADER + "'");
		}
		Map<String, String> values = new HashMap<>();
		for (int i = 1; i < end; i++) {
			int separator = lines[i].indexOf('=');
			String name = separator < 0 ? lines[i] : lines[i].substring(0, separator);
			if (separator < 0 || !FIELDS.contains(name)) {
				throw new GeneralSecurityException("line " + (i + 1) + " is not one of " + FIELDS);
			}
			if (values.put(name, lines[i].substring(separator + 1)) != null) {
				throw new GeneralSecurityException("field '" + name + "' appears twice");
			}
		}
		for (String field : FIELDS) {
			if (!values.containsKey(field)) throw new GeneralSecurityException("field '" + field + "' is missing");
		}
		return HybridSigner.load(values.get(SUITE), base64(CLASSICAL, values), base64(PQ_SEED, values));
	}

	private static byte[] base64(String field, Map<String, String> values) throws GeneralSecurityException {
		try {
			return Base64.getDecoder().decode(values.get(field));
		} catch (IllegalArgumentException e) {
			throw new GeneralSecurityException("field '" + field + "' is not base64", e);
		}
	}
}
