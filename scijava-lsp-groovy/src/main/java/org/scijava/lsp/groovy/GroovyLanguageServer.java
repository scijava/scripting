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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import groovy.lang.GroovySystem;
import groovy.lang.MetaMethod;
import groovyjarjarantlr4.v4.runtime.Vocabulary;

import org.apache.groovy.parser.antlr4.GroovyLexer;
import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.ast.ClassNode;
import org.codehaus.groovy.ast.ConstructorNode;
import org.codehaus.groovy.ast.FieldNode;
import org.codehaus.groovy.ast.MethodNode;
import org.codehaus.groovy.ast.Parameter;
import org.codehaus.groovy.ast.PropertyNode;
import org.codehaus.groovy.ast.expr.ClassExpression;
import org.codehaus.groovy.ast.expr.ConstructorCallExpression;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.expr.PropertyExpression;
import org.codehaus.groovy.ast.expr.StaticMethodCallExpression;
import org.codehaus.groovy.ast.expr.VariableExpression;
import org.codehaus.groovy.control.ResolveVisitor;
import org.codehaus.groovy.transform.stc.ExtensionMethodNode;
import org.codehaus.groovy.transform.stc.StaticTypesMarker;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionItemKind;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.MarkupContent;
import org.eclipse.lsp4j.MarkupKind;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureInformation;
import org.scijava.lsp.jvm.ClassIndex;
import org.scijava.lsp.CompletionItems;
import org.scijava.lsp.Environment;
import org.scijava.lsp.Positions;
import org.scijava.lsp.jvm.AbstractInProcessLanguageServer;
import org.scijava.lsp.jvm.Javadoc;
import org.scijava.util.Types;

/**
 * An in-process language server for Groovy, driven by Groovy's own compiler
 * (see {@link TypedAST}).
 *
 * @author Gabriel Selzer
 */
public class GroovyLanguageServer extends AbstractInProcessLanguageServer {

	private static final Set<String> KEYWORDS = keywords();

	/** Packages Groovy imports by default, e.g. "java.util." */
	private static final List<String> DEFAULT_IMPORTS = Arrays.asList(
		ResolveVisitor.DEFAULT_IMPORTS);

	/** Upper bound on class-name suggestions, which can be very numerous. */
	private static final int MAX_CLASSES = 500;

	/** An import statement being typed: "import a.b.C". */
	private static final Pattern IMPORT = Pattern.compile(
		"^\\s*import\\s+(static\\s+)?([\\w$.]*)$");

	/**
	 * A declaration's keyword, e.g. "class " or "def ": what follows is the
	 * name of the new type, method or variable.
	 */
	private static final Pattern DECLARATION = Pattern.compile(
		"(?<![\\w$.@])(def|class|interface|@interface|enum|trait|record)\\s+$");

	/** The identifier (possibly empty) being typed at the caret. */
	private static final Pattern IDENTIFIER = Pattern.compile("[\\w$]*$");

	/**
	 * A number literal followed by a dot, e.g. "1."
	 * (There's nothing to autocomplete when typing out a number)
	 */
	private static final Pattern NUMBER_DOT = Pattern.compile(
		"(?<![\\w$])\\d+\\.\\s*$");

	/** A package name followed by a dot, e.g. "java.util." */
	private static final Pattern QUALIFIER = Pattern.compile(
		"((?:[a-z_][\\w$]*\\.)+)\\s*$");

	static {
		// Warm the class index in the background, as completion needs it.
		new Thread(ClassIndex::ensureCache, "Groovy-ClassIndex-warmup").start();
	}

	/**
	 * @param environment Where the scripts run (e.g. a live interpreter).
	 */
	public GroovyLanguageServer(final Environment environment) {
		super(environment);
	}


	@Override
	protected CompletionList complete(final Document doc, final int caret) {
		final String text = doc.text();
		final String line = doc.lineTo(caret);
		final List<CompletionItem> none = new ArrayList<>();

		// An import being typed, e.g. "import java.ut": complete the package or
		// class name, replacing all of it. (Static imports aren't completed.)
		final Matcher imp = IMPORT.matcher(line);
		if (imp.find()) {
			if (imp.group(1) != null) return list(doc, caret, caret, none);
			final String token = imp.group(2);
			return list(doc, caret - token.length(), caret, importCompletions(
				token));
		}

		// Otherwise, find the word/prefix being typed at the caret
		final Matcher id = IDENTIFIER.matcher(line);
		id.find();
		final String prefix = id.group();
		final int replaceStart = caret - prefix.length();
		final String before = line
			.substring(0, line.length() - prefix.length());
		// If a dot precedes the word, it's a member of what precedes it
		// (e.g. "s.", "5.ti") OR it's a range ("1..") OR it's a decimal value
		// ("1.", "1.5")
		final boolean decimal = NUMBER_DOT.matcher(before).find() && (prefix
			.isEmpty() || Character.isDigit(prefix.charAt(0)));
		final boolean member = before.trim().endsWith(".") && !before.trim()
			.endsWith("..") && !decimal;
		if (!member && DECLARATION.matcher(before).find()) {
			// A name being declared, e.g. "class Fo" or "def fo": it's new, so
			// there is nothing to complete it with.
			return list(doc, caret, caret, none);
		}
		// If it's not a member, there are two cases with less work to do:
		if (!member && prefix.isEmpty()) {
			// Nothing typed yet: only a call's arguments are worth offering, e.g.
			// "max(" offers the variables in scope, those fitting the parameter
			// first. (Elsewhere, including after "1." or "1..", nothing is.)
			return list(doc, caret, caret, argumentChoices(doc, caret, line));
		}
		if (!member && Character.isDigit(prefix.charAt(0))) {
			// Number or range - nothing to complete
			return list(doc, caret, caret, none);
		}

		// Analyze the script up to the prefix, to know the types and variables
		// there. NB: The prefix is left out, as it's incomplete code.
		final TypedAST ast = typedAST(text.substring(0, replaceStart), line
			.substring(0, line.length() - prefix.length()));
		if (ast == null) return list(doc, caret, caret, none); // string, comment

		// After a dot: the members of the type before it (e.g. String's for
		// "s."). Otherwise: the names in scope, keywords, and class names.
		final List<CompletionItem> items = new ArrayList<>();
		if (member) items.addAll(memberCompletions(ast, before, prefix));
		else {
			items.addAll(variableCompletions(ast.variablesAtCaret(), prefix));
			items.addAll(functionCompletions(functionsAtCaret(ast, text,
				replaceStart, caret), prefix));
			items.addAll(keywordCompletions(prefix));
			items.addAll(classCompletions(doc, prefix));
		}
		return list(doc, replaceStart, caret, items);
	}

	@Override
	protected SignatureHelp signatureHelp(final Document doc, final int caret) {
		final String line = doc.lineTo(caret);
		final CallContext call = callContext(doc, caret, line);
		if (call == null) {
			// The caret isn't in a call (or is in a string or comment)
			return null;
		}
		final List<Overload> overloads = overloads(call.ast, call.call);
		if (overloads.isEmpty()) {
			// Nothing the call could be calling is known, e.g. the receiver's
			// type is unknown, or nothing of the method's name exists
			return null;
		}
		// The types of the arguments typed so far (the one at the caret, being
		// typed, isn't known yet)
		final List<String> argTypes = new ArrayList<>();
		for (int i = 0; i < call.call.arguments.size(); i++) {
			argTypes.add(i == call.call.active ? null : call.ast.typeName(
				call.call.arguments.get(i)));
		}
		// Order overloads by how well those arguments fit them (the first is
		// shown), then by their parameter types, so that equally good fits are
		// always in the same order.
		final ClassLoader loader = loader();
		final Map<Overload, Fit> fits = new HashMap<>();
		for (final Overload o : overloads) fits.put(o, fit(o, argTypes, loader));
		overloads.sort(Comparator.comparing((Overload o) -> fits.get(o))
			.thenComparing(Overload::parameterTypes));
		final List<SignatureInformation> signatures = new ArrayList<>();
		for (final Overload o : overloads) signatures.add(o.toSignature());
		return new SignatureHelp(signatures, 0, call.call.active);
	}

	/**
	 * Finds the problems Groovy's compiler and type checker would report
	 * that also trouble the script when it runs (see
	 * {@link TypedAST#problems}).
	 */
	@Override
	protected List<Diagnostic> diagnose(final Document doc) {
		final String text = doc.text();
		final TypedAST ast = TypedAST.of(text, loader());
		final List<Diagnostic> found = new ArrayList<>();
		// NB: Asked anew each time, as the interpreter's variables change.
		for (final TypedAST.Problem p : ast.problems(environment().live())) {
			final int start = offset(text, p.line, p.column);
			int end = offset(text, p.endLine, p.endColumn);
			// NB: At least one character, on the line where it starts.
			final int lineEnd = text.indexOf('\n', start);
			if (end <= start) end = Math.min(start + 1, text.length());
			if (lineEnd >= 0 && end > lineEnd) end = Math.max(lineEnd, start);
			found.add(diagnostic(doc, start, end, p.warning
				? DiagnosticSeverity.Warning : DiagnosticSeverity.Error, p.message,
				"groovy"));
		}
		return found;
	}

	/** Gets what is known about the code at an offset, or null. */
	@Override
	protected Hover hover(final Document doc, final int caret) {
		final String text = doc.text();
		final Position position = Positions.position(doc.text(), caret);
		final TypedAST ast = TypedAST.of(text, loader());
		ASTNode node = ast.caretNode(position);

		if (node instanceof VariableExpression) {
			final VariableExpression v = (VariableExpression) node;
			final ClassNode type = TypedAST.typeOf(v);
			if (type == null) {
				return null;
			}
			return new Hover(
					markup(type.toString(false) + " " + v.getName()),
					TypedAST.range(v)
			);
		}
		if (node instanceof ClassExpression) {
			return new Hover(
					classMarkup(ast, TypedAST.typeOf((ClassExpression) node)),
					TypedAST.range(node)
			);
		}
		if (node instanceof ClassNode) {
			// NB: A type as written refers to the class (e.g. its modifiers).
			ClassNode type = ((ClassNode) node).redirect();
			// NB: An array, by the class of its elements.
			while (type.isArray()) type = type.getComponentType().redirect();
			return new Hover(
					classMarkup(ast, type),
					TypedAST.range(node)
			);
		}
		if (node instanceof MethodCallExpression) {
			final MethodCallExpression call = (MethodCallExpression) node;
			return callHover(ast, call, TypedAST.range(call.getMethod()));
		}
		if (node instanceof StaticMethodCallExpression) {
			final StaticMethodCallExpression call =
				(StaticMethodCallExpression) node;
			return callHover(ast, call, TypedAST.nameRange(call));
		}
		if (node instanceof PropertyExpression) {
			final PropertyExpression e = (PropertyExpression) node;
			final ClassNode type = TypedAST.typeOf(e);
			if (type == null) return null;
			final ClassNode owner = TypedAST.typeOf(e.getObjectExpression());
			final String of = owner == null ? "" : owner.redirect().getName() + ".";
			final String declaration = type.toString(false) + " " + of + e
				.getPropertyAsString();
			return new Hover(propertyMarkup(ast, e, owner, declaration), TypedAST
				.range(e.getProperty()));
		}
		if (node instanceof ConstructorCallExpression) {
			final ConstructorCallExpression call = (ConstructorCallExpression) node;
			// NB: "new" and the class's name, e.g. "new Square".
			return callHover(ast, call, new Range(TypedAST.newRange(call)
				.getStart(), TypedAST.range(call.getType()).getEnd()));
		}
		if (node instanceof Parameter) {
			final Parameter p = (Parameter) node;
			final Object inferred = p.getNodeMetaData(StaticTypesMarker.INFERRED_TYPE);
			// NB: Inferred to be just Object, an untyped parameter says nothing.
			final boolean known = inferred instanceof ClassNode && !"java.lang.Object"
					.equals(((ClassNode) inferred).getName());
			final ClassNode type = known ? (ClassNode) inferred : p.isDynamicTyped()
					? null : p.getOriginType();
			if (type == null) return null;
			return new Hover(markup(type.toString(false) + " " + p.getName()),
					TypedAST.range(p));
		}
		if (node instanceof MethodNode) {
			// NB: A declaration's name, e.g. "area" of "def area(int w, h) {".
			final MethodNode m = (MethodNode) node;
			return new Hover(markup(signature(ast, m)), ast.nameRange(m));
		}
		return null;
	}

	// -- Helper methods --

	private static MarkupContent propertyMarkup(final TypedAST ast,
		final PropertyExpression e, final ClassNode owner,
		final String declaration)
	{
		final Class<?> c = ast.toClass(owner);
		final String name = e.getPropertyAsString();
		if (c == null || name == null || name.isEmpty())
			return markup(declaration);
		// NB: Maps use the dot operator - what follows is not a property
		if (Map.class.isAssignableFrom(c))
			return markup(declaration);

		final boolean staticOnly = e.getObjectExpression() instanceof ClassExpression;

		// Check getters, which groovy prefers over a public field. See
		// https://docs.groovy-lang.org/docs/groovy-4.0.28/html/documentation/core-operators.html#_direct_field_access_operator
		final String cap = Character.toUpperCase(name.charAt(0)) + name.substring(
			1);
		for (final String getter : new String[] { "get" + cap, "is" + cap }) {
			try {
				final Method m = c.getMethod(getter);
				if (staticOnly && !Modifier.isStatic(m.getModifiers())) continue;
				if (getter.startsWith("is") && m.getReturnType() != boolean.class)
					continue;
				final Class<?> declaring = m.getDeclaringClass();
				return markup(declaration, Javadoc.ofMember(declaring, getter +
					"()"), declaring);
			}
			catch (final NoSuchMethodException exc) {
				// NB: Try the next.
			}
		}
		// Check for a public field
		try {
			final Field f = c.getField(name);
			if (!staticOnly || Modifier.isStatic(f.getModifiers())) {
				final Class<?> declaring = f.getDeclaringClass();
				return markup(declaration, Javadoc.ofMember(declaring, name),
					declaring);
			}
		}
		catch (final NoSuchFieldException exc) {
			// NB: Neither a getter nor a field: no docs.
		}
		return markup(declaration);
	}

	/**
	 * Describes the method a call calls, as the type checker resolved it; or
	 * null if it did not (e.g. a call on an untyped binding).
	 */
	private static Hover callHover(final TypedAST ast, final Expression call,
		final Range range)
	{
		final Object target = call.getNodeMetaData(
			StaticTypesMarker.DIRECT_METHOD_CALL_TARGET);
		if (!(target instanceof MethodNode)) return null;
		final MethodNode m = (MethodNode) target;
		// NB: Not a GDK method's: the page of the type it extends lacks it.
		final Class<?> owner = m instanceof ExtensionMethodNode ||
			m.getDeclaringClass() == null ? null : ast.toClass(m.getDeclaringClass());
		final String docs = owner == null ? null : Javadoc.ofMember(owner, anchor(
			ast, m));
		return new Hover(markup(signature(ast, m), docs, owner), range);
	}

	/**
	 * A method's or constructor's anchor in its class's javadoc: its name and
	 * its parameters' erased types, e.g. {@code add(java.lang.Object)} or
	 * {@code <init>(int)}; or null if a parameter's class is unknown.
	 */
	private static String anchor(final TypedAST ast, final MethodNode m) {
		final List<String> types = new ArrayList<>();
		for (final Parameter p : m.getParameters()) {
			final Class<?> c = ast.toClass(p.getType());
			if (c == null) return null;
			// NB: As javadoc writes them, e.g. java.util.Map.Entry, int[].
			types.add(c.getCanonicalName());
		}
		return m.getName() + "(" + String.join(",", types) + ")";
	}

	/**
	 * A link to a class's javadoc, to end a hover's text; or nothing if it has
	 * none known (e.g. a class the script declares).
	 */
	private static String javadocLink(final Class<?> c) {
		final String url = c == null ? null : ClassIndex.javadocURL(c);
		return url == null ? "" : "\n\n[Javadoc](" + url + ")";
	}

	/**
	 * A method's or constructor's declaration, e.g.
	 * {@code public int java.lang.String.length()} or
	 * {@code public java.util.ArrayList(int)}; or, for a function the script
	 * declares, as it does, e.g. {@code def area(int w, h)}.
	 */
	private static String signature(final TypedAST ast, final MethodNode m) {
		final ClassNode owner = m.getDeclaringClass() == null ? null : m
			.getDeclaringClass().redirect();
		final boolean function = owner != null && ast.isScriptClass(owner);
		// NB: Declared in the script, so its parameters' names are known.
		final boolean declared = owner != null && owner.isPrimaryClassNode();
		final boolean constructor = m instanceof ConstructorNode;
		int flags = m.getModifiers() & (constructor ? Modifier
			.constructorModifiers() : Modifier.methodModifiers());
		// NB: Interfaces' methods are abstract unless default; Java does not say.
		if (owner != null && owner.isInterface()) flags &= ~Modifier.ABSTRACT;
		// NB: The script's functions are public; it does not say so.
		if (function) flags &= ~Modifier.PUBLIC;
		// NB: A GDK method is static, but called on an instance (unless it is a
		// static extension, e.g. Thread.sleep(long, Closure)).
		if (m instanceof ExtensionMethodNode && !((ExtensionMethodNode) m)
			.isStaticExtension()) flags &= ~Modifier.STATIC;
		final StringBuilder s = new StringBuilder(Modifier.toString(flags));
		if (s.length() > 0) s.append(' ');
		if (constructor) s.append(owner == null ? m.getName() : owner.getName());
		else {
			s.append(m.isDynamicReturnType() ? "def" : m.getReturnType().toString(
				false)).append(' ');
			if (!function && owner != null) s.append(owner.getName()).append('.');
			s.append(m.getName());
		}
		s.append('(');
		final List<String> params = new ArrayList<>();
		for (final Parameter p : m.getParameters()) {
			if (!declared) params.add(p.getType().toString(false));
			else if (p.isDynamicTyped()) params.add(p.getName());
			else params.add(p.getOriginType().toString(false) + " " + p.getName());
		}
		return s.append(String.join(", ", params)).append(')').toString();
	}

	/** Hover text of a declaration alone. */
	private static MarkupContent markup(final String declaration) {
		return markup(declaration, null, null);
	}

	/**
	 * Hover text, as Markdown, laid out as language servers commonly do: the
	 * declaration, as code; then, below a rule, its documentation; then a link
	 * to its class's javadoc.
	 *
	 * @param declaration E.g. {@code public int java.lang.String.length()}.
	 * @param docs Its documentation, as Markdown; or null if none.
	 * @param c The class whose javadoc to link to; or null for no link.
	 */
	private static MarkupContent markup(final String declaration,
		final String docs, final Class<?> c)
	{
		final StringBuilder s = new StringBuilder("```groovy\n").append(
			declaration).append("\n```");
		if (docs != null && !docs.isEmpty()) s.append("\n---\n").append(docs);
		s.append(javadocLink(c));
		return new MarkupContent(MarkupKind.MARKDOWN, s.toString());
	}

	private MarkupContent classMarkup(TypedAST ast, ClassNode type) {
		final Class<?> cls = ast.toClass(type);
		final StringBuilder s = new StringBuilder();
		if (cls != null) {
			String declaration = cls.toGenericString();
			// NB: Interfaces are all abstract; Java does not say so, nor do we.
			if (cls.isInterface()) {
				declaration = declaration.replaceFirst("abstract ", "");
			}
			s.append(declaration);
			final Type superClass = cls.getGenericSuperclass();
			if (superClass != null && superClass != Object.class) {
				s.append("\nextends ").append(superClass.getTypeName());
			}
			final Type[] superIfaces = cls.getGenericInterfaces();
			if (superIfaces.length > 0) {
				s.append("\n")
						.append(cls.isInterface() ? "extends " : "implements ")
						.append(
								Arrays.stream(superIfaces)
										.map(Type::getTypeName)
										.collect(Collectors.joining(", ")
										)
						);
			}
		} else {
			// Declared within the script
			final String kind = type.isAnnotationDefinition() ? "@interface" : type
					.isInterface() ? "interface" : type.isEnum() ? "enum" : "class";
			int flags = type.getModifiers() & Modifier.classModifiers();
			if (type.isInterface()) flags &= ~Modifier.ABSTRACT;
			final String modifiers = Modifier.toString(flags);
			s.append(modifiers.isEmpty() ? "" : modifiers + " ").append(kind).append(" ").append(type.getName());
		}
		return markup(s.toString(), cls == null ? null : Javadoc.ofClass(cls),
			cls);
	}

	/** How well arguments fit an overload, best first. */
	private enum Fit {
			/** The arguments fit as they are. */
			MATCH,
			/** The arguments fit after a conversion (e.g. int to double). */
			CONVERSION,
			/** Not known (e.g. the arguments' types are unknown). */
			UNKNOWN,
			/** Some argument cannot fit. */
			MISMATCH
	}

	/**
	 * Rates an overload against the types of the arguments typed so far: as
	 * well as its worst-fitting argument; {@link Fit#MISMATCH} if there are
	 * more arguments than parameters; {@link Fit#UNKNOWN} if no argument's type
	 * is known.
	 *
	 * @param argTypes Types of the arguments, null where unknown.
	 */
	private static Fit fit(final Overload overload, final List<String> argTypes,
		final ClassLoader loader)
	{
		final List<Overload.Param> params = overload.params();
		Fit worst = null;
		for (int i = 0; i < argTypes.size(); i++) {
			if (argTypes.get(i) == null) continue;
			if (i >= params.size()) return Fit.MISMATCH;
			final Fit f = fit(argTypes.get(i), params.get(i).type(), loader);
			if (f == Fit.UNKNOWN) continue;
			if (worst == null || f.compareTo(worst) > 0) worst = f;
		}
		return worst == null ? Fit.UNKNOWN : worst;
	}

	/**
	 * Rates passing a value of type {@code argType} to a parameter of type
	 * {@code paramType}, with the conversions Groovy makes calling Java:
	 * <ul>
	 * <li>{@link Fit#MATCH}: the same type, an assignable one (with boxing), or
	 * the same kind of number (integral to integral, floating-point to
	 * floating-point).</li>
	 * <li>{@link Fit#CONVERSION}: an integral number to a floating-point
	 * parameter.</li>
	 * <li>{@link Fit#MISMATCH}: anything else.</li>
	 * <li>{@link Fit#UNKNOWN}: either type is unknown.</li>
	 * </ul>
	 *
	 * @param argType E.g. {@code int}, {@code java.lang.String} or
	 *          {@code long[]}; or null if unknown.
	 * @param paramType Likewise.
	 */
	private static Fit fit(final String argType, final String paramType,
		final ClassLoader loader)
	{
		if (argType == null || paramType == null) return Fit.UNKNOWN;
		if (argType.equals(paramType)) return Fit.MATCH;
		final Class<?> a = TypedAST.load(argType, loader);
		final Class<?> p = TypedAST.load(paramType, loader);
		if (a == null || p == null) return Fit.UNKNOWN;
		final Class<?> ba = Types.box(a), bp = Types.box(p);
		if (bp.isAssignableFrom(ba)) return Fit.MATCH;
		if (isIntegral(ba)) {
			if (isIntegral(bp)) return Fit.MATCH;
			if (isFloating(bp)) return Fit.CONVERSION;
		}
		if (isFloating(ba) && isFloating(bp)) return Fit.MATCH;
		return Fit.MISMATCH;
	}

	private static boolean isIntegral(final Class<?> c) {
		return c == Integer.class || c == Long.class || c == Short.class ||
			c == Byte.class || c == BigInteger.class;
	}

	private static boolean isFloating(final Class<?> c) {
		return c == Double.class || c == Float.class || c == BigDecimal.class;
	}

	/** A call around the caret, as analyzed. */
	private static final class CallContext {

		private final TypedAST ast;
		private final TypedAST.Call call;

		private CallContext(final TypedAST ast,
			final TypedAST.Call call)
		{
			this.ast = ast;
			this.call = call;
		}
	}

	/** Analyzes the call around the caret, or returns null if none. */
	private CallContext callContext(final Document doc, final int caret,
		final String line)
	{
		final String text = doc.text();
		// NB: The argument being typed, if a name, is replaced by the marker.
		final Matcher id = IDENTIFIER.matcher(line);
		id.find();
		final String prefix = id.group();
		final int start = caret - prefix.length();
		final TypedAST ast = typedAST(text.substring(0, start), line.substring(0,
			line.length() - prefix.length()));
		if (ast == null) return null; // string or comment
		final TypedAST.Call call = ast.callAtCaret();
		return call == null ? null : new CallContext(ast, call);
	}

	/**
	 * In a call's arguments, with nothing typed yet: the variables in scope,
	 * those fitting the parameter first (as preselected).
	 */
	private List<CompletionItem> argumentChoices(final Document doc,
		final int caret, final String line)
	{
		if (Positions.callStart(doc.text(), caret) < 0) return new ArrayList<>();
		final CallContext call = callContext(doc, caret, line);
		if (call == null) return new ArrayList<>();
		final Set<Class<?>> targets = new HashSet<>();
		for (final Overload o : overloads(call.ast, call.call)) {
			if (call.call.active >= o.params().size()) continue;
			final String type = o.params().get(call.call.active).type();
			final Class<?> t = type == null ? null : Types.box(TypedAST.load(
				type, loader()));
			if (t != null && t != Object.class) targets.add(t);
		}
		final Map<String, Class<?>> vars = new LinkedHashMap<>();
		final Map<String, ClassNode> local = call.ast.variablesAtCaret();
		final List<String> order = new ArrayList<>(local.keySet());
		Collections.reverse(order);
		for (final String name : order) {
			vars.put(name, Types.box(call.ast.toClass(local.get(name))));
		}
		final List<CompletionItem> fitting = new ArrayList<>();
		final List<CompletionItem> others = new ArrayList<>();
		for (final Map.Entry<String, Class<?>> v : vars.entrySet()) {
			final Class<?> c = Types.box(v.getValue());
			final boolean fits = c != null && targets.stream().anyMatch(t -> t
				.isAssignableFrom(c));
			final CompletionItem item = variable(v.getKey(), c == null ? null
				: typeName(c));
			if (fits) {
				item.setPreselect(fitting.isEmpty());
				fitting.add(item);
			}
			else others.add(item);
		}
		fitting.addAll(others);
		return fitting;
	}

	/**
	 * Builds the typed syntax tree of the script up to the caret. If it does not
	 * parse (e.g. due to a syntax error above the caret), falls back to the
	 * caret's line alone.
	 *
	 * @return The tree, or null if the caret is in a string or comment.
	 */
	private TypedAST typedAST(final String textBefore,
		final String lineBefore)
	{
		final String code = TypedAST.closeBrackets(TypedAST.markCaret(
			textBefore));
		if (code == null) return null;
		final TypedAST ast = TypedAST.of(code, loader());
		if (ast.isParsed()) return ast;
		final String lineCode = TypedAST.closeBrackets(TypedAST.markCaret(
			lineBefore));
		return lineCode == null ? ast : TypedAST.of(lineCode, loader());
	}

	private List<CompletionItem> memberCompletions(
		final TypedAST ast, final String before, final String prefix)
	{
		final Expression receiver = ast.receiverAtCaret();
		final ClassNode type = TypedAST.typeOf(receiver);
		if (type == null) {
			// Perhaps a package name, e.g. "java.util."
			final Matcher q = QUALIFIER.matcher(before);
			if (q.find()) return packageMemberCompletions(q.group(1), prefix);
			return new ArrayList<>();
		}
		final boolean staticOnly = receiver instanceof ClassExpression;
		if (type.redirect().isPrimaryClassNode()) {
			return scriptClassMembers(ast, type.redirect(), prefix, staticOnly);
		}
		final Class<?> c = Types.box(ast.toClass(type));
		if (c == null) return new ArrayList<>();
		final List<CompletionItem> out = sorted(members(c, prefix, staticOnly));
		if (!staticOnly) {
			for (final Overload m : gdkMethods(c, prefix)) out.add(m.toItem());
		}
		return out;
	}

	/** Members of a class defined in the script itself. */
	private List<CompletionItem> scriptClassMembers(
		final TypedAST ast, final ClassNode type, final String prefix,
		final boolean staticOnly)
	{
		final List<CompletionItem> out = new ArrayList<>();
		// Its properties and public fields, and those it inherits.
		final Set<String> names = new HashSet<>();
		for (ClassNode t = type; t != null; t = t.getSuperClass() == null ? null
			: t.getSuperClass().redirect())
		{
			final List<PropertyNode> properties;
			final List<FieldNode> fields;
			try {
				properties = t.getProperties();
				fields = t.getFields();
			}
			catch (final RuntimeException | LinkageError exc) {
				break; // NB: An unloadable class; its members are unknown.
			}
			for (final PropertyNode p : properties) {
				if (staticOnly && !p.isStatic() || !matches(p.getName(), prefix) ||
					!names.add(p.getName())) continue;
				out.add(field(p.getName(), p.getType().toString(false)));
			}
			for (final FieldNode f : fields) {
				if (!f.isPublic() || f.isSynthetic() || staticOnly && !f.isStatic() ||
					!matches(f.getName(), prefix) || !names.add(f.getName())) continue;
				out.add(field(f.getName(), f.getType().toString(false)));
			}
		}
		// Its public methods, and those it inherits.
		for (final Overload m : classMethods(ast, type, prefix, staticOnly,
			false))
		{
			out.add(m.toItem());
		}
		return sorted(out);
	}

	/** A compiled class's members, as reached through it or an instance. */
	private static List<CompletionItem> members(final Class<?> c,
		final String prefix, final boolean staticOnly)
	{
		return staticOnly ? CompletionItems.staticMembers(c, prefix)
			: CompletionItems.instanceMembers(c, prefix);
	}

	/**
	 * Public methods of a class defined in the script, including those it
	 * inherits (see {@link TypedAST#methodsOf}): by prefix, or exact name.
	 */
	private static List<Overload> classMethods(final TypedAST ast,
		final ClassNode type, final String name, final boolean staticOnly,
		final boolean exact)
	{
		final List<Overload> out = new ArrayList<>();
		for (final MethodNode m : ast.methodsOf(type)) {
			if (!m.isPublic() || staticOnly && !m.isStatic()) continue;
			if (exact ? !m.getName().equals(name) : !matches(m.getName(), name)) {
				continue;
			}
			out.add(methodNode(m.getName(), m).detail(m.getTypeDescriptor()));
		}
		return out;
	}

	/** Classes and subpackages of a package, e.g. after "java.util." */
	private static List<CompletionItem> packageMemberCompletions(
		final String qualifier, final String prefix)
	{
		if (!ClassIndex.isCacheReady()) return new ArrayList<>();
		final String pkg = qualifier.substring(0, qualifier.length() - 1);
		return ClassIndex.findClassNamesForPackage(pkg) //
			.filter(s -> s.lastIndexOf('.') == pkg.length()) //
			.map(s -> s.substring(pkg.length() + 1)) //
			.filter(s -> matches(s, prefix) && !s.contains("$")) //
			.sorted().limit(MAX_CLASSES) //
			.map(s -> item(s, CompletionItemKind.Class, pkg + "." + s)) //
			.collect(Collectors.toList());
	}

	/**
	 * The GDK methods Groovy adds to {@code c}, e.g. {@code each} and
	 * {@code collect} for collections; by prefix.
	 */
	private static List<Overload> gdkMethods(final Class<?> c,
		final String prefix)
	{
		final Map<String, Overload> out = new LinkedHashMap<>();
		for (final MetaMethod m : GroovySystem.getMetaClassRegistry()
			.getMetaClass(c).getMetaMethods())
		{
			if (m.isStatic() || !matches(m.getName(), prefix)) continue;
			final List<Overload.Param> params = new ArrayList<>();
			final Class<?>[] types = m.getNativeParameterTypes();
			for (int i = 0; i < types.length; i++) {
				params.add(new Overload.Param("arg" + i, typeName(types[i])));
			}
			final String signature = typeName(m.getReturnType()) + " " + m
				.getName() + params.stream().map(Overload.Param::type).collect(
					Collectors.joining(", ", "(", ")"));
			// NB: Groovy lists some methods more than once.
			out.putIfAbsent(signature, new Overload(m.getName(), params, typeName(m
				.getReturnType())).detail("GDK: " + signature));
		}
		final List<Overload> sorted = new ArrayList<>(out.values());
		sorted.sort(Comparator.comparing(m -> m.name().toLowerCase(Locale.ROOT)));
		return sorted;
	}

	private static List<CompletionItem> variableCompletions(
		final Map<String, ClassNode> vars, final String prefix)
	{
		final List<CompletionItem> out = new ArrayList<>();
		// Innermost (most recently declared) variables first.
		final List<String> order = new ArrayList<>(vars.keySet());
		Collections.reverse(order);
		for (final String name : order) {
			if (!matches(name, prefix) || name.equals(prefix)) continue;
			final ClassNode type = vars.get(name);
			out.add(variable(name, type != null ? type.toString(false) : "Object"));
		}
		return out;
	}

	/**
	 * The {@link MethodNode}s callable without a receiver at the caret (see
	 * {@link TypedAST#methodsAtCaret()}): as the whole script declares them,
	 * with the caret marked, if it parses (as they may be declared after the
	 * caret); else as declared before the caret.
	 */
	private List<MethodNode> functionsAtCaret(final TypedAST before,
		final String text, final int replaceStart, final int caret)
	{
		// NB: A newline ends the text, in case it ends with a line comment.
		final String code = TypedAST.closeBrackets(TypedAST.markCaret(text
			.substring(0, replaceStart)) + text.substring(caret) + "\n");
		if (code != null) {
			final TypedAST whole = TypedAST.of(code, loader());
			if (whole.isParsed()) return whole.methodsAtCaret();
		}
		return before.methodsAtCaret();
	}

	private static List<CompletionItem> functionCompletions(
		final List<MethodNode> functions, final String prefix)
	{
		final List<CompletionItem> out = new ArrayList<>();
		for (final MethodNode m : functions) {
			// NB: An exact match is kept: its snippet still adds the call's
			// parentheses and arguments.
			if (!matches(m.getName(), prefix)) continue;
			out.add(methodNode(m.getName(), m).detail(m.getTypeDescriptor())
				.toItem());
		}
		return sorted(out);
	}

	/** Groovy's keywords */
	private static Set<String> keywords() {
		// NB: The lexer literals don't contain primitives - we add those ourselves
		final Set<String> out = new TreeSet<>(Arrays.asList("true", "false",
			"boolean", "byte", "char", "short", "int", "long", "float", "double"));
		final Vocabulary v = GroovyLexer.VOCABULARY;
		for (int i = 0; i <= v.getMaxTokenType(); i++) {
			// NB: The vocabulary has every kind of token: keywords, operators and
			// punctuation, which have fixed text (their literal name, quoted, e.g.
			// "'class'"), plus identifiers, strings and numbers, which don't
			// (null). We want just the literals that are words, i.e. keywords
			// (with hyphens, as in "non-sealed").
			final String literal = v.getLiteralName(i);
			if (literal == null) continue;
			final String word = literal.substring(1, literal.length() - 1);
			if (word.matches("[a-z][a-z-]*")) out.add(word);
		}
		return out;
	}

	private static List<CompletionItem> keywordCompletions(final String prefix) {
		return KEYWORDS.stream().filter(k -> k.startsWith(prefix) && !k.equals(
			prefix)).map(k -> item(k, CompletionItemKind.Keyword, null)).collect(
				Collectors.toList());
	}

	/** Class names starting with the prefix, imported on acceptance. */
	private static List<CompletionItem> classCompletions(final Document doc,
		final String prefix)
	{
		if (!Character.isUpperCase(prefix.charAt(0)) || !ClassIndex
			.isCacheReady()) return new ArrayList<>();
		final List<String> classNames = ClassIndex.findSimpleClassNamesStartingWith(
			prefix);
		// Closest matches first: shortest simple name, then alphabetical.
		classNames.sort(Comparator.comparingInt((String cn) -> cn.length() - cn
			.lastIndexOf('.')).thenComparing(Comparator.naturalOrder()));
		final List<CompletionItem> out = new ArrayList<>();
		for (final String className : classNames) {
			if (className.contains("$")) continue;
			final String simpleName = className.substring(className.lastIndexOf(
				'.') + 1);
			final CompletionItem item = item(simpleName, CompletionItemKind.Class,
				className);
			final int at = importOffset(doc.text(), className);
			if (at >= 0) {
				item.setAdditionalTextEdits(Collections.singletonList(insert(doc, at,
					"import " + className + "\n")));
			}
			out.add(item);
			if (out.size() >= MAX_CLASSES) break;
		}
		return out;
	}

	/**
	 * Where to import the given class: after the script's last import (or at
	 * the top); or -1 if no import is needed.
	 */
	private static int importOffset(final String text,
		final String className)
	{
		final String pkg = className.substring(0, Math.max(0, className
			.lastIndexOf('.')));
		// NB: Groovy also imports BigDecimal and BigInteger, by name.
		if (DEFAULT_IMPORTS.contains(pkg + ".") || className.equals(
			"java.math.BigDecimal") || className.equals("java.math.BigInteger"))
		{
			return -1;
		}
		final Pattern imports = Pattern.compile("^\\s*import\\s+(?:static\\s+)?" +
			"([\\w$.]+?)(\\.\\*)?\\s*(?:as\\s+\\w+\\s*)?;?\\s*$", Pattern.MULTILINE);
		final Matcher m = imports.matcher(text);
		int insertAt = 0;
		while (m.find()) {
			final String imported = m.group(1);
			if (imported.equals(className) || m.group(2) != null && imported.equals(
				pkg)) return -1;
			insertAt = m.end() + 1;
		}
		if (insertAt == 0 && text.startsWith("#!")) {
			insertAt = text.indexOf('\n') + 1; // NB: After the shebang.
		}
		return Math.min(insertAt, text.length());
	}

	private static List<CompletionItem> importCompletions(final String token) {
		if (token.isEmpty() || !ClassIndex.isCacheReady()) {
			return new ArrayList<>();
		}
		return ClassIndex.findClassNamesStartingWith(token) //
			.filter(s -> !s.contains("$")) //
			.sorted().limit(MAX_CLASSES) //
			.map(s -> item(s, CompletionItemKind.Module, null)) //
			.collect(Collectors.toList());
	}

	/** The signatures the call may be calling: methods or constructors. */
	private List<Overload> overloads(final TypedAST ast,
		final TypedAST.Call call)
	{
		final List<Overload> out = new ArrayList<>();
		if (call.expression instanceof ConstructorCallExpression) {
			final ClassNode type = call.expression.getType().redirect();
			final Class<?> c = ast.toClass(type);
			if (c != null) out.addAll(Overload.constructors(c));
			else if (type.isPrimaryClassNode()) {
				for (final ConstructorNode ctor : type.getDeclaredConstructors()) {
					out.add(methodNode(type.getNameWithoutPackage(), ctor));
				}
			}
			return out;
		}
		if (call.expression instanceof StaticMethodCallExpression) {
			final StaticMethodCallExpression e =
				(StaticMethodCallExpression) call.expression;
			return Overload.methods(ast.toClass(e.getOwnerType()), e.getMethod(),
				true);
		}
		final MethodCallExpression e = (MethodCallExpression) call.expression;
		final String name = e.getMethodAsString();
		if (name == null) return out;
		if (e.isImplicitThis()) {
			// A method callable at the caret, e.g. a function the script defines;
			// or a GDK method such as println.
			for (final MethodNode m : ast.methodsAtCaret()) {
				if (m.getName().equals(name)) out.add(methodNode(name, m));
			}
			out.addAll(named(gdkMethods(Object.class, name), name));
			return out;
		}
		final Expression receiver = e.getObjectExpression();
		final ClassNode type = TypedAST.typeOf(receiver);
		if (type == null) return out;
		final boolean staticOnly = receiver instanceof ClassExpression;
		if (type.redirect().isPrimaryClassNode()) {
			return classMethods(ast, type.redirect(), name, staticOnly, true);
		}
		final Class<?> c = Types.box(ast.toClass(type));
		if (c == null) return out;
		out.addAll(Overload.methods(c, name, staticOnly));
		if (!staticOnly) out.addAll(named(gdkMethods(c, name), name));
		return out;
	}

	/** The overloads with exactly the given name. */
	private static List<Overload> named(final List<Overload> overloads,
		final String name)
	{
		return overloads.stream().filter(c -> c.name().equals(name)).collect(
			Collectors.toList());
	}

	/** A method defined in the script itself. */
	private static Overload methodNode(final String name, final MethodNode m) {
		final List<Overload.Param> params = new ArrayList<>();
		for (final org.codehaus.groovy.ast.Parameter p : m.getParameters()) {
			params.add(new Overload.Param(p.getName(), p.isDynamicTyped() ? null : p
				.getType().getName()));
		}
		return new Overload(name, params, m.getReturnType().toString(false));
	}

	private static CompletionItem item(final String text,
		final CompletionItemKind kind, final String detail)
	{
		final CompletionItem item = new CompletionItem(text);
		item.setKind(kind);
		item.setInsertText(text);
		item.setDetail(detail);
		return item;
	}

	private static CompletionItem variable(final String name,
		final String type)
	{
		return item(name, CompletionItemKind.Variable, type == null ? name : type +
			" " + name);
	}

	private static CompletionItem field(final String name, final String type) {
		return item(name, CompletionItemKind.Field, type + " " + name);
	}

	private static ClassLoader loader() {
		final ClassLoader loader = Thread.currentThread().getContextClassLoader();
		return loader != null ? loader : GroovyLanguageServer.class
			.getClassLoader();
	}

	/** The offset of a 1-based line and column, as Groovy reports them. */
	private static int offset(final String text, final int line,
		final int column)
	{
		return Positions.offset(text, new Position(Math.max(line - 1, 0), Math
			.max(column - 1, 0)));
	}

	private static boolean matches(final String name, final String prefix) {
		return name.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(
			Locale.ROOT));
	}

	/** Sorts completions by name, case-insensitively (stably). */
	private static List<CompletionItem> sorted(
		final List<CompletionItem> items)
	{
		final List<CompletionItem> out = new ArrayList<>(items);
		out.sort(Comparator.comparing(c -> c.getLabel().toLowerCase(
			Locale.ROOT)));
		return out;
	}

	/**
	 * Gets the name by which Groovy code refers to a class, e.g.
	 * {@code java.util.List} or {@code int[]}; or {@code Object} if it has none
	 * (e.g. an anonymous class).
	 */
	static String typeName(final Class<?> c) {
		final String name = c == null ? null : c.getCanonicalName();
		return name == null ? "Object" : name;
	}

}
