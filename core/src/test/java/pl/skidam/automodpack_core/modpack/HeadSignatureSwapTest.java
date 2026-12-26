package pl.skidam.automodpack_core.modpack;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;

import pl.skidam.automodpack_core.config.ServerConfigJsons;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.host.HostRole;
import pl.skidam.automodpack_core.host.Hosting;
import pl.skidam.automodpack_core.host.ModpackExecutor;
import pl.skidam.automodpack_core.host.PackOutcomes;
import pl.skidam.automodpack_core.host.TestExecutors;
import pl.skidam.automodpack_core.protocol.netty.HttpContractHandler;
import pl.skidam.automodpack_core.protocol.netty.NettyServer;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** Every path that swaps the served head or journal re-signs them before the swap goes live. */
class HeadSignatureSwapTest extends ServerGenerationFixtures {

	@Test
	void publishReplaceNotesRevertAndWaitingMusicAllReSign() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 config = config();
		config.validateSecrets = false;
		try (Runtime runtime = new Runtime(config)) {
			Path server = tempDir.resolve("server");
			Path groups = tempDir.resolve("host-modpack");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "one", StandardCharsets.UTF_8);
			NettyServer host = new NettyServer(server);
			Hosting.installServer(host);
			ModpackExecutor executor = TestExecutors.at(server, groups, tempDir.resolve("host-generations"));
			Set<String> served = new HashSet<>();
			try {
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				String fingerprint = signedPair(host, served);

				Files.writeString(source, "two", StandardCharsets.UTF_8);
				assertInstanceOf(PackOutcomes.Published.class, executor.publish());
				assertEquals(fingerprint, signedPair(host, served));

				assertInstanceOf(PackOutcomes.NotesReplaced.class, executor.replaceNotes("caption"));
				assertEquals(fingerprint, signedPair(host, served));

				assertInstanceOf(PackOutcomes.Reverted.class, executor.revert(1, null));
				assertEquals(fingerprint, signedPair(host, served));

				Path track = server.resolve(StoragePaths.HOST_MODPACK_DIR).resolve(StoragePaths.WAITING_MUSIC_FILE);
				Files.createDirectories(track.getParent());
				Files.write(track, "ogg-bytes".getBytes(StandardCharsets.UTF_8));
				executor.publish();
				assertEquals(fingerprint, signedPair(host, served));
			} finally {
				executor.stop();
			}
		}
	}

	@Test
	void bootCrashesAndServesNothingWhenSigningKeyIsCorrupt() throws Exception {
		ServerConfigJsons.ServerConfigFieldsV3 config = config();
		config.generateModpackOnStart = true;
		try (Runtime runtime = new Runtime(config)) {
			Path server = tempDir.resolve("corrupt-server");
			Path groups = tempDir.resolve("corrupt-groups");
			Path source = groups.resolve("main/config/example.txt");
			Files.createDirectories(source.getParent());
			Files.writeString(source, "one", StandardCharsets.UTF_8);

			Path keyFile = server.resolve(StoragePaths.SIGNING_KEY_FILE);
			Files.createDirectories(keyFile.getParent());
			String corrupt = "not a valid signing key\n";
			Files.writeString(keyFile, corrupt, StandardCharsets.UTF_8);

			NettyServer host = new NettyServer(server);
			Hosting.installServer(host);
			ModpackExecutor executor = TestExecutors.at(server, groups, tempDir.resolve("corrupt-generations"));
			try {
				HostRole role = HostRole.open(EnvironmentType.SERVER, server, executor);
				IllegalStateException failure = assertThrows(IllegalStateException.class, () -> role.bind(host));
				assertTrue(
						failure.getMessage().contains("signing-key") || (failure.getCause() != null
								&& failure.getCause().getMessage().contains("signing-key")),
						"crash must name the unreadable key file: " + failure);
				assertEquals(
						corrupt, Files.readString(keyFile, StandardCharsets.UTF_8),
						"corrupt key file must remain untouched");
				EmbeddedChannel channel = new EmbeddedChannel(new HttpContractHandler(host, Runnable::run, false));
				try {
					assertTrue(rawResponse(channel, "/head").startsWith("HTTP/1.1 404 Not Found\r\n"));
					assertTrue(rawResponse(channel, "/head.sig").startsWith("HTTP/1.1 404 Not Found\r\n"));
				} finally {
					channel.finishAndReleaseAll();
				}
			} finally {
				executor.stop();
			}
		}
	}

	/** Fetches head, journal and head.sig as a client would; the signature verifies over exactly those bytes, and the pair is new. */
	private static String signedPair(NettyServer host, Set<String> served) throws Exception {
		EmbeddedChannel channel = new EmbeddedChannel(new HttpContractHandler(host, Runnable::run, false));
		try {
			byte[] head = body(channel, "/head");
			byte[] journal = body(channel, "/journal");
			HeadSignature signature = HeadSignature.parse(body(channel, "/head.sig"));
			assertEquals(HeadSignature.sha256Hex(head), signature.headSha256());
			assertEquals(HeadSignature.sha256Hex(journal), signature.journalSha256());
			assertTrue(
					served.add(signature.headSha256() + signature.journalSha256()),
					"each swap serves a head and journal pair not served before");
			return signature.fingerprint();
		} finally {
			channel.finishAndReleaseAll();
		}
	}

	private static String rawResponse(EmbeddedChannel channel, String target) {
		channel.writeInbound(
				Unpooled.wrappedBuffer(
						("GET " + target + " HTTP/1.1\r\nHost: swap.test\r\n\r\n").getBytes(StandardCharsets.UTF_8)));
		channel.runPendingTasks();
		ByteArrayOutputStream response = new ByteArrayOutputStream();
		Object message;
		while ((message = channel.readOutbound()) != null) {
			try {
				ByteBuf buffer = (ByteBuf) message;
				byte[] bytes = new byte[buffer.readableBytes()];
				buffer.readBytes(bytes);
				response.writeBytes(bytes);
			} finally {
				ReferenceCountUtil.release(message);
			}
		}
		return response.toString(StandardCharsets.UTF_8);
	}

	private static byte[] body(EmbeddedChannel channel, String target) {
		String text = rawResponse(channel, target);
		byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
		assertTrue(text.startsWith("HTTP/1.1 200 OK\r\n"), target + ": " + text);
		int end = text.indexOf("\r\n\r\n");
		return Arrays.copyOfRange(bytes, end + 4, bytes.length); // the head is ASCII, so its char and byte offsets agree
	}
}
