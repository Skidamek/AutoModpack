package pl.skidam.automodpack_core.protocol.netty.handler;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;

import pl.skidam.automodpack_core.protocol.netty.NettyServer;

/** The PROXY protocol header handler. */
class HttpProxyProtocolTest extends HttpContractFixtures {
	@Test
	void aProxyHeaderFeedsRealRemoteAddrAndPassesTheRestThrough() {
		EmbeddedChannel channel = new EmbeddedChannel(new ProxyProtocolHandler());
		String proxy = "PROXY TCP4 192.0.2.1 192.0.2.2 5555 25565\r\n";
		byte[] rest = "GET /head HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8);
		channel.writeInbound(Unpooled.wrappedBuffer(proxy.getBytes(StandardCharsets.UTF_8), rest));
		InetSocketAddress remote = (InetSocketAddress) channel.attr(NettyServer.REAL_REMOTE_ADDR).get();
		assertEquals("192.0.2.1", remote.getAddress().getHostAddress());
		assertEquals(5555, remote.getPort());
		assertNull(channel.pipeline().get(ProxyProtocolHandler.class));
		assertArrayEquals(rest, readBytes(channel));
		channel.finishAndReleaseAll();
		EmbeddedChannel plain = new EmbeddedChannel(new ProxyProtocolHandler());
		byte[] untouched = "PLAIN\r\n".getBytes(StandardCharsets.UTF_8);
		plain.writeInbound(Unpooled.wrappedBuffer(untouched));
		assertNull(plain.attr(NettyServer.REAL_REMOTE_ADDR).get());
		assertNull(plain.pipeline().get(ProxyProtocolHandler.class));
		assertArrayEquals(untouched, readBytes(plain));
		plain.finishAndReleaseAll();
	}

	@Test
	void aProxyHeaderSplitAcrossPacketsWaitsForTheRestBeforeFeedingRealRemoteAddr() {
		EmbeddedChannel channel = new EmbeddedChannel(new ProxyProtocolHandler());
		channel.writeInbound(Unpooled.copiedBuffer("PROXY TCP4 192.0.2.1 198.", StandardCharsets.US_ASCII));
		assertTrue(channel.isOpen(), "an incomplete PROXY header must not close the connection");
		channel.writeInbound(Unpooled.copiedBuffer("51.100.1 41000 25565\r\nhello", StandardCharsets.US_ASCII));
		ByteBuf payload = channel.readInbound();
		try {
			assertEquals("hello", payload.toString(StandardCharsets.US_ASCII));
		} finally {
			payload.release();
		}
		assertEquals(new InetSocketAddress("192.0.2.1", 41000), channel.attr(NettyServer.REAL_REMOTE_ADDR).get());
		channel.finishAndReleaseAll();
	}
}
