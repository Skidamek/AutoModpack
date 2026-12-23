package pl.skidam.automodpack.client.autotest;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;

import pl.skidam.automodpack_core.fs.DurableFiles;

/** Socket and file transport between the autotest harness and the in-game bridge. */
final class AutoTestTransport {
	static final String BRIDGE_DIR = "automodpack-autotest";
	private static final long MAIN_THREAD_TIMEOUT_SECONDS = 15;
	private static final int FILE_MOVE_RETRIES = 10;
	private static final Object READY_STATE_LOCK = new Object();
	private static final AtomicBoolean READY_STATE_PUBLISHED = new AtomicBoolean(false);
	private static final AtomicBoolean READY_STATE_WRITE_FAILED = new AtomicBoolean(false);

	private AutoTestTransport() {}

	static Path ensureBridgeDir(Path gameDir) throws IOException {
		Path dir = gameDir.resolve(BRIDGE_DIR);
		Files.createDirectories(dir);
		AutoTestBridge.bridgeDir(dir);
		return dir;
	}

	static void publishReadyState() {
		if (!AutoTestBridge.clientReady()) return;
		synchronized (READY_STATE_LOCK) {
			Path dir = AutoTestBridge.bridgeDir();
			int port = AutoTestBridge.serverPort();
			if (dir == null || port <= 0) return;
			if (READY_STATE_PUBLISHED.get()) return;
			try {
				JsonObject state = new JsonObject();
				state.addProperty("status", "ready");
				state.addProperty("port", port);
				writeFile(dir.resolve("bridge-state.json"), state.toString());
				READY_STATE_PUBLISHED.set(true);
				READY_STATE_WRITE_FAILED.set(false);
				AutoTestBridge.LOGGER
						.info("AutoModpack autotest: client ready on 127.0.0.1:{}, wrote bridge-state.json", port);
			} catch (IOException e) {
				if (READY_STATE_WRITE_FAILED.compareAndSet(false, true)) {
					AutoTestBridge.LOGGER.error("Cannot write client-ready state", e);
				}
			}
		}
	}

	static void runSocketServer(Path gameDir, String token, int requestedPort) {
		try {
			ensureBridgeDir(gameDir);
		} catch (IOException e) {
			AutoTestBridge.LOGGER.error("Cannot initialize autotest bridge directory", e);
			return;
		}
		try (ServerSocket server = new ServerSocket(requestedPort, 16, InetAddress.getByName("127.0.0.1"))) {
			AutoTestBridge.serverPort(server.getLocalPort());
			AutoTestBridge.LOGGER.info("AutoModpack bridge socket listening on 127.0.0.1:{}", server.getLocalPort());
			publishReadyState();
			while (!server.isClosed()) {
				Socket client = server.accept();
				Thread handler = new Thread(() -> serveClient(client, token), "AutoModpackBridgeConn");
				handler.setDaemon(true);
				handler.start();
			}
		} catch (IOException e) {
			AutoTestBridge.LOGGER.error("AutoModpack bridge socket server stopped", e);
		}
	}

	static void serveClient(Socket socket, String token) {
		try (socket;
				BufferedReader in = new BufferedReader(
						new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
				BufferedWriter out = new BufferedWriter(
						new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
			socket.setTcpNoDelay(true);
			String line;
			while ((line = in.readLine()) != null) {
				if (line.isBlank()) continue;
				String response = handle(line, token);
				out.write(response);
				out.newLine();
				out.flush();
			}
		} catch (IOException ignored) {
			// The client disconnected; the next connection gets a fresh loop.
		}
	}

	static void runFileFallback(Path gameDir, String token) {
		Path dir;
		try {
			dir = ensureBridgeDir(gameDir);
		} catch (IOException e) {
			AutoTestBridge.LOGGER.error("Cannot initialize autotest bridge directory", e);
			return;
		}
		publishReadyState();
		Path cmd = dir.resolve("bridge-command.json");
		Path rsp = dir.resolve("bridge-response.json");
		while (true) {
			try {
				if (AutoTestBridge.clientReady() && !READY_STATE_PUBLISHED.get()) publishReadyState();
				if (Files.exists(cmd)) {
					String json = Files.readString(cmd, StandardCharsets.UTF_8);
					Files.deleteIfExists(cmd);
					writeFile(rsp, handle(json, token));
				}
				Thread.sleep(50);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				break;
			} catch (Exception e) {
				AutoTestBridge.LOGGER.error("AutoModpack bridge error", e);
			}
		}
	}

	private static String handle(String json, String token) {
		JsonElement requestId = null;
		try {
			JsonObject req = JsonParser.parseString(json).getAsJsonObject();
			requestId = req.get("reqId");
			if (!token.equals(optString(req, "token"))) {
				return withId(err("invalid bridge token"), requestId);
			}
			return withId(exec(req), requestId);
		} catch (Exception e) {
			AutoTestBridge.LOGGER.error("AutoModpack bridge command failed", e);
			return withId(err(e.getMessage()), requestId);
		}
	}

	private static String withId(String responseJson, JsonElement requestId) {
		if (requestId == null || requestId.isJsonNull()) return responseJson;
		JsonObject obj = JsonParser.parseString(responseJson).getAsJsonObject();
		obj.add("reqId", requestId);
		return obj.toString();
	}

	private static String exec(JsonObject req) throws Exception {
		return switch (optString(req, "op")) {
			case "ping" -> ok();
			case "state" -> onMain(() -> AutoTestCapture.state().toString());
			case "gui" -> onMain(() -> AutoTestCapture.gui().toString());
			case "click" -> onMain(() -> AutoTestUiDriver.click(req));
			case "text" -> onMain(() -> AutoTestUiDriver.text(req));
			case "key" -> onMain(() -> AutoTestUiDriver.key(req));
			case "scroll" -> onMain(() -> AutoTestUiDriver.scroll(req));
			case "screenshot" -> AutoTestCapture.screenshot(req);
			case "connect" -> onMain(() -> AutoTestUiDriver.connect(req));
			case "pause" -> onMain(AutoTestUiDriver::pause);
			case "clipboard" -> onMain(AutoTestUiDriver::clipboard);
			case "allowOfflineLan" -> onMain(AutoTestUiDriver::allowOfflineLan);
			case "openChat" -> onMain(() -> AutoTestUiDriver.openChat(req));
			case "disconnect" -> onMain(AutoTestUiDriver::disconnect);
			case "quit" -> onMain(AutoTestUiDriver::quit);
			case "show" -> onMain(() -> AutoTestScreens.show(req));
			case "fixtures" -> AutoTestScreens.list();
			case "window" -> onMain(() -> AutoTestScreens.window(req));
			default -> err("unknown operation: " + optString(req, "op"));
		};
	}

	static <T> String onMain(ThrowingSupplier<T> supplier) throws Exception {
		Minecraft c = Minecraft.getInstance();
		CompletableFuture<T> f = new CompletableFuture<>();
		AtomicBoolean started = new AtomicBoolean();
		Runnable task = () -> {
			if (!started.compareAndSet(false, true)) return;
			try {
				f.complete(supplier.get());
			} catch (Throwable e) {
				// An Error left uncaught would surface as a bogus main-thread timeout.
				f.completeExceptionally(e);
			}
		};
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MAIN_THREAD_TIMEOUT_SECONDS);
		c.execute(task);
		while (true) {
			try {
				T result = f.get(1, TimeUnit.SECONDS);
				return result instanceof String string ? string : String.valueOf(result);
			} catch (TimeoutException e) {
				if (System.nanoTime() > deadline) {
					return err(
							"main_thread_timeout",
							"Minecraft main thread did not respond within " + MAIN_THREAD_TIMEOUT_SECONDS + "s");
				}
				// Minecraft.disconnect drops every queued task, a pending bridge call included.
				if (!started.get()) c.execute(task);
			}
		}
	}

	static void writeFile(Path p, String c) throws IOException {
		Path t = p.resolveSibling(p.getFileName() + ".tmp");
		Files.writeString(t, c, StandardCharsets.UTF_8);
		IOException last = null;
		for (int attempt = 0; attempt < FILE_MOVE_RETRIES; attempt++) {
			try {
				DurableFiles.replace(t, p);
				return;
			} catch (IOException e) {
				last = e;
				try {
					Thread.sleep(25);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw last;
				}
			}
		}
		throw last;
	}

	static JsonObject base() {
		JsonObject o = new JsonObject();
		o.addProperty("ok", true);
		return o;
	}

	static String ok() {
		return "{\"ok\":true}";
	}

	static String err(String m) {
		JsonObject o = new JsonObject();
		o.addProperty("ok", false);
		o.addProperty("error", m == null ? "unknown" : m);
		return o.toString();
	}

	static String err(String code, String message) {
		JsonObject o = new JsonObject();
		o.addProperty("ok", false);
		o.addProperty("code", code);
		o.addProperty("error", message);
		return o.toString();
	}

	static boolean has(JsonObject o, String k) {
		JsonElement e = o.get(k);
		return e != null && !e.isJsonNull();
	}

	static String optString(JsonObject o, String k) {
		JsonElement e = o.get(k);
		return e != null && !e.isJsonNull() ? e.getAsString() : "";
	}

	static int optInt(JsonObject o, String k, int d) {
		JsonElement e = o.get(k);
		return e != null && !e.isJsonNull() ? e.getAsInt() : d;
	}

	static long optLong(JsonObject o, String k, long d) {
		JsonElement e = o.get(k);
		return e != null && !e.isJsonNull() ? e.getAsLong() : d;
	}

	static double optDouble(JsonObject o, String k, double d) {
		JsonElement e = o.get(k);
		return e != null && !e.isJsonNull() ? e.getAsDouble() : d;
	}

	@FunctionalInterface
	interface ThrowingSupplier<T> {
		T get() throws Exception;
	}
}
