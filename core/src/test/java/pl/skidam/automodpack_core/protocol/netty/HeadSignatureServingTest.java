package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.cert.X509Certificate;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.junit.jupiter.api.Test;

import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.config.ServerConfigStore;
import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.signing.HeadSignature;
import pl.skidam.automodpack_core.storage.StoragePaths;

/** {@code /head.sig}: unauthenticated on every listener, bound to the served documents and the presented leaf. */
class HeadSignatureServingTest extends HttpContractFixtures {
	private static final String GET_SIGNATURE = request("/head.sig");

	@Test
	void servedWithoutASecretOnPackAndAdvertiseOnlyListenersOverTheServedDocuments() throws Exception {
		fixture();
		ServerConfigStore.current().validateSecrets = true;
		EmbeddedChannel pack = channel();
		EmbeddedChannel advertiseOnly = new EmbeddedChannel(new HttpContractHandler(server, Runnable::run, true));
		channels.add(advertiseOnly);

		byte[] fromPack = exchangeBytes(pack, GET_SIGNATURE);
		byte[] fromAdvertiseOnly = exchangeBytes(advertiseOnly, GET_SIGNATURE);
		assertTrue(headOf(fromPack).startsWith("HTTP/1.1 200 OK\r\n"), headOf(fromPack));
		assertArrayEquals(bodyOf(fromPack), bodyOf(fromAdvertiseOnly), "one signature serves every listener");
		assertEquals(
				"HTTP/1.1 401 Unauthorized", statusOf(exchange(pack, request("/head"))),
				"the pack still needs a secret");
		assertEquals("HTTP/1.1 404 Not Found", statusOf(exchange(advertiseOnly, request("/head"))));

		HeadSignature signature = HeadSignature.parse(bodyOf(fromPack));
		assertEquals("", signature.tlsLeafSha256(), "a host that never prepared TLS presents no leaf");
		assertEquals(server.signingFingerprint(), signature.fingerprint());

		ServerConfigStore.current().validateSecrets = false;
		pack = channel(); // the 401 closed the first lane
		assertEquals(HeadSignature.sha256Hex(bodyOf(exchangeBytes(pack, request("/head")))), signature.headSha256());
		assertEquals(
				HeadSignature.sha256Hex(bodyOf(exchangeBytes(pack, request("/journal")))), signature.journalSha256());

		String etag = server.documentEtag("head.sig");
		assertEquals(
				"HTTP/1.1 304 Not Modified",
				statusOf(exchange(advertiseOnly, request("/head.sig", "If-None-Match: \"" + etag + "\""))));
		String headOnly = exchange(pack, GET_SIGNATURE.replaceFirst("GET", "HEAD"));
		assertTrue(headOnly.startsWith("HTTP/1.1 200 OK\r\n") && bodyOf(headOnly).isEmpty(), headOnly);
	}

	@Test
	void nothingIsSignedOrCreatedBeforeAPackIsHosted() {
		server = new NettyServer(tempDir);
		assertEquals("HTTP/1.1 404 Not Found", statusOf(exchange(channel(), GET_SIGNATURE)));
		assertFalse(Files.exists(tempDir.resolve(StoragePaths.SIGNING_KEY_FILE)));
	}

	@Test
	void theListenerLeafIsSignedAndReSignedWhenTlsReloads() throws Exception {
		fixture();
		listenOnLoopback();
		ServerConfigStore.current().validateSecrets = true;
		assertTrue(server.start().isPresent());
		Fetched first = fetchOverTls(port());
		assertEquals(server.getCertificateFingerprint(), first.leaf());
		HeadSignature before = HeadSignature.parse(first.body());
		assertEquals(first.leaf(), before.tlsLeafSha256(), "the signature names the leaf the listener presents");
		assertArrayEquals(first.body(), bodyOf(exchangeBytes(advertiseOnlyChannel(), GET_SIGNATURE)));

		server.stop();
		Files.delete(tempDir.resolve(StoragePaths.SERVER_CERT_FILE));
		Files.delete(tempDir.resolve(StoragePaths.SERVER_PRIVATE_KEY_FILE));
		assertTrue(server.start().isPresent());
		Fetched second = fetchOverTls(port());
		assertNotEquals(first.leaf(), second.leaf());
		HeadSignature after = HeadSignature.parse(second.body());
		assertEquals(second.leaf(), after.tlsLeafSha256());
		assertEquals(before.fingerprint(), after.fingerprint(), "a new certificate keeps the signing identity");
		assertEquals(before.headSha256(), after.headSha256());
		assertArrayEquals(second.body(), bodyOf(exchangeBytes(advertiseOnlyChannel(), GET_SIGNATURE)));
	}

	@Test
	void disabledInternalTlsSignsAnEmptyLeaf() throws Exception {
		fixture();
		listenOnLoopback();
		ServerConfigStore.current().disableInternalTLS = true;
		assertTrue(server.start().isPresent());
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress("127.0.0.1", port()), 5000);
			byte[] body = exchangeOver(socket);
			assertEquals("", HeadSignature.parse(body).tlsLeafSha256());
		}
	}

	@Test
	void theHostKeepsX25519ForOlderPeersAndRefusesOtherSmallCurves() throws Exception {
		fixture();
		listenOnLoopback();
		assertTrue(server.start().isPresent());
		handshake("secp384r1");
		handshake("x25519");
		assertThrows(IOException.class, () -> handshake("secp256r1"));
	}

	private void handshake(String group) throws Exception {
		SSLContext context = SSLContext.getInstance("TLSv1.3");
		context.init(null, new TrustManager[]{new AcceptAny()}, null);
		try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port())) {
			SSLParameters parameters = socket.getSSLParameters();
			// Java 20 API: the tests run on 25 but compile against 17.
			SSLParameters.class.getMethod("setNamedGroups", String[].class)
					.invoke(parameters, (Object) new String[]{group});
			socket.setSSLParameters(parameters);
			socket.startHandshake();
		}
	}

	private record Fetched(String leaf, byte[] body) {}

	private static Fetched fetchOverTls(int port) throws Exception {
		SSLContext context = SSLContext.getInstance("TLS");
		context.init(null, new TrustManager[]{new AcceptAny()}, null);
		try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)) {
			socket.startHandshake();
			X509Certificate leaf = (X509Certificate) socket.getSession().getPeerCertificates()[0];
			return new Fetched(NetUtils.getFingerprint(leaf), exchangeOver(socket));
		}
	}

	private static byte[] exchangeOver(Socket socket) throws Exception {
		OutputStream out = socket.getOutputStream();
		out.write(
				"GET /head.sig HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
						.getBytes(StandardCharsets.UTF_8));
		out.flush();
		InputStream in = socket.getInputStream();
		byte[] response = in.readAllBytes();
		assertTrue(headOf(response).startsWith("HTTP/1.1 200 OK\r\n"), headOf(response));
		return bodyOf(response);
	}

	/** The test reads the presented leaf itself; trust is what {@code /head.sig} is checked against, not the subject. */
	private static final class AcceptAny implements X509TrustManager {
		@Override
		public void checkClientTrusted(X509Certificate[] chain, String authType) {}

		@Override
		public void checkServerTrusted(X509Certificate[] chain, String authType) {}

		@Override
		public X509Certificate[] getAcceptedIssuers() {
			return new X509Certificate[0];
		}
	}
}
