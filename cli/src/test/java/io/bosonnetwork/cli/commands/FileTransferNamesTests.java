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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.bosonnetwork.cli.common.CliException;

class FileTransferNamesTests {
	@Test
	void preservesOriginalFilename(@TempDir Path dir) {
		String name = "report \u00E9.txt";
		assertEquals(dir.resolve(name), FileTransferCommand.originalDestination(dir, name));
	}

	@ParameterizedTest
	@ValueSource(strings = {"", ".", "..", "../report.txt", "folder\\report.txt", "/report.txt", "C:report.txt", "bad\nname"})
	void rejectsUnsafeOriginalFilenames(String name, @TempDir Path dir) {
		assertThrows(CliException.class, () -> FileTransferCommand.originalDestination(dir, name));
	}

	@Test
	void recognizesWindowsFilenameRestrictionsOnAnyHost() {
		for (String name : new String[] {"CON", "nul.txt", "PrN .txt", "LPT9", "COM\u00B9.txt", "file.", "file "})
			assertTrue(FileTransferCommand.invalidWindowsName(name), name);
		for (String name : new String[] {"COM10.txt", "auxiliary.txt", "report 1.txt"})
			assertFalse(FileTransferCommand.invalidWindowsName(name), name);
	}
}
