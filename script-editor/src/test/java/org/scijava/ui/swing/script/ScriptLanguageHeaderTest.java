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

import java.util.Collections;

import org.junit.Test;

/** Tests {@link ScriptLanguageHeader}. */
public class ScriptLanguageHeaderTest {

	@Test
	public void testShebang() {
		assertEquals("appose-python", parse("#!appose-python\nprint(1)\n"));
		assertEquals("appose-python", parse("#!appose-python\r\nprint(1)\r\n"));
		// NB: Whitespace is kept, as in ShebangScriptProcessor, so this names no language
		assertEquals(" appose-python ", parse("#! appose-python \nprint(1)\n"));
	}

	@Test
	public void testShebangOnlyOnFirstLine() {
		assertNull(parse("\n#!appose-python\n"));
	}

	@Test
	public void testScriptDirective() {
		assertEquals("appose-python", parse(
			"#@script (language=\"appose-python\")\n"));
		assertEquals("appose-python", parse(
			"# A comment\n\n#@script(name='x', language = 'appose-python')\n"));
	}

	@Test
	public void testNoDeclaration() {
		assertNull(parse(""));
		assertNull(parse("#!\nprint(1)\n"));
		assertNull(parse("#@ String language\nprint(language)\n"));
		assertNull(parse("#@script(name=\"x\")\n"));
		// NB: Directives must start the line, as in DirectiveScriptProcessor
		assertNull(parse("  #@script(language=\"appose-python\")\n"));
	}

	@Test
	public void testScriptDirectiveAfterManyLines() {
		final String comments = String.join("", Collections.nCopies(1000, "# A comment\n"));
		assertEquals("appose-python", parse(comments +
			"#@script(language=\"appose-python\")\n"));
	}

	@Test
	public void testScriptDirectiveWinsOverShebang() {
		assertEquals("appose-python", parse(
			"#!/usr/bin/env python\n#@script(language=\"appose-python\")\n"));
		// A directive without a language leaves the shebang in charge
		assertEquals("appose-python", parse(
			"#!appose-python\n#@script(name=\"x\")\n"));
	}

	private static String parse(final String script) {
		return ScriptLanguageHeader.parse(script);
	}
}
