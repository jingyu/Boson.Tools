/*
 * Copyright (c) 2026 -      bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;

import io.bosonnetwork.Id;
import io.bosonnetwork.cli.BosonCliTunnelTests.Gateway;
import io.bosonnetwork.cli.BosonCliTunnelTests.RunningCommand;
import io.bosonnetwork.cli.common.ExitCode;
import io.bosonnetwork.cli.common.testing.CliRunner;
import io.bosonnetwork.crypto.CryptoIdentity;
import io.bosonnetwork.crypto.Signature;
import io.bosonnetwork.datachannel.DataChannelListener;
import io.bosonnetwork.datachannel.DataChannelManager;
import io.bosonnetwork.datachannel.DhtSignalingChannel;

class BosonCliFileTransferTests {
	@ParameterizedTest
	@ValueSource(booleans = {true, false})
	void transfersOneFileInEitherStartupOrder(boolean senderFirst, @TempDir Path dir) throws Exception {
		Path sendDir = dir.resolve("sender");
		Path receiveDir = dir.resolve("receiver");
		String name = "boson transfer " + UUID.randomUUID() + " \u00E9.bin";
		Path file = dir.resolve(name);
		Path target = senderFirst ? receiveDir.resolve("chosen.bin") : Path.of(name).toAbsolutePath();
		byte[] data = senderFirst ? new byte[2 * 1024 * 1024 + 19] : new byte[0];
		new Random(19).nextBytes(data);
		Files.write(file, data);

		try (Gateway gateway = new Gateway(false)) {
			Id sender = BosonCliTunnelTests.configure(sendDir, gateway.director);
			Id receiver = BosonCliTunnelTests.configure(receiveDir, gateway.director);
			if (senderFirst) {
				try (RunningCommand send = send(sendDir, receiver, file)) {
					send.event("waiting");
					gateway.firstValueStored.get(10, TimeUnit.SECONDS);
					// A different command using this device would displace its Gateway subscription.
					var duplicate = new CliRunner(BosonCli::new, sendDir).run("tunnel", "--offer", "--peer",
							receiver.toString(), "--forward");
					assertEquals(ExitCode.CONFLICT, duplicate.exitCode(), duplicate::toString);
					Files.writeString(target, "existing content");
					try (RunningCommand receive = new RunningCommand(receiveDir, "--json", "receive", "--from",
							sender.toString(), "-o", target.toString(), "--overwrite")) {
						receive.event("waiting");
						assertTransfer(send, receive, receiver, sender, target, data);
					}
				}
			} else {
				try (RunningCommand receive = new RunningCommand(receiveDir, "--json", "receive", "--from", sender.toString())) {
					receive.event("waiting");
					try (RunningCommand send = send(sendDir, receiver, file)) {
						send.event("waiting");
						assertTransfer(send, receive, receiver, sender, target, data);
					}
				}
			}
		} finally {
			Files.deleteIfExists(target);
		}
	}

	@Test
	void preservesExistingDestinationWithoutOverwrite(@TempDir Path dir) throws Exception {
		Path sendDir = dir.resolve("sender");
		Path receiveDir = dir.resolve("receiver");
		Path file = Files.writeString(dir.resolve("source.txt"), "incoming");
		Path target = Files.writeString(dir.resolve("destination.txt"), "existing");
		try (Gateway gateway = new Gateway(false)) {
			Id sender = BosonCliTunnelTests.configure(sendDir, gateway.director);
			var result = new CliRunner(BosonCli::new, receiveDir).run("receive", "--from", sender.toString(), "-o", target.toString());
			assertEquals(ExitCode.CONFLICT, result.exitCode(), result::toString);
			assertEquals("existing", Files.readString(target));
			assertEquals("incoming", Files.readString(file));
			try (var files = Files.list(dir)) {
				assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".part")));
			}
		}
	}

	@Test
	void validatesWaitAndPeerBeforeConnecting(@TempDir Path dir) throws Exception {
		CliRunner cli = new CliRunner(BosonCli::new, dir);
		String peer = Id.random().toString();
		String absent = dir.resolve("missing.txt").toString();
		var invalidPeer = cli.run("receive", "--from", "bad-peer");
		assertEquals(ExitCode.USAGE, invalidPeer.exitCode(), invalidPeer::toString);
		assertTrue(invalidPeer.err().contains("--from needs a valid Boson device ID"), invalidPeer::toString);
		var invalidTimeout = cli.run("send", "--peer", peer, "--wait", "301", absent);
		assertEquals(ExitCode.USAGE, invalidTimeout.exitCode(), invalidTimeout::toString);
		assertTrue(invalidTimeout.err().contains("--wait must be between 1 and 300 seconds"), invalidTimeout::toString);
		var missingSource = cli.run("send", "--peer", peer, absent);
		assertEquals(ExitCode.NOT_FOUND, missingSource.exitCode(), missingSource::toString);
		assertTrue(missingSource.err().contains("No such file or directory"), missingSource::toString);
		var directory = cli.run("receive", "--from", peer, "-o", dir.toString());
		assertEquals(ExitCode.USAGE, directory.exitCode(), directory::toString);
		assertTrue(directory.err().contains("The destination must be a regular file"), directory::toString);
		assertFalse(directory.err().contains("--overwrite"), directory::toString);
	}

	@Test
	void rejectsTheLocalDeviceInEitherRole(@TempDir Path dir) throws Exception {
		try (Gateway gateway = new Gateway(false)) {
			String device = BosonCliTunnelTests.configure(dir, gateway.director).toString();
			String file = Files.writeString(dir.resolve("source.txt"), "contents").toString();
			CliRunner cli = new CliRunner(BosonCli::new, dir);
			for (var result : new CliRunner.Result[] {cli.run("send", "--peer", device, file), cli.run("receive", "--from", device)}) {
				assertEquals(ExitCode.USAGE, result.exitCode(), result::toString);
				assertTrue(result.err().contains("Choose another device for the file transfer"), result::toString);
			}
		}
	}

	@Test
	void ignoresOtherSendersAndRejectsTunnelOffers(@TempDir Path dir) throws Exception {
		Path sendDir = dir.resolve("sender");
		Path otherDir = dir.resolve("other-sender");
		Path receiveDir = dir.resolve("receiver");
		Path file = Files.writeString(dir.resolve("source.txt"), "contents");
		Path target = dir.resolve("destination.txt");
		try (Gateway gateway = new Gateway(false)) {
			Id sender = BosonCliTunnelTests.configure(sendDir, gateway.director);
			BosonCliTunnelTests.configure(otherDir, gateway.director);
			Id receiver = BosonCliTunnelTests.configure(receiveDir, gateway.director);
			try (RunningCommand receive = new RunningCommand(receiveDir, "--json", "receive", "--from", sender.toString(),
					"-o", target.toString())) {
				receive.event("waiting");
				var other = new CliRunner(BosonCli::new, otherDir).run("send", "--peer", receiver.toString(), "--wait", "2",
						file.toString());
				assertEquals(ExitCode.UNAVAILABLE, other.exitCode(), other::toString);
				try (RunningCommand tunnel = new RunningCommand(sendDir, "tunnel", "--offer", "--peer", receiver.toString(), "--forward")) {
					tunnel.expectedExitCode = ExitCode.NOT_AUTHORIZED;
					assertEquals(ExitCode.NOT_AUTHORIZED, tunnel.awaitExit(), tunnel.err::toString);
				}
				assertFalse(Files.exists(target));
				try (RunningCommand send = send(sendDir, receiver, file)) {
					send.event("waiting");
					assertTransfer(send, receive, receiver, sender, target, Files.readAllBytes(file));
				}
			}
		}
	}

	@Test
	void senderSeesTheReceiversRejectionBeforeDataIsTransferred(@TempDir Path dir) throws Exception {
		Path sendDir = dir.resolve("sender");
		Path receiveDir = dir.resolve("receiver");
		Path file = Files.writeString(dir.resolve("source.txt"), "incoming");
		Path target = dir.resolve("destination.txt");
		try (Gateway gateway = new Gateway(false)) {
			Id sender = BosonCliTunnelTests.configure(sendDir, gateway.director);
			Id receiver = BosonCliTunnelTests.configure(receiveDir, gateway.director);
			try (RunningCommand receive = new RunningCommand(receiveDir, "--json", "receive", "--from", sender.toString(),
					"-o", target.toString())) {
				receive.expectedExitCode = ExitCode.CONFLICT;
				receive.event("waiting");
				Files.writeString(target, "existing");
				try (RunningCommand send = send(sendDir, receiver, file)) {
					send.expectedExitCode = ExitCode.FAILED;
					assertEquals(ExitCode.FAILED, send.awaitExit(), send.err::toString);
					assertTrue(send.err.toString().contains("The receiver declined the file"), send.err::toString);
				}
				assertEquals(ExitCode.CONFLICT, receive.awaitExit(), receive.err::toString);
				assertEquals("existing", Files.readString(target));
			}
		}
	}

	@Test
	void releasesDeviceLockAfterTimeoutOrInterruption(@TempDir Path dir) throws Exception {
		try (Gateway gateway = new Gateway(false)) {
			Id receiver = BosonCliTunnelTests.configure(dir, gateway.director);
			Id absent = Id.of(Signature.KeyPair.random().publicKey().bytes());
			var result = new CliRunner(BosonCli::new, dir).run("receive", "--from", absent.toString(), "--wait", "1");
			assertEquals(ExitCode.UNAVAILABLE, result.exitCode(), result::toString);
			Path lock = dir.resolve("state/boson/client/tunnel-" + receiver + ".lock");
			assertFalse(Files.exists(lock));
			try (RunningCommand waiting = new RunningCommand(dir, "--json", "receive", "--from", absent.toString())) {
				waiting.expectedExitCode = ExitCode.FAILED;
				waiting.event("waiting");
			}
			assertFalse(Files.exists(lock));
		}
	}

	private enum ReceiveFailure {
		BAD_DIGEST, DESTINATION_CONFLICT, SHORT_FILE, EXTRA_DATA, OVERLONG_NAME
	}

	@ParameterizedTest
	@EnumSource(ReceiveFailure.class)
	void rejectsFailedTransfersAndPreservesExistingFiles(ReceiveFailure failure, @TempDir Path dir) throws Exception {
		Path receiverDir = dir.resolve("receiver");
		Path target = dir.resolve("destination.bin");
		Signature.KeyPair key = Signature.KeyPair.random();
		CryptoIdentity sender = new CryptoIdentity(key);
		Vertx vertx = Vertx.vertx();
		try (Gateway gateway = new Gateway(false)) {
			Id receiver = BosonCliTunnelTests.configure(receiverDir, gateway.director);
			boolean overlong = failure == ReceiveFailure.OVERLONG_NAME;
			boolean conflict = failure == ReceiveFailure.DESTINATION_CONFLICT;
			String peer = sender.getId().toString();
			String[] args = switch (failure) {
				case OVERLONG_NAME -> new String[]{"--json", "receive", "--from", peer};
				case DESTINATION_CONFLICT -> new String[]{"--json", "receive", "--from", peer, "-o", target.toString()};
				default -> new String[]{"--json", "receive", "--from", peer, "-o", target.toString(), "--overwrite"};
			};
			if (!overlong && !conflict)
				Files.writeString(target, "existing");
			try (RunningCommand receive = new RunningCommand(receiverDir, args)) {
				receive.expectedExitCode = conflict ? ExitCode.CONFLICT : ExitCode.FAILED;
				receive.event("waiting");
				var node = gateway.createClient(vertx, key);
				node.start().get(10, TimeUnit.SECONDS);
				try (DhtSignalingChannel signaling = new DhtSignalingChannel(vertx, node, sender);
						 DataChannelManager manager = DataChannelManager.builder(vertx, signaling)
								 .userId(sender.getId()).deviceIdentity(sender).build()) {
					var channel = manager.openChannel(receiver, "boson-file/1", null, new DataChannelListener() {})
							.get(10, TimeUnit.SECONDS);
					var stream = channel.openStream().get(10, TimeUnit.SECONDS);
					var statuses = new LinkedBlockingQueue<Short>();
					stream.handler(buffer -> {
						for (int i = 0; i < buffer.length(); i++)
							statuses.add(buffer.getUnsignedByte(i));
					});
					byte[] data = "contents".getBytes(StandardCharsets.UTF_8);
					byte[] name = (overlong ? "a".repeat(512) : "original.bin").getBytes(StandardCharsets.UTF_8);
					byte[] header = ByteBuffer.allocate(2 + name.length + Long.BYTES)
							.putShort((short) name.length).put(name).putLong(data.length).array();
					stream.write(Buffer.buffer(header)).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
					if (!overlong) {
						assertEquals((short) 1, statuses.poll(5, TimeUnit.SECONDS), "receiver should be ready");
						if (conflict)
							Files.writeString(target, "existing");
						stream.end(invalidPayload(failure, data)).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
					}
					assertEquals((short) 3, statuses.poll(5, TimeUnit.SECONDS), "receiver should reject the transfer");
					manager.closeAll().get(5, TimeUnit.SECONDS);
				} finally {
					node.stop().get(5, TimeUnit.SECONDS);
				}
				assertEquals(receive.expectedExitCode, receive.awaitExit(), receive.err::toString);
				String message = switch (failure) {
					case BAD_DIGEST -> "checksum did not match";
					case DESTINATION_CONFLICT -> "file already exists";
					case SHORT_FILE -> "ended before its advertised length";
					case EXTRA_DATA -> "Unexpected bytes after the file checksum";
					case OVERLONG_NAME -> "Hint: Choose a local filename with --output.";
				};
				assertTrue(receive.err.toString().contains(message), receive.err::toString);
				if (!overlong) {
					assertEquals("existing", Files.readString(target));
					try (var files = Files.list(dir)) {
						assertFalse(files.anyMatch(path -> path.getFileName().toString().endsWith(".part")));
					}
				}
			}
		} finally {
			vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
		}
	}

	private static Buffer invalidPayload(ReceiveFailure failure, byte[] data) throws Exception {
		if (failure == ReceiveFailure.SHORT_FILE)
			return Buffer.buffer().appendByte(data[0]);
		byte[] digest = failure == ReceiveFailure.BAD_DIGEST ? new byte[32] : MessageDigest.getInstance("SHA-256").digest(data);
		Buffer payload = Buffer.buffer(data).appendBytes(digest);
		return failure == ReceiveFailure.EXTRA_DATA ? payload.appendByte((byte) 0) : payload;
	}

	private static RunningCommand send(Path sendDir, Id receiver, Path file) {
		return new RunningCommand(sendDir, "--json", "send", "--peer", receiver.toString(), file.toString());
	}

	private static void assertTransfer(RunningCommand send, RunningCommand receive, Id receiver, Id sender,
			Path target, byte[] data) throws Exception {
		assertEquals(receiver.toString(), send.event("connected").getString("peerId"));
		assertEquals(sender.toString(), receive.event("connected").getString("peerId"));
		assertEquals(data.length, send.event("complete").getLong("bytes"));
		assertEquals(target.toString(), receive.event("complete").getString("path"));
		assertEquals(0, send.awaitExit(), send.err::toString);
		assertEquals(0, receive.awaitExit(), receive.err::toString);
		assertArrayEquals(data, Files.readAllBytes(target));
		try (var files = Files.list(target.getParent())) {
			assertFalse(files.anyMatch(path -> path.getFileName().toString().startsWith(".boson-receive-")));
		}
	}
}
