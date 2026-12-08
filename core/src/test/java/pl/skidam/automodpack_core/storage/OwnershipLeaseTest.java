package pl.skidam.automodpack_core.storage;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;

import javax.net.ssl.X509ExtendedTrustManager;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import pl.skidam.automodpack_core.protocol.NetUtils;
import pl.skidam.automodpack_core.protocol.OneCrl;
import pl.skidam.automodpack_core.protocol.Trust;
import pl.skidam.automodpack_core.storage.DataRootResolver.Location;
import pl.skidam.automodpack_core.update.ClientObjectStore;
import pl.skidam.automodpack_core.update.ClientStorage;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * In-flight pins are additive leases, so the waiting music and a durable publish (or a second lease) can never drop
 * each other's hashes. Every property here is a deletion-safety property: what a lease states, a collection keeps.
 */
class OwnershipLeaseTest {

	@Test
	void aWaitingMusicLeaseKeepsDurablePinsAndAnotherLease(@TempDir Path temporaryDirectory) throws Exception {
		ClientStorage storage = TestDataRoot
				.open(temporaryDirectory.resolve("game"), temporaryDirectory.resolve("data"));
		Path owners = storage.dataLocation().layout().objectOwnersDirectory();
		Location observer = new Location(
				storage.dataLocation().root(), HashUtils.sha1("observer"), temporaryDirectory.resolve("observer"));
		String music = hash("music");
		String reserved = hash("reserved");
		String other = hash("other");

		try (SharedObjectOwnership.Lease musicLease = ClientObjectStore.acquireLease(storage, Set.of(music));
				SharedObjectOwnership.Lease otherLease = SharedObjectOwnership
						.acquireLease(owners, observer.ownerId(), Set.of(other))) {
			SharedObjectOwnership.publish(storage.dataLocation(), "client", Set.of(reserved));
			Set<String> seen = snapshotSeenBy(observer);
			assertTrue(
					seen.containsAll(Set.of(music, reserved, other)),
					() -> "a lease and a durable publish are additive, never replacements: " + seen);
		}
	}

	@Test
	void closingALeaseRemovesOnlyItsFileAndPin(@TempDir Path temporaryDirectory) throws Exception {
		Location owner = location(temporaryDirectory, "owner");
		Location observer = location(temporaryDirectory, "observer");
		String leased = hash("leased");
		String durable = hash("durable");
		Path leaseFile;

		try (SharedObjectOwnership.Lease lease = SharedObjectOwnership
				.acquireLease(owner.layout().objectOwnersDirectory(), owner.ownerId(), Set.of(leased))) {
			leaseFile = lease.file();
			assertTrue(Files.isRegularFile(leaseFile));
			assertTrue(leaseFile.getFileName().toString().matches(owner.ownerId() + "\\.\\d+-\\d+\\.lease"));
			assertEquals(leased, Files.readString(leaseFile, StandardCharsets.UTF_8).strip());
			SharedObjectOwnership.publish(owner, "client", Set.of(durable));
			assertTrue(snapshotSeenBy(observer).containsAll(Set.of(leased, durable)));
		}

		assertFalse(Files.exists(leaseFile));
		Set<String> seen = snapshotSeenBy(observer);
		assertFalse(seen.contains(leased), "a closed lease no longer pins");
		assertTrue(seen.contains(durable), "a closed lease never removes a durable pin");
	}

	@Test
	void aLeaseFromADeadProcessIsReapedAndItsPinIsDropped(@TempDir Path temporaryDirectory) throws Exception {
		Location owner = location(temporaryDirectory, "owner");
		Location observer = location(temporaryDirectory, "observer");
		Path owners = owner.layout().objectOwnersDirectory();
		Files.createDirectories(owners);
		String stale = hash("stale");
		Path lease = owners.resolve(owner.ownerId() + "." + deadPid() + "-1.lease");
		Files.writeString(lease, stale + "\n", StandardCharsets.UTF_8);

		Set<String> seen = snapshotSeenBy(observer);

		assertFalse(Files.exists(lease), "a lease whose process is gone must not pin bytes forever");
		assertFalse(seen.contains(stale));
	}

	@Test
	void oneCrlGenerationAdvancesAndTheTrustManagerKeepsRejectingABlockedCertificate() throws Exception {
		Trust.start();
		X509Certificate certificate = NetUtils.selfSign(NetUtils.generateKeyPair());
		KeyStore anchors = KeyStore.getInstance(KeyStore.getDefaultType());
		anchors.load(null, null);
		anchors.setCertificateEntry("lease-test-anchor", certificate);
		X509ExtendedTrustManager manager = Trust.trustManager(anchors);
		assertDoesNotThrow(() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"));

		String spki = HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getPublicKey().getEncoded()));
		long before = OneCrl.generation();
		try {
			OneCrl.applyFeed(Set.of(), Set.of(spki));
			assertTrue(OneCrl.generation() > before, "applying a blocked set advances the generation");
			CertificateException rejected = assertThrows(
					CertificateException.class,
					() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"));
			assertTrue(rejected.getMessage().contains("OneCRL"), rejected::toString);
			assertThrows(
					CertificateException.class,
					() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"),
					"the same manager must reject on the cached handshake path too");
		} finally {
			OneCrl.applyFeed(Set.of(), Set.of());
		}
		assertDoesNotThrow(
				() -> manager.checkServerTrusted(new X509Certificate[]{certificate}, "RSA"),
				"the memoized anchors refresh when the blocked set changes");
	}

	private static Set<String> snapshotSeenBy(Location location) throws Exception {
		Set<String> seen = new HashSet<>();
		SharedObjectOwnership.withGlobalReferences(location, "client", Set.of(), snapshot -> {
			seen.addAll(snapshot);
			return null;
		});
		return seen;
	}

	private static Location location(Path temporaryDirectory, String instance) {
		Path root = temporaryDirectory.resolve("data");
		Path instancePath = temporaryDirectory.resolve(instance);
		return new Location(
				root, HashUtils.sha1(instancePath.toString().getBytes(StandardCharsets.UTF_8)), instancePath);
	}

	private static String hash(String value) {
		return HashUtils.sha1(value.getBytes(StandardCharsets.UTF_8));
	}

	private static long deadPid() {
		long pid = Integer.MAX_VALUE;
		while (ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent()) pid--;
		return pid;
	}
}
