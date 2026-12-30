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

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.script.ScriptContext;

import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.AnnotationNode;
import org.codehaus.groovy.ast.ClassCodeVisitorSupport;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ConstructorNode;
import org.codehaus.groovy.ast.DynamicVariable;
import org.codehaus.groovy.ast.FieldNode;
import org.codehaus.groovy.ast.GenericsType;
import org.codehaus.groovy.ast.ImportNode;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.Variable;
import org.codehaus.groovy.ast.expr.AnnotationConstantExpression;
import org.codehaus.groovy.ast.expr.BinaryExpression;
import org.codehaus.groovy.ast.expr.CastExpression;
import org.codehaus.groovy.ast.expr.ClassExpression;
import org.codehaus.groovy.ast.expr.ClosureExpression;
import org.codehaus.groovy.ast.expr.ConstantExpression;
import org.codehaus.groovy.ast.expr.ConstructorCallExpression;
import org.codehaus.groovy.ast.expr.DeclarationExpression;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.GStringExpression;
import org.codehaus.groovy.ast.expr.ListExpression;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.expr.PropertyExpression;
import org.codehaus.groovy.ast.expr.SpreadExpression;
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression;
import org.codehaus.groovy.ast.expr.TupleExpression;
import org.codehaus.groovy.ast.expr.VariableExpression;
import org.codehaus.groovy.ast.stmt.BlockStatement;
import org.codehaus.groovy.ast.stmt.CatchStatement;
import org.codehaus.groovy.ast.stmt.ForStatement;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.control.messages.Message;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;
import org.codehaus.groovy.syntax.SyntaxException;
import org.codehaus.groovy.transform.stc.StaticTypeCheckingVisitor;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;
import org.codehaus.groovy.transform.stc.TypeCheckingContext;
import org.codehaus.groovy.transform.stc.TypeCheckingExtension;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.scijava.util.Types;

/**
 * The typed syntax tree of a Groovy script, up to the caret. Useful for
 * answering LSP-related questions.
 * <p>
 * Built by Groovy's own compiler: the script is
 * parsed and its names resolved, then it is run through the static type
 * checker, which infers the types of its expressions.
 * </p>
 * <p>
 * Scripts being edited are usually incomplete, and usually dynamically typed,
 * so compilation errors are expected and ignored: the tree has whatever types
 * the compiler could work out, and none elsewhere. Only a syntax error leaves
 * no tree; see {@link #isParsed()}.
 * </p>
 * <p>
 * The source <em>actually parsed</em> is the provided source, with the
 * following modifications:
 * <ol>
 * <li>Text after the caret is omitted</li>
 * <li>The identifier {@link #CARET} (see {@link #markCaret}) is inserted
 * 		at the caret position, so that it can be found in the syntax tree
 * </li>
 * <li>Any brackets left open are closed to pass parsing</li>
 * </ol>
 * </p>
 *
 * @author Gabriel Selzer
 */
final class TypedAST {

	/** Identifier marking the caret position in the source. */
	static final String CARET = "__scijava_caret__";

	/** Cache recent trees for each source file. */
	private static final Map<String, TypedAST> CACHE =
		new LinkedHashMap<String, TypedAST>(16, 0.75f, true)
		{

			@Override
			protected boolean removeEldestEntry(
				final Map.Entry<String, TypedAST> eldest)
			{
				return size() > 16;
			}
		};

	private final SourceUnit source;
	private final ModuleNode module;
	private final ClassLoader loader;

	private TypedAST(final SourceUnit source, final ClassLoader loader) {
		this.source = source;
		this.module = source.getAST();
		this.loader = loader;
	}

	// -- Source preparation --

	/**
	 * Marks the caret: the script up to the caret, then {@link #CARET}.
	 *
	 * @param text The script up to the caret, without the partial token being
	 *          completed.
	 */
	static String markCaret(final String text) {
		return text + CARET;
	}

	/**
	 * Closes the brackets left open at the end of {@code text}, appending the
	 * closing ones (e.g. {@code foo(bar.} becomes {@code foo(bar.)}), so that
	 * it parses.
	 *
	 * @return The text, closed; or null if it ends inside a string or comment.
	 */
	static String closeBrackets(final String text) {
		final Deque<Character> open = new ArrayDeque<>();
		int i = 0;
		final int n = text.length();
		while (i < n) {
			final char c = text.charAt(i);
			if (text.startsWith("//", i)) {
				final int end = text.indexOf('\n', i);
				if (end < 0) return null;
				i = end + 1;
			}
			else if (text.startsWith("/*", i)) {
				final int end = text.indexOf("*/", i + 2);
				if (end < 0) return null;
				i = end + 2;
			}
			else if (text.startsWith("'''", i) || text.startsWith("\"\"\"", i)) {
				final int end = text.indexOf(text.substring(i, i + 3), i + 3);
				if (end < 0) return null;
				i = end + 3;
			}
			else if (c == '\'' || c == '"') {
				int j = i + 1;
				while (j < n && text.charAt(j) != c && text.charAt(j) != '\n') {
					if (text.charAt(j) == '\\') j++;
					j++;
				}
				if (j >= n || text.charAt(j) != c) return null;
				i = j + 1;
			}
			else {
				if (c == '(') open.push(')');
				else if (c == '[') open.push(']');
				else if (c == '{') open.push('}');
				else if ((c == ')' || c == ']' || c == '}') && !open.isEmpty() && open
					.peek() == c) open.pop();
				i++;
			}
		}
		final StringBuilder sb = new StringBuilder(text);
		for (final char c : open) {
			sb.append(c == '}' ? "\n}" : String.valueOf(c));
		}
		return sb.toString();
	}

	// -- Building --

	/**
	 * Builds the typed syntax tree of the given source (its caret marked, its
	 * brackets closed), or reuses a recent one.
	 */
	static TypedAST of(final String code, final ClassLoader loader) {
		synchronized (CACHE) {
			final TypedAST cached = CACHE.get(code);
			if (cached != null) return cached;
		}
		final TypedAST ast = build(code, loader);
		synchronized (CACHE) {
			CACHE.put(code, ast);
		}
		return ast;
	}

	/**
	 * Builds the typed syntax tree of the given source, with Groovy's
	 * compiler: parses it, resolves its names, and runs the static type checker
	 * over it (see {@link #typeCheck}), typing what it can; but makes no
	 * bytecode.
	 */
	private static TypedAST build(final String code,
		final ClassLoader loader)
	{
		final CompilerConfiguration config = new CompilerConfiguration();
		// NB: Collect all errors, rather than stopping at the first few.
		config.setTolerance(Integer.MAX_VALUE);
		// Prevent Groovy Grape from grabbing as a security measure
		// TODO: We could probably enable this down the line
		config.setDisabledGlobalASTTransformations(Collections.singleton("groovy.grape.GrabAnnotationTransformation"));
		final GroovyClassLoader gcl = new GroovyClassLoader(loader, config);
		final GroovyClassLoader transforms = new TransformLoader(loader, config);
		try {
			final CompilationUnit unit = new CompilationUnit(config, null, gcl,
				transforms);
			unit.addPhaseOperation(TypedAST::dropUnsafeArguments,
				Phases.CONVERSION);
			final SourceUnit source = unit.addSource("CompletionScript.groovy",
				code);
			try {
				// Parse, resolve names and canonicalize; stop before bytecode.
				unit.compile(Phases.CANONICALIZATION);
			}
			catch (final RuntimeException | LinkageError | AssertionError exc) {
				// NB: Compilation errors are expected. Use what we have.
			}
			final ModuleNode module = source.getAST();
			if (module != null) {
				final Set<String> definedNames = definedNames(source, module);
				for (final ClassNode c : module.getClasses()) {
					try {
						typeCheck(unit, source, c, definedNames);
					}
					catch (final RuntimeException | LinkageError | AssertionError exc) {
						// NB: Keep whatever types were inferred before the failure.
					}
				}
			}
			return new TypedAST(source, loader);
		}
		finally {
			try {
				gcl.close();
				transforms.close();
			}
			catch (final IOException exc) {
				// NB: Nothing to clean up, then.
			}
		}
	}

	/**
	 * Drops the arguments of annotations that could run code: Groovy evaluates
	 * some while compiling, e.g. the {@code strategy} of {@code @DelegatesTo}.
	 */
	private static void dropUnsafeArguments(final SourceUnit source) {
		final ClassCodeVisitorSupport dropper = new ClassCodeVisitorSupport() {

			@Override
			protected SourceUnit getSourceUnit() {
				return source;
			}

			@Override
			protected void visitAnnotation(final AnnotationNode node) {
				node.getMembers().values().removeIf(v -> !isInert(v));
				// The class @AnnotationCollector instantiates; it has a default.
				node.getMembers().remove("processor");
				// Evaluated for @DelegatesTo, which may call a getter, e.g. Foo.bar.
				// Without it, only methods in both owner and delegate may differ.
				node.getMembers().remove("strategy");
			}
		};
		source.getAST().getClasses().forEach(dropper::visitClass);
	}

	/** True iff the expression runs no code of the script when evaluated. */
	private static boolean isInert(final Expression e) {
		// Constants, e.g. 1 or 'abc'. NB: Nested annotations are constants too.
		if (e instanceof AnnotationConstantExpression) {
			final Object nested = ((AnnotationConstantExpression) e).getValue();
			return ((AnnotationNode) nested).getMembers().values().stream().allMatch(
				TypedAST::isInert);
		}
		if (e instanceof ConstantExpression) return true;
		// Classes, e.g. String. NB: Variables, until Groovy resolves names.
		if (e instanceof VariableExpression || e instanceof ClassExpression)
			return true;
		// Closures, which only run if called. Only @ASTTest is known to call its
		// closure, and TransformLoader blocks it.
		if (e instanceof ClosureExpression) return true;
		// Properties, e.g. TypeCheckingMode.SKIP, unless of e.g. a call's result,
		// or with a name to evaluate, e.g. TypeCheckingMode."${name()}".
		if (e instanceof PropertyExpression) {
			final PropertyExpression p = (PropertyExpression) e;
			return isInert(p.getObjectExpression()) && p
				.getProperty() instanceof ConstantExpression;
		}
		// Lists, e.g. [String, Integer], if all their elements are inert.
		if (e instanceof ListExpression) return ((ListExpression) e)
			.getExpressions().stream().allMatch(TypedAST::isInert);

		// Everything else may run code, e.g. method and constructor calls.
		return false;
	}

	/**
	 * Runs the static type checker over a class of the script.
	 * <p>
	 * A variable used without a declaration is fine if it will exist when that
	 * code runs:
	 * </p>
	 * <ul>
	 * <li>a binding (a variable assigned without a declaration, e.g.
	 * {@code z = "abc"}) that the script assigned earlier. Each use of one takes
	 * the type last assigned to it, if known (the source ends at the caret).</li>
	 * <li>in closures and methods, which may run later, a variable the script
	 * defines anywhere.</li>
	 * </ul>
	 * <p>
	 * Any other is complained of as undeclared, which {@link #problems} reports
	 * unless the live interpreter has the variable.
	 * </p>
	 *
	 * @param unit The compilation, whose {@link TransformLoader} the type checker
	 *          must use too: it instantiates classes for {@code @ClosureParams}.
	 * @param source The script being compiled, where the type checker records
	 *          its complaints (see {@link #problems}).
	 * @param c The class to check: the class Groovy generates for the script
	 *          (its statements and functions), or one the script declares.
	 * @param definedNames The names the script declares or assigns as bindings,
	 *          anywhere (see {@link #definedNames}): variables which closures and
	 *          methods may use undeclared.
	 */
	private static void typeCheck(final CompilationUnit unit,
		final SourceUnit source, final ClassNode c,
		final Set<String> definedNames)
	{
		// All bindings assigned so far, mapped to the type last assigned to it,
		// if known.
		final Map<String, Optional<ClassNode>> assigned = new HashMap<>();
		// The bindings being assigned within the current BinaryExpression.
		final Set<VariableExpression> assigning = Collections.newSetFromMap(
			new IdentityHashMap<>());
		final StaticTypeCheckingVisitor checker = new StaticTypeCheckingVisitor(
			source, c)
		{

			@Override
			public void visitBinaryExpression(final BinaryExpression e) {
				// Add all bindings in this expression
				final List<VariableExpression> to = bindingsAssigned(e);
				assigning.addAll(to);
				// Do type checking
				super.visitBinaryExpression(e);
				assigning.removeAll(to);

				// Remember the type of each binding's value as its type (unless just
				// Object, which says nothing). Record the bindings as assigned only
				// after checking the assignment, so the "b" read in "b = b + 1" (not
				// yet assigned) is still an error.
				for (final VariableExpression v : to) {
					final Expression value = valueAssigned(e, v);
					assigned.put(v.getName(), Optional.ofNullable(value == null ? null
						: getType(value)).filter(t -> !"java.lang.Object".equals(t
							.getName())));
				}
			}

			@Override
			public void visitClosureExpression(final ClosureExpression c) {
				// Copy assigned
				final Map<String, Optional<ClassNode>> before = new HashMap<>(assigned);
				super.visitClosureExpression(c);
				// And restore its state after leaving the closure
				assigned.clear();
				assigned.putAll(before);
			}
		};
		checker.setCompilationUnit(unit);
		checker.addTypeCheckingExtension(new TypeCheckingExtension(checker) {

			/**
			 * Called by {@link StaticTypeCheckingVisitor#visitVariableExpression}
			 * when the script uses a variable without declaring it (e.g. {@code b}
			 * in {@code b = 1}, or a typo).
			 *
			 * @param v The use of the variable, e.g. {@code b} of
			 *          {@code println b}.
			 * @return True iff the use of the variable is fine. Returning
			 *         {@code false} makes the type checker complain that it is
			 *         undeclared, which {@link TypedAST#problems} then reports
			 *         (unless the live interpreter has the variable).
			 */
			@Override
			public boolean handleUnresolvedVariableExpression(
				final VariableExpression v)
			{
				// 1. Assigned already: fine.
				if (assigned.containsKey(v.getName())) {
					// Give this use the type last assigned to it, if known, - the type
					// checker can use this information for further validation
					// (e.g. knowing "b" is a String can help validating a call to
					// "b.length()")
					assigned.get(v.getName()).ifPresent(type -> storeType(v, type));
					return true;
				}
				// 2. Being assigned here for the first time: fine. It needs no type,
				// as nothing reads it here; visitBinaryExpression records the value's
				// type once the assignment is checked, for the uses that follow.
				if (assigning.contains(v)) return true;
				// 3. Not assigned so far: fine only in closures and methods, which
				// may run later, given that the variable is defined somewhere in the
				// file.
				// NB: Loosely: the variable must be defined before the closure or
				// method is called, and as a binding (a "def" at the top level does
				// not reach a method), but both are harder to check.
				final TypeCheckingContext context = typeCheckingVisitor
					.getTypeCheckingContext();
				final MethodNode method = context.getEnclosingMethod();
				final boolean later = context.getEnclosingClosure() != null ||
					method != null && !method.isScriptBody();
				return later && definedNames.contains(v.getName());
			}
		});
		checker.visitClass(c);
	}

	/** The names a script declares or assigns as bindings, anywhere. */
	private static Set<String> definedNames(final SourceUnit source,
		final ModuleNode module)
	{
		final Set<String> names = new HashSet<>();
		final ClassCodeVisitorSupport finder = new ClassCodeVisitorSupport() {

			@Override
			protected SourceUnit getSourceUnit() {
				return source;
			}

			@Override
			public void visitDeclarationExpression(final DeclarationExpression e) {
				if (!e.isMultipleAssignmentDeclaration()) names.add(e
					.getVariableExpression().getName());
				else for (final Expression v : e.getTupleExpression()
					.getExpressions())
				{
					if (v instanceof VariableExpression) names.add(
						((VariableExpression) v).getName());
				}
				super.visitDeclarationExpression(e);
			}

			@Override
			public void visitBinaryExpression(final BinaryExpression e) {
				for (final VariableExpression v : bindingsAssigned(e)) names.add(v
					.getName());
				super.visitBinaryExpression(e);
			}
		};
		for (final ClassNode c : module.getClasses()) {
			try {
				finder.visitClass(c);
			}
			catch (final RuntimeException exc) {
				// NB: Malformed tree; skip this class.
			}
		}
		return names;
	}

	/**
	 * The bindings an expression assigns: e.g. {@code z} of {@code z = 1}, or
	 * {@code a} and {@code b} of {@code (a, b) = [1, 2]}.
	 */
	private static List<VariableExpression> bindingsAssigned(
		final BinaryExpression e)
	{
		if (e instanceof DeclarationExpression || e.getOperation()
			.getType() != org.codehaus.groovy.syntax.Types.ASSIGN) return Collections
				.emptyList();
		final Expression left = e.getLeftExpression();
		final List<Expression> targets = left instanceof TupleExpression
			? ((TupleExpression) left).getExpressions() : Collections.singletonList(
				left);
		final List<VariableExpression> out = new ArrayList<>();
		for (final Expression t : targets) {
			if (t instanceof VariableExpression && ((VariableExpression) t)
				.getAccessedVariable() instanceof DynamicVariable) out.add(
					(VariableExpression) t);
		}
		return out;
	}

	/**
	 * The value an assignment gives one of its variables: e.g. {@code 2} for
	 * {@code b} of {@code (a, b) = [1, 2]}; or null if that is not known from
	 * the source (e.g. of {@code (a, b) = list}).
	 */
	private static Expression valueAssigned(final BinaryExpression e,
		final VariableExpression v)
	{
		final Expression left = e.getLeftExpression();
		final Expression right = e.getRightExpression();
		if (left == v) return right;
		if (!(left instanceof TupleExpression) ||
			!(right instanceof ListExpression)) return null;
		final List<Expression> values = ((ListExpression) right).getExpressions();
		final int index = ((TupleExpression) left).getExpressions().indexOf(v);
		if (index < 0 || index >= values.size()) return null;
		// NB: A spread, e.g. [*x, 1], is any number of values.
		for (final Expression value : values.subList(0, index + 1)) {
			if (value instanceof SpreadExpression) return null;
		}
		return values.get(index);
	}

	/** A problem the compiler found in the source. */
	static final class Problem {

		/** Where it starts and ends: 1-based lines and columns. */
		final int line, column, endLine, endColumn;

		final String message;

		/** Whether it may yet work at run time (else it fails for sure). */
		final boolean warning;

		private Problem(final SyntaxException e, final String message,
			final boolean warning)
		{
			line = e.getStartLine();
			column = e.getStartColumn();
			endLine = e.getEndLine();
			endColumn = e.getEndColumn();
			this.message = message;
			this.warning = warning;
		}
	}

	/** The type checker's messages, e.g. about a call it cannot resolve. */
	private static final String TYPE_CHECKING = "[Static type checking] - ";

	/**
	 * Gets the problems the compiler found that would also trouble the script
	 * when it runs: syntax errors, unresolvable classes and variables used but
	 * not defined (see {@link #typeCheck}); and, as warnings, methods
	 * and properties the type checker cannot find on a known type (e.g.
	 * {@code "abc".fooBar()}). The type checker's other complaints, e.g. about
	 * dynamically typed code, are left out: Groovy resolves those when the
	 * script runs.
	 * <p>
	 * If the script grabs dependencies ({@code @Grab}), problems which may only
	 * be due to a grabbed class are left out as well: nothing is grabbed here
	 * (see {@link #build}), so such classes are missing, and look the same as
	 * misspelled ones.
	 * </p>
	 *
	 * @param live The interpreter where the script runs, containing bindings
	 *          that may be used by the script.
	 */
	List<Problem> problems(final Optional<ScriptContext> live) {
		final List<Problem> problems = new ArrayList<>();
		final List<? extends Message> errors = source.getErrorCollector()
			.getErrors();
		if (errors == null) return problems;
		final boolean hasGrabs = grabs();
		// Names of classes the compiler could not find, as written in the script.
		final Set<String> maybeGrabbed = new HashSet<>();
		for (final Message m : errors) {
			if (!(m instanceof SyntaxErrorMessage)) continue;
			final SyntaxException e = ((SyntaxErrorMessage) m).getCause();
			final String message = e.getOriginalMessage() == null ? null : e
				.getOriginalMessage().trim();
			if (message == null || message.contains(CARET)) continue;
			if (!message.startsWith(TYPE_CHECKING)) {
				final Matcher missing = UNRESOLVED.matcher(message);
				if (hasGrabs && missing.lookingAt()) {
					maybeGrabbed.add(missing.group(1));
					continue;
				}
				problems.add(new Problem(e, message, false));
				continue;
			}
			final String complaint = message.substring(TYPE_CHECKING.length())
				.replace(" Please check if the declared type is correct and if the " +
					"method exists.", "");
			final String undeclared = undeclaredVariable(complaint);
			if (undeclared != null) {
				// NB: Groovy takes the name of a class it cannot find for a variable,
				// e.g. "Foo" of "Foo.bar()" after "import com.example.*".
				if (hasGrabs && Character.isUpperCase(undeclared.charAt(0))) continue;
				if (live.isEmpty() || live.get().getAttributesScope(
					undeclared) == -1)
				{
					problems.add(new Problem(e, complaint, false));
				}
				continue;
			}
			// NB: The compiler resolves classes before the type checker runs, so
			// maybeGrabbed is complete by now.
			if (isKnownTypeMissing(complaint) && maybeGrabbed.stream().noneMatch(
				type -> complaint.contains(" " + type + "#") || complaint.endsWith(
					" for class: " + type)))
			{
				problems.add(new Problem(e, complaint, true));
			}
		}
		return problems;
	}

	/** The annotations that grab dependencies: Groovy imports them by default. */
	private static final Set<String> GRABS = new HashSet<>(Arrays.asList("Grab",
		"Grapes", "groovy.lang.Grab", "groovy.lang.Grapes"));

	/** True iff the script has a {@code @Grab} or {@code @Grapes} annotation. */
	private boolean grabs() {
		if (module == null) return false;
		final boolean[] found = { false };
		final ClassCodeVisitorSupport finder = new ClassCodeVisitorSupport() {

			@Override
			protected SourceUnit getSourceUnit() {
				return source;
			}

			@Override
			protected void visitAnnotation(final AnnotationNode node) {
				// NB: An import that cannot be resolved stops the compiler before it
				// resolves annotations, leaving their names as written.
				final String written = node.getClassNode().getName();
				final ImportNode imported = module.getImport(written);
				final String name = imported == null ? written : imported
					.getClassName();
				if (GRABS.contains(name)) found[0] = true;
			}
		};
		for (final ClassNode c : module.getClasses()) {
			try {
				finder.visitClass(c);
			}
			catch (final RuntimeException exc) {
				// NB: Malformed tree; skip this class.
			}
		}
		return found[0];
	}

	/** The compiler's complaint about a class it cannot find. */
	private static final Pattern UNRESOLVED = Pattern.compile(
		"unable to resolve class ([\\w.$]+)");

	/** The type checker's complaint about a variable used undeclared. */
	private static final Pattern UNDECLARED = Pattern.compile(
            "The variable \\[([^]]+)] is undeclared\\.");

	/**
	 * The variable the type checker's complaint says is used undeclared, e.g.
	 * {@code b} of "The variable [b] is undeclared."; or null if it says
	 * something else.
	 */
	private static String undeclaredVariable(final String complaint) {
		final Matcher m = UNDECLARED.matcher(complaint);
		return m.matches() ? m.group(1) : null;
	}

	/**
	 * True iff the type checker's complaint is that a known, specific type
	 * lacks a method or property: rather than, e.g., that a variable's type is
	 * unknown ({@code Object}), or that the script calls methods it does not
	 * declare (which bindings may provide when it runs).
	 */
	private static boolean isKnownTypeMissing(final String complaint) {
		final String type;
		if (complaint.startsWith("Cannot find matching method ")) {
			final String call = complaint.substring(
				"Cannot find matching method ".length());
			final int hash = call.indexOf('#');
			if (hash < 0) return false;
			type = call.substring(0, hash);
		}
		else if (complaint.startsWith("No such property: ")) {
			final int at = complaint.indexOf(" for class: ");
			if (at < 0) return false;
			type = complaint.substring(at + " for class: ".length()).trim();
		}
		else return false;
		return type.contains(".") && !type.equals("java.lang.Object") && !type
			.startsWith("groovy.lang.");
	}

	/** True iff the source parsed (a syntax error leaves no tree). */
	boolean isParsed() {
		return module != null;
	}

	/**
	 * Gets the expression whose member is being completed, e.g. {@code img} in
	 * {@code img.CARET}, or null if the caret is not after a dot.
	 */
	Expression receiverAtCaret() {
		final Expression[] found = { null };
		visit(new Visitor() {

			@Override
			public void visitPropertyExpression(final PropertyExpression e) {
				if (CARET.equals(e.getPropertyAsString())) found[0] = e
					.getObjectExpression();
				super.visitPropertyExpression(e);
			}

			@Override
			public void visitMethodCallExpression(final MethodCallExpression e) {
				if (CARET.equals(e.getMethodAsString()) && !e.isImplicitThis()) {
					found[0] = e.getObjectExpression();
				}
				super.visitMethodCallExpression(e);
			}
		});
		return found[0];
	}

	/**
	 * Gets the variables visible at the caret, with their types (null if
	 * unknown), innermost last.
	 */
	Map<String, ClassNode> variablesAtCaret() {
		final ASTNode caret = caretNode();
		if (caret == null) return Collections.emptyMap();
		final int line = caret.getLineNumber(), column = caret.getColumnNumber();
		final Map<String, ClassNode> vars = new LinkedHashMap<>();
		visit(new Visitor() {

			private boolean contains(final ASTNode node) {
				if (node.getLineNumber() < 0) return true; // synthetic: unknown span
				return before(node.getLineNumber(), node.getColumnNumber()) && //
					!before(node.getLastLineNumber(), node.getLastColumnNumber());
			}

			private boolean before(final int l, final int c) {
				return l < line || l == line && c <= column;
			}

			private void add(final Variable v) {
				if (CARET.equals(v.getName())) return;
				vars.remove(v.getName()); // NB: Re-insert, so innermost comes last.
				vars.put(v.getName(), v.isDynamicTyped() ? null : v.getOriginType());
			}

			@Override
			protected void visitConstructorOrMethod(final MethodNode node,
				final boolean isConstructor)
			{
				if (!node.isScriptBody() && !contains(node)) return;
				for (final Parameter p : node.getParameters()) add(p);
				super.visitConstructorOrMethod(node, isConstructor);
			}

			@Override
			public void visitClosureExpression(final ClosureExpression e) {
				if (!contains(e)) return;
				if (e.getParameters() != null) {
					for (final Parameter p : e.getParameters()) add(p);
				}
				super.visitClosureExpression(e);
			}

			@Override
			public void visitBlockStatement(final BlockStatement block) {
				if (contains(block)) super.visitBlockStatement(block);
			}

			@Override
			public void visitForLoop(final ForStatement loop) {
				if (!contains(loop)) return;
				final Parameter v = loop.getVariable();
				if (v != null && v != ForStatement.FOR_LOOP_DUMMY) add(v);
				super.visitForLoop(loop);
			}

			@Override
			public void visitCatchStatement(final CatchStatement statement) {
				if (!contains(statement)) return;
				add(statement.getVariable());
				super.visitCatchStatement(statement);
			}

			@Override
			public void visitDeclarationExpression(final DeclarationExpression e) {
				if (before(e.getLineNumber(), e.getColumnNumber())) {
					if (e.isMultipleAssignmentDeclaration()) {
						for (final Expression v : e.getTupleExpression()
							.getExpressions())
						{
							if (v instanceof VariableExpression) {
								addDeclared((VariableExpression) v);
							}
						}
					}
					else addDeclared(e.getVariableExpression());
				}
				super.visitDeclarationExpression(e);
			}

			@Override
			public void visitBinaryExpression(final BinaryExpression e) {
				// NB: Bindings assigned, e.g. z = "abc".
				for (final VariableExpression v : bindingsAssigned(e)) {
					if (CARET.equals(v.getName())) continue;
					vars.remove(v.getName());
					vars.put(v.getName(), typeOf(valueAssigned(e, v)));
				}
				super.visitBinaryExpression(e);
			}

			private void addDeclared(final VariableExpression v) {
				if (CARET.equals(v.getName())) return;
				vars.remove(v.getName());
				vars.put(v.getName(), typeOf(v));
			}
		});
		return vars;
	}

	/** The call whose arguments contain the caret marker. */
	static final class Call {

		/**
		 * The call: a {@link MethodCallExpression},
		 * {@link StaticMethodCallExpression} or
		 * {@link ConstructorCallExpression}.
		 */
		final Expression expression;

		/** Its arguments, up to the one containing the caret. */
		final List<Expression> arguments;

		/** Index of the argument containing the caret. */
		final int active;

		private Call(final Expression expression,
			final List<Expression> arguments, final int active)
		{
			this.expression = expression;
			this.arguments = arguments;
			this.active = active;
		}
	}

	/**
	 * Gets the innermost call whose arguments contain the caret marker, e.g.
	 * {@code max} in {@code Math.max(1.5, CARET)}; or null if there is none.
	 */
	Call callAtCaret() {
		final Call[] found = { null };
		visit(new Visitor() {

			@Override
			public void visitMethodCallExpression(final MethodCallExpression e) {
				consider(e, e.getArguments());
				super.visitMethodCallExpression(e);
			}

			@Override
			public void visitStaticMethodCallExpression(
				final StaticMethodCallExpression e)
			{
				consider(e, e.getArguments());
				super.visitStaticMethodCallExpression(e);
			}

			@Override
			public void visitConstructorCallExpression(
				final ConstructorCallExpression e)
			{
				consider(e, e.getArguments());
				super.visitConstructorCallExpression(e);
			}

			private void consider(final Expression call, final Expression args) {
				if (!(args instanceof TupleExpression)) return;
				final List<Expression> list = ((TupleExpression) args)
					.getExpressions();
				for (int i = 0; i < list.size(); i++) {
					if (!containsCaret(list.get(i))) continue;
					// NB: Visited outside in, so the innermost call is found last.
					found[0] = new Call(call, list.subList(0, i + 1), i);
					return;
				}
			}
		});
		return found[0];
	}

	/**
	 * Gets the type of an expression, e.g. an argument, as a type name (e.g.
	 * {@code int} or {@code java.lang.String}); or null if unknown.
	 */
	String typeName(final Expression e) {
		if (e instanceof GStringExpression) return String.class.getName();
		if (e instanceof ConstantExpression) {
			final Object value = ((ConstantExpression) e).getValue();
			if (value == null) return null;
			if (value instanceof Integer) return "int";
			if (value instanceof Long) return "long";
			if (value instanceof Double) return "double";
			if (value instanceof Float) return "float";
			if (value instanceof Boolean) return "boolean";
			return value.getClass().getName(); // e.g. String, BigDecimal
		}
		final Class<?> c = toClass(typeOf(e));
		if (c == null || c == Object.class) return null; // dynamic: unknown
		final String name = c.getCanonicalName();
		return name == null ? c.getName() : name;
	}

	/**
	 * Gets the methods callable without a receiver (e.g. {@code area(3, 4)}) at
	 * the caret.
	 */
	List<MethodNode> methodsAtCaret() {
		if (module == null) return Collections.emptyList();
		final ClassNode enclosing = caretClass();
		if (enclosing == null) return module.getMethods();
		final List<MethodNode> out = new ArrayList<>();
		// NB: An inner class's method hides an outer class's of the same
		// signature.
		final Set<String> signatures = new HashSet<>();
		for (ClassNode c = enclosing; c != null; c = c.getOuterClass()) {
			for (final MethodNode m : methodsOf(c)) {
				if (signatures.add(signature(m))) out.add(m);
			}
		}
		return out;
	}

	/**
	 * Gets the methods of a type, namely:
	 * <ol>
	 *     <li>those it declares</li>
	 *     <li>public members inherited from superclasses</li>
	 * </ol>
	 * but not:
	 * <ol>
	 *     <li>superclass members overridden by subclasses</li>
	 *     <li>synthetic methods</li>
	 * </ol>
	 */
	List<MethodNode> methodsOf(final ClassNode type) {
		final List<MethodNode> out = new ArrayList<>();
		final Set<String> signatures = new HashSet<>();
		final Set<ClassNode> visited = new HashSet<>();
		boolean own = true;
		for (ClassNode t = type.redirect(); t != null && visited.add(t); t =
			superclass(t))
		{
			final List<MethodNode> methods;
			try {
				methods = t.getMethods();
			}
			catch (final RuntimeException | LinkageError exc) {
				break; // NB: An unloadable class; its methods are unknown.
			}
			// NB: The script class's methods include those Groovy generates for it
			// (e.g. run and main); the module has only those the script declares.
			final Set<MethodNode> declared = Collections.newSetFromMap(
				new IdentityHashMap<>());
			declared.addAll(isScriptClass(t) ? module.getMethods() : methods);
			for (final MethodNode m : methods) {
				if (m.getName().startsWith("<") || m.isSynthetic() || m.getName()
					.contains("$") || !own && m.isPrivate()) continue;
				if (signatures.add(signature(m)) && declared.contains(m)) out.add(m);
			}
			own = false;
		}
		return out;
	}

	/**
	 * True iff the type is the class Groovy generates for the script, i.e. the
	 * one whose {@code run} method holds the script's top-level code. NB: Not
	 * {@link ClassNode#isScript()}, which is also true of
	 * {@code groovy.lang.Script} and its other subclasses.
	 */
	boolean isScriptClass(final ClassNode type) {
		if (module == null || !type.isPrimaryClassNode()) return false;
		for (final MethodNode m : type.getDeclaredMethods("run")) {
			if (m.isScriptBody()) return true;
		}
		return false;
	}

	/** A type's superclass, or null if it has none or it is unknown. */
	private static ClassNode superclass(final ClassNode type) {
		try {
			final ClassNode s = type.getSuperClass();
			return s == null ? null : s.redirect();
		}
		catch (final RuntimeException | LinkageError exc) {
			return null;
		}
	}

	/** A method's name and parameter types, e.g. {@code add,java.lang.Object}. */
	private static String signature(final MethodNode m) {
		final StringBuilder signature = new StringBuilder(m.getName());
		for (final Parameter p : m.getParameters()) {
			signature.append(',').append(p.getType().getName());
		}
		return signature.toString();
	}

	/** True iff the expression is, or contains, the caret marker. */
	private boolean containsCaret(final Expression e) {
		final boolean[] found = { false };
		e.visit(new Visitor() {

			@Override
			public void visitVariableExpression(final VariableExpression v) {
				if (CARET.equals(v.getName())) found[0] = true;
			}
		});
		return found[0];
	}

	// -- Types --

	/** Gets the (inferred or declared) type of an expression, or null. */
	static ClassNode typeOf(final Expression e) {
		if (e == null) return null;
		// NB: The type checker infers Class<T> for a class reference; we want T.
		if (e instanceof ClassExpression) return e.getType();
		final Object inferred = e.getNodeMetaData(StaticTypesMarker.INFERRED_TYPE);
		if (inferred instanceof ClassNode) return (ClassNode) inferred;
		if (e instanceof VariableExpression) {
			final Variable v = ((VariableExpression) e).getAccessedVariable();
			if (v != null && v != e && !v.isDynamicTyped()) return v.getOriginType();
			final VariableExpression ve = (VariableExpression) e;
			return ve.isDynamicTyped() ? null : ve.getOriginType();
		}
		final ClassNode type = e.getType();
		if (type == null || "java.lang.Object".equals(type.getName())) return null;
		return type;
	}

	/**
	 * Gets the Java class of a type, or null if it is unknown or defined in the
	 * script itself.
	 */
	Class<?> toClass(final ClassNode type) {
		if (type == null) return null;
		final ClassNode t = type.redirect();
		if (t.isPrimaryClassNode()) return null; // NB: Not compiled.
		try {
			return t.getTypeClass();
		}
		catch (final RuntimeException | LinkageError | AssertionError exc) {
			// NB: Not loaded yet; load it by name.
		}
		return load(t.getName(), loader);
	}

	/**
	 * Loads a type by name, e.g. {@code int}, {@code long[]}, {@code a.b.C} or
	 * {@code a.b.Outer.Inner}, or returns null if it cannot be loaded.
	 */
	static Class<?> load(final String name, final ClassLoader loader) {
		if (name == null) return null;
		final Class<?> c = Types.load(name, loader);
		if (c != null) return c;
		// NB: Perhaps a nested class, named canonically: a.b.Outer.Inner.
		final int dot = name.lastIndexOf('.');
		return dot < 0 ? null : load(name.substring(0, dot) + "$" + name
			.substring(dot + 1), loader);
	}

	// -- Helper methods --

	/** Where a node is in the source, as an LSP range (0-based, end exclusive). */
	static Range range(final ASTNode node) {
		return new Range(new Position(node.getLineNumber() - 1, node
			.getColumnNumber() - 1), new Position(node.getLastLineNumber() - 1, node
				.getLastColumnNumber() - 1));
	}

	/**
	 * Where a method's name is in its declaration, e.g. {@code area} of
	 * {@code def area(int w, h) { ... }} (a constructor's: its class's), or
	 * null if it is not in the source. NB: Groovy keeps no position of its
	 * own for it, so it is looked for: as the first word of the method's text
	 * that is its name, followed by {@code (}.
	 */
	Range nameRange(final MethodNode m) {
		if (m.getLineNumber() < 1 || m.isScriptBody()) return null;
		String name = m instanceof ConstructorNode ? m.getDeclaringClass()
			.getNameWithoutPackage() : m.getName();
		name = name.substring(name.lastIndexOf('$') + 1); // NB: Nested class.
		final Pattern declared = Pattern.compile("(?<![\\w$])" + Pattern.quote(
			name) + "\\s*\\(");
		for (int line = m.getLineNumber(); line <= m.getLastLineNumber(); line++) {
			final String text = source.getSource().getLine(line, null);
			if (text == null) return null;
			final int from = line == m.getLineNumber() ? m.getColumnNumber() - 1 : 0;
			final Matcher match = declared.matcher(text);
			if (match.find(Math.min(Math.max(from, 0), text.length()))) {
				return new Range(new Position(line - 1, match.start()), new Position(
					line - 1, match.start() + name.length()));
			}
		}
		return null;
	}

	/**
	 * Where a constructor call's {@code new} is: from the call's start to its
	 * class's name, e.g. {@code new } of {@code new Square(4)}.
	 */
	static Range newRange(final ConstructorCallExpression e) {
		return new Range(range(e).getStart(), range(e.getType()).getStart());
	}

	/**
	 * Where a static call's method name is, e.g. {@code max} of
	 * {@code max(1, 2)} after {@code import static java.lang.Math.max}: unlike
	 * other calls', it has no node of its own, but starts the call.
	 */
	static Range nameRange(final StaticMethodCallExpression e) {
		final Position start = new Position(e.getLineNumber() - 1, e
			.getColumnNumber() - 1);
		return new Range(start, new Position(start.getLine(), start
			.getCharacter() + e.getMethod().length()));
	}

	/** Gets the node of the caret marker. */
	private ASTNode caretNode() {
		final CaretFinder finder = new CaretFinder();
		visit(finder);
		return finder.found;
	}

	/** Gets the node of the caret marker. */
	ASTNode caretNode(final Position position) {
		final NodeFinder finder = new NodeFinder(position);
		visit(finder);
		return finder.found;
	}

	/**
	 * Gets the class whose code contains the caret: the script class (for the
	 * script's body and functions), or a class the script declares; or null if
	 * the caret is not found.
	 */
	private ClassNode caretClass() {
		if (module == null) return null;
		// NB: A class's visit skips the classes nested in it, so the first class
		// found containing the caret is the innermost.
		for (final ClassNode c : module.getClasses()) {
			final CaretFinder finder = new CaretFinder();
			try {
				finder.visitClass(c);
			}
			catch (final RuntimeException exc) {
				continue; // NB: Malformed tree; skip this class.
			}
			if (finder.found != null) return c;
		}
		return null;
	}

	/** Finds the node of the caret marker. */
	private class CaretFinder extends Visitor {

		private ASTNode found;

		@Override
		public void visitVariableExpression(final VariableExpression e) {
			if (CARET.equals(e.getName())) found = e;
			super.visitVariableExpression(e);
		}

		@Override
		public void visitPropertyExpression(final PropertyExpression e) {
			if (CARET.equals(e.getPropertyAsString())) found = e.getProperty();
			super.visitPropertyExpression(e);
		}

		@Override
		public void visitMethodCallExpression(final MethodCallExpression e) {
			if (CARET.equals(e.getMethodAsString())) found = e.getMethod();
			super.visitMethodCallExpression(e);
		}
	}

	/** Finds the node of the caret marker. */
	private class NodeFinder extends Visitor {

		private ASTNode found;
		private final Position pos;

		private NodeFinder(final Position pos) {
			this.found = null;
			this.pos = pos;
		}

		/** True iff the node is in the source and contains the position. */
		private boolean contains(final ASTNode node) {
			if (node.getLineNumber() < 0) return false; // NB: Synthetic.
			return contains(range(node));
		}

		/** True iff the range contains the position (its end excluded). */
		private boolean contains(final Range range) {
			final Position start = range.getStart(), end = range.getEnd();
			final boolean afterStart = pos.getLine() > start.getLine() || pos
				.getLine() == start.getLine() && pos.getCharacter() >= start
					.getCharacter();
			final boolean beforeEnd = pos.getLine() < end.getLine() || pos
				.getLine() == end.getLine() && pos.getCharacter() < end.getCharacter();
			return afterStart && beforeEnd;
		}

		@Override
		public void visitVariableExpression(final VariableExpression e) {
			if (contains(e)) found = e;
			super.visitVariableExpression(e);
		}


		@Override
		protected void visitConstructorOrMethod(final MethodNode node,
			final boolean isConstructor)
		{
			// NB: Only its name, not the whole method (e.g. its body's blanks).
			final Range name = nameRange(node);
			if (name != null && contains(name)) found = node;
			consider(node.getReturnType());
			consider(node.getParameters());
			super.visitConstructorOrMethod(node, isConstructor);
		}

		@Override
		public void visitClosureExpression(final ClosureExpression e) {
			// NB: An implicit "it" is not in the source, so is not found.
			if (e.getParameters() != null) consider(e.getParameters());
			super.visitClosureExpression(e);
		}

		@Override
		public void visitForLoop(final ForStatement loop) {
			final Parameter v = loop.getVariable();
			if (v != null && v != ForStatement.FOR_LOOP_DUMMY) {
				if (contains(v)) found = v;
				consider(v.getOriginType());
			}
			super.visitForLoop(loop);
		}

		private void consider(final Parameter[] parameters) {
			for (final Parameter p : parameters) {
				if (contains(p)) found = p;
				// NB: Its type, as written, is within it, e.g. "int" of "int w".
				consider(p.getOriginType());
			}
		}

		/**
		 * Considers a type as written (e.g. a declaration's), then its generic
		 * arguments, e.g. {@code String} of {@code List<String>}: as they are
		 * within it, they are found if the position is on one. A placeholder
		 * (e.g. {@code T}) is not: it is no class to describe.
		 */
		private void consider(final ClassNode type) {
			if (type == null || type.isGenericsPlaceHolder()) return;
			if (contains(type)) found = type;
			final GenericsType[] generics = type.getGenericsTypes();
			if (generics == null) return;
			for (final GenericsType g : generics) {
				if (g.isPlaceholder()) continue;
				if (!g.isWildcard()) consider(g.getType());
				if (g.getUpperBounds() != null) {
					for (final ClassNode bound : g.getUpperBounds()) consider(bound);
				}
				consider(g.getLowerBound());
			}
		}

		@Override
		public void visitClass(final ClassNode node) {
			// NB: Its supertypes as written, e.g. "Shape" of "extends Shape".
			consider(node.getUnresolvedSuperClass(false));
			for (final ClassNode i : node.getInterfaces()) consider(i);
			super.visitClass(node);
		}

		@Override
		public void visitField(final FieldNode node) {
			consider(node.getOriginType());
			super.visitField(node);
		}

		@Override
		public void visitCastExpression(final CastExpression e) {
			// NB: Both "(Number) x" and "x as Number".
			consider(e.getType());
			super.visitCastExpression(e);
		}

		@Override
		public void visitCatchStatement(final CatchStatement statement) {
			// NB: The type only: the variable has no position of its own.
			consider(statement.getVariable().getOriginType());
			super.visitCatchStatement(statement);
		}

		@Override
		public void visitPropertyExpression(final PropertyExpression e) {
			// NB: Only its name, but the type is the whole expression's.
			if (contains(e.getProperty())) found = e;
			super.visitPropertyExpression(e);
		}

		@Override
		public void visitMethodCallExpression(final MethodCallExpression e) {
			// NB: Only its name: not, e.g., the blanks between its arguments.
			if (contains(e.getMethod())) found = e;
			super.visitMethodCallExpression(e);
		}

		@Override
		public void visitClassExpression(final ClassExpression e) {
			if (contains(e)) found = e;
			super.visitClassExpression(e);
		}

		@Override
		public void visitDeclarationExpression(final DeclarationExpression e) {
			if (!e.isMultipleAssignmentDeclaration()) {
				consider(e.getVariableExpression().getOriginType());
				super.visitDeclarationExpression(e);
				return;
			}
			super.visitDeclarationExpression(e);
			// NB: e.g. "def (int a, String b) = [1, 'x']". Here, a variable's range
			// includes its type, so consider the types after the variables.
			for (final Expression v : e.getTupleExpression().getExpressions()) {
				if (v instanceof VariableExpression) {
					consider(((VariableExpression) v).getOriginType());
				}
			}
		}

		@Override
		public void visitConstructorCallExpression(final ConstructorCallExpression e) {
			// NB: On "new", the constructor; on the class's name, the class.
			if (e.getType().getLineNumber() > 0) {
				if (contains(e.getType())) consider(e.getType());
				else if (contains(newRange(e))) found = e;
			}
			super.visitConstructorCallExpression(e);
		}

		@Override
		public void visitStaticMethodCallExpression(final StaticMethodCallExpression e) {
			if (e.getLineNumber() > 0 && contains(nameRange(e))) found = e;
			super.visitStaticMethodCallExpression(e);
		}

	}

	/** Visits every class (including the script itself) of the source. */
	private void visit(final Visitor visitor) {
		if (module == null) return;
		for (final ClassNode c : module.getClasses()) {
			try {
				visitor.visitClass(c);
			}
			catch (final RuntimeException exc) {
				// NB: Malformed tree; skip this class.
			}
		}
	}

	private abstract class Visitor extends ClassCodeVisitorSupport {

		@Override
		protected SourceUnit getSourceUnit() {
			return source;
		}
	}
}
