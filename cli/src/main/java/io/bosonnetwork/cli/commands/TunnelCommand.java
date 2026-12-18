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

package io.bosonnetwork.cli.commands;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import io.bosonnetwork.Id;
import io.bosonnetwork.cli.common.Causes;
import io.bosonnetwork.cli.common.CliException;
import io.bosonnetwork.cli.common.ErrorReporter;
import io.bosonnetwork.cli.common.ExitCode;
import io.bosonnetwork.cli.director.CliContext;
import io.bosonnetwork.cli.director.ConfigFile;
import io.bosonnetwork.cli.director.DirectorCommand;
import io.bosonnetwork.cli.director.Settings;
import io.bosonnetwork.cli.director.Settings.ListSetting;
import io.bosonnetwork.cli.director.Settings.Setting;
import io.bosonnetwork.cli.director.Settings.Source;
import io.bosonnetwork.cli.director.ToolSpec;
import io.bosonnetwork.crypto.CryptoIdentity;
import io.bosonnetwork.datachannel.ChannelException;
import io.bosonnetwork.datachannel.DataChannelConfig;
import io.bosonnetwork.datachannel.DataChannelManager;
import io.bosonnetwork.datachannel.DhtSignalingChannel;
import io.bosonnetwork.datachannel.tunnel.Tunnel;
import io.bosonnetwork.datachannel.tunnel.TunnelAuthorizer;
import io.bosonnetwork.datachannel.tunnel.TunnelDecision;
import io.bosonnetwork.datachannel.tunnel.TunnelEndpoint;
import io.bosonnetwork.datachannel.tunnel.TunnelMode;
import io.bosonnetwork.datachannel.tunnel.TunnelPolicy;
import io.bosonnetwork.datachannel.tunnel.TunnelRequest;
import io.bosonnetwork.higgs.HiggsNode;
import io.bosonnetwork.higgs.exceptions.HiggsException;
import io.bosonnetwork.utils.ApplicationLock;

/** Opens or answers peer-to-peer TCP tunnels using this machine's device identity. */
@Command(name = "tunnel", description = {
		"Open or answer a peer-to-peer TCP tunnel. Runs in the foreground until Ctrl+C.",
		"Select --offer or --answer. Options override the corresponding tunnel.offer or tunnel.answer settings.",
		"An answerer with no endpoint rules asks for approval on the terminal."})
public class TunnelCommand extends DirectorCommand {
	private static final int STOP_TIMEOUT_SECONDS = 30;
	private static final int CLOSE_TIMEOUT_SECONDS = 10;
	private static final DataChannelConfig CONFIG = DataChannelConfig.builder()
			.connectTimeout(Duration.ofSeconds(90))
			.offerAdmissionTimeout(Duration.ofSeconds(60))
			.build();
	private static final Pattern ENDPOINT = Pattern.compile(
			"(?:([a-zA-Z0-9_.-]+)|\\[([0-9a-fA-F:.]+(?:%[a-zA-Z0-9_.-]+)?)\\]):([0-9]{1,5})");

	@Option(names = "--offer", description = "Initiate a tunnel.")
	boolean offer;

	@Option(names = "--answer", description = "Wait for tunnel offers from an allowed peer.")
	boolean answer;

	@Option(names = "--peer", paramLabel = "<device-id>", description = "Device to contact in offer mode.")
	String peer;

	@Option(names = "--allow-peer", paramLabel = "<device-id>", description = "Device allowed to offer in answer mode.")
	String allowPeer;

	@Option(names = "--forward", description = "Offer a tunnel from a local listener to a service on the remote side.")
	boolean forward;

	@Option(names = "--reverse", description = "Offer a tunnel from a remote listener to a service on this side.")
	boolean reverse;

	@Option(names = "--bind", paramLabel = "<host:port>", description = {
			"The listener address. In forward mode it defaults to 127.0.0.1:0.",
			"In reverse mode omit it to let the answerer choose. Port 0 requests an ephemeral port."})
	String bind;

	@Option(names = "--target", paramLabel = "<host:port>", description = {
			"The upstream service. In forward mode omit it to let the answerer choose.",
			"In reverse mode the target on this machine is required."})
	String target;

	@Option(names = "--allow-forward", paramLabel = "<host:port>", description = "Allow a forward target. Repeat for more.")
	List<String> allowForward = new ArrayList<>();

	@Option(names = "--allow-reverse", paramLabel = "<host:port>", description = "Allow a reverse bind. Repeat for more.")
	List<String> allowReverse = new ArrayList<>();

	@Override
	protected void run() throws Exception {
		TunnelOptions options = validateOptions();
		CliContext context = context();
		context.checkConnection();
		Id userId = context.userId();
		CryptoIdentity identity = new CryptoIdentity(context.deviceKey());
		if (identity.getId().equals(options.remotePeer()))
			throw CliException.usage("Choose another device as the tunnel peer.",
					"Use " + tool().command("dht id") + " to check each device ID.");

		PeerConnections.checkNativeLibraries("tunnel");
		ApplicationLock lock = PeerConnections.lock(context, identity.getId());
		HiggsNode node;
		try {
			node = context.higgsNode();
		} catch (Exception e) {
			lock.close();
			throw e;
		}
		DhtSignalingChannel signaling = new DhtSignalingChannel(context.vertx(), node, identity);
		runTunnel(context, lock, signaling, options, userId, identity);
	}

	private TunnelOptions validateOptions() {
		if (offer == answer)
			throw CliException.usage("Choose either --offer or --answer.", null);

		if (answer) {
			if (peer != null)
				throw CliException.usage("--peer is for offer mode.", "Use --answer --allow-peer <device-id>.");
			if (forward || reverse || bind != null || target != null)
				throw CliException.usage("--forward, --reverse, --bind and --target are offer options.", null);
			return resolveAnswer(context().settings());
		}

		if (allowPeer != null)
			throw CliException.usage("--allow-peer requires --answer.", null);
		if (!allowForward.isEmpty() || !allowReverse.isEmpty())
			throw CliException.usage("--allow-forward and --allow-reverse require --answer.", null);
		if (forward && reverse)
			throw CliException.usage("Choose exactly one of --forward and --reverse.", null);
		return resolveOffer(context().settings());
	}

	private TunnelOptions resolveOffer(Settings settings) {
		Id remote = resolvePeer(settings, ConfigFile.TUNNEL_PEER, peer, "--peer");
		String selected = forward ? "forward" : reverse ? "reverse" : null;
		Setting savedDirection = settings.commandPreset(ConfigFile.TUNNEL_DIRECTION);
		TunnelMode mode;
		if (selected != null) {
			mode = forward ? TunnelMode.FORWARD : TunnelMode.REVERSE;
		} else if (savedDirection != null) {
			mode = parseDirection(savedDirection.value(), savedDirection.origin(), ExitCode.CONFIG);
		} else {
			throw CliException.usage("Choose exactly one of --forward and --reverse.",
					"You can also set tunnel.offer.direction in the configuration.");
		}

		// A direction change moves each endpoint to the other device.
		boolean inherit = selected == null || savedDirection == null || selected.equalsIgnoreCase(savedDirection.value());
		Setting bindSetting = inherit || bind != null ? settings.commandPreset(ConfigFile.TUNNEL_BIND, bind, "--bind") : null;
		Setting targetSetting = inherit || target != null ? settings.commandPreset(ConfigFile.TUNNEL_TARGET, target, "--target") : null;
		if (mode == TunnelMode.REVERSE && targetSetting == null)
			throw CliException.usage("A reverse offer requires --target <host:port>.", inherit
					? "You can also set tunnel.offer.target in the configuration." : null);
		TunnelEndpoint bindEndpoint = bindSetting == null && mode == TunnelMode.FORWARD
				? TunnelEndpoint.ephemeralLocalhost() : resolveEndpoint(bindSetting, true);
		return new TunnelOptions(remote, mode, bindEndpoint, resolveEndpoint(targetSetting, false), null, List.of(), List.of());
	}

	private TunnelOptions resolveAnswer(Settings settings) {
		Id allowed = resolvePeer(settings, ConfigFile.TUNNEL_ALLOW_PEER, allowPeer, "--allow-peer");
		boolean inherit = allowPeer == null || samePeer(allowed, settings.commandPreset(ConfigFile.TUNNEL_ALLOW_PEER));
		List<TunnelEndpoint> targets = resolveEndpoints(
				settings.commandList(ConfigFile.TUNNEL_ALLOW_FORWARD, allowForward, "--allow-forward"), false, inherit);
		List<TunnelEndpoint> binds = resolveEndpoints(
				settings.commandList(ConfigFile.TUNNEL_ALLOW_REVERSE, allowReverse, "--allow-reverse"), true, inherit);
		if (targets.isEmpty() && binds.isEmpty()) {
			if (output().isJson() || !terminal().isInteractive())
				throw CliException.usage("Interactive tunnel authorization requires a terminal.",
						"Supply --allow-forward or --allow-reverse, or configure rules for the allowed peer.");
			return new TunnelOptions(allowed, null, null, null, null, List.of(), List.of());
		}
		TunnelPolicy.Builder policy = TunnelPolicy.builder();
		for (TunnelEndpoint endpoint : targets)
			policy.allowForward(allowed, endpoint);
		for (TunnelEndpoint endpoint : binds)
			policy.allowReverse(allowed, endpoint);
		return new TunnelOptions(allowed, null, null, null, policy.build(), targets, binds);
	}

	private static boolean samePeer(Id peer, Setting saved) {
		try {
			return saved != null && peer.equals(Id.of(saved.value()));
		} catch (IllegalArgumentException ignored) {
			// An explicit peer can replace an invalid preset, without taking its rules.
			return false;
		}
	}

	private Id resolvePeer(Settings settings, String path, String value, String flag) {
		Setting setting = settings.commandPreset(path, value, flag);
		if (setting == null)
			throw CliException.usage(flag + " <device-id> is required.",
					"Set " + path + " or use " + tool().command("dht id") + " on the other device.");
		return parsePeer(tool(), setting.value(), setting.origin(), settingExitCode(setting.source()));
	}

	private static TunnelEndpoint resolveEndpoint(Setting setting, boolean bind) {
		return setting == null ? null : parseEndpoint(setting.value(), bind, setting.origin(), settingExitCode(setting.source()));
	}

	private static List<TunnelEndpoint> resolveEndpoints(ListSetting setting, boolean bind, boolean inherit) {
		if (setting == null || (!inherit && setting.source() == Source.FILE))
			return List.of();
		return setting.values().stream()
				.map(value -> parseEndpoint(value, bind, setting.origin(), settingExitCode(setting.source())))
				.toList();
	}

	private static int settingExitCode(Source source) {
		return source == Source.FILE ? ExitCode.CONFIG : ExitCode.USAGE;
	}

	private record TunnelOptions(Id remotePeer, TunnelMode mode, TunnelEndpoint bind, TunnelEndpoint target,
			TunnelPolicy policy, List<TunnelEndpoint> allowedForwards, List<TunnelEndpoint> allowedReverses) {
		private String policySummary() {
			if (policy == null)
				return "interactive approval";
			List<String> parts = new ArrayList<>();
			if (!allowedForwards.isEmpty())
				parts.add("allow-forward: " + joinEndpoints(allowedForwards));
			if (!allowedReverses.isEmpty())
				parts.add("allow-reverse: " + joinEndpoints(allowedReverses));
			return String.join("; ", parts);
		}

		private static String joinEndpoints(List<TunnelEndpoint> endpoints) {
			return String.join(", ", endpoints.stream().map(TunnelEndpoint::toString).toList());
		}
	}

	/** Validates a tunnel preset entered with {@code config set} and returns its canonical value. */
	public static String normalizePreset(ToolSpec tool, String path, String value) {
		return switch (path) {
			case ConfigFile.TUNNEL_PEER, ConfigFile.TUNNEL_ALLOW_PEER ->
					parsePeer(tool, value, path, ExitCode.USAGE).toBase58String();
			case ConfigFile.TUNNEL_DIRECTION -> modeText(parseDirection(value, path, ExitCode.USAGE));
			case ConfigFile.TUNNEL_BIND, ConfigFile.TUNNEL_ALLOW_REVERSE ->
					parseEndpoint(value, true, path, ExitCode.USAGE).toString();
			case ConfigFile.TUNNEL_TARGET, ConfigFile.TUNNEL_ALLOW_FORWARD ->
					parseEndpoint(value, false, path, ExitCode.USAGE).toString();
			default -> throw new IllegalArgumentException("Unknown tunnel preset " + path);
		};
	}

	private static Id parsePeer(ToolSpec tool, String value, String origin, int exitCode) {
		try {
			return Id.of(value);
		} catch (IllegalArgumentException e) {
			throw new CliException(exitCode, origin + " needs a valid Boson device ID.",
					"Use " + tool.command("dht id") + " on the other device.");
		}
	}

	private static TunnelMode parseDirection(String value, String origin, int exitCode) {
		return switch (value.toLowerCase(Locale.ROOT)) {
			case "forward" -> TunnelMode.FORWARD;
			case "reverse" -> TunnelMode.REVERSE;
			default -> throw new CliException(exitCode, "Invalid direction for " + origin + ".", "Use forward or reverse.");
		};
	}

	private static TunnelEndpoint parseEndpoint(String value, boolean bind, String origin, int exitCode) {
		Matcher match = ENDPOINT.matcher(value.strip());
		if (match.matches()) {
			String host = match.group(1);
			String ipv6 = match.group(2);
			int port = Integer.parseInt(match.group(3));
			if ((host != null || ipv6.indexOf(':') >= 0) && (bind || port > 0)) {
				try {
					return TunnelEndpoint.of(host != null ? host : ipv6, port);
				} catch (IllegalArgumentException e) {
					throw new CliException(exitCode, "Invalid endpoint for " + origin + ". " + e.getMessage());
				}
			}
		}
		throw new CliException(exitCode, "Invalid endpoint for " + origin + ".",
				"Use host:port or [IPv6]:port. The port must be " + (bind ? "0 to 65535." : "1 to 65535."));
	}

	private void runTunnel(CliContext context, ApplicationLock lock, DhtSignalingChannel signaling,
			TunnelOptions options, Id userId, CryptoIdentity identity) throws Exception {
		RunState state = new RunState(identity.getId());
		InteractiveApproval approval = null;
		DataChannelManager manager = null;
		Thread hook = null;
		CompletableFuture<Tunnel> opening = null;
		try {
			DataChannelManager.Builder builder = DataChannelManager.builder(context.vertx(), signaling)
					.userId(userId).deviceIdentity(identity).config(CONFIG);
			PeerConnections.configureIce(context, builder, output());
			if (answer) {
				approval = options.policy() == null
						? new InteractiveApproval(terminal()::readLine, output()::warning, state::requestStop) : null;
				TunnelAuthorizer authorizer = approval == null ? options.policy() : approval;
				builder.incomingOfferHandler(Tunnel.incomingOfferHandler(context.vertx(), request -> {
					if (!options.remotePeer().equals(request.getRemotePeerId()) || state.stopping.isDone())
						return CompletableFuture.completedFuture(TunnelDecision.reject(Tunnel.REASON_UNAUTHORIZED));
					return state.ready.thenCompose(ignored -> {
						if (state.stopping.isDone() || request.isCancelled())
							return CompletableFuture.completedFuture(TunnelDecision.reject(Tunnel.REASON_UNAUTHORIZED));
						return authorizer.authorize(request);
					}).thenApply(decision -> {
						if (!request.isCancelled())
							output().progress((decision.isApproved() ? "Approved " : "Declined ") +
									modeText(request.getMode()) + " tunnel from device " + request.getRemotePeerId() + ".");
						return decision;
					});
				}, state::connected));
			}

			manager = builder.build();
			// Let the command thread close the manager while the shutdown hook keeps the JVM alive.
			hook = new Thread(() -> {
				state.requestStop();
				try {
					state.finished.get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
				} catch (Exception ignored) {
					// Bound the shutdown hook even if one of the services is unreachable.
				}
			}, "boson-cli-tunnel-stop");
			Runtime.getRuntime().addShutdownHook(hook);

			CompletableFuture<Void> subscription = signaling.subscribePeer(options.remotePeer())
					.orTimeout(CONFIG.getConnectTimeout().toMillis(), TimeUnit.MILLISECONDS);
			try {
				awaitStoppable(CompletableFuture.anyOf(subscription, state.stopping));
			} catch (HiggsException e) {
				throw e;
			} catch (Exception e) {
				throw new CliException(ExitCode.UNAVAILABLE, "Could not subscribe to tunnel " +
						(answer ? "offers" : "responses") + " from device " + options.remotePeer() + ". " +
						ErrorReporter.sentence(Causes.describe(e)),
						"Check Web Gateway access and make sure another client is not using this device's subscriptions.");
			}
			if (state.stopping.isDone() || Thread.currentThread().isInterrupted())
				return;

			if (answer) {
				state.waiting(options);
				awaitStoppable(state.stopping);
			} else {
				output().progress("Offering a " + modeText(options.mode()) + " tunnel to device " +
						options.remotePeer() + " as device " + identity.getId() + ".");
				opening = options.mode() == TunnelMode.FORWARD
						? Tunnel.openForward(context.vertx(), manager, options.remotePeer(), options.bind(), options.target())
						: Tunnel.openReverse(context.vertx(), manager, options.remotePeer(), options.target(), options.bind());
				awaitStoppable(CompletableFuture.anyOf(opening.thenCompose(state::connected), state.stopping));
			}
		} catch (ChannelException e) {
			if (!state.stopping.isDone())
				throw tunnelFailure(e);
		} finally {
			boolean interrupted = Thread.interrupted();
			state.requestStop();
			if (opening != null)
				opening.cancel(false);
			if (approval != null)
				approval.close();
			try {
				close(state.closeTunnels(), "tunnels");
				if (manager != null)
					close(manager.closeAll(), "the tunnel manager");
			} finally {
				if (hook != null) {
					try {
						Runtime.getRuntime().removeShutdownHook(hook);
					} catch (IllegalStateException ignored) {
						// The hook is waiting for the command to finish closing its resources.
					}
				}
				signaling.close();
				context.close();
				lock.close();
				state.finished.complete(null);
				if (interrupted)
					Thread.currentThread().interrupt();
			}
		}
	}

	private static void awaitStoppable(CompletableFuture<?> future) throws Exception {
		try {
			future.get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof Exception exception)
				throw exception;
			if (cause instanceof Error error)
				throw error;
			throw e;
		}
	}

	private void close(CompletableFuture<Void> closed, String resource) {
		try {
			closed.get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			output().warning("Could not close " + resource + ". " +
					ErrorReporter.sentence(Causes.describe(ErrorReporter.unwrap(e))));
		}
	}

	private static CliException tunnelFailure(ChannelException failure) {
		return switch (failure.getCode()) {
			case REJECTED -> {
				long reason = failure.getApplicationErrorCode();
				if (reason == Tunnel.REASON_BIND_FAILED)
					yield CliException.failed("The answerer could not bind its listener.", "Check the requested bind address and port.");
				yield new CliException(ExitCode.NOT_AUTHORIZED, "The answerer declined the tunnel offer.",
						"Check its peer and endpoint policy, or approve the request on its terminal.");
			}
			case AUTH_FAILED -> new CliException(ExitCode.NOT_AUTHORIZED, "Could not verify the tunnel peer's identity.",
					"Check that --peer names the remote device's ID.");
			case TIMEOUT -> new CliException(ExitCode.UNAVAILABLE, "The tunnel connection timed out.",
					"Check that the answering device is waiting and that the peers can connect directly or through TURN.");
			case TURN_ERROR -> new CliException(ExitCode.UNAVAILABLE, "The tunnel could not get TURN credentials.",
					"Check that this device is registered and can use the advertised TURN service.");
			default -> CliException.failed("The tunnel could not connect. " + ErrorReporter.sentence(failure.getMessage()),
					"Run the command again with --verbose for details.");
		};
	}

	private static String modeText(TunnelMode mode) {
		return mode.name().toLowerCase(Locale.ROOT);
	}

	private final class RunState {
		private final Id localDevice;
		private final Set<Tunnel> active = ConcurrentHashMap.newKeySet();
		private final CompletableFuture<Void> ready = new CompletableFuture<>();
		private final CompletableFuture<Void> stopping = new CompletableFuture<>();
		private final CompletableFuture<Void> finished = new CompletableFuture<>();

		private RunState(Id localDevice) {
			this.localDevice = localDevice;
		}

		private void requestStop() {
			stopping.complete(null);
			ready.complete(null);
		}

		private void waiting(TunnelOptions options) {
			if (output().isJson()) {
				Map<String, Object> event = new LinkedHashMap<>();
				event.put("event", "waiting");
				event.put("deviceId", localDevice);
				event.put("peerId", options.remotePeer());
				output().jsonLine(event);
			} else {
				output().event("Device " + localDevice + " is waiting for tunnel offers from " + options.remotePeer() +
						" (" + options.policySummary() + "). Press Ctrl+C to stop.");
			}
			ready.complete(null);
		}

		private CompletableFuture<Void> connected(Tunnel tunnel) {
			active.add(tunnel);
			if (stopping.isDone()) {
				active.remove(tunnel);
				return tunnel.closeAsync();
			}

			String sessionId = tunnel.getChannel().getSessionId();
			TunnelMode mode = tunnel.getMode();
			boolean localListener = answer ? mode == TunnelMode.REVERSE : mode == TunnelMode.FORWARD;
			TunnelEndpoint local = tunnel.getLocalEndpoint();
			TunnelEndpoint remote = tunnel.getRemoteEndpoint();
			Map<String, Object> event = new LinkedHashMap<>();
			event.put("event", "connected");
			event.put("deviceId", localDevice);
			event.put("peerId", tunnel.getRemotePeerId());
			event.put("sessionId", sessionId);
			event.put("mode", modeText(mode));
			event.put(localListener ? "localBind" : "localTarget", local.toString());
			if (remote != null)
				event.put(localListener ? "remoteTarget" : "remoteBind", remote.toString());

			if (output().isJson()) {
				output().jsonLine(event);
			} else {
				String localLabel = localListener ? "Local listener " : "Local target ";
				String remoteLabel = remote == null
						? (!answer && mode == TunnelMode.FORWARD ? ". The answerer selected the target" : "")
						: (localListener ? ". Remote target " : ". Remote listener ") + remote;
				output().event("Connected " + modeText(mode) + " tunnel with device " + tunnel.getRemotePeerId() +
						". " + localLabel + local + remoteLabel + ". Press Ctrl+C to stop.");
			}
			return tunnel.whenClosed().whenComplete((ignored, error) -> {
				active.remove(tunnel);
				if (output().isJson()) {
					Map<String, Object> closed = new LinkedHashMap<>();
					closed.put("event", "closed");
					closed.put("deviceId", localDevice);
					closed.put("peerId", tunnel.getRemotePeerId());
					closed.put("sessionId", sessionId);
					output().jsonLine(closed);
				} else {
					output().event("Tunnel with device " + tunnel.getRemotePeerId() + " closed.");
				}
			});
		}

		private CompletableFuture<Void> closeTunnels() {
			return CompletableFuture.allOf(active.stream().map(Tunnel::closeAsync).toArray(CompletableFuture[]::new));
		}
	}

	static final class InteractiveApproval implements TunnelAuthorizer, AutoCloseable {
		private final Function<String, String> readLine;
		private final Consumer<String> warning;
		private final Runnable onEof;
		private final AtomicBoolean busy = new AtomicBoolean();
		private final AtomicBoolean closed = new AtomicBoolean();
		private final ExecutorService worker = Executors.newSingleThreadExecutor(task -> {
			Thread thread = new Thread(task, "boson-cli-tunnel-approval");
			// A blocking console read can outlive the cancelled request.
			thread.setDaemon(true);
			return thread;
		});

		InteractiveApproval(Function<String, String> readLine, Consumer<String> warning, Runnable onEof) {
			this.readLine = readLine;
			this.warning = warning;
			this.onEof = onEof;
		}

		@Override
		public CompletableFuture<TunnelDecision> authorize(TunnelRequest request) {
			if (closed.get())
				return CompletableFuture.completedFuture(TunnelDecision.reject());
			if (!busy.compareAndSet(false, true)) {
				warning.accept("Another approval prompt is still open; dismiss it before approving new tunnel offers.");
				return CompletableFuture.completedFuture(TunnelDecision.reject());
			}
			CompletableFuture<TunnelDecision> decision = new CompletableFuture<>();
			request.onCancelled(() -> {
				if (decision.complete(TunnelDecision.reject()) && !closed.get())
					warning.accept("The tunnel offer expired or was cancelled. Press Enter to dismiss its prompt.");
			});
			try {
				worker.execute(() -> {
					try {
						prompt(request, decision);
					} catch (CliException e) {
						warning.accept(e.getMessage());
						decision.complete(TunnelDecision.reject());
					} catch (RuntimeException e) {
						decision.completeExceptionally(e);
					} finally {
						busy.set(false);
					}
				});
			} catch (RejectedExecutionException e) {
				busy.set(false);
				decision.complete(TunnelDecision.reject());
			}
			return decision;
		}

		private void prompt(TunnelRequest request, CompletableFuture<TunnelDecision> decision) {
			if (decision.isDone())
				return;
			boolean bind = request.getMode() == TunnelMode.REVERSE;
			TunnelEndpoint requested = request.getRequestedEndpoint();
			TunnelEndpoint endpoint;
			if (requested != null) {
				endpoint = parseEndpoint(requested.toString(), bind, "the requested endpoint", ExitCode.USAGE);
			} else if (bind) {
				endpoint = TunnelEndpoint.ephemeralLocalhost();
			} else {
				String target = readLine.apply("Forward offer from device " + request.getRemotePeerId() +
						". Enter the target on this machine (host:port), or leave blank to decline: ");
				if (target == null) {
					endInput(decision);
					return;
				}
				if (decision.isDone())
					return;
				if (target.isBlank()) {
					decision.complete(TunnelDecision.reject());
					return;
				}
				endpoint = parseEndpoint(target, false, "the target", ExitCode.USAGE);
			}
			String response = readLine.apply("Allow device " + request.getRemotePeerId() + " to " +
					(bind ? "listen on " : "reach ") + endpoint + " through a " +
					modeText(request.getMode()) + " tunnel? [y/N] ");
			if (response == null) {
				endInput(decision);
				return;
			}
			boolean approved = "y".equalsIgnoreCase(response) || "yes".equalsIgnoreCase(response);
			decision.complete(approved ? TunnelDecision.approve(endpoint) : TunnelDecision.reject());
		}

		private void endInput(CompletableFuture<TunnelDecision> decision) {
			decision.complete(TunnelDecision.reject());
			if (!closed.get())
				onEof.run();
		}

		@Override
		public void close() {
			closed.set(true);
			worker.shutdownNow();
		}
	}
}
