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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.file.AccessDeniedException;
import java.nio.file.NoSuchFileException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import org.junit.jupiter.api.Test;

import io.vertx.core.Future;

import io.bosonnetwork.cli.commands.FileTransferCommand.FileTransfer;
import io.bosonnetwork.cli.common.ExitCode;
import io.bosonnetwork.datachannel.ChannelException;

class FileTransferFailuresTests {
	@Test
	void reportsFileErrorsWithSanitizedPaths() {
		var denied = FileTransferCommand.fileFailure(new AccessDeniedException("output\nfile"));
		assertEquals(ExitCode.FAILED, denied.getExitCode());
		assertEquals("Permission denied at output?file.", denied.getMessage());
		var missing = FileTransferCommand.fileFailure(new NoSuchFileException("input\nfile"));
		assertEquals(ExitCode.NOT_FOUND, missing.getExitCode());
		assertEquals("No such file or directory at input?file.", missing.getMessage());
	}

	@Test
	void reportsFileChannelInterruption() {
		var interrupted = FileTransferCommand.fileFailure(new ClosedByInterruptException());
		assertEquals("File transfer interrupted.", interrupted.getMessage());
	}

	@Test
	void propagatesTheChannelErrorFromAWrite() {
		var reset = new ChannelException(ChannelException.ErrorCode.STREAM_RESET, "Peer stopped the stream.");
		var failure = assertThrows(ChannelException.class,
				() -> FileTransfer.awaitWrite(Future.failedFuture(new CompletionException(reset))));
		assertSame(reset, failure);
	}

	@Test
	void reportsAStalledWriteAsTransferInactivity() {
		var failure = assertThrows(IOException.class,
				() -> FileTransfer.awaitWrite(Future.failedFuture(new TimeoutException())));
		assertEquals("The file transfer stopped making progress.", failure.getMessage());
	}
}
