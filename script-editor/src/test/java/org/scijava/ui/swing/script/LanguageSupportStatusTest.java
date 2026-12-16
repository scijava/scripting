/*
 * #%L
 * Script Editor and Interpreter for SciJava script languages.
 * %%
 * Copyright (C) 2009 - 2026 SciJava developers.
 * %%
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 * 
 * 1. Redistributions of source code must retain the above copyright notice,
 *    this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 * 
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
 * ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDERS OR CONTRIBUTORS BE
 * LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
 * CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
 * SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
 * INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
 * CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
 * ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
 * POSSIBILITY OF SUCH DAMAGE.
 * #L%
 */

package org.scijava.ui.swing.script;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;
import org.scijava.lsp.ConnectionStatus;
import org.scijava.lsp.WorkDoneProgress;
import org.scijava.ui.swing.script.LanguageSupportStatus.Backend;
import org.scijava.ui.swing.script.LanguageSupportStatus.Level;

/**
 * Tests {@link LanguageSupportStatus}: how well each way of being (half-)
 * installed works, and how each is shown.
 *
 * @author Curtis Rueden
 */
public class LanguageSupportStatusTest {

	/** Tests how well each kind of support works, as set up. */
	@Test
	public void testSetupLevel() {
		assertEquals(Level.OK, server(true).setupLevel);
		assertEquals(Level.OFF, server(false).setupLevel);
		assertEquals(Level.NONE, of(Backend.NONE, true, false).setupLevel);
		assertEquals(Level.LIMITED, of(Backend.LEGACY, true, false).setupLevel);
		// NB: Half-installed servers are an error...
		assertEquals(Level.ERROR, of(Backend.NONE, true, true).setupLevel);
		assertEquals(Level.ERROR, of(Backend.LEGACY, true, true).setupLevel);
		// NB: ...unless a language support plugin is used: it needs no servers.
		assertEquals(Level.OK, of(Backend.PLUGIN, true, true).setupLevel);
	}

	/** Tests that only a language server support says what it serves. */
	@Test
	public void testServerLanguage() {
		assertEquals("groovy", server(true).serverLanguage);
		assertTrue(server(true).summary(), server(true).summary().contains(
			"('groovy')"));
		assertNull(of(Backend.LEGACY, true, false).serverLanguage);
	}
	/**
	 * Tests what a language server's status adds to how the language is set up:
	 * busy as it starts or works (the support still OK), OK once running, an
	 * error (with why) once failed.
	 */
	@Test
	public void testServerStatus() {
		final LanguageSupportStatus status = server(true);
		assertFalse(status.isBusy());
		assertEquals(Level.OK, status.level());

		final LanguageSupportStatus starting = with(status,
			ConnectionStatus.INITIALIZING);
		assertTrue(starting.isBusy());
		assertEquals(Level.OK, starting.level());
		assertTrue(starting.summary().contains("starting the language server"));

		final LanguageSupportStatus building = with(status,
			ConnectionStatus.INITIALIZING, task("1", "Starting python language server",
				"Solving", 40));
		assertTrue(building.isBusy());
		assertTrue(building.summary(), building.summary().contains(
			"Starting python language server: Solving (40%)"));

		final LanguageSupportStatus running = with(status,
			ConnectionStatus.CONNECTED);
		assertFalse(running.isBusy());
		assertEquals(Level.OK, running.level());
		assertNull(running.failure());

		final LanguageSupportStatus working = with(status,
			ConnectionStatus.CONNECTED, task("a", "Writing Java stubs", "ij", null),
			task("b", "Indexing", null, null));
		assertTrue(working.isBusy());
		assertEquals(Level.OK, working.level());
		assertTrue(working.summary(), working.summary().contains("2 tasks"));
		assertEquals(Arrays.asList("Writing Java stubs: ij", "Indexing"), working
			.tasks());
		// NB: Without the server's status, only how it is set up.
		assertTrue(status.tasks().isEmpty());
		assertTrue(with(working, null).tasks().isEmpty());

		// NB: Failed, even if still doing something: an error, not busy.
		final IllegalStateException boom = new IllegalStateException("boom");
		final LanguageSupportStatus failed = with(status, ConnectionStatus
			.failed(boom), task("a", "Writing Java stubs", null, null));
		assertEquals(Level.ERROR, failed.level());
		assertFalse(failed.isBusy());
		assertSame(boom, failed.failure());
		// NB: How it is set up is unchanged.
		assertEquals(Level.OK, failed.setupLevel);
	}

	/**
	 * Tests that the same server status again changes nothing: the very same
	 * status, so that no change is fired.
	 */
	@Test
	public void testSameServerStatus() {
		final LanguageSupportStatus status = server(true);
		assertSame(status, with(status, null));
		final LanguageSupportStatus running = with(status,
			ConnectionStatus.CONNECTED);
		assertSame(running, with(running, ConnectionStatus.CONNECTED));
	}

	/**
	 * Tests that a language server's status leaves alone a level not of a
	 * working language server: e.g. completion turned off.
	 */
	@Test
	public void testServerStatusWhenOff() {
		final LanguageSupportStatus off = server(false);
		assertEquals(Level.OFF, off.setupLevel);
		final LanguageSupportStatus starting = with(off, ConnectionStatus.INITIALIZING);
		assertEquals(Level.OFF, starting.level());
		assertFalse(starting.isBusy());
		assertEquals(Level.OFF, with(off, ConnectionStatus.failed(
			new IllegalStateException())).level());
		// NB: Not even kept: nothing changes.
		assertSame(off, starting);
	}

	/**
	 * Tests the state line of the popup: how well code intelligence works, and
	 * with what, for each level; a starting server is working (its tasks say
	 * what it is doing).
	 */
	@Test
	public void testState() {
		final LanguageSupportStatus server = server(true);
		assertEquals("Working · Language server", server.state());
		assertEquals("Working · Language server", with(server,
			ConnectionStatus.CONNECTED, task("a", "Indexing", null, null)).state());
		assertEquals("Working · Language server", with(server,
			ConnectionStatus.INITIALIZING).state());
		assertEquals("Working · Language server", with(server,
			ConnectionStatus.INITIALIZING, task("1", "Starting python language server",
				"Solving", 40)).state());
		assertEquals("The language server failed to start", with(server, ConnectionStatus.failed(new IllegalStateException("boom")))
			.state());

		assertEquals("Working · Language support plugin", of(Backend.PLUGIN, true,
			false).state());
		assertEquals("Turned off (Options > Enable Autocompletion)", server(false)
			.state());
		assertEquals("Limited · Built-in (legacy) completion", of(Backend.LEGACY,
			true, false).state());
		assertEquals("Not available", of(Backend.NONE, true, false).state());
		assertEquals("Not set up correctly", of(Backend.NONE, true, true).state());
	}

	/** The status, with what its language server's session says. */
	private static LanguageSupportStatus with(final LanguageSupportStatus status,
		final ConnectionStatus connection, final WorkDoneProgress... tasks)
	{
		return status.withConnection(connection).withProgress(Arrays.asList(
			tasks));
	}

	private static WorkDoneProgress task(final String token, final String title,
		final String message, final Integer percentage)
	{
		return new WorkDoneProgress(token, title, message, percentage);
	}

	/** The status of a Groovy editor with a language server set up. */
	private static LanguageSupportStatus server(final boolean enabled) {
		return of(Backend.SERVER, enabled, false);
	}

	/** The status of a Groovy editor, whose dialect makes scripts "groovy". */
	private static LanguageSupportStatus of(final Backend backend,
		final boolean enabled, final boolean misconfigured)
	{
		return LanguageSupportStatus.of("Groovy", backend, enabled, misconfigured,
			"groovy");
	}
}