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

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongConsumer;

import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;

import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import io.bosonnetwork.Id;
import io.bosonnetwork.cli.common.CliException;
import io.bosonnetwork.cli.common.ErrorReporter;
import io.bosonnetwork.cli.common.ExitCode;
import io.bosonnetwork.cli.common.Formats;
import io.bosonnetwork.cli.director.CliContext;
import io.bosonnetwork.cli.director.DirectorCommand;
import io.bosonnetwork.crypto.CryptoIdentity;
import io.bosonnetwork.datachannel.ChannelException;
import io.bosonnetwork.datachannel.DataChannel;
import io.bosonnetwork.datachannel.DataChannelConfig;
import io.bosonnetwork.datachannel.DataChannelListener;
import io.bosonnetwork.datachannel.DataChannelManager;
import io.bosonnetwork.datachannel.DataStream;
import io.bosonnetwork.datachannel.DhtSignalingChannel;
import io.bosonnetwork.utils.ApplicationLock;
import io.bosonnetwork.utils.MonotonicClock;

/** Foreground lifecycle for sending or receiving one file over a DataChannel. */
public abstract class FileTransferCommand extends DirectorCommand {
	private static final int SHUTDOWN_SECONDS = 30;
	private static final int CLOSE_SECONDS = 10;
	private static final int RECEIPT_DRAIN_SECONDS = 5;
	private static final int STREAM_WAIT_SECONDS = 60;
	private static final String ORIGINAL_FILENAME_HINT = "Choose a local filename with --output.";

	@Option(names = "--wait", paramLabel = "<seconds>", defaultValue = "120",
			description = "Connection setup timeout in seconds (1 to 300, default ${DEFAULT-VALUE}).")
	int waitSeconds;

	@Override
	protected final void run() throws Exception {
		int maxWait = (int) DataChannelConfig.DEFAULT_MAX_OFFER_AGE.toSeconds();
		if (waitSeconds < 1 || waitSeconds > maxWait)
			throw CliException.usage("--wait must be between 1 and " + maxWait + " seconds.", null);
		try {
			runFileTransfer();
		} catch (IOException e) {
			throw fileFailure(e);
		}
	}

	abstract void runFileTransfer() throws Exception;

	@Command(name = "send", description = "Offer a file to a peer and wait for the receiver to save it.")
	public static class Send extends FileTransferCommand {
		@Option(names = "--peer", required = true, paramLabel = "<device-id>", description = "The receiver's device ID.")
		String peer;

		@Parameters(index = "0", paramLabel = "<file>", description = "The regular file to send.")
		Path file;

		@Override
		void runFileTransfer() throws Exception {
			Id receiver = parsePeer(peer, "--peer");
			if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile())
				throw CliException.usage("The source must be a regular file.", null);
			try (FileChannel source = FileChannel.open(file, StandardOpenOption.READ)) {
				long size = source.size();
				byte[] header = new FileTransfer.Header(file.getFileName().toString(), size).encode();
				InputStream input = Channels.newInputStream(source);
				transfer(receiver, true, (stream, closed) -> {
					output().progress("Sending " + display(file.getFileName().toString()) + " (" + Formats.bytes(size) + ")...");
					stream.send(header, size, input, progress("Sent", size));
					completed(receiver, file, size, "Sent");
				});
			}
		}
	}

	@Command(name = "receive", description = "Receive one file from the named peer and save it after verification.")
	public static class Receive extends FileTransferCommand {
		@Option(names = "--from", required = true, paramLabel = "<device-id>", description = "The sender's device ID.")
		String from;

		@Option(names = {"-o", "--output"}, paramLabel = "<file>",
				description = "The destination. Defaults to the original filename in the current directory.")
		Path destination;

		@Option(names = "--overwrite", description = "Replace an existing file after verifying the transfer.")
		boolean overwrite;

		@Override
		void runFileTransfer() throws Exception {
			Id sender = parsePeer(from, "--from");
			Path directory = Path.of("").toAbsolutePath();
			Path requested = destination == null ? null : destination.toAbsolutePath();
			if (requested != null)
				checkDestination(requested);
			transfer(sender, false, (stream, closed) -> receive(sender, directory, requested, stream, closed));
		}

		private void receive(Id sender, Path directory, Path requested, FileTransfer stream,
				CompletableFuture<Void> closed) throws Exception {
			FileTransfer.Header header;
			Path target;
			Path partial = null;
			try {
				header = stream.readHeader();
				target = checkedDestination(directory, requested, header.name());
				partial = Files.createTempFile(target.getParent(), ".boson-receive-", ".part");
				output().progress("Receiving " + display(header.name()) + " (" + Formats.bytes(header.size()) + ")...");
				try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(partial), FileTransfer.CHUNK_SIZE)) {
					stream.receive(header.size(), file, progress("Received", header.size()));
				}
				publish(partial, target);
			} catch (Exception e) {
				if (!(e instanceof InterruptedException) && !Thread.currentThread().isInterrupted())
					stream.reject(closed);
				throw e;
			} finally {
				if (partial != null) {
					try {
						Files.deleteIfExists(partial);
					} catch (IOException e) {
						output().warning("Could not remove temporary file " + display(partial.toString()) + ".");
					}
				}
			}

			try {
				stream.confirmSaved();
				closed.get(RECEIPT_DRAIN_SECONDS, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				output().warning("The file was saved. Confirmation to the sender was interrupted.");
			} catch (Exception e) {
				output().warning("The file was saved. The sender may not have received confirmation.");
			}
			completed(sender, target, header.size(), "Received");
		}

		private Path checkedDestination(Path directory, Path requested, String name) throws IOException {
			Path target = requested == null ? originalDestination(directory, name) : requested;
			try {
				checkDestination(target);
			} catch (FileSystemException e) {
				if (requested != null)
					throw e;
				CliException failure = fileFailure(e);
				throw new CliException(failure.getExitCode(), failure.getMessage(), ORIGINAL_FILENAME_HINT);
			}
			return target;
		}

		private void checkDestination(Path target) throws IOException {
			try {
				// Query the destination itself so the filesystem can reject invalid or overlong names before READY.
				BasicFileAttributes attributes = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
				if (!attributes.isRegularFile())
					throw CliException.usage("The destination must be a regular file.", "Choose a file with --output.");
				if (!overwrite)
					throw existingFile(target);
			} catch (NoSuchFileException e) {
				Path parent = target.getParent();
				if (parent == null || !Files.readAttributes(parent, BasicFileAttributes.class).isDirectory())
					throw new IOException("The destination's parent must be a directory.");
			}
		}

		private void publish(Path partial, Path target) throws IOException {
			try {
				if (overwrite) {
					checkDestination(target);
					Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
				} else {
					// Claim the name atomically without replacing a file created during the transfer.
					Files.createLink(target, partial);
				}
			} catch (FileAlreadyExistsException e) {
				throw existingFile(target);
			} catch (AtomicMoveNotSupportedException | UnsupportedOperationException e) {
				throw CliException.failed("The filesystem cannot publish the file safely.",
						"Choose another destination with --output.");
			}
		}
	}

	@FunctionalInterface
	interface Operation {
		void run(FileTransfer stream, CompletableFuture<Void> closed) throws Exception;
	}

	final void transfer(Id peer, boolean sending, Operation operation) throws Exception {
		CliContext context = context();
		context.checkConnection();
		Id userId = context.userId();
		CryptoIdentity identity = new CryptoIdentity(context.deviceKey());
		if (identity.getId().equals(peer))
			throw CliException.usage("Choose another device for the file transfer.", null);
		PeerConnections.checkNativeLibraries("file transfer");

		Thread command = Thread.currentThread();
		CompletableFuture<Void> finished = new CompletableFuture<>();
		Thread hook = new Thread(() -> {
			command.interrupt();
			try {
				finished.get(SHUTDOWN_SECONDS, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (ExecutionException | TimeoutException ignored) {
				// Bound the time spent in the shutdown hook.
			}
		}, "boson-cli-file-transfer-stop");

		try (ApplicationLock lock = PeerConnections.lock(context, identity.getId())) {
			Runtime.getRuntime().addShutdownHook(hook);
			try (DhtSignalingChannel signaling = new DhtSignalingChannel(context.vertx(), context.higgsNode(), identity)) {
				connectAndTransfer(context, signaling, userId, identity, peer, sending, operation);
			} finally {
				boolean interrupted = Thread.interrupted();
				try {
					context.close();
				} finally {
					if (interrupted)
						Thread.currentThread().interrupt();
				}
			}
		} catch (TimeoutException e) {
			throw new CliException(ExitCode.UNAVAILABLE, "The file transfer timed out.",
					"Check that the other device is waiting and both devices can connect.");
		} catch (ChannelException e) {
			throw channelFailure(e);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw CliException.failed("File transfer interrupted.", null);
		} finally {
			finished.complete(null);
			try {
				Runtime.getRuntime().removeShutdownHook(hook);
			} catch (IllegalStateException ignored) {
				// The hook is waiting for the command to finish.
			}
		}
	}

	private void connectAndTransfer(CliContext context, DhtSignalingChannel signaling, Id userId,
			CryptoIdentity identity, Id peer, boolean sending, Operation operation) throws Exception {
		DataChannelConfig config = DataChannelConfig.builder().alpn(FileTransfer.ALPN)
				.connectTimeout(Duration.ofSeconds(waitSeconds))
				.maxBidiStreams(sending ? 0 : 1).maxUniStreams(0)
				.build();
		CompletableFuture<DataChannel> answered = new CompletableFuture<>();
		CompletableFuture<FileTransfer> incoming = new CompletableFuture<>();
		CompletableFuture<Void> closed = new CompletableFuture<>();
		DataChannelListener listener = new DataChannelListener() {
			@Override
			public void onStream(DataChannel channel, DataStream stream) {
				if (!sending && stream.isBidirectional() && !incoming.isDone()) {
					incoming.complete(new FileTransfer(stream));
				} else {
					incoming.completeExceptionally(new IOException("Unexpected stream in the file transfer."));
					stream.reset(1);
					channel.close(1, "invalid file transfer stream");
				}
			}

			@Override
			public void onClosed(DataChannel channel, Throwable cause) {
				closed.complete(null);
				incoming.completeExceptionally(new IOException("The peer disconnected before opening a file stream.", cause));
			}
		};

		DataChannelManager.Builder builder = DataChannelManager.builder(context.vertx(), signaling)
				.userId(userId).deviceIdentity(identity).config(config);
		PeerConnections.configureIce(context, builder, output());
		if (!sending) {
			AtomicBoolean admitted = new AtomicBoolean();
			builder.incomingOfferHandler(offer -> {
				if (!peer.equals(offer.getRemotePeerId()) || !FileTransfer.ALPN.equals(offer.getAlpn()) ||
						!admitted.compareAndSet(false, true)) {
					offer.reject(1);
					return;
				}
				offer.accept(listener).whenComplete((channel, error) -> {
					if (error == null)
						answered.complete(channel);
					else
						answered.completeExceptionally(error);
				});
			});
		}

		DataChannelManager manager = builder.build();
		CompletableFuture<DataChannel> opening = null;
		try {
			long deadline = MonotonicClock.elapsedNanos() + TimeUnit.SECONDS.toNanos(waitSeconds);
			await(signaling.subscribePeer(peer), deadline - MonotonicClock.elapsedNanos());
			opening = sending ? manager.openChannel(peer, listener) : answered;
			event("waiting", peer, sending ? "Waiting for receiver " + peer + "." : "Waiting for sender " + peer + ".");
			DataChannel channel = await(opening, deadline - MonotonicClock.elapsedNanos());
			event("connected", peer, "Connected to " + peer + ".");
			long streamWait = TimeUnit.SECONDS.toNanos(STREAM_WAIT_SECONDS);
			FileTransfer stream = sending ? new FileTransfer(await(channel.openStream(), streamWait)) : await(incoming, streamWait);
			operation.run(stream, closed);
		} finally {
			boolean interrupted = Thread.interrupted();
			if (opening != null)
				opening.cancel(false);
			try {
				manager.closeAll().get(CLOSE_SECONDS, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				interrupted = true;
			} catch (ExecutionException | TimeoutException e) {
				output().warning("Could not finish closing the file transfer.");
			} finally {
				if (interrupted)
					Thread.currentThread().interrupt();
			}
		}
	}

	private static <T> T await(CompletableFuture<T> future, long nanos) throws Exception {
		try {
			return future.get(nanos, TimeUnit.NANOSECONDS);
		} catch (ExecutionException e) {
			Throwable cause = ErrorReporter.unwrap(e);
			if (cause instanceof Exception exception)
				throw exception;
			if (cause instanceof Error error)
				throw error;
			throw e;
		}
	}

	final Id parsePeer(String value, String option) {
		try {
			return Id.of(value);
		} catch (IllegalArgumentException e) {
			throw CliException.usage(option + " needs a valid Boson device ID.",
					"Use " + tool().command("dht id") + " on the other device.");
		}
	}

	static Path originalDestination(Path directory, String name) {
		try {
			boolean driveRelative = name.length() >= 2 && Character.isLetter(name.charAt(0)) && name.charAt(1) == ':';
			boolean windows = directory.getFileSystem().getSeparator().equals("\\");
			if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 ||
					driveRelative || name.chars().anyMatch(Character::isISOControl) || (windows && invalidWindowsName(name)))
				throw new InvalidPathException(name, "Unsafe filename");
			Path basename = directory.getFileSystem().getPath(name);
			if (basename.getRoot() != null || basename.getNameCount() != 1)
				throw new InvalidPathException(name, "Filename must be one path component");
			return directory.resolve(basename);
		} catch (InvalidPathException e) {
			throw CliException.failed("The original filename cannot be used here.", ORIGINAL_FILENAME_HINT);
		}
	}

	static boolean invalidWindowsName(String name) {
		String stem = name.split("\\.", 2)[0].stripTrailing().toUpperCase(Locale.ROOT);
		return name.endsWith(".") || name.endsWith(" ") ||
				stem.matches("CON|PRN|AUX|NUL|COM[1-9\u00B9\u00B2\u00B3]|LPT[1-9\u00B9\u00B2\u00B3]");
	}

	private static CliException existingFile(Path target) {
		return new CliException(ExitCode.CONFLICT, "The file already exists at " + display(target.toString()) + ".",
				"Choose another destination or pass --overwrite.");
	}

	static CliException fileFailure(IOException failure) {
		if (failure instanceof ClosedByInterruptException || Thread.currentThread().isInterrupted())
			return CliException.failed("File transfer interrupted.", null);
		if (failure instanceof AccessDeniedException e)
			return CliException.failed(fileDiagnostic("Permission denied", e.getFile()), null);
		if (failure instanceof NoSuchFileException e)
			return new CliException(ExitCode.NOT_FOUND, fileDiagnostic("No such file or directory", e.getFile()));
		return CliException.failed(ErrorReporter.sentence(display(failure.getMessage())), null);
	}

	private static String fileDiagnostic(String problem, String file) {
		return ErrorReporter.sentence(file == null ? problem : problem + " at " + display(file));
	}

	private static CliException channelFailure(ChannelException cause) {
		return switch (cause.getCode()) {
			case REJECTED, AUTH_FAILED -> new CliException(ExitCode.NOT_AUTHORIZED,
					"The peer declined the transfer or could not be verified.", "Check the device IDs on both commands.");
			case TURN_ERROR -> new CliException(ExitCode.UNAVAILABLE, "The file transfer could not get TURN credentials.",
					"Check that this device is registered and can use the advertised TURN service.");
			case TIMEOUT -> new CliException(ExitCode.UNAVAILABLE, "The file transfer connection timed out.",
					"Check that the other device is waiting and that the peers can connect.");
			default -> CliException.failed("The file transfer channel closed (" + cause.getCode() + ").",
					"Run the command again with --verbose for details.");
		};
	}

	final LongConsumer progress(String verb, long total) {
		return new LongConsumer() {
			private long lastUpdate = MonotonicClock.elapsedNanos();

			@Override
			public void accept(long bytes) {
				long now = MonotonicClock.elapsedNanos();
				if (now - lastUpdate >= TimeUnit.SECONDS.toNanos(1)) {
					output().progress(verb + " " + Formats.bytes(bytes) + " of " + Formats.bytes(total) + ".");
					lastUpdate = now;
				}
			}
		};
	}

	private void event(String name, Id peer, String message) {
		if (output().isJson()) {
			Map<String, Object> event = new LinkedHashMap<>();
			event.put("event", name);
			event.put("peerId", peer);
			output().jsonLine(event);
		} else {
			output().progress(message);
		}
	}

	final void completed(Id peer, Path file, long size, String verb) {
		if (output().isJson()) {
			Map<String, Object> event = new LinkedHashMap<>();
			event.put("event", "complete");
			event.put("peerId", peer);
			event.put("path", file.toString());
			event.put("bytes", size);
			output().jsonLine(event);
		} else {
			output().message(verb + " " + display(file.toString()) + " (" + Formats.bytes(size) + ").");
		}
	}

	private static String display(String value) {
		return value == null ? "File transfer failed." : value.replaceAll("[\\p{Cntrl}\\p{Cf}]", "?");
	}

	/** The boson-file/1 wire format on one bidirectional stream. */
	static final class FileTransfer {
		static final String ALPN = "boson-file/1";
		private static final int MAX_NAME_BYTES = 1024;
		private static final int CHUNK_SIZE = 64 * 1024;
		private static final int DIGEST_BYTES = 32;
		private static final int INACTIVITY_SECONDS = 60;
		private static final String INACTIVITY_MESSAGE = "The file transfer stopped making progress.";
		private static final byte READY = 1;
		private static final byte OK = 2;
		private static final byte REJECTED = 3;

		private final DataStream stream;
		private final DataInputStream input;

		FileTransfer(DataStream stream) {
			this.stream = stream;
			input = new DataInputStream(new StreamInput(stream));
		}

		record Header(String name, long size) {
			byte[] encode() {
				byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
				if (utf8.length == 0 || utf8.length > MAX_NAME_BYTES)
					throw CliException.usage("The source filename must be between 1 and " + MAX_NAME_BYTES + " UTF-8 bytes.", null);
				return ByteBuffer.allocate(Short.BYTES + utf8.length + Long.BYTES)
						.putShort((short) utf8.length).put(utf8).putLong(size).array();
			}
		}

		void send(byte[] header, long size, InputStream file, LongConsumer progress) throws Exception {
			awaitWrite(stream.write(Buffer.buffer(header)));
			int reply = input.read();
			if (reply == REJECTED)
				throw CliException.failed("The receiver declined the file.", "Check the destination on the receiving device.");
			if (reply != READY)
				throw new IOException("The receiver did not confirm it was ready for the file.");

			MessageDigest digest = sha256();
			byte[] chunk = new byte[CHUNK_SIZE];
			long sent = 0;
			while (sent < size) {
				int length = file.read(chunk, 0, (int) Math.min(chunk.length, size - sent));
				if (length < 0)
					throw new IOException("The source file became shorter during transfer.");
				digest.update(chunk, 0, length);
				awaitWrite(stream.write(Buffer.buffer(Arrays.copyOf(chunk, length))));
				sent += length;
				progress.accept(sent);
			}
			if (file.read() != -1)
				throw new IOException("The source file grew during transfer.");

			try {
				awaitWrite(stream.end(Buffer.buffer(digest.digest())));
				reply = input.read();
				if (reply == OK && input.read() == -1)
					return;
			} catch (IOException | ChannelException e) {
				throw new IOException("Delivery unconfirmed. The receiver did not confirm that it saved the file.", e);
			}
			if (reply == REJECTED)
				throw CliException.failed("The receiver could not verify or save the file.", "Check the receiving device for details.");
			throw new IOException("Delivery unconfirmed. The receiver did not confirm that it saved the file.");
		}

		Header readHeader() throws IOException {
			int length = input.readUnsignedShort();
			if (length == 0 || length > MAX_NAME_BYTES)
				throw new IOException("Invalid file header filename length.");
			byte[] name = new byte[length];
			input.readFully(name);
			long size = input.readLong();
			if (size < 0)
				throw new IOException("Invalid file size in the transfer header.");
			try {
				String decoded = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
						.decode(ByteBuffer.wrap(name)).toString();
				return new Header(decoded, size);
			} catch (CharacterCodingException e) {
				throw new IOException("Invalid UTF-8 filename in the transfer header.", e);
			}
		}

		void receive(long size, OutputStream file, LongConsumer progress) throws Exception {
			awaitWrite(stream.write(Buffer.buffer().appendByte(READY)));
			MessageDigest digest = sha256();
			byte[] chunk = new byte[CHUNK_SIZE];
			long received = 0;
			while (received < size) {
				int length = input.read(chunk, 0, (int) Math.min(chunk.length, size - received));
				if (length < 0)
					throw new IOException("The file ended before its advertised length.");
				file.write(chunk, 0, length);
				digest.update(chunk, 0, length);
				received += length;
				progress.accept(received);
			}
			byte[] expected = new byte[DIGEST_BYTES];
			input.readFully(expected);
			if (input.read() != -1)
				throw new IOException("Unexpected bytes after the file checksum.");
			if (!MessageDigest.isEqual(expected, digest.digest()))
				throw new IOException("The file checksum did not match.");
		}

		void confirmSaved() throws Exception {
			awaitWrite(stream.end(Buffer.buffer().appendByte(OK)));
		}

		void reject(CompletableFuture<Void> closed) {
			try {
				stream.end(Buffer.buffer().appendByte(REJECTED)).toCompletionStage().toCompletableFuture()
						.get(2, TimeUnit.SECONDS);
				closed.get(RECEIPT_DRAIN_SECONDS, TimeUnit.SECONDS);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			} catch (Exception ignored) {
				// The original receive error is reported by the command.
			}
		}

		static void awaitWrite(Future<Void> write) throws Exception {
			try {
				await(write.toCompletionStage().toCompletableFuture(), TimeUnit.SECONDS.toNanos(INACTIVITY_SECONDS));
			} catch (TimeoutException e) {
				throw new IOException(INACTIVITY_MESSAGE, e);
			}
		}

		private static MessageDigest sha256() {
			try {
				return MessageDigest.getInstance("SHA-256");
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException(e);
			}
		}

		/** Reads at most one requested DataStream buffer at a time on the command thread. */
		private static final class StreamInput extends InputStream {
			private static final Object END = new Object();
			private final DataStream stream;
			// fetch(1) limits data delivery; retain terminal notifications even when a chunk is queued.
			private final BlockingQueue<Object> events = new LinkedBlockingQueue<>();
			private Buffer current;
			private int offset;
			private boolean ended;

			StreamInput(DataStream stream) {
				this.stream = stream;
				stream.pause().handler(events::offer)
						.endHandler(ignored -> events.offer(END)).exceptionHandler(events::offer);
			}

			@Override
			public int read() throws IOException {
				return nextBuffer() ? current.getUnsignedByte(offset++) : -1;
			}

			@Override
			public int read(byte[] bytes, int start, int length) throws IOException {
				Objects.checkFromIndexSize(start, length, bytes.length);
				if (length == 0)
					return 0;
				if (!nextBuffer())
					return -1;
				int count = Math.min(length, current.length() - offset);
				current.getBytes(offset, offset + count, bytes, start);
				offset += count;
				return count;
			}

			private boolean nextBuffer() throws IOException {
				while (!ended && (current == null || offset == current.length())) {
					Object event = events.poll();
					if (event == null) {
						stream.fetch(1);
						try {
							event = events.poll(INACTIVITY_SECONDS, TimeUnit.SECONDS);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							throw new IOException("File transfer interrupted.", e);
						}
					}
					if (event == END) {
						ended = true;
					} else if (event instanceof Buffer buffer) {
						current = buffer;
						offset = 0;
					} else if (event instanceof Throwable error) {
						throw new IOException("The file stream closed unexpectedly.", error);
					} else {
						throw new IOException(INACTIVITY_MESSAGE);
					}
				}
				return !ended;
			}
		}
	}
}
