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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.NetServer;

import io.bosonnetwork.AnnounceResult;
import io.bosonnetwork.Id;
import io.bosonnetwork.Value;
import io.bosonnetwork.cli.common.CliEnvironment;
import io.bosonnetwork.cli.common.IdentityFile;
import io.bosonnetwork.cli.common.testing.CliRunner;
import io.bosonnetwork.cli.testing.StubDirector;
import io.bosonnetwork.crypto.Signature;
import io.bosonnetwork.cwt.Claim;
import io.bosonnetwork.cwt.SignedCwt;
import io.bosonnetwork.director.client.NodeStatus;
import io.bosonnetwork.higgs.HiggsNode;
import io.bosonnetwork.json.Json;

class BosonCliTunnelTests {
	private static final String LOOPBACK = "127.0.0.1";
	private static final String DHT = "/gw/v1/";

	@Test
	void validatesModePeerAndEndpointOptionsBeforeConnecting(@TempDir Path dir) {
		CliRunner cli = cli(dir);
		String peer = Id.random().toString();
		assertUsage(cli, "Choose either --offer or --answer.", "tunnel");
		assertUsage(cli, "--peer <device-id> is required.", "tunnel", "--offer");
		assertUsage(cli, "--allow-peer requires --answer.", "tunnel", "--offer", "--allow-peer", peer);
		assertUsage(cli, "Choose either --offer or --answer.", "tunnel", "--offer", "--answer");
		assertUsage(cli, "--peer is for offer mode.", "tunnel", "--answer", "--peer", peer);
		assertUsage(cli, "--allow-peer <device-id> is required.", "tunnel", "--answer");
		assertUsage(cli, "Interactive tunnel authorization requires a terminal.", "tunnel", "--answer", "--allow-peer", peer);
		assertUsage(cli, "Interactive tunnel authorization requires a terminal.",
				"--json", "tunnel", "--answer", "--allow-peer", peer);
		assertUsage(cli, "Choose exactly one of --forward and --reverse.", "tunnel", "--offer", "--peer", peer);
		assertUsage(cli, "A reverse offer requires --target", "tunnel", "--offer", "--peer", peer, "--reverse");
		assertUsage(cli, "Invalid endpoint for --target.", "tunnel", "--offer", "--peer", peer, "--reverse", "--target", "localhost:0");
		assertUsage(cli, "Invalid endpoint for --bind.", "tunnel", "--offer", "--peer", peer, "--forward", "--bind", "::1:8080");
		assertUsage(cli, "Invalid endpoint for --allow-forward.", "tunnel", "--answer", "--allow-peer", peer,
				"--allow-forward", "http://localhost:8080");

		var help = cli.run("tunnel", "--help");
		assertEquals(0, help.exitCode(), help::toString);
		assertTrue(help.out().contains("--answer"), help::toString);
		assertTrue(help.out().contains("--allow-peer"), help::toString);
	}

	@Test
	void appliesOnlyTheSelectedRoleAndScopesPresetsToTheirDirectionAndDevice(@TempDir Path dir) throws Exception {
		CliRunner cli = cli(dir);
		Id savedPeer = deviceId();
		Id otherPeer = deviceId();
		Path configFile = dir.resolve("presets.yaml");
		Files.writeString(configFile, """
				tunnel:
				  offer:
				    peer: invalid-peer
				    direction: forward
				    bind: invalid-bind
				    target: '127.0.0.1:8080'
				  answer:
				    allow-peer: '%s'
				    allow-reverse: ['127.0.0.1:0']
				""".formatted(savedPeer));

		var badPeer = cli.run("--config", configFile.toString(), "tunnel", "--offer");
		assertEquals(3, badPeer.exitCode(), badPeer::toString);
		assertTrue(badPeer.err().contains("tunnel.offer.peer in " + configFile), badPeer::toString);
		var badBind = cli.run("--config", configFile.toString(), "tunnel", "--offer", "--peer", otherPeer.toString());
		assertEquals(3, badBind.exitCode(), badBind::toString);
		assertTrue(badBind.err().contains("tunnel.offer.bind in " + configFile), badBind::toString);
		assertUsage(cli, "A reverse offer requires --target", "--config", configFile.toString(),
				"tunnel", "--offer", "--peer", otherPeer.toString(), "--reverse");
		assertReadyForDirector(cli, "--config", configFile.toString(), "tunnel", "--offer", "--peer", otherPeer.toString(),
				"--reverse", "--target", "127.0.0.1:8080");

		assertUsage(cli, "Interactive tunnel authorization requires a terminal.", "--config", configFile.toString(),
				"tunnel", "--answer", "--allow-peer", otherPeer.toString());
		assertReadyForDirector(cli, "--config", configFile.toString(), "tunnel", "--answer", "--allow-peer", otherPeer.toString(),
				"--allow-reverse", "127.0.0.1:0");
		assertReadyForDirector(cli, "--config", configFile.toString(), "tunnel", "--answer", "--allow-peer", savedPeer.toHexString());
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void forwardsOverHiggsSignalingAndReportsTheListener(boolean reverse, @TempDir Path dir) throws Exception {
		try (Gateway gateway = new Gateway(false)) {
			Path offeringDir = dir.resolve("offer");
			Path answeringDir = dir.resolve("answer");
			Id offerer = configure(offeringDir, gateway.director);
			Id answerer = configure(answeringDir, gateway.director);
			int echoPort = gateway.echo.actualPort();
			String allowedEndpoint = LOOPBACK + ":" + (reverse ? 0 : echoPort);
			Files.writeString(offeringDir.resolve("boson/client/boson.yaml"), """
					tunnel:
					  offer:
					    peer: '%s'
					    direction: %s
					""".formatted(answerer, reverse ? "reverse" : "forward") +
					(reverse ? "    target: '127.0.0.1:" + echoPort + "'\n" : ""), StandardOpenOption.APPEND);
			Files.writeString(answeringDir.resolve("boson/client/boson.yaml"), """
					tunnel:
					  answer:
					    allow-peer: '%s'
					    %s: ['%s']
					""".formatted(offerer, reverse ? "allow-reverse" : "allow-forward",
					reverse ? allowedEndpoint : "127.0.0.1:1"), StandardOpenOption.APPEND);
			List<String> answerArgs = new ArrayList<>(List.of("--json", "tunnel", "--answer"));
			if (!reverse)
				answerArgs.addAll(List.of("--allow-forward", allowedEndpoint));
			try (RunningCommand answer = new RunningCommand(answeringDir, answerArgs.toArray(String[]::new))) {
				JsonObject waiting = answer.event("waiting");
				assertEquals(offerer.toString(), waiting.getString("peerId"));
				assertEquals(answerer.toString(), waiting.getString("deviceId"));

				if (!reverse) {
					var duplicate = cli(answeringDir).run("tunnel", "--answer", "--allow-peer", offerer.toString(),
							"--allow-forward", allowedEndpoint);
					assertEquals(6, duplicate.exitCode(), duplicate::toString);
					try (RunningCommand rejected = new RunningCommand(offeringDir, "tunnel", "--offer", "--target", LOOPBACK + ":1")) {
						assertEquals(5, rejected.exited.get(8, TimeUnit.SECONDS), rejected.err::toString);
						rejected.expectedExitCode = 5;
					}
				}

				try (RunningCommand offer = new RunningCommand(offeringDir, "--json", "tunnel", "--offer")) {
					JsonObject connected = offer.event("connected");
					JsonObject accepted = answer.event("connected");
					assertEquals(connected.getString("sessionId"), accepted.getString("sessionId"));
					assertEquals(answerer.toString(), connected.getString("peerId"));
					assertEquals(reverse ? "reverse" : "forward", connected.getString("mode"));
					String listener = connected.getString(reverse ? "remoteBind" : "localBind");
					if (reverse)
						assertEquals(listener, accepted.getString("localBind"));
					assertEcho(listener);
					assertTrue(offer.err.toString().contains("does not offer TURN"));
					assertTrue(answer.err.toString().contains("does not offer TURN"));
				}
				answer.event("closed");
			}
			assertFalse(Files.exists(offeringDir.resolve("state/boson/client/tunnel-" + offerer + ".lock")));
			assertFalse(Files.exists(answeringDir.resolve("state/boson/client/tunnel-" + answerer + ".lock")));
		}
	}

	@Test
	void offererExitsCleanlyWhenAnswererClosesAndHumanWaitingShowsActivePolicy(@TempDir Path dir) throws Exception {
		try (Gateway gateway = new Gateway(false)) {
			Path offeringDir = dir.resolve("offer");
			Path answeringDir = dir.resolve("answer");
			Id offerer = configure(offeringDir, gateway.director);
			Id answerer = configure(answeringDir, gateway.director);
			int echoPort = gateway.echo.actualPort();
			String allowedEndpoint = LOOPBACK + ":" + echoPort;

			try (RunningCommand offer = new RunningCommand(offeringDir, "--json", "tunnel", "--offer",
					"--peer", answerer.toString(), "--forward")) {
				try (RunningCommand answer = new RunningCommand(answeringDir, "tunnel", "--answer",
						"--allow-peer", offerer.toString(), "--allow-forward", allowedEndpoint)) {
					String waitingLine = answer.line();
					assertTrue(waitingLine.contains("allow-forward: " + allowedEndpoint), waitingLine);
					offer.event("connected");
				}
				offer.event("closed");
				assertEquals(0, offer.exited.get(10, TimeUnit.SECONDS), offer.err::toString);
			}
		}
	}

	@Test
	void rejectsSelfPeerAndTranslatesGatewaySubscriptionAuthFailure(@TempDir Path dir) throws Exception {
		try (Gateway gateway = new Gateway(false)) {
			Id device = configure(dir, gateway.director);
			assertUsage(cli(dir), "Choose another device as the tunnel peer.",
					"tunnel", "--offer", "--peer", device.toString(), "--forward");
			assertUsage(cli(dir), "Choose another device as the tunnel peer.",
					"tunnel", "--answer", "--allow-peer", device.toString(), "--allow-forward", "127.0.0.1:8080");

			gateway.rejectSubscriptions = true;
			var result = cli(dir).run("tunnel", "--offer", "--peer", deviceId().toString(), "--forward");
			assertEquals(5, result.exitCode(), result::toString);
			assertTrue(result.err().contains("web gateway did not accept this device"), result::toString);
		}
	}

	@Test
	void fetchesTurnCredentialsForAnOfferAndReportsFailure(@TempDir Path dir) throws Exception {
		try (Gateway gateway = new Gateway(true)) {
			Id device = configure(dir, gateway.director);
			var result = cli(dir).run("tunnel", "--offer", "--peer", deviceId().toString(), "--forward");
			assertEquals(7, result.exitCode(), result::toString);
			assertTrue(result.err().contains("could not get TURN credentials"), result::toString);
			assertFalse(result.err().contains("test-credential"), result::toString);
			assertFalse(result.err().contains("does not offer TURN"), result::toString);
			SignedCwt credentialRequest = gateway.turnRequests.poll();
			assertNotNull(credentialRequest);
			assertEquals(device, credentialRequest.getClaimAsId(Claim.CLIENT_ID.getValue()));
			assertEquals(gateway.turnId, credentialRequest.getClaimAsId(Claim.AUDIENCE.getValue()));
		}
	}

	private static void assertUsage(CliRunner cli, String text, String... args) {
		var result = cli.run(args);
		assertEquals(2, result.exitCode(), result::toString);
		assertTrue(result.err().contains(text), result::toString);
	}

	private static void assertReadyForDirector(CliRunner cli, String... args) {
		var result = cli.run(args);
		assertEquals(3, result.exitCode(), result::toString);
		assertTrue(result.err().contains("No Director URL is configured"), result::toString);
	}

	private static CliRunner cli(Path dir) {
		return new CliRunner(BosonCli::new, dir);
	}

	private static Id deviceId() {
		return Id.of(Signature.KeyPair.random().publicKey().bytes());
	}

	static Id configure(Path dir, StubDirector director) throws Exception {
		CliRunner cli = cli(dir);
		assertEquals(0, cli.run("--url", director.url(), "config", "init").exitCode());
		assertEquals(0, cli.run("identity", "create").exitCode());
		Signature.KeyPair key = Signature.KeyPair.random();
		IdentityFile.create(dir.resolve("boson/client/device.identity"), key);
		return Id.of(key.publicKey().bytes());
	}

	private static void assertEcho(String listener) throws Exception {
		int port = Integer.parseInt(listener.substring(listener.lastIndexOf(':') + 1));
		byte[] payload = "hello across the tunnel".getBytes(StandardCharsets.UTF_8);
		try (Socket socket = new Socket()) {
			socket.connect(new InetSocketAddress(LOOPBACK, port), 5_000);
			socket.setSoTimeout(5_000);
			socket.getOutputStream().write(payload);
			assertArrayEquals(payload, socket.getInputStream().readNBytes(payload.length));
		}
	}

	private static <T> T await(Future<T> future) throws Exception {
		return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
	}

	static final class RunningCommand implements AutoCloseable {
		final StringWriter err = new StringWriter();
		int expectedExitCode;
		private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
		private final CompletableFuture<Integer> exited = new CompletableFuture<>();
		private final Thread thread;

		RunningCommand(Path dir, String... args) {
			PrintWriter stdout = new PrintWriter(new StringWriter()) {
				@Override
				public void println(String line) {
					lines.add(line);
				}
			};
			CliEnvironment env = new CliEnvironment(Map.of(), dir, dir.resolve("state"),
					new ByteArrayInputStream(new byte[0]), null, stdout, new PrintWriter(err), new ByteArrayOutputStream());
			thread = new Thread(() -> {
				try {
					exited.complete(new BosonCli(env).execute(args));
				} catch (Throwable error) {
					exited.completeExceptionally(error);
				}
			}, "tunnel-test-command");
			thread.setDaemon(true);
			thread.start();
		}

		String line() throws InterruptedException {
			String line = lines.poll(15, TimeUnit.SECONDS);
			assertNotNull(line, () -> "Missing CLI output line. CLI stderr: " + err);
			return line;
		}

		JsonObject event(String name) throws InterruptedException {
			String line = lines.poll(15, TimeUnit.SECONDS);
			assertNotNull(line, () -> "Missing " + name + " event. CLI stderr: " + err);
			assertTrue(line.startsWith("{\"event\":\"" + name + "\""), () -> "Expected event key first: " + line);
			JsonObject event = new JsonObject(line);
			assertEquals(name, event.getString("event"));
			return event;
		}

		int awaitExit() throws Exception {
			return exited.get(20, TimeUnit.SECONDS);
		}

		@Override
		public void close() throws Exception {
			if (!exited.isDone())
				thread.interrupt();
			int code = exited.get(25, TimeUnit.SECONDS);
			assertEquals(expectedExitCode, code, () -> "Unexpected tunnel exit code. CLI stderr: " + err);
		}
	}

	/** Minimal Web Gateway wire fixture with per-device subscriptions and validated DHT values. */
	static final class Gateway implements AutoCloseable {
		final StubDirector director;
		final NetServer echo;
		final Id turnId = deviceId();
		final BlockingQueue<SignedCwt> turnRequests = new LinkedBlockingQueue<>();
		final CompletableFuture<Void> firstValueStored = new CompletableFuture<>();
		volatile boolean rejectSubscriptions;

		private final Vertx vertx = Vertx.vertx();
		private final Id nodeId = Id.random();
		private final Id gatewayId = deviceId();
		private final Map<String, Value> values = new HashMap<>();
		private final Map<Id, DeviceSubscription> devices = new HashMap<>();
		private final HttpServer http;
		private long eventId;

		Gateway(boolean turn) throws Exception {
			director = StubDirector.start().nodeId(nodeId);
			http = await(vertx.createHttpServer().requestHandler(this::handle).listen(0, LOOPBACK));
			echo = await(vertx.createNetServer().connectHandler(socket -> socket.pipeTo(socket)).listen(0, LOOPBACK));
			String url = "http://" + LOOPBACK + ":" + http.actualPort();
			if (turn)
				director.nodeStatus(nodeId, NodeStatus.Service.WEB_GATEWAY, gatewayId.toString(), url + "/gw",
						NodeStatus.Service.TURN, turnId.toString(), url + "/turn");
			else
				director.nodeStatus(nodeId, NodeStatus.Service.WEB_GATEWAY, gatewayId.toString(), url + "/gw");
		}

		HiggsNode createClient(Vertx vertx, Signature.KeyPair key) throws Exception {
			return HiggsNode.builder().vertx(vertx).deviceKey(key).userId(Id.of(key.publicKey().bytes()))
					.gatewayPeerId(gatewayId).gatewayUrl(URI.create("http://" + LOOPBACK + ":" + http.actualPort() + "/gw").toURL())
					.build();
		}

		private void handle(HttpServerRequest request) {
			HttpMethod method = request.method();
			String path = request.path();
			HttpServerResponse response = request.response();
			if (path.equals(DHT + "info")) {
				json(response, 200, new JsonObject().put("nodeId", nodeId.toString())
						.put("peerId", gatewayId.toString()).put("version", "Test/1").encode());
			} else if (path.equals("/turn/v1/credentials")) {
				turnRequests.add(token(request));
				json(response, 403, "{\"password\":\"test-credential\"}");
			} else if (path.equals(DHT + "values") && method == HttpMethod.POST) {
				request.body().onSuccess(body -> {
					Value value = Json.parse(body.toJsonObject().getJsonObject("value").encode(), Value.class);
					if (!value.isValid()) {
						response.setStatusCode(400).end();
						return;
					}
					String id = value.getId().toString();
					values.put(id, value);
					firstValueStored.complete(null);
					for (DeviceSubscription device : devices.values()) {
						if (device.targets.contains(id))
							update(device, id, value);
					}
					json(response, 201, Json.toString(AnnounceResult.of(List.of(
							new AnnounceResult.Target(nodeId, AnnounceResult.Outcome.ACKNOWLEDGED, null)))));
				});
			} else if (path.startsWith(DHT + "values/") && method == HttpMethod.GET) {
				Value value = values.get(path.substring((DHT + "values/").length()));
				if (value == null)
					response.setStatusCode(404).end();
				else
					json(response, 200, Json.toString(value));
			} else if (path.equals(DHT + "subscriptions") && method == HttpMethod.POST) {
				if (rejectSubscriptions) {
					response.setStatusCode(401).end("Unauthorized");
					return;
				}
				DeviceSubscription device = device(request);
				request.body().onSuccess(body -> {
					JsonArray accepted = new JsonArray();
					for (Object item : body.toJsonObject().getJsonArray("targets")) {
						String id = ((JsonObject) item).getString("id");
						device.targets.add(id);
						reportStatus(device, id);
						accepted.add(new JsonObject().put("accepted", true));
					}
					json(response, 200, new JsonObject().put("targets", accepted).encode());
				});
			} else if (path.equals(DHT + "subscriptions/events")) {
				DeviceSubscription device = device(request);
				device.stream = response.setChunked(true).putHeader("Content-Type", "text/event-stream");
				device.stream.write(": ready\n\n");
				for (String id : device.targets)
					reportStatus(device, id);
			} else if (path.startsWith(DHT + "subscriptions") && method == HttpMethod.DELETE) {
				DeviceSubscription device = device(request);
				if (path.equals(DHT + "subscriptions")) {
					devices.remove(token(request).getClaimAsId(Claim.CLIENT_ID.getValue()));
					if (device.stream != null)
						device.stream.end();
				} else {
					device.targets.remove(path.substring((DHT + "subscriptions/value/").length()));
				}
				response.setStatusCode(204).end();
			} else {
				response.setStatusCode(404).end();
			}
		}

		private DeviceSubscription device(HttpServerRequest request) {
			Id id = token(request).getClaimAsId(Claim.CLIENT_ID.getValue());
			return devices.computeIfAbsent(id, ignored -> new DeviceSubscription());
		}

		private static SignedCwt token(HttpServerRequest request) {
			try {
				return SignedCwt.parse(request.getHeader("Authorization").substring("Bearer ".length()));
			} catch (Exception e) {
				throw new IllegalArgumentException("Invalid test client authorization", e);
			}
		}

		private void reportStatus(DeviceSubscription device, String id) {
			event(device, "status", new JsonObject().put("id", id).put("kind", "value").put("subscribedNodes", 1));
			Value value = values.get(id);
			if (value != null)
				update(device, id, value);
		}

		private void update(DeviceSubscription device, String id, Value value) {
			event(device, "update", new JsonObject().put("id", id).put("kind", "value")
					.put("record", new JsonObject(Json.toString(value))));
		}

		private void event(DeviceSubscription device, String name, JsonObject payload) {
			if (device.stream != null && !device.stream.closed())
				device.stream.write("id: " + ++eventId + "\nevent: " + name + "\ndata: " + payload.encode() + "\n\n");
		}

		private static void json(HttpServerResponse response, int status, String body) {
			response.setStatusCode(status).putHeader("Content-Type", "application/json").end(body);
		}

		@Override
		public void close() throws Exception {
			try {
				await(vertx.close());
			} finally {
				director.close();
			}
		}
	}

	private static final class DeviceSubscription {
		final List<String> targets = new ArrayList<>();
		HttpServerResponse stream;
	}
}
