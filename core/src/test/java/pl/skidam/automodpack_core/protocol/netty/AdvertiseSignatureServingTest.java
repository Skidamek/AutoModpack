package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;

import org.junit.jupiter.api.Test;

import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.modpack.GenerationJsons;
import pl.skidam.automodpack_core.protocol.WireJsons;
import pl.skidam.automodpack_core.signing.AdvertiseSignature;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** {@code /advertise.sig}: unauthenticated wherever {@code /advertise} is served, over exactly the bytes it serves. */
class AdvertiseSignatureServingTest extends HttpContractFixtures {
	@Test
	void servedWithoutASecretOnPackAndAdvertiseOnlyListeners() throws Exception {
		fixture();
		ServerConfigStore.current().validateSecrets = true;
		EmbeddedChannel pack = channel();
		EmbeddedChannel advertiseOnly = advertiseOnlyChannel();

		AdvertiseSignature signature = assertMatches(pack);
		assertMatches(advertiseOnly);
		assertEquals(server.signingFingerprint(), signature.fingerprint());
		assertArrayEquals(
				bodyOf(exchangeBytes(pack, request("/advertise.sig"))),
				bodyOf(exchangeBytes(advertiseOnly, request("/advertise.sig"))));

		String headOnly = exchange(advertiseOnly, request("/advertise.sig").replaceFirst("GET", "HEAD"));
		assertTrue(headOnly.startsWith("HTTP/1.1 200 OK\r\n") && bodyOf(headOnly).isEmpty(), headOnly);
		assertEquals("HTTP/1.1 401 Unauthorized", statusOf(exchange(pack, request("/head"))));
	}

	@Test
	void nothingIsAdvertisedOrSignedBeforeTheHostAdvertises() {
		server = new NettyServer(tempDir);
		assertEquals("HTTP/1.1 404 Not Found", statusOf(exchange(channel(), request("/advertise.sig"))));
		assertNull(server.advertiseSignaturePayload());
		assertTrue(Files.notExists(tempDir.resolve(StoragePaths.SIGNING_KEY_FILE)));
	}

	@Test
	void withNoPackPublishedTheAdvertisementIsSignedWhileTheHeadSignatureIs404() throws Exception {
		ServerConfigStore.current().validateSecrets = true;
		server = new NettyServer(tempDir);
		server.clearAdvertisement();
		EmbeddedChannel advertiseOnly = advertiseOnlyChannel();

		AdvertiseSignature signature = assertMatches(advertiseOnly);
		assertNull(server.advertisement().pack, "no pack is advertised");
		assertEquals(server.signingFingerprint(), signature.fingerprint(), "clearing creates the key it signs with");
		assertEquals("HTTP/1.1 404 Not Found", statusOf(exchange(advertiseOnly, request("/head.sig"))));
		assertEquals("HTTP/1.1 404 Not Found", statusOf(exchange(channel(), request("/head.sig"))));
	}

	@Test
	void everyAdvertisementWriterReSignsTheBytesItServes() throws Exception {
		fixture();
		EmbeddedChannel channel = advertiseOnlyChannel();
		AdvertiseSignature published = assertMatches(channel);

		Path headFile = tempDir.resolve("other-head.json");
		GenerationJsons.HeadDocumentFields head = head("gen-2", "otherpk", "Other Pack");
		Files.writeString(headFile, ConfigTools.GSON.toJson(head), StandardCharsets.UTF_8);
		server.replacePaths(hosting(headFile, head.policy, head.contentToken));
		AdvertiseSignature replaced = assertMatches(channel);
		assertEquals("otherpk", server.advertisement().pack.modpackId);
		assertNotEquals(published.advertiseSha256(), replaced.advertiseSha256(), "the new bytes are signed");

		server.clearAdvertisement();
		AdvertiseSignature cleared = assertMatches(channel);
		assertNull(server.advertisement().pack);
		assertNotEquals(replaced.advertiseSha256(), cleared.advertiseSha256());
		assertEquals(published.fingerprint(), cleared.fingerprint(), "one identity signs every advertisement");
	}

	@Test
	void aTlsReloadLeavesTheAdvertisementAndItsSignatureUntouched() throws Exception {
		fixture();
		listenOnLoopback();
		assertTrue(server.start().isPresent());
		byte[] signatureBefore = server.advertiseSignaturePayload();
		assertMatches(advertiseOnlyChannel());

		server.stop();
		Files.delete(tempDir.resolve(StoragePaths.SERVER_CERT_FILE));
		Files.delete(tempDir.resolve(StoragePaths.SERVER_PRIVATE_KEY_FILE));
		assertTrue(server.start().isPresent());
		assertArrayEquals(
				signatureBefore, server.advertiseSignaturePayload(), "it names no leaf, so nothing re-signs it");
		assertMatches(advertiseOnlyChannel());

		server.clearAdvertisement();
		server.stop();
		Files.delete(tempDir.resolve(StoragePaths.SERVER_CERT_FILE));
		Files.delete(tempDir.resolve(StoragePaths.SERVER_PRIVATE_KEY_FILE));
		byte[] clearedSignature = server.advertiseSignaturePayload();
		assertTrue(server.start().isPresent());
		assertArrayEquals(clearedSignature, server.advertiseSignaturePayload());
		assertMatches(advertiseOnlyChannel());
	}

	@Test
	void theTwoSignedDocumentsNeverParseAsEachOther() throws Exception {
		fixture();
		EmbeddedChannel channel = channel();
		byte[] advertiseSignature = bodyOf(exchangeBytes(channel, request("/advertise.sig")));
		byte[] headSignature = bodyOf(exchangeBytes(channel, request("/head.sig")));
		assertThrows(GeneralSecurityException.class, () -> HeadSignature.parse(advertiseSignature));
		assertThrows(GeneralSecurityException.class, () -> AdvertiseSignature.parse(headSignature));
	}

	@Test
	void clearAdvertisementCrashesOnAnUnreadableSigningKey() throws Exception {
		var keyFile = tempDir.resolve(StoragePaths.SIGNING_KEY_FILE);
		Files.createDirectories(keyFile.getParent());
		Files.writeString(keyFile, "not a valid signing key\n", StandardCharsets.UTF_8);
		server = new NettyServer(tempDir);
		IllegalStateException failure = assertThrows(IllegalStateException.class, server::clearAdvertisement);
		assertNotNull(failure.getCause());
		assertEquals(null, server.advertiseSignaturePayload());
	}

	/** Fetches both documents as a client would; the signature verifies and hashes exactly the advertisement served. */
	private static AdvertiseSignature assertMatches(EmbeddedChannel channel) throws GeneralSecurityException {
		byte[] advertise = exchangeBytes(channel, request("/advertise"));
		byte[] signature = exchangeBytes(channel, request("/advertise.sig"));
		assertTrue(headOf(advertise).startsWith("HTTP/1.1 200 OK\r\n"), headOf(advertise));
		assertTrue(headOf(signature).startsWith("HTTP/1.1 200 OK\r\n"), headOf(signature));
		assertNotNull(WireJsons.AdvertiseFields.fromJson(new String(bodyOf(advertise), StandardCharsets.UTF_8)));
		AdvertiseSignature parsed = AdvertiseSignature.parse(bodyOf(signature));
		assertEquals(HeadSignature.sha256Hex(bodyOf(advertise)), parsed.advertiseSha256());
		return parsed;
	}
}
