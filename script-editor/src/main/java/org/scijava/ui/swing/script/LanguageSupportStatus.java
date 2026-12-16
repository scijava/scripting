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

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

import org.scijava.lsp.ConnectionStatus;
import org.scijava.lsp.WorkDoneProgress;

/**
 * Describes {@link org.fife.rsta.ac.LanguageSupport} status.
 *
 * @author Curtis Rueden
 * @author Gabriel Selzer
 */
final class LanguageSupportStatus {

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

	final Level setupLevel;
	final Backend backend;
	final String languageName;
	/**
	 * The LSP language its language server serves (e.g. "groovy"), if the
	 * support is a language server; otherwise null.
	 */
	final String serverLanguage;
	/**
	 * How the editor's session is connected to its language server, if that
	 * matters (see {@link #serverMatters}) and is known; otherwise null.
	 */
	private final ConnectionStatus connection;
	/**
	 * What the language server is doing, in the order begun, if that matters
	 * (see {@link #serverMatters}); otherwise empty.
	 */
	private final List<WorkDoneProgress> progress;

	private LanguageSupportStatus(final Level setupLevel, final Backend backend,
		final String languageName, final String serverLanguage,
		final ConnectionStatus connection, final List<WorkDoneProgress> progress)
	{
		this.setupLevel = setupLevel;
		this.backend = backend;
		this.languageName = languageName;
		this.serverLanguage = serverLanguage;
		this.connection = connection;
		this.progress = progress;
	}

	/**
	 * The status of an editor of the given language.
	 *
	 * @param enabled Whether code completion is turned on.
	 * @param misconfigured Whether language servers are half-installed for the
	 *          language (e.g. a dialect without a server, or plugins that do not
	 *          load): an error, unless a language support plugin is used.
	 * @param serverLanguage The LSP language language servers would serve
	 *          (e.g. "groovy"), or null if none.
	 */
	static LanguageSupportStatus of(final String languageName,
		final Backend backend, final boolean enabled, final boolean misconfigured,
		final String serverLanguage)
	{
		final Level level;
		if (misconfigured && backend != Backend.PLUGIN) level = Level.ERROR;
		else if (!enabled) level = Level.OFF;
		else if (backend == Backend.PLUGIN || backend == Backend.SERVER) level =
			Level.OK;
		else if (backend == Backend.NONE) level = Level.NONE;
		else level = Level.LIMITED;
		return new LanguageSupportStatus(level, backend, languageName,
			backend == Backend.SERVER ? serverLanguage : null, null, List.of());
	}

	/**
	 * This status, with how the session is connected to its language server (if
	 * it matters). NB: This very status if nothing changes, so that no change
	 * is seen.
	 */
	LanguageSupportStatus withConnection(final ConnectionStatus connection) {
		final ConnectionStatus c = serverMatters() ? connection : null;
		if (Objects.equals(this.connection, c)) return this;
		return new LanguageSupportStatus(setupLevel, backend, languageName,
			serverLanguage, c, progress);
	}

	/**
	 * This status, with what the language server is doing, in the order begun
	 * (if it matters). NB: This very status if nothing changes, so that no
	 * change is seen.
	 */
	LanguageSupportStatus withProgress(final List<WorkDoneProgress> progress) {
		final List<WorkDoneProgress> p = serverMatters() ? List.copyOf(progress)
			: List.of();
		if (this.progress.equals(p)) return this;
		return new LanguageSupportStatus(setupLevel, backend, languageName,
			serverLanguage, connection, p);
	}

	/**
	 * Whether the language server's status matters: only to a language server
	 * set up correctly, with completion on.
	 */
	private boolean serverMatters() {
		return backend == Backend.SERVER && setupLevel == Level.OK;
	}

	// -- With the language server's status --

	/**
	 * How well the language is supported: as set up, unless the language server
	 * failed.
	 */
	Level level() {
		return failure() != null ? Level.ERROR : setupLevel;
	}

	/** Why the language server failed, if it did; otherwise null. */
	Throwable failure() {
		return connection == null ? null : connection.failure().orElse(null);
	}

	/**
	 * Whether the language server is starting, or doing something (and has not
	 * failed).
	 */
	boolean isBusy() {
		if (connection != null &&
			connection.state() == ConnectionStatus.State.FAILED) return false;
		return connection == ConnectionStatus.INITIALIZING || !progress.isEmpty();
	}

	/** What the language server is doing, in the order begun. */
	List<WorkDoneProgress> progress() {
		return progress;
	}

	/** What the language server is doing, one line each (e.g. for a tooltip). */
	List<String> tasks() {
		return progress().stream().map(WorkDoneProgress::toString).collect(
			Collectors.toList());
	}

	// -- Presentation --

	/**
	 * One line, for the tooltip of the status bar: how it is set up, and what
	 * the language server is doing.
	 */
	String summary() {
		if (isBusy()) return languageName + " code intelligence: " + busy();
		switch (level()) {
			case OK:
				return languageName + " code intelligence: " + backend.label +
					(serverLanguage != null ? " ('" + serverLanguage + "')" : "") +
					". Ctrl+Space to complete";
			case LIMITED:
				return languageName + " code intelligence: limited (" +
					backend.label + ")";
			case NONE:
				return "No code intelligence for " + languageName;
			case OFF:
				return "Code completion is turned off (Options > Enable Autocompletion)";
			default:
				return failure() != null
					? "Language server problem: starting the language server failed"
					: languageName + " code intelligence is not set up correctly";
		}
	}

	/**
	 * One short line, for the popup of the status bar (whose heading names the
	 * language): how well code intelligence works, and with what. NB: A server
	 * still starting is working: its icon spins meanwhile, and its tasks say
	 * what it is doing.
	 */
	String state() {
		switch (level()) {
			case OK:
				return "Working · " + backend.label;
			case LIMITED:
				return "Limited · " + backend.label;
			case NONE:
				return "Not available";
			case OFF:
				return "Turned off (Options > Enable Autocompletion)";
			default:
				return failure() != null ? "The language server failed to start"
					: "Not set up correctly";
		}
	}

	/** What the busy language server is doing, briefly. */
	private String busy() {
		final List<String> tasks = tasks();
		if (tasks.isEmpty()) return "starting the language server...";
		if (tasks.size() == 1) return tasks.get(0) + "...";
		return tasks.size() + " tasks in progress...";
	}
}
