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

import java.io.File;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Supplier;

import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

import org.fife.rsta.ac.AbstractLanguageSupport;
import org.fife.ui.autocomplete.AutoCompletion;
import org.fife.ui.autocomplete.DescWindowVisibility;
import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea;
import org.scijava.lsp.ScriptSession;
import org.scijava.log.Logger;

/**
 * RSyntaxTextArea language support from language servers, via a
 * {@link ScriptSession} per text area (usually from
 * {@code org.scijava.lsp.LanguageServerService}): completion with
 * parameter assistance, documentation on hover, problems as squiggles, and
 * signatures as a call is typed. The session is told the script's text on
 * install and with each edit, and closed on uninstall (in the background).
 *
 * @author Curtis Rueden
 * @author Gabriel Selzer
 */
public class LanguageServerLanguageSupport extends AbstractLanguageSupport {

	/**
	 * Where sessions are closed: off the UI thread, as closing one may wait for
	 * its server (e.g. still starting, for up to 10 seconds).
	 */
	private static final ExecutorService CLOSER = Executors.newCachedThreadPool(
		r -> {
			final Thread t = new Thread(r, "Script Editor language server shutdown");
			t.setDaemon(true);
			return t;
		});

	private final Supplier<ScriptSession> sessions;
	private final Logger log;
	private final Supplier<File> file;
	private boolean hoverEnabled = true;
	private boolean diagnosticsEnabled = true;
	private volatile Consumer<LanguageServerStatus> statusListener;

	/** What was installed in each text area, to uninstall. */
	private final Map<RSyntaxTextArea, Installed> installed =
		new WeakHashMap<>();

	/**
	 * @param sessions Starts a session about the script, for each text area
	 *          this is installed in (e.g.
	 *          {@code () -> new ScriptSession(servers, language)}).
	 * @param log Where to report problems, or null.
	 * @param file Supplies the file of the script being edited (or null if
	 *          unsaved).
	 */
	public LanguageServerLanguageSupport(final Supplier<ScriptSession> sessions,
		final Logger log, final Supplier<File> file)
	{
		this.sessions = sessions;
		this.log = log;
		this.file = file;
		setAutoCompleteEnabled(true);
		setParameterAssistanceEnabled(true);
		setDescWindowVisibility(DescWindowVisibility.ALWAYS);
	}

	/**
	 * Sets whether to show what the server knows about the code under the
	 * mouse. Applies to later installs.
	 */
	public void setHoverEnabled(final boolean enabled) {
		hoverEnabled = enabled;
	}

	/**
	 * Sets whether to show the problems the server finds. Applies to later
	 * installs.
	 */
	public void setDiagnosticsEnabled(final boolean enabled) {
		diagnosticsEnabled = enabled;
	}

	/**
	 * Sets a listener which hears the status of the servers (e.g. starting,
	 * busy, or failed), e.g. to show it. Applies to later installs.
	 */
	public void setServerStatusListener(
		final Consumer<LanguageServerStatus> listener)
	{
		statusListener = listener;
	}

	@Override
	public void install(final RSyntaxTextArea textArea) {
		final ScriptSession session = sessions.get();
		session.setFile(file);
		// NB: Listeners are called with the session's status locked, so its
		// status, failure and progress are read as one.
		final Runnable changed = () -> {
			final Consumer<LanguageServerStatus> l = statusListener;
			if (l != null) l.accept(LanguageServerStatus.of(session));
		};
		session.setStatusListener(status -> changed.run());
		session.setProgressListener(progress -> changed.run());
		final SciJavaCompletionProvider provider = new SciJavaCompletionProvider(
			session);
		provider.setLogger(log);
		final AutoCompletion ac = new SciJavaAutoCompletion(provider);
		ac.setAutoCompleteEnabled(isAutoCompleteEnabled());
		ac.setAutoActivationEnabled(isAutoActivationEnabled());
		ac.setParameterAssistanceEnabled(isParameterAssistanceEnabled());
		configureDescWindow(ac);
		ac.install(textArea);
		installImpl(textArea, ac);

		// Documentation on hover, problems as squiggles, signatures as typed.
		final Installed extras = new Installed(session);
		if (hoverEnabled) {
			final HoverToolTipSupplier hover = new HoverToolTipSupplier(session, log);
			textArea.setToolTipSupplier(hover);
		}
		if (diagnosticsEnabled) {
			extras.parser = new DiagnosticsParser(textArea);
			textArea.addParser(extras.parser);
			session.setDiagnosticsListener(extras.parser::accept);
		}
		if (isParameterAssistanceEnabled()) {
			extras.popup = new SignaturePopup(textArea, provider::signatureHelp);
			extras.popup.install();
		}

		// Keep the server's copy of the script up to date: opened now (which
		// lets the servers get ready for it), changed with each edit.
		extras.listener = new DocumentListener() {

			@Override
			public void insertUpdate(final DocumentEvent e) {
				changed();
			}

			@Override
			public void removeUpdate(final DocumentEvent e) {
				changed();
			}

			@Override
			public void changedUpdate(final DocumentEvent e) {
				// NB: Attributes only.
			}

			private void changed() {
				try {
					session.update(textArea.getText());
				}
				catch (final Exception | LinkageError exc) {
					// NB: Never let a misbehaving server break the editor.
					if (log != null) log.debug("Document sync failed", exc);
				}
			}
		};
		textArea.getDocument().addDocumentListener(extras.listener);
		installed.put(textArea, extras);
		try {
			session.update(textArea.getText());
		}
		catch (final Exception | LinkageError exc) {
			if (log != null) log.debug("Document sync failed", exc);
		}
	}

	@Override
	public void uninstall(final RSyntaxTextArea textArea) {
		uninstallImpl(textArea);
		final Installed extras = installed.remove(textArea);
		if (extras == null) return;
		textArea.getDocument().removeDocumentListener(extras.listener);
		if (textArea.getToolTipSupplier() instanceof HoverToolTipSupplier) {
			textArea.setToolTipSupplier(null);
		}
		if (extras.parser != null) textArea.removeParser(extras.parser);
		if (extras.popup != null) extras.popup.uninstall();
		// Let the servers release what they keep for this script. NB: Stop
		// hearing the session first, so nothing it says reaches the editor after
		// this; then close it in the background, as that may wait for its server.
		final ScriptSession session = extras.session;
		session.setStatusListener(null);
		session.setProgressListener(null);
		session.setDiagnosticsListener(null);
		CLOSER.execute(() -> {
			try {
				session.close();
			}
			catch (final Exception | LinkageError exc) {
				if (log != null) log.debug("Document close failed", exc);
			}
		});
	}

	private static final class Installed {

		private final ScriptSession session;
		private DiagnosticsParser parser;
		private SignaturePopup popup;
		private DocumentListener listener;

		private Installed(final ScriptSession session) {
			this.session = session;
		}
	}
}
