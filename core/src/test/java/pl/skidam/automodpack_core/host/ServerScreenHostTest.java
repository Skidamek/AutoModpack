package pl.skidam.automodpack_core.host;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.Executor;

import org.junit.jupiter.api.Test;

import pl.skidam.automodpack_core.TestEnvironment;
import pl.skidam.automodpack_core.change.ChangeSet;
import pl.skidam.automodpack_core.env.EnvironmentType;
import pl.skidam.automodpack_core.env.ModPlatform;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Action;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Reply;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Request;
import pl.skidam.automodpack_core.host.ServerScreenJsons.Result;
import pl.skidam.automodpack_core.json.ConfigTools;
import pl.skidam.automodpack_core.storage.StoragePaths;
import pl.skidam.automodpack_core.update.ClientStorage;

/** The Server screen's requests: who may make them, what they change, and what a reply may carry. */
class ServerScreenHostTest extends HostHarness {
	private final FakePlayer player = new FakePlayer();
	private Executor worker = Runnable::run;
	private int sharingChanges;

	@Test
	void aPlayerWhoIsNoOperatorChangesNothing() throws Exception {
		publishTwoVersions();
		server.start();
		write("three");
		String token = token();
		String journal = journal();
		player.manages = false;

		for (Action action : Action.values()) {
			Reply reply = ask(action, request -> {
				request.seq = 1;
				request.guard = token;
				request.packId = "";
				request.notice = HostCommands.Notice.FORCE;
			});
			assertEquals(Result.DENIED, reply.result, action.name());
			assertNull(reply.state, action.name());
			assertNull(reply.history, action.name());
			assertNull(reply.preview, action.name());
		}

		assertFalse(host().open(player));
		assertEquals(token, token());
		assertEquals(journal, journal());
		assertTrue(server.isRunning());
		assertEquals(0, sharingChanges);
		assertEquals("", sink.text());
	}

	@Test
	void anOperatorWhoLosesTheRightMeanwhileLearnsNothingMore() throws Exception {
		publishTwoVersions();
		Queue<Runnable> queued = new ArrayDeque<>();
		worker = queued::add;
		send(Action.HISTORY, request -> {});
		player.manages = false;
		queued.remove().run();

		assertEquals(Result.DENIED, player.last().result);
		assertNull(player.last().history);
	}

	@Test
	void onlyTheWorldOwnerSwitchesSharing() throws Exception {
		TestEnvironment.swap(
				EnvironmentType.CLIENT, ModPlatform.FABRIC, "test", "test", "test", "test", TestEnvironment.outerJar());
		Hosting.installRole(HostRole.open(EnvironmentType.CLIENT, gameDirectory, executor));

		assertEquals(Result.DENIED, ask(Action.SHARE, request -> request.packId = "").result);
		assertNull(ask(Action.STATE, request -> {}).state.sharing);
		assertTrue(ClientStorage.open(gameDirectory).clientConfig().current().shareGeneratedModpack);

		player.owner = true;
		assertTrue(ask(Action.STATE, request -> {}).state.sharing.shared);
		assertEquals(Result.CHANGED, ask(Action.SHARE, request -> request.packId = "another").result);
		Reply off = ask(Action.SHARE, request -> request.packId = "");
		assertEquals(Result.OK, off.result);
		assertFalse(off.state.sharing.shared);
		assertEquals(1, sharingChanges);
	}

	@Test
	void publishesWhatThePreviewShowedAndRefusesAnythingElse() throws Exception {
		installGeneratedRole();
		write("one");
		Reply first = ask(Action.PREVIEW, request -> {});
		assertEquals(1, first.preview.added);
		assertNull(first.preview.guard);
		assertEquals(Result.OK, ask(Action.PUBLISH, request -> request.notes = "First").result);
		assertEquals(Result.CHANGED, ask(Action.PUBLISH, request -> {}).result);

		write("two");
		String guard = ask(Action.PREVIEW, request -> {}).preview.guard;
		write("three");
		String before = token();
		assertEquals(Result.CHANGED, ask(Action.PUBLISH, request -> request.guard = guard).result);
		assertEquals(before, token());

		String fresh = ask(Action.PREVIEW, request -> {}).preview.guard;
		assertEquals(Result.OK, ask(Action.PUBLISH, request -> request.guard = fresh).result);
		assertEquals(Result.NO_CHANGES, republish().result);
		assertEquals(2, ask(Action.HISTORY, request -> {}).history.entries.size());
	}

	@Test
	void revertsOnlyThePackTheOperatorLookedAt() throws Exception {
		publishTwoVersions();
		Reply preview = ask(Action.PREVIEW, request -> request.seq = 1);
		assertEquals(1, preview.preview.modified);

		write("three");
		assertEquals(Result.OK, republish().result);
		assertEquals(
				Result.CHANGED, revert(preview.preview.guard).result, "another operator published in the meantime");

		assertEquals(Result.OK, revert(ask(Action.PREVIEW, request -> request.seq = 1).preview.guard).result);
		ServerScreenJsons.History history = ask(Action.HISTORY, request -> {}).history;
		assertEquals(4, history.currentSeq);
		assertEquals("First", history.entries.get(0).notes);
		assertEquals(Result.FAILED, ask(Action.VERSION, request -> request.seq = 99).result);
		assertEquals(1, ask(Action.VERSION, request -> request.seq = 2).version.changes.changes().size());
	}

	@Test
	void startsAndStopsTheHost() throws Exception {
		publishTwoVersions();
		assertTrue(ask(Action.START, request -> {}).state.running);
		assertTrue(ask(Action.RESTART, request -> {}).state.running);
		assertFalse(ask(Action.STOP, request -> {}).state.running);
	}

	@Test
	void unreadableAndOversizedRequestsAreIgnored() throws Exception {
		publishTwoVersions();
		String token = token();
		String longNotes = "n".repeat(ServerScreenJsons.MAX_NOTES + 1);
		for (String payload : List.of(
				"", "nonsense", "[]", "{\"id\":1}", "{\"id\":1,\"action\":\"NOPE\"}", "{\"id\":0,\"action\":\"STATE\"}",
				"{\"id\":1,\"action\":\"STOP\",\"seq\":-1}",
				"{\"id\":1,\"action\":\"REVERT\",\"seq\":1,\"guard\":\"" + token + "\",\"notes\":\"" + longNotes
						+ "\"}",
				"{\"id\":1,\"action\":\"STOP\",\"notes\":\"" + "n".repeat(ServerScreenJsons.MAX_REQUEST_BYTES)
						+ "\"}")) {
			host().receive(player, payload.getBytes(StandardCharsets.UTF_8));
		}
		assertTrue(player.replies.isEmpty());
		assertEquals(token, token());
	}

	@Test
	void onePlayerCannotQueueWorkWithoutEnd() throws Exception {
		publishTwoVersions();
		Queue<Runnable> queued = new ArrayDeque<>();
		worker = queued::add;
		ServerScreenHost host = host();
		for (int index = 0; index < 20; index++) {
			host.receive(player, "{\"id\":7,\"action\":\"STATE\"}".getBytes(StandardCharsets.UTF_8));
		}
		assertTrue(queued.size() < 20);
		assertTrue(player.replies.stream().allMatch(reply -> reply.result == Result.BUSY));
		queued.forEach(Runnable::run);
		player.replies.clear();
		queued.clear();
		host.receive(player, "{\"id\":8,\"action\":\"STATE\"}".getBytes(StandardCharsets.UTF_8));
		queued.remove().run();
		assertEquals(Result.OK, player.last().result);
	}

	@Test
	void aHugeFileListIsCutToFitOnePayload() {
		List<ChangeSet.Change> changes = new ArrayList<>();
		for (int index = 0; index < 20000; index++) {
			String path = "config/folder/file-number-" + index + ".json";
			changes.add(
					new ChangeSet.Change(
							path, ChangeSet.Kind.ADDED,
							List.of(
									new ChangeSet.Occurrence(
											"catalogue", path, 1, null, null, "a".repeat(40), null, List.of("main"),
											List.of()))));
		}
		Reply reply = new Reply();
		reply.result = Result.OK;
		reply.preview = new ServerScreenJsons.Preview();
		reply.preview.changes = ChangeSet.of(changes);
		byte[] encoded = ServerScreenHost.encode(reply);

		assertTrue(encoded.length <= ServerScreenJsons.MAX_REPLY_BYTES);
		ServerScreenJsons.Preview read = read(encoded).preview;
		assertFalse(read.changes.validated().changes().isEmpty());
		assertEquals(20000, read.changes.changes().size() + read.hiddenChanges);
	}

	@Test
	void repliesNameNoFolderOfTheServer() {
		ServerScreenHost host = host();
		String game = gameDirectory.toAbsolutePath().normalize().toString();
		assertEquals(
				"Cannot read automodpack/server.toml",
				host.withoutPaths("Cannot read " + game + "/automodpack/server.toml"));
		assertEquals(
				"key.pem: denied; key.pem", host.withoutPaths("/etc/secret/key.pem: denied; C:\\Users\\me\\key.pem"));
		for (String kept : List
				.of("Run /automodpack generate", "main/mods/a.jar", "https://modrinth.com/mod/sodium", "1/2")) {
			assertEquals(kept, host.withoutPaths(kept));
		}
	}

	private interface Fill {
		void accept(Request request);
	}

	private Reply ask(Action action, Fill fill) {
		send(action, fill);
		return player.last();
	}

	private void send(Action action, Fill fill) {
		Request request = new Request();
		request.id = 5;
		request.action = action;
		fill.accept(request);
		host().receive(player, ConfigTools.COMPACT.toJson(request).getBytes(StandardCharsets.UTF_8));
	}

	private Reply republish() {
		String guard = ask(Action.PREVIEW, request -> {}).preview.guard;
		return ask(Action.PUBLISH, request -> request.guard = guard);
	}

	private Reply revert(String guard) {
		return ask(Action.REVERT, request -> {
			request.seq = 1;
			request.guard = guard;
		});
	}

	private ServerScreenHost host() {
		return new ServerScreenHost(gameDirectory, task -> worker.execute(task), () -> sharingChanges++);
	}

	private void publishTwoVersions() throws IOException {
		installGeneratedRole();
		write("one");
		executor.publish("First");
		write("two");
		executor.publish("Second");
	}

	private void write(String text) throws IOException {
		Path content = gameDirectory.resolve(StoragePaths.HOST_MODPACK_DIR).resolve("main/config/example.txt");
		Files.createDirectories(content.getParent());
		Files.writeString(content, text, StandardCharsets.UTF_8);
	}

	private String token() throws IOException {
		return executor.currentDocument().orElseThrow().contentToken();
	}

	private String journal() throws IOException {
		return executor.technicalHistory(100).toString();
	}

	private static Reply read(byte[] encoded) {
		return ConfigTools.parse(new String(encoded, StandardCharsets.UTF_8), Reply.class);
	}

	private final class FakePlayer implements ServerScreenHost.Player {
		private final UUID id = new UUID(1, 2);
		private final List<Reply> replies = new ArrayList<>();
		private boolean manages = true;
		private boolean owner;

		private Reply last() {
			return replies.get(replies.size() - 1);
		}

		@Override
		public UUID id() {
			return id;
		}

		@Override
		public boolean mayManage() {
			return manages;
		}

		@Override
		public boolean ownsWorld() {
			return owner;
		}

		@Override
		public HostCommands commands() {
			return ServerScreenHostTest.this.commands();
		}

		@Override
		public void onServerThread(Runnable task) {
			task.run();
		}

		@Override
		public void send(byte[] reply) {
			replies.add(read(reply));
		}
	}
}
