/*-
 * #%L
 * Groovy code intelligence for SciJava, via Groovy's own compiler.
 * %%
 * Copyright (C) 2026 SciJava developers.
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

package org.scijava.lsp.groovy;

import groovy.lang.GroovyClassLoader;

import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.control.CompilePhase;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.transform.ASTTestTransformation;
import org.codehaus.groovy.transform.ASTTransformation;
import org.codehaus.groovy.transform.GroovyASTTransformation;

/**
 * {@link ClassLoader} for AST transformations, and other classes that
 * annotations have the compiler instantiate. Used during compilation within
 * {@link TypedAST}, replacing classes not known to be safe with {@link NoOp}.
 * <p>
 * {@link ASTTransformation}s run while a script compiles and may do
 * anything, including running the script's own code (see {@code @ASTTest}).
 * {@link TypedAST} compiles scripts only to analyze them, which must not
 * have such side effects.
 * </p>
 *
 * @author Gabriel Selzer
 */
final class TransformLoader extends GroovyClassLoader {

	TransformLoader(final ClassLoader parent,
		final CompilerConfiguration config)
	{
		super(parent, config);
	}

	@Override
	@SuppressWarnings("rawtypes")
	public Class loadClass(final String name, final boolean lookupScriptFiles,
		final boolean preferClassOverScript, final boolean resolve)
		throws ClassNotFoundException
	{
		final Class<?> c = super.loadClass(name, lookupScriptFiles,
			preferClassOverScript, resolve);
		return isAllowed(c) ? c : NoOp.class;
	}

	/** True iff the class is known to be safe to run while compiling. */
	private static boolean isAllowed(final Class<?> c) {
		// @ASTTest, can run arbitrary closures
		if (c == ASTTestTransformation.class) return false;

		final String name = c.getName();
		// Groovy's standard annotations, e.g. @Singleton and @Delegate.
		if (name.startsWith("org.codehaus.groovy.transform.")) return true;
		// Groovy's annotations for beans, e.g. @Bindable.
		if (name.startsWith("groovy.beans.")) return true;
		// Groovy's annotations for logging, e.g. @Log.
		if (name.startsWith("groovy.util.logging.")) return true;
		// Classes given to Groovy's annotations, e.g. @Builder's SimpleStrategy.
		if (name.startsWith("groovy.transform.")) return true;
		// Classes Groovy needs to evaluate arguments, e.g. a constant's value.
		if (name.startsWith("java.lang.") || name.startsWith("groovy.lang.") ||
			name.startsWith("org.codehaus.groovy.vmplugin.")) return true;

		// Everything else is disabled for now
		return false;
	}

	/** Does nothing. NB: Public, as Groovy instantiates it. */
	@GroovyASTTransformation(phase = CompilePhase.SEMANTIC_ANALYSIS)
	public static final class NoOp implements ASTTransformation {

		@Override
		public void visit(final ASTNode[] nodes, final SourceUnit source) {
			// NB: Nothing to do.
		}
	}
}
