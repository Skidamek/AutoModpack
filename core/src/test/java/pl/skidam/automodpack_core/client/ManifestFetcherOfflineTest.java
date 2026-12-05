package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.auth.ConnectionStore;
import pl.skidam.automodpack_core.config.ConnectionJsons;
import pl.skidam.automodpack_core.modpack.ModpackId;
import pl.skidam.automodpack_core.protocol.MissingObjectException;
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.UnauthorizedException;
import pl.skidam.automodpack_core.update.ClientStorage;

class ManifestFetcherOfflineTest {

	@Test
	void classifiesReachabilityAndLaneRecoveryFromOneCauseChain() {
		ManifestFetcher.Failure refused = ManifestFetcher.classify(new ConnectException("Connection refused"));
		assertTrue(refused.serverUnreachable());
		assertFalse(refused.retryableLaneLoss(), "a refused route is not a lane that can be re-issued");

		ManifestFetcher.Failure reset = ManifestFetcher.classify(new SocketException("Connection reset"));
		assertTrue(reset.serverUnreachable());
		assertTrue(reset.retryableLaneLoss(), "a reset lane is re-issued even though the endpoint counts as unreachable when the retries are spent");

		ManifestFetcher.Failure readTimeout = ManifestFetcher.classify(new SocketTimeoutException("Read timed out"));
		assertTrue(readTimeout.serverUnreachable());
		assertTrue(readTimeout.retryableLaneLoss());

		ManifestFetcher.Failure waitTimeout = ManifestFetcher.classify(new TimeoutException("Timed out"));
		assertTrue(waitTimeout.serverUnreachable());
		assertFalse(waitTimeout.retryableLaneLoss());

		assertTrue(ManifestFetcher.classify(new UnknownHostException("offline.invalid")).serverUnreachable());
		assertTrue(ManifestFetcher.classify(new CompletionException(new IOException("wrapped", new ConnectException("refused")))).serverUnreachable());
		assertTrue(ManifestFetcher.classify(new IOException("lane lost")).retryableLaneLoss());

		assertFalse(ManifestFetcher.classify(new UnauthorizedException()).retryableLaneLoss());
		assertFalse(ManifestFetcher.classify(new MissingObjectException()).retryableLaneLoss());
		assertFalse(ManifestFetcher.classify(new IllegalStateException("corrupt")).serverUnreachable());
		assertFalse(ManifestFetcher.classify(new IllegalStateException("corrupt")).retryableLaneLoss());
		assertFalse(ManifestFetcher.classify(null).serverUnreachable());
		assertFalse(ManifestFetcher.classify(null).retryableLaneLoss());
	}

	@Test
	void offlineServerReturnsConnectionFailedAndThrowsServerUnreachable(@TempDir Path tempDir) throws Exception {
		int unusedPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			unusedPort = socket.getLocalPort();
		}
		ClientStorage storage = ClientStorage.open(tempDir);
		InetSocketAddress address = new InetSocketAddress("127.0.0.1", unusedPort);
		ConnectionJsons.ConnectionInfo info = new ConnectionJsons.ConnectionInfo(address, address, ModpackConnectionMode.MAGIC, null);
		String modpackId = ModpackId.generate();
		ConnectionStore.saveConnection(storage, modpackId, info);

		ManifestFetcher.ManifestFetchResult result = ManifestFetcher.requestServerModpackContent(storage, info, null, false, modpackId);
		assertFalse(result.successful());
		assertEquals(ManifestFetcher.ManifestFetchState.CONNECTION_FAILED, result.state());

		assertThrows(ModpackSync.ServerUnreachableException.class, () -> openTransport(storage, modpackId));

		ModpackSync sync = new ModpackSync(storage, TestEnvironment.noopLoader());
		ModpackSync.Route.Stored route = sync.storedRoute(modpackId, false).orElseThrow();
		ModpackSync.FetchFailure failure = assertThrows(ModpackSync.FetchFailure.class, () -> sync.fetch(route));
		assertEquals(ManifestFetcher.ManifestFetchState.CONNECTION_FAILED, failure.state());
		assertTrue(failure.serverUnreachable());
	}

	private static void openTransport(ClientStorage storage, String modpackId) throws Exception {
		ModpackSync.Seeded seeded = ModpackSync.seed(storage, modpackId);
		ModpackSync.openTransport(seeded.connection(), seeded.secret(), false);
	}
}
