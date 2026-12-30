/*-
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
import static org.junit.Assert.assertNull;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;

import javax.script.ScriptEngine;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.scijava.Context;
import org.scijava.script.AbstractScriptLanguage;
import org.scijava.script.ScriptLanguage;
import org.scijava.script.ScriptService;

/**
 * Tests {@link ScriptLanguage} selection by the {@link EditorPane}.
 *
 * @author Gabriel Selzer
 */
public class EditorPaneLanguageTest {

	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private Context context;
	private EditorPane pane;

	@Before
	public void setUp() {
		context = new Context();
		final ScriptService scriptService = context.service(ScriptService.class);
		scriptService.getIndex().add(new TestLanguage("high_priority"), true);
		scriptService.getIndex().add(new TestLanguage("low_priority"), true);
		pane = new EditorPane();
		context.inject(pane);
	}

	@After
	public void tearDown() {
		pane.releaseLanguageSupport();
		context.dispose();
	}

	@Test
	public void testOpenWithDirective() throws IOException {
		open("script.priority", "#@script (language=\"low_priority\")\nprint(1)\n");
		assertLanguage("low_priority");
	}

	@Test
	public void testOpenWithShebang() throws IOException {
		open("script.priority", "#!low_priority\nprint(1)\n");
		assertLanguage("low_priority");
	}

	@Test
	public void testOpenWithoutHeader() throws IOException {
		open("script.priority", "print(1)\n");
		assertLanguage("high_priority");
	}

	@Test
	public void testShebangMatchingNoScriptLanguage() throws IOException {
		// Use unix conventions just for fun, as it could be encountered in practice
		open("script.priority", "#!/usr/bin/env python\nprint(1)\n");
		assertLanguage("high_priority");
	}

	@Test
	public void testUnknownLanguageAndExtension() throws IOException {
		open("script.nonesuch", "#!/usr/bin/env unknown\nprint(1)\n");
		assertNull(pane.getCurrentLanguage());
	}

	/** Follows a script from template to file, as its header changes. */
	@Test
	public void testLanguageFollowsHeader() throws IOException {
		final String header = "#@script (language=\"low_priority\")\n";

		// Set text, language and name but no file
		// NB: TextEditor does this for script templates
		pane.setText(header + "print(1)\n");
		pane.setLanguage(context.service(ScriptService.class).getLanguageByName(
			"low_priority"));
		pane.setFileName("template.priority");

		// Sync the language, with the header still there
		// NB: TextEditor does this when switching tabs
		pane.syncLanguageWithFileName();
		assertLanguage("low_priority");
		assertEquals("template.priority", pane.getFileName());

		// Remove the header, and sync the language
		// NB: Only the extension is left to go by
		pane.setText("print(1)\n");
		pane.syncLanguageWithFileName();
		assertLanguage("high_priority");

		// Put the header back, and sync the language
		pane.setText(header + "print(1)\n");
		pane.syncLanguageWithFileName();
		assertLanguage("low_priority");

		// Set a file, with an extension of no language
		// NB: TextEditor does this after "Save As"
		final File file = folder.newFile("saved.other");
		pane.setFileName(file);
		assertLanguage("low_priority");
		assertEquals(file, pane.getFile());
	}

	/** Opens a file the way {@link TextEditor#open(File)} does. */
	private void open(final String name, final String text) throws IOException {
		final File file = folder.newFile(name);
		Files.write(file.toPath(), text.getBytes(StandardCharsets.UTF_8));
		pane.open(file);
		pane.setFileName(file);
	}

	private void assertLanguage(final String name) {
		final ScriptLanguage language = pane.getCurrentLanguage();
		assertEquals(name, language == null ? null : language.getLanguageName());
	}

	private static final class TestLanguage extends AbstractScriptLanguage {

		private final String name;

		private TestLanguage(final String name) {
			this.name = name;
		}

		@Override
		public String getLanguageName() {
			return name;
		}

		@Override
		public List<String> getNames() {
			return Collections.singletonList(name);
		}

		@Override
		public List<String> getExtensions() {
			return Collections.singletonList("priority");
		}

		@Override
		public ScriptEngine getScriptEngine() {
			throw new UnsupportedOperationException();
		}
	}
}
