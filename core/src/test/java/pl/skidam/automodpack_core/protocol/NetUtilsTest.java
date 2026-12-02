package pl.skidam.automodpack_core.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NetUtilsTest {
	@Test
	void shortensFingerprintWithoutShowingItsMiddle() {
		String fingerprint = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

		String shortened = NetUtils.shortenFingerprint(fingerprint, 16);

		assertEquals("0123456789abcdef...0123456789abcdef", shortened);
		assertFalse(shortened.contains(fingerprint));
		assertEquals("short fingerprint", NetUtils.shortenFingerprint("short fingerprint", 16));
	}

	@Test
	void matchesFingerprintNormalizesSeparatorsAndCase() {
		String expected = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
		String upper = "0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF";
		String colonSeparated = "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef:01:23:45:67:89:ab:cd:ef";
		String spacedAndHyphenated = " 0123-4567 89ab-cdef 0123-4567 89ab-cdef\n0123-4567 89ab-cdef 0123-4567 89ab-cdef ";

		assertTrue(NetUtils.matchesFingerprint(expected, expected));
		assertTrue(NetUtils.matchesFingerprint(upper, expected));
		assertTrue(NetUtils.matchesFingerprint(colonSeparated, expected));
		assertTrue(NetUtils.matchesFingerprint(spacedAndHyphenated, upper));
		assertFalse(NetUtils.matchesFingerprint(expected.substring(0, 63), expected));
		assertFalse(NetUtils.matchesFingerprint(expected + "0", expected));
		assertFalse(NetUtils.matchesFingerprint(null, expected));
		assertFalse(NetUtils.matchesFingerprint(expected, null));
		assertFalse(NetUtils.matchesFingerprint("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz", "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz"));
	}

	@Test
	void privateKeyIsOwnerOnlyOnPosix(@TempDir Path directory) throws Exception {
		Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
		Path keyPath = directory.resolve("private-key.pem");

		NetUtils.savePrivateKey(NetUtils.generateKeyPair().getPrivate(), keyPath);
		assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(keyPath));
	}

	@Test
	void privateKeyIsOwnerOnlyOnAcl(@TempDir Path directory) throws Exception {
		Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("acl"));
		Path keyPath = directory.resolve("private-key.pem");
		NetUtils.savePrivateKey(NetUtils.generateKeyPair().getPrivate(), keyPath);
		AclFileAttributeView view = Files.getFileAttributeView(keyPath, AclFileAttributeView.class);
		Assumptions.assumeTrue(view != null);
		UserPrincipal owner = Files.getOwner(keyPath);
		for (AclEntry entry : view.getAcl()) {
			if (entry.type() == AclEntryType.ALLOW) assertEquals(owner, entry.principal(), entry::toString);
		}
		assertTrue(view.getAcl().stream().anyMatch(entry -> entry.type() == AclEntryType.ALLOW && owner.equals(entry.principal())));
	}

	@Test
	void createsJdkCompatibleSelfSignedCertificateWithoutInstallingProvider(@TempDir Path directory) throws Exception {
		Provider providerBefore = Security.getProvider("BC");
		var keyPair = NetUtils.generateKeyPair();

		X509Certificate certificate = NetUtils.selfSign(keyPair);

		assertEquals(certificate.getSubjectX500Principal(), certificate.getIssuerX500Principal());
		assertEquals(keyPair.getPublic(), certificate.getPublicKey());
		assertEquals("SHA256withRSA", certificate.getSigAlgName());
		assertDoesNotThrow(() -> certificate.checkValidity());
		assertDoesNotThrow(() -> certificate.verify(keyPair.getPublic()));
		assertSame(providerBefore, Security.getProvider("BC"));

		Path certificatePath = directory.resolve("certificate.pem");
		NetUtils.saveCertificate(certificate, certificatePath);
		X509Certificate loadedCertificate = NetUtils.loadCertificate(certificatePath);
		assertEquals(NetUtils.getFingerprint(certificate), NetUtils.getFingerprint(loadedCertificate));
	}

	@Test
	void ensureSelfSignedTlsPairWritesAMatchingPairAndLeavesItAlone(@TempDir Path directory) throws Exception {
		Path certFile = directory.resolve("certificate.crt");
		Path keyFile = directory.resolve("private-key.pem");
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		assertTrue(Files.isRegularFile(certFile));
		assertTrue(Files.isRegularFile(keyFile));
		NetUtils.validateKeyMatchesCertificate(NetUtils.loadPrivateKey(keyFile), NetUtils.loadCertificate(certFile));
		String fingerprint = NetUtils.getFingerprint(NetUtils.loadCertificate(certFile));
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		assertEquals(fingerprint, NetUtils.getFingerprint(NetUtils.loadCertificate(certFile)));
	}

	@Test
	void ensureSelfSignedTlsPairKeepsAnExistingKeyAndSignsACertificateWithIt(@TempDir Path directory) throws Exception {
		Path certFile = directory.resolve("certificate.crt");
		Path keyFile = directory.resolve("private-key.pem");
		NetUtils.savePrivateKey(NetUtils.generateKeyPair().getPrivate(), keyFile);
		byte[] existingKey = Files.readAllBytes(keyFile);
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		assertArrayEquals(existingKey, Files.readAllBytes(keyFile));
		NetUtils.validateKeyMatchesCertificate(NetUtils.loadPrivateKey(keyFile), NetUtils.loadCertificate(certFile));
	}

	@Test
	void ensureSelfSignedTlsPairSignsACertificateWithAnExistingEcKey(@TempDir Path directory) throws Exception {
		for (String curve : new String[]{"secp256r1", "secp384r1", "secp521r1"}) {
			Path subdir = Files.createDirectory(directory.resolve(curve));
			Path certFile = subdir.resolve("certificate.crt");
			Path keyFile = subdir.resolve("private-key.pem");
			KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
			generator.initialize(new ECGenParameterSpec(curve));
			KeyPair ecPair = generator.generateKeyPair();
			NetUtils.savePrivateKey(ecPair.getPrivate(), keyFile);
			NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
			X509Certificate certificate = NetUtils.loadCertificate(certFile);
			assertEquals(ecPair.getPublic(), certificate.getPublicKey(), curve);
			assertEquals("SHA256withECDSA", certificate.getSigAlgName(), curve);
			NetUtils.validateKeyMatchesCertificate(NetUtils.loadPrivateKey(keyFile), certificate);
		}
	}

	@Test
	void ensureSelfSignedTlsPairRefusesAnUnreadableKeyWithoutTouchingIt(@TempDir Path directory) throws Exception {
		Path certFile = directory.resolve("certificate.crt");
		Path keyFile = directory.resolve("private-key.pem");
		Files.writeString(keyFile, "not a key");
		assertThrows(IllegalStateException.class, () -> NetUtils.ensureSelfSignedTlsPair(certFile, keyFile));
		assertEquals("not a key", Files.readString(keyFile));
		assertFalse(Files.exists(certFile));
	}

	@Test
	void ensureSelfSignedTlsPairRefusesWhenOnlyTheCertExists(@TempDir Path directory) throws Exception {
		Path certFile = directory.resolve("certificate.crt");
		Path keyFile = directory.resolve("private-key.pem");
		NetUtils.ensureSelfSignedTlsPair(certFile, keyFile);
		String fingerprint = NetUtils.getFingerprint(NetUtils.loadCertificate(certFile));
		Files.delete(keyFile);
		IllegalStateException failure = assertThrows(IllegalStateException.class, () -> NetUtils.ensureSelfSignedTlsPair(certFile, keyFile));
		assertTrue(failure.getMessage().contains("without a private key"));
		assertFalse(Files.exists(keyFile));
		assertEquals(fingerprint, NetUtils.getFingerprint(NetUtils.loadCertificate(certFile)));
	}

	@Test
	void oidWritesTheDottedFormTheStandardsName() {
		assertArrayEquals(new byte[]{0x06, 0x09, 0x2A, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xF7, 0x0D, 0x01, 0x01, 0x0B}, Der.oid("1.2.840.113549.1.1.11"),
				"id-sha256WithRSAEncryption");
		assertArrayEquals(new byte[]{0x06, 0x08, 0x2A, (byte) 0x86, 0x48, (byte) 0xCE, 0x3D, 0x04, 0x03, 0x02}, Der.oid("1.2.840.10045.4.3.2"), "ecdsa-with-SHA256");
		// A second arc past 127 spans more than one base-128 octet, which the first arc's join does not hide.
		assertArrayEquals(new byte[]{0x06, 0x03, (byte) 0x82, 0x18, 0x03}, Der.oid("2.200.3"));
		assertThrows(IllegalArgumentException.class, () -> Der.oid("1.40.1"));
	}
}
