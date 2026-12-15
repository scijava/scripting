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

import java.util.ArrayList;
import java.util.List;

import org.scijava.InstantiableException;
import org.scijava.lsp.ConnectionStatus;
import org.scijava.lsp.LanguageServerPlugin;
import org.scijava.lsp.LanguageServerService;
import org.scijava.lsp.ScriptDialect;
import org.scijava.lsp.WorkDoneProgress;
import org.scijava.ui.swing.script.autocompletion.LanguageServerStatus;
import org.scijava.plugin.PluginInfo;
import org.scijava.plugin.PluginService;
import org.scijava.plugin.SciJavaPlugin;
import org.scijava.script.ScriptLanguage;

/**
 * What code intelligence (completion, hover, problems) an editor has for its
 * language: which kind of support is installed, and whether it works or is
 * broken. Shown by the status bar.
 *
 * @author Curtis Rueden
 */
final class CodeAssistStatus {

	/** How well the language is supported, as the status bar shows it. */
	enum Level {
			/** Full support: a language support plugin, or a language server. */
			OK,
			/** Some support, but not from a language server (e.g. legacy). */
			LIMITED,
			/** No code intelligence for the language: nothing is wrong. */
			NONE,
			/** Turned off by the user. */
			OFF,
			/** Something is installed but broken or incomplete. */
			ERROR
	}

	/** Which kind of support is installed. */
	enum Backend {
			/** A heavy RSTA language support plugin, e.g. the Java parser. */
			PLUGIN("Language support plugin"),
			/** Language servers, via scijava-lsp. */
			SERVER("Language server"),
			/** RSyntaxTextArea's own built-in support for the syntax style. */
			LEGACY("Built-in (legacy) completion"),
			/** Java completion, as a fallback for an unsupported language. */
			JAVA_FALLBACK("Java completion (fallback)"),
			/** Nothing. */
			NONE("None");

		private final String label;

		Backend(final String label) {
			this.label = label;
		}
	}

	/**
	 * Whether language servers can serve a script language: its dialect, the
	 * server plugin for the dialect's output language, and whether any such
	 * plugins are installed but cannot be loaded.
	 */
	static final class Servers {

		/** The dialect of the language, or null if none. */
		ScriptDialect dialect;
		/** The LSP language the dialect makes scripts into, or null. */
		String output;
		/** Whether a server plugin serves {@link #output}. */
		boolean served;
		/** Why asking the service failed unexpectedly, or null. */
		Throwable error;
		/** Whether plugins are installed but not loadable: a likely cause of trouble. */
		boolean broken;

		/** Whether the language is served by language servers. */
		boolean ok() {
			return served && error == null;
		}

		/**
		 * Whether something is half-installed: a dialect without a server, or
		 * plugins that do not load.
		 */
		boolean misconfigured() {
			return error != null || broken || dialect != null && !served;
		}
	}

	/** How well the language is supported, as set up. */
	final Level level;
	final Backend backend;
	final String languageName;
	final Servers servers;

	private CodeAssistStatus(final Level level, final Backend backend,
		final String languageName, final Servers servers)
	{
		this.level = level;
		this.backend = backend;
		this.languageName = languageName;
		this.servers = servers;
	}

	/**
	 * The status of an editor of the given language.
	 *
	 * @param servers What {@link #servers} says of the language.
	 */
	static CodeAssistStatus of(final String languageName, final Backend backend,
		final boolean enabled, final Servers servers)
	{
		final Level level;
		if (servers.misconfigured() && backend != Backend.PLUGIN) level =
			Level.ERROR;
		else if (!enabled) level = Level.OFF;
		else if (backend == Backend.PLUGIN || backend == Backend.SERVER) level =
			Level.OK;
		else if (backend == Backend.NONE) level = Level.NONE;
		else level = Level.LIMITED;
		return new CodeAssistStatus(level, backend, languageName, servers);
	}

	// -- With a language server's status --
	//
	// NB: The methods below take the status of the editor's language server,
	// which changes far more often than how the language is set up (e.g. as
	// the server reports progress), so it is not kept here. A server's status
	// matters only to a language server set up correctly, with completion on.

	/**
	 * How well the language is supported, given its language server's status
	 * (or null): as set up, unless the server failed.
	 */
	Level level(final LanguageServerStatus server) {
		return failure(server) != null ? Level.ERROR : level;
	}

	/**
	 * Why the language server failed, if its status (or null) says it did;
	 * otherwise null.
	 */
	Throwable failure(final LanguageServerStatus server) {
		final LanguageServerStatus s = relevant(server);
		return s == null ? null : s.connection().failure().orElse(null);
	}

	/**
	 * Whether the language server is starting, or doing something, as its
	 * status (or null) says.
	 */
	boolean isBusy(final LanguageServerStatus server) {
		final LanguageServerStatus s = relevant(server);
		return s != null && s.connection().state() != ConnectionStatus.State.FAILED &&
			s.isBusy();
	}

	/** What the language server is doing, one line each (e.g. for a tooltip). */
	List<String> tasks(final LanguageServerStatus server) {
		final List<String> lines = new ArrayList<>();
		final LanguageServerStatus s = relevant(server);
		if (s != null) {
			for (final WorkDoneProgress t : s.progress())
				lines.add(t.toString());
		}
		return lines;
	}

	/** The server's status if it matters here; otherwise null. */
	private LanguageServerStatus relevant(final LanguageServerStatus server) {
		return backend == Backend.SERVER && level == Level.OK ? server : null;
	}

	/**
	 * Finds out whether language servers can serve a script language. Never
	 * throws: a broken installation is what this detects.
	 */
	static Servers servers(final LanguageServerService service,
		final PluginService plugins, final ScriptLanguage language)
	{
		final Servers s = new Servers();
		checkLoadable(plugins, ScriptDialect.class, s);
		checkLoadable(plugins, LanguageServerPlugin.class, s);
		try {
			try {
				s.dialect = service.dialect(language);
			}
			catch (final IllegalArgumentException exc) {
				// NB: The language has no dialect.
			}
			if (s.dialect == null) return s;
			s.output = s.dialect.outputLanguage();
			s.served = service.supports(s.output);
		}
		catch (final RuntimeException | LinkageError exc) {
			s.error = exc;
		}
		return s;
	}

	/** Notes whether any installed plugin of a type does not load. */
	private static <P extends SciJavaPlugin> void checkLoadable(
		final PluginService plugins, final Class<P> type, final Servers s)
	{
		try {
			for (final PluginInfo<P> info : plugins.getPluginsOfType(type))
				info.loadClass();
		}
		catch (final InstantiableException | RuntimeException | LinkageError exc) {
			s.broken = true;
		}
	}

	// -- Presentation --

	/** One line, for the tooltip of the status bar: how it is set up. */
	String summary() {
		return summary(null);
	}

	/**
	 * One line, for the tooltip of the status bar: how it is set up, and what
	 * the language server (whose status this is, or null) is doing.
	 */
	String summary(final LanguageServerStatus server) {
		if (isBusy(server)) return languageName + " code intelligence: " + busy(
			server);
		switch (level(server)) {
			case OK:
				return languageName + " code intelligence: " + backend.label +
					(backend == Backend.SERVER && servers.output != null ? " ('" +
						servers.output + "')" : "") + ". Ctrl+Space to complete";
			case LIMITED:
				return languageName + " code intelligence: limited (" +
					backend.label + ")";
			case NONE:
				return "No code intelligence for " + languageName;
			case OFF:
				return "Code completion is turned off (Options > Enable Autocompletion)";
			default:
				return failure(server) != null
					? "Language server problem: starting the language server failed"
					: languageName + " code intelligence is not set up correctly";
		}
	}

	/**
	 * One short line, for the popup of the status bar (whose heading names the
	 * language): how well code intelligence works, and with what, given the
	 * language server's status (or null). NB: A server still starting is
	 * working: its icon spins meanwhile, and its tasks say what it is doing.
	 */
	String state(final LanguageServerStatus server) {
		switch (level(server)) {
			case OK:
				return "Working · " + backend.label;
			case LIMITED:
				return "Limited · " + backend.label;
			case NONE:
				return "Not available";
			case OFF:
				return "Turned off (Options > Enable Autocompletion)";
			default:
				return failure(server) != null ? "The language server failed to start"
					: "Not set up correctly";
		}
	}

	/** What the busy language server is doing, briefly. */
	private String busy(final LanguageServerStatus server) {
		final List<String> tasks = tasks(server);
		if (tasks.isEmpty()) return "starting the language server...";
		if (tasks.size() == 1) return tasks.get(0) + "...";
		return tasks.size() + " tasks in progress...";
	}
}
