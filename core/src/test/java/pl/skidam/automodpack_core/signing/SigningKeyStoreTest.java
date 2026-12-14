package pl.skidam.automodpack_core.signing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SigningKeyStoreTest {
	@TempDir
	Path tempDir;

	@Test
	void anAbsentKeyIsCreatedOwnerOnlyAndReloadsAsTheSameIdentity() throws Exception {
		Path file = tempDir.resolve("automodpack/credentials/signing-key");
		SigningKeyStore store = new SigningKeyStore(file);
		HybridSigner created = store.signer();
		assertSame(created, store.signer(), "one store loads once");

		List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
		assertEquals(4, lines.size());
		assertEquals("automodpack-signing-key v1", lines.get(0));
		assertEquals("suite=ecdsa-p384+ml-dsa-65", lines.get(1));
		assertArrayEquals(
				created.classicalPkcs8(), Base64.getDecoder().decode(lines.get(2).substring("classical=".length())));
		assertArrayEquals(created.pqSeed(), Base64.getDecoder().decode(lines.get(3).substring("pq-seed=".length())));
		if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
			assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
		}

		byte[] stored = Files.readAllBytes(file);
		assertEquals(created.fingerprint(), new SigningKeyStore(file).signer().fingerprint());
		assertArrayEquals(stored, Files.readAllBytes(file), "loading never rewrites the file");

		Files.writeString(
				file, new String(stored, StandardCharsets.UTF_8).replace("\n", "\r\n"), StandardCharsets.UTF_8);
		assertEquals(
				created.fingerprint(), new SigningKeyStore(file).signer().fingerprint(), "a CRLF copy still loads");
	}

	@Test
	void anUnusableKeyFileCrashesAndIsNeverReplaced() throws Exception {
		HybridSigner signer = HybridSigner.generate();
		String valid = SigningKeyStore.encode(signer);
		Base64.Encoder base64 = Base64.getEncoder();
		KeyPairGenerator p256 = KeyPairGenerator.getInstance("EC");
		p256.initialize(new ECGenParameterSpec("secp256r1"));
		String classical = "classical=" + base64.encodeToString(signer.classicalPkcs8());
		String seed = "pq-seed=" + base64.encodeToString(signer.pqSeed());

		List<String> corrupt = List.of(
				"", valid.substring(0, valid.length() / 2), valid.replace("v1", "v2"),
				valid.replace("suite=ecdsa-p384+ml-dsa-65", "suite=ed25519+ml-dsa-65"), valid + "extra=1\n",
				valid + seed + "\n", valid.replace(seed + "\n", ""),
				valid.replace(
						classical,
						"classical=" + base64.encodeToString(p256.generateKeyPair().getPrivate().getEncoded())),
				valid.replace(classical, "classical=***"),
				valid.replace(seed, "pq-seed=" + base64.encodeToString(new byte[31])),
				valid.replace(classical, "classical=" + base64.encodeToString(new byte[]{0x30, 0x00})), "\n" + valid);
		for (String text : corrupt) {
			Path file = tempDir.resolve("case-" + corrupt.indexOf(text)).resolve("signing-key");
			Files.createDirectories(file.getParent());
			Files.writeString(file, text, StandardCharsets.UTF_8);
			IllegalStateException crash = assertThrows(
					IllegalStateException.class, () -> new SigningKeyStore(file).signer(), text);
			assertTrue(crash.getMessage().contains(file.toString()), crash.getMessage());
			assertEquals(
					text, Files.readString(file, StandardCharsets.UTF_8), "a corrupt key is never regenerated over");
		}

		Path unreadable = tempDir.resolve("unreadable").resolve("signing-key");
		Files.createDirectories(unreadable);
		assertThrows(IllegalStateException.class, () -> new SigningKeyStore(unreadable).signer());
		assertTrue(Files.isDirectory(unreadable));
	}
}
