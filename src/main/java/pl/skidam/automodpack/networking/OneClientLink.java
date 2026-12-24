package pl.skidam.automodpack.networking;

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import io.netty.channel.Channel;

import pl.skidam.automodpack_core.protocol.PeerHosts;
import pl.skidam.automodpack_core.protocol.PeerLinks;
import pl.skidam.automodpack_core.protocol.netty.SharedBacklog;
import pl.skidam.automodpack_core.utils.HashUtils;

/**
 * Worlds shared through OneClient, whose PolyPlus mod carries the game over Epic's peer-to-peer network. PolyPlus
 * offers no API for this, so its classes are reached by reflection, and only from a connection it made.
 */
public final class OneClientLink {
	private static final Logger LOGGER = LogManager.getLogger(OneClientLink.class);
	private static final String NETWORK_PACKAGE = "org.polyfrost.polyplus.client.network.";
	private static final String ADDRESS_CLASS = NETWORK_PACKAGE + "p2p.EosP2PAddress";
	private static final String CHANNEL_CLASS = NETWORK_PACKAGE + "p2p.EosP2PChannel";
	// A host accepts any socket named like its session up to these last hex digits, which tell a guest's connections apart.
	private static final int SOCKET_TAIL = 4;

	/** Every link of this game sends through PolyPlus' one queue, so all lanes share one budget. */
	private static final SharedBacklog BACKLOG = new SharedBacklog(OneClientLink::queuedBytes);
	private static volatile ClassLoader polyPlus;

	private OneClientLink() {}

	/** Opens the link behind a joined world and returns the host's own origin; null when the address is no OneClient world or this PolyPlus is incompatible. */
	public static InetSocketAddress open(SocketAddress remote) {
		if (!isLink(remote)) return null;
		try {
			ClassLoader loader = remote.getClass().getClassLoader();
			Object user = call(remote, "getUser");
			Object socket = call(remote, "getSocket");
			String socketName = (String) call(socket, "getName");
			String session = socketName.substring(0, socketName.length() - SOCKET_TAIL);
			String gameTail = socketName.substring(session.length());
			Constructor<?> newSocket = socket.getClass().getConstructor(String.class);
			Constructor<?> newAddress = remote.getClass().getConstructor(user.getClass(), socket.getClass());
			Constructor<?> newChannel = Class.forName(CHANNEL_CLASS, true, loader).getConstructor();
			AtomicInteger tails = new AtomicInteger(ThreadLocalRandom.current().nextInt());

			InetSocketAddress origin = PeerHosts.origin(HashUtils.sha1((String) call(user, "getRaw")));
			PeerLinks.open(origin, new PeerLinks.Link(() -> (Channel) create(newChannel), () -> {
				String tail;
				do {
					tail = String.format(Locale.ROOT, "%04x", tails.getAndIncrement() & 0xffff);
				} while (tail.equals(gameTail));
				return (SocketAddress) create(newAddress, user, create(newSocket, session + tail));
			}));
			return origin;
		} catch (ReflectiveOperationException | RuntimeException e) {
			LOGGER.error("This PolyPlus version is not one AutoModpack can open a download lane through", e);
			return null;
		}
	}

	/** The send budget {@code channel} shares with the other links when it is one of PolyPlus', else null. */
	public static SharedBacklog backlog(Channel channel) {
		if (!channel.getClass().getName().equals(CHANNEL_CLASS)) return null;
		polyPlus = channel.getClass().getClassLoader();
		return BACKLOG;
	}

	private static long queuedBytes() {
		try {
			Object holder = Class.forName(CHANNEL_CLASS + "$Holder", true, polyPlus).getField("INSTANCE").get(null);
			return (long) call(call(holder, "getBridge"), "outboundQueueBytes");
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Cannot read PolyPlus' send queue", e);
		}
	}

	/** Accepts the invite to the last OneClient world again, the only way back into one; false when PolyPlus cannot. */
	public static boolean rejoin(SocketAddress remote) {
		try {
			Class<?> sessions = Class
					.forName(NETWORK_PACKAGE + "p2p.P2PSessionManager", true, remote.getClass().getClassLoader());
			if (!(boolean) sessions.getMethod("canRejoin").invoke(null)) return false;
			sessions.getMethod("rejoin").invoke(null);
			return true;
		} catch (ReflectiveOperationException e) {
			LOGGER.error("Could not rejoin the OneClient world", e);
			return false;
		}
	}

	public static boolean isLink(SocketAddress remote) {
		return remote != null && remote.getClass().getName().equals(ADDRESS_CLASS);
	}

	private static Object call(Object target, String method) throws ReflectiveOperationException {
		return target.getClass().getMethod(method).invoke(target);
	}

	private static Object create(Constructor<?> constructor, Object... arguments) {
		try {
			return constructor.newInstance(arguments);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Cannot create PolyPlus' " + constructor.getDeclaringClass().getName(), e);
		}
	}
}
