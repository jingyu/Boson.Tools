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

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;

import io.bosonnetwork.Id;
import io.bosonnetwork.cli.common.Causes;
import io.bosonnetwork.cli.common.CliException;
import io.bosonnetwork.cli.common.ErrorReporter;
import io.bosonnetwork.cli.common.ExitCode;
import io.bosonnetwork.cli.common.Output;
import io.bosonnetwork.cli.director.CliContext;
import io.bosonnetwork.datachannel.DataChannelManager;
import io.bosonnetwork.datachannel.IceServerProvider;
import io.bosonnetwork.director.client.NodeStatus;
import io.bosonnetwork.ice.IceAgent;
import io.bosonnetwork.quiche.Quiche;
import io.bosonnetwork.utils.ApplicationLock;

/** Bootstrap shared by CLI commands that use a device's Gateway subscription stream. */
final class PeerConnections {
	private PeerConnections() {
	}

	static void checkNativeLibraries(String operation) {
		try {
			Quiche.version();
			IceAgent.version();
		} catch (LinkageError e) {
			throw CliException.config("The " + operation + " could not load BosonQuiche or BosonIce. " +
					ErrorReporter.sentence(Causes.describe(e)),
					"Use the package for this platform, or set -Dboson.quiche.library=<path> and -Dboson.ice.library=<path> in JAVA_OPTS.");
		}
	}

	static void configureIce(CliContext context, DataChannelManager.Builder builder, Output output) throws Exception {
		if (context.nodeStatus().getService(NodeStatus.Service.TURN).isEmpty()) {
			output.warning("The super node does not offer TURN. Trying direct connections with host candidates only.");
			builder.iceServerProvider(IceServerProvider.none());
			return;
		}
		CliContext.HttpService turn = context.httpService(NodeStatus.Service.TURN, "TURN");
		builder.iceServer(turn.service().getPeerId(), turn.url().toExternalForm());
	}

	static ApplicationLock lock(CliContext context, Id deviceId) {
		Path stateDir = context.environment().userStateDir();
		// Preserve the tunnel lock name so existing tunnel binaries also exclude file transfers.
		Path file = stateDir.resolve("boson").resolve("client").resolve("tunnel-" + deviceId + ".lock");
		try {
			Files.createDirectories(file.getParent());
			return new ApplicationLock(file);
		} catch (IllegalStateException e) {
			throw new CliException(ExitCode.CONFLICT, "A peer-to-peer command already uses device " + deviceId + ".",
					"Stop it first, or use a separate registered device identity.");
		} catch (AccessDeniedException e) {
			throw CliException.failed("Permission denied while creating the peer-to-peer lock at " + e.getFile() + ".",
					"Check ownership and write permissions under " + stateDir + ".");
		} catch (IOException e) {
			throw CliException.failed("Cannot create the peer-to-peer lock at " + file + ". " + e.getMessage(), null);
		}
	}
}
