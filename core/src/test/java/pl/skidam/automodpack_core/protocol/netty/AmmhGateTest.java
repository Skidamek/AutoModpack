package pl.skidam.automodpack_core.protocol.netty;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.protocol.NetUtils;

/** The AMMH magic gate's mode-dependent routing. */
class AmmhGateTest extends HttpContractFixtures {
	private record GateCase(boolean shared, boolean magic, boolean closed, boolean forwarded, boolean served) {}

	static List<GateCase> gateCases() {
		return List.of(
				new GateCase(false, true, false, false, true), new GateCase(true, true, false, false, true),
				new GateCase(false, false, true, false, false), new GateCase(true, false, false, true, false));
	}

	@Test
	void theMagicGateSwapsOrPassesTrafficByMode() throws Exception {
		for (GateCase gate : gateCases()) {
			fixture();
			server.startSharedTraffic();
			server.startReaders();
			CountingVanillaHandler vanilla = new CountingVanillaHandler();
			EmbeddedChannel channel = new EmbeddedChannel();
			channel.pipeline().addFirst("automodpack-magic-gate", new AmmhGateHandler(server, gate.shared()));
			if (gate.shared() && gate.magic()) channel.pipeline().addLast(vanilla);
			ByteBuf inbound = gate.magic() ? magicPacket("automodpack.example", request("/head"))
					: Unpooled.wrappedBuffer("GET /head HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8));
			channel.writeInbound(inbound);
			channel.runPendingTasks();
			if (gate.closed()) assertFalse(channel.isActive(), "non-magic dedicated traffic closes");
			if (gate.forwarded()) {
				assertTrue(channel.isActive());
				assertEquals("GET /head HTTP/1.1\r\n\r\n", new String(readBytes(channel), StandardCharsets.UTF_8));
				assertNull(channel.pipeline().get(HttpContractHandler.class));
			}
			if (gate.served()) {
				ByteBuf amok = channel.readOutbound();
				try {
					assertEquals(NetUtils.MAGIC_AMOK, amok.readInt());
				} finally {
					amok.release();
				}
				long responseDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
				String response = drain(channel);
				while (!response.startsWith("HTTP/1.1 200 OK\r\n") && System.nanoTime() < responseDeadline) {
					Thread.sleep(10);
					channel.runPendingTasks();
					response = drain(channel);
				}
				assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
				assertNull(channel.pipeline().get(AmmhGateHandler.class));
				assertNotNull(channel.pipeline().get(HttpContractHandler.class));
				assertEquals(0, vanilla.received.get());
			}
			channel.finishAndReleaseAll();
			server.stop();
			server = null;
		}
	}
}
