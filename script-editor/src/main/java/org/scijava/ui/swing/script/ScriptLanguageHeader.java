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

import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.scijava.script.ScriptLanguage;
import org.scijava.script.ScriptService;

/**
 * Finds the {@link ScriptLanguage} a script declares, via either:
 * <ul>
 * <li>a shebang, e.g. {@code #!appose-python} (see
 * {@link org.scijava.script.process.ShebangScriptProcessor}), or</li>
 * <li>a directive, e.g. {@code #@script(language="appose-python")} (see
 * {@link org.scijava.script.process.ScriptDirectiveScriptProcessor}).</li>
 * </ul>
 * <p>
 * TODO: Ideally, this would use scijava-common API rather than a bespoke
 * mini-parser. {@code ScriptInfo#parseParameters()} does understand these
 * declarations, but also registers the script as a module (see
 * {@code ScriptDirectiveScriptProcessor}), which is unwanted here. What we
 * would like there is a side-effect-free way to ask about a script without
 * registering it, e.g. {@code ScriptService#getLanguage(URL)} or a
 * {@code ScriptInfo} flag/subclass which skips {@code addModule}.
 * </p>
 */
final class ScriptLanguageHeader {

	/** Matches a shebang line declaring the script language. */
	private static final Pattern SHEBANG = Pattern.compile("^#!(.+)");

	/** Matches the language attribute of a {@code #@script} directive. */
	private static final Pattern SCRIPT_LANGUAGE = Pattern.compile(
		"^#@script\\s*\\(.*\\blanguage\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

	private ScriptLanguageHeader() {
		// NB: Prevent instantiation of utility class.
	}

	/**
	 * Scans a script for a language declaration. A directive wins over a shebang,
	 * as it does when the script runs.
	 *
	 * @return the language as declared, whether it exists or not, or null if none
	 */
	static String parse(final String script) {
		final Iterator<String> lines = script.lines().iterator();
		while (lines.hasNext()) {
			final Matcher m = SCRIPT_LANGUAGE.matcher(lines.next());
			if (m.find()) return m.group(1) != null ? m.group(1) : m.group(2);
		}
		final Matcher shebang = SHEBANG.matcher(script);
		return shebang.find() ? shebang.group(1) : null;
	}

	/** Gets the language with the declared name or extension, or null if none. */
	static ScriptLanguage find(final ScriptService scriptService,
		final String declared)
	{
		final ScriptLanguage language = scriptService.getLanguageByName(declared);
		return language != null ? language : //
			scriptService.getLanguageByExtension(declared);
	}
}
