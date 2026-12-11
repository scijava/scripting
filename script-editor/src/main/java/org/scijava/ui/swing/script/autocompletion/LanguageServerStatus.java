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

package org.scijava.ui.swing.script.autocompletion;

import java.util.List;
import java.util.Objects;

import org.scijava.lsp.ConnectionStatus;
import org.scijava.lsp.ScriptSession;
import org.scijava.lsp.WorkDoneProgress;

/**
 * A script session's language server, as the editor shows it, as of a moment:
 * how the session is connected to it (and why it failed, if it did), and what
 * it is doing.
 *
 * @author Gabriel Selzer
 */
public final class LanguageServerStatus {

	private final ConnectionStatus connection;
	private final List<WorkDoneProgress> progress;

	/**
	 * A status, e.g. for tests of what shows statuses.
	 *
	 * @param connection How the session is connected to its server.
	 * @param progress What the server is doing, in the order begun.
	 */
	public LanguageServerStatus(final ConnectionStatus connection,
		final List<WorkDoneProgress> progress)
	{
		this.connection = Objects.requireNonNull(connection);
		this.progress = List.copyOf(progress);
	}

	/** A session's status, as of now. */
	static LanguageServerStatus of(final ScriptSession session) {
		return new LanguageServerStatus(session.status(), session.progress());
	}

	/** How the session is connected to its server, and why it failed, if it did. */
	public ConnectionStatus connection() {
		return connection;
	}

	/** What the server is doing, in the order begun. */
	public List<WorkDoneProgress> progress() {
		return progress;
	}

	/** Whether the server is initializing, or doing something. */
	public boolean isBusy() {
		return connection == ConnectionStatus.INITIALIZING || !progress.isEmpty();
	}

	@Override
	public boolean equals(final Object o) {
		if (!(o instanceof LanguageServerStatus)) return false;
		final LanguageServerStatus that = (LanguageServerStatus) o;
		return connection.equals(that.connection) && progress.equals(
			that.progress);
	}

	@Override
	public int hashCode() {
		return Objects.hash(connection, progress);
	}

	@Override
	public String toString() {
		return connection + (progress.isEmpty() ? "" : " " + progress);
	}
}
