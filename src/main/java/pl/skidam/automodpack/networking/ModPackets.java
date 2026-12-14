package pl.skidam.automodpack.networking;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;

public class ModPackets {
	public record ConnectionAttempt(
			InetSocketAddress origin,
			String expectedFingerprint,
			String expectedSigningFingerprint) {}

	private static volatile ConnectionAttempt connectionAttempt;
	private static final AtomicBoolean loginQueryArrived = new AtomicBoolean();

	public static void setConnectionAttempt(ConnectionAttempt attempt) {
		connectionAttempt = attempt;
		loginQueryArrived.set(false);
	}

	public static ConnectionAttempt getConnectionAttempt() {
		return connectionAttempt;
	}

	public static void markLoginQueryArrived() {
		loginQueryArrived.set(true);
	}

	public static boolean loginQueryArrived() {
		return loginQueryArrived.get();
	}
}
