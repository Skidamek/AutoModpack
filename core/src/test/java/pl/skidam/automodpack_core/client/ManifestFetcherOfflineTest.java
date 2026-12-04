package pl.skidam.automodpack_core.client;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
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
import pl.skidam.automodpack_core.protocol.ModpackConnectionMode;
import pl.skidam.automodpack_core.protocol.UnauthorizedException;
import pl.skidam.automodpack_core.update.ClientStorage;

class ManifestFetcherOfflineTest {

	@Test
	void classifiesConnectionFailuresDistinctlyFromProtocolErrors() {
		assertTrue(ManifestFetcher.isConnectionFailure(new ConnectException("Connection refused")));
		assertTrue(ManifestFetcher.isConnectionFailure(new UnknownHostException("offline.invalid")));
		assertTrue(ManifestFetcher.isConnectionFailure(new SocketTimeoutException("Read timed out")));
		assertTrue(ManifestFetcher.isConnectionFailure(new TimeoutException("Timed out")));
		assertTrue(ManifestFetcher.isConnectionFailure(new CompletionException(new IOException("wrapped", new ConnectException("refused")))));

		assertFalse(ManifestFetcher.isConnectionFailure(new UnauthorizedException()));
		assertFalse(ManifestFetcher.isConnectionFailure(new IllegalStateException("corrupt")));
		assertFalse(ManifestFetcher.isConnectionFailure(null));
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

		assertThrows(StoredModpackConnection.ServerUnreachableException.class, () -> StoredModpackConnection.open(storage, modpackId, false));
		assertThrows(StoredModpackConnection.ServerUnreachableException.class, () -> StoredModpackConnection.openTransport(storage, modpackId, false));

		ModpackSync sync = new ModpackSync(storage, TestEnvironment.noopLoader());
		ModpackSync.Route.Stored route = sync.storedRoute(modpackId, false).orElseThrow();
		ModpackSync.FetchFailure failure = assertThrows(ModpackSync.FetchFailure.class, () -> sync.fetch(route));
		assertEquals(ManifestFetcher.ManifestFetchState.CONNECTION_FAILED, failure.state());
		assertTrue(failure.serverUnreachable());
	}
}
