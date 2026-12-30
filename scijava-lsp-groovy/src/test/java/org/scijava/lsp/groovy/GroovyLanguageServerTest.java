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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import groovy.grape.Grape;
import groovy.grape.GrapeEngine;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.script.ScriptContext;
import javax.script.ScriptEngine;
import javax.script.SimpleScriptContext;

import org.codehaus.groovy.control.CompilerConfiguration;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.services.LanguageServer;
import org.junit.jupiter.api.*;
import org.scijava.Context;
import org.scijava.lsp.*;
import org.scijava.lsp.jvm.ClassIndex;
import org.scijava.plugin.Plugin;
import org.scijava.script.AbstractScriptLanguage;
import org.scijava.script.ScriptLanguage;

/**
 * Tests {@link GroovyLanguageServer}
 *
 * @author Gabriel Selzer
 */
public class GroovyLanguageServerTest {

	/** A test fixture: a script language whose scripts are plain Groovy. */
	private static final ScriptLanguage TEST_LANGUAGE =
		new AbstractScriptLanguage()
	{

		@Override
		public ScriptEngine getScriptEngine() {
			return null;
		}
	};

	/** Gives access to the engine {@link Grape} grabs with. */
	private static final class GrapeAccess extends Grape {

		/** Replaces the engine, returning the previous one (null if unset). */
		static GrapeEngine swap(final GrapeEngine engine) {
			synchronized (Grape.class) {
				final GrapeEngine previous = instance;
				instance = engine;
				return previous;
			}
		}
	}

	/** Records whether its constructor was called. */
	public static class ConstructorProbe {

		private static volatile boolean constructed;

		public ConstructorProbe() {
			constructed = true;
		}
	}

	/** Has a getter that analyzing a script must not call. */
	public static class GetterProbe {

		public static int getStrategy() {
			System.setProperty("scijava.scriptRan", "ran");
			return 0;
		}
	}

	private static Context context;

	@BeforeAll
	public static void startContext() {
		context = new Context(LanguageServerService.class);
	}

	@AfterAll
	public static void disposeContext() {
		context.dispose();
	}

	@Test
	public void testCompleteMembersOfInferredTypes() {
		assertTrue(complete("def s = 'hello'\ns.toUpp").contains("toUpperCase"));
		// Types flow through method calls...
		assertTrue(complete("def x = new ArrayList()\n" +
			"def y = x.subList(0, 1)\ny.isEm").contains("isEmpty"));
		assertTrue(complete("'abc'.toUpperCase().trim().len").contains("length"));
		// ...and through closures.
		assertTrue(complete("[1, 2].collect { it * 2 }.isEm").contains(
			"isEmpty"));
		// Inherited members are included.
		assertTrue(complete("def x = new ArrayList()\nx.containsA").contains(
			"containsAll"));
	}

	@Test
	public void testCompleteMembersOfDeclaredTypes() {
		// Variables' declared types, whatever they're assigned...
		assertTrue(complete("List items = null\nitems.isEm").contains("isEmpty"));
		assertTrue(complete("CharSequence cs = 'abc'\ncs.subSeq").contains(
			"subSequence"));
		// ...and parameters' too.
		assertTrue(complete("def shout(String s) {\n  s.toUpp").contains(
			"toUpperCase"));
	}

	/**
	 * Variables assigned without a declaration ({@code x = ...}) are not local
	 * variables but script bindings. The static type checker sees as
	 * dynamic (of unknown type) so {@link TypedAST} types them itself.
	 */
	@Test
	public void testCompleteMembersOfBindings() {
		// Variables assigned without a declaration are typed as assigned...
		assertTrue(complete("z = \"abc\"\nz.toU").contains("toUpperCase"));
		assertTrue(complete("z = new ArrayList()\ny = z.subList(0, 1)\ny.isEm")
			.contains("isEmpty"));
		// ...as last assigned.
		final List<String> reassigned = complete(
			"z = 'abc'\nz = new File('a')\nz.getN");
		assertTrue(reassigned.contains("getName"));
		// ...and offered with their type.
		final List<CompletionItem> items = items("zed = 'abc'\nx = ze");
		final CompletionItem zed = items.stream().filter(c -> "zed".equals(c
			.getLabel())).findFirst().orElse(null);
		assertTrue(zed != null, String.valueOf(labels(items)));
		assertEquals("java.lang.String zed", zed.getDetail());
		// Likewise those assigned together.
		assertTrue(complete("(y, z) = [1, 'abc']\nz.toU").contains("toUpperCase"));
		assertTrue(items("(yak, zed) = [1, 'abc']\nx = ze").stream().anyMatch(
			c -> "java.lang.String zed".equals(c.getDetail())));
	}

	@Test
	public void testDiagnoseProblems() throws Exception {
		// Syntax errors, and unresolvable classes: errors, where they are.
		assertEquals(Collections.singletonList("Error@1:11-12 Unexpected input: '+'"),
			problems("sigma = 1.5\ndef x = (1 +\n"));
		assertEquals(Collections.singletonList(
			"Error@0:0-14 unable to resolve class foo.Bar"), problems(
				"import foo.Bar\nx = 1\n"));
		assertEquals(Collections.singletonList(
			"Error@0:0-9 unable to resolve class Foo"), problems("new Foo()\n"));
		// Members a known type lacks: warnings, also through calls and bindings.
		assertEquals(Collections.singletonList(
			"Warning@1:0-24 Cannot find matching method java.lang.String#fooBar()."),
			problems("def s = 'abc'\ns.toUpperCase().fooBar()\n"));
		assertEquals(Collections.singletonList(
			"Warning@1:0-10 Cannot find matching method java.lang.String#fooBar()."),
			problems("z = 'abc'\nz.fooBar()\n"));
		assertEquals(Collections.singletonList(
			"Warning@1:0-5 No such property: nme for class: java.io.File"), problems(
				"def f = new File('a')\nf.nme\n"));
		// Dynamic code, which Groovy resolves when the script runs: nothing.
		for (final String fine : new String[] { "x = 1\nprintln x\n",
			"def m = [:]\nm.foo = 1\nprintln m.foo\n",
			"def o = something()\no.foo()\n", "def c = { it * 2 }\nc(3)\n",
			"def x\nx = 'a'\nx.size()\n", "[1, 2].collect { it }.sum()\n",
			"class A { def go() { bar() } }\n" })
		{
			assertEquals(Collections.emptyList(), problems(fine), fine);
		}
	}

	@Test
	public void testDiagnoseUndeclaredVariables() throws Exception {
		// Never given: an error, where it is used.
		assertEquals(Collections.singletonList(
			"Error@0:0-1 The variable [b] is undeclared."), problems("b\n"));
		assertEquals(Collections.singletonList(
			"Error@0:8-22 The variable [undefinedThing] is undeclared."), problems(
				"println undefinedThing\n"));
		// Used before it is assigned, by code that runs as it is written.
		assertEquals(Collections.singletonList(
			"Error@0:8-9 The variable [b] is undeclared."), problems(
				"println b\nb = 1\n"));
		assertEquals(Collections.singletonList(
			"Error@0:4-5 The variable [b] is undeclared."), problems("b = b + 1\n"));

		// Defined in a closure
		assertEquals(Collections.singletonList(
				"Error@1:8-9 The variable [b] is undeclared."), problems("def c = {b = 1}\nprintln b"));
		// Defined in a method
		assertEquals(Collections.singletonList(
				"Error@1:8-9 The variable [b] is undeclared."), problems("def c() {b = 1}\nprintln b"));
		// Given by then: nothing.
		for (final String fine : new String[] { "b = 1\nprintln b\n",
			"b = something()\nprintln b\n", "(a, b) = [1, 2]\nprintln a + b\n",
			// Assignments within assignments.
			"a = b = 1\nprintln a + b\n", "c = { b = 1 }\nc()\n",
			"b = 1\nb = 'x'\nprintln b.length()\n",
			// Closures and methods may run once the script assigned it.
			"def show() { println b }\nb = 1\nshow()\n",
			"def c = { println b }\nb = 1\nc()\n",
			"def c = {b = 1\nprintln b}\n"})
		{
			assertEquals(Collections.emptyList(), problems(fine), fine);
		}
	}

	@Test
	public void testDiagnoseUndeclaredVariablesOfLiveInterpreter()
		throws Exception
	{
		final ScriptContext live = new SimpleScriptContext();
		live.setAttribute("injected", 1, ScriptContext.ENGINE_SCOPE);
		// NB: Not declared for the server, but where the script runs has it.
		live.setAttribute("__hidden", 1, ScriptContext.ENGINE_SCOPE);
		final Environment env = new Environment().withLive(live);
		assertEquals(Collections.emptyList(), problems(env,
			"println injected\nprintln __hidden\n"));
		assertEquals(Collections.singletonList(
			"Error@0:8-15 The variable [missing] is undeclared."), problems(env,
				"println missing\n"));
	}

	/**
	 * Analyzing a script must not grab its dependencies: that would access the
	 * network, and could run downloaded code, for a script merely being edited.
	 */
	@Test
	public void testAnalysisDoesNotGrab() throws Exception {
		// NB: Without Ivy, as here, Groovy would silently grab nothing. So record
		// the calls to a fake engine, which needs no network either.
		final List<String> calls = Collections.synchronizedList(
			new ArrayList<>());
		final GrapeEngine engine = (GrapeEngine) Proxy.newProxyInstance(
			GrapeEngine.class.getClassLoader(), new Class<?>[] {
				GrapeEngine.class }, (proxy, method, args) -> {
					calls.add(method.getName());
					return null;
				});
		final GrapeEngine original = GrapeAccess.swap(engine);
		try {
			final String grab = "@Grab('com.example:foo:1.0')\n";
			for (final String header : new String[] { grab,
				"@GrabResolver(name='r', root='http://localhost/')\n" + grab,
				"@Grapes([@Grab('com.example:foo:1.0')])\n",
				"@groovy.lang.Grab('com.example:foo:1.0')\n",
				"import groovy.lang.Grab as G\n@G('com.example:foo:1.0')\n" })
			{
				final String code = header + "def s = 'hello'\n";
				problems(code);
				// The rest of the script is still analyzed.
				assertTrue(complete(code + "s.toUpp").contains("toUpperCase"),
					header);
				assertEquals(Collections.emptyList(), calls, header);
			}
		}
		finally {
			GrapeAccess.swap(original);
		}
	}

	/**
	 * Analyzing a script must not run its code, as {@code @ASTTest} would. But
	 * Groovy's other transformations must still run, even beside it.
	 */
	@Test
	public void testAnalysisRunsOnlySafeTransformations() throws Exception {
		final String closure = "{ System.setProperty('scijava.scriptRan', 'ran') }";

		final String plain = "import groovy.transform.ASTTest\n" +
			"@ASTTest(value=" + closure + ")\n" +
			"def f() { 1 }\n";
		assertDoesNotRun(plain);

		final String aliased = "import groovy.transform.ASTTest as T\n" +
			"@T(value=" + closure + ")\n" +
			"def f() { 1 }\n";
		assertDoesNotRun(aliased);

		final String qualifiedName = "@groovy.transform.ASTTest(value=" + closure +
			")\n" +
			"def f() { 1 }\n";
		assertDoesNotRun(qualifiedName);

		// Within another annotation, which the compiler replaces with it.
		final String collected = "import groovy.transform.*\n" +
			"@ASTTest(value=" + closure + ")\n" +
			"@AnnotationCollector\n" +
			"@interface Foo {}\n" +
			"@Foo\n" +
			"def f() { 1 }\n";
		assertDoesNotRun(collected);

		// Beside @ASTTest, members made by other transformations are completed.
		final String blocked = "@groovy.transform.ASTTest(value={ 1 })\n" +
			"def f() { 1 }\n";

		final String singleton = blocked +
			"@Singleton class A {}\n" +
			"A.getInst";
		assertTrue(complete(singleton).contains("getInstance"), singleton);

		final String delegate = blocked +
			"class A { @Delegate List l = [] }\n" +
			"new A().isEm";
		assertTrue(complete(delegate).contains("isEmpty"), delegate);

		final String bindable = blocked +
			"@groovy.beans.Bindable class A { int x }\n" +
			"new A().addProp";
		assertTrue(complete(bindable).contains("addPropertyChangeListener"),
			bindable);

		final String field = blocked +
			"@groovy.transform.Field String s = 'a'\n" +
			"s.toUpp";
		assertTrue(complete(field).contains("toUpperCase"), field);
	}

	/**
	 * Groovy evaluates some annotations' arguments while compiling. Analyzing a
	 * script must not run code within them.
	 */
	@Test
	public void testAnalysisDoesNotRunAnnotationArguments() throws Exception {
		final String call = "System.setProperty('scijava.scriptRan', 'ran')";

		final String mode = "import groovy.transform.*\n" +
			"@AnnotationCollector(mode=" + call + ")\n" +
			"@interface Foo {}\n" +
			"@Foo\n" +
			"def f() { 1 }\n";
		assertDoesNotRun(mode);

		final String processor = "import groovy.transform.*\n" +
			"@AnnotationCollector(processor=" + call + ")\n" +
			"@interface Foo {}\n" +
			"@Foo\n" +
			"def f() { 1 }\n";
		assertDoesNotRun(processor);

		final String strategy = "def f(@DelegatesTo(value=String, strategy=" +
			call + ".length()) Closure c) { 1 }\n" +
			"f { length() }\n";
		assertDoesNotRun(strategy);

		// A property's name may be computed, which runs the code within it.
		final String computedName = "import groovy.transform.*\n" +
			"@AnnotationCollector(mode=AnnotationCollectorMode.\"${" + call +
			"}\")\n" +
			"@interface Foo {}\n" +
			"@Foo\n" +
			"def f() { 1 }\n";
		assertDoesNotRun(computedName);

		// What looks like a constant may be a getter.
		final String getter = "def f(@DelegatesTo(value=String, strategy=" +
			GetterProbe.class.getCanonicalName() + ".strategy) Closure c) { 1 }\n" +
			"f { length() }\n";
		assertDoesNotRun(getter);

		// Plain arguments still work, e.g. to complete members of the delegate.
		final String plain = "def f(@DelegatesTo(value=String, " +
			"strategy=Closure.DELEGATE_FIRST) Closure c) { 1 }\n" +
			"f { delegate.toUpp";
		assertTrue(complete(plain).contains("toUpperCase"), plain);
	}

	/**
	 * Some annotations' arguments name a class for Groovy to use while compiling,
	 * e.g. {@link groovy.transform.builder.Builder#builderStrategy()}. Groovy
	 * instantiates that class before checking that it is of the right type, so
	 * {@code @Builder(builderStrategy=java.util.Timer)} would start a thread.
	 * <p>
	 * Analyzing a script must not do so, except for Groovy's own classes. Here,
	 * {@link ConstructorProbe} takes the place of {@code Timer}, recording when
	 * any instance has been created.
	 * </p>
	 */
	@Test
	public void testAnalysisDoesNotInstantiateNamedClasses() throws Exception {
		final String type = ConstructorProbe.class.getCanonicalName();

		final String processor = "import groovy.transform.*\n" +
			"@AnnotationCollector(processor='" + ConstructorProbe.class.getName() +
			"')\n" +
			"@interface Foo {}\n" +
			"@Foo\n" +
			"def f() { 1 }\n";
		assertDoesNotInstantiate(processor);

		final String builder = "import groovy.transform.builder.*\n" +
			"@Builder(builderStrategy=" + type + ")\n" +
			"class A { int x }\n";
		assertDoesNotInstantiate(builder);

		final String handler = "import groovy.transform.*\n" +
			"@PropertyOptions(propertyHandler=" + type + ")\n" +
			"@TupleConstructor\n" +
			"class A { int x }\n";
		assertDoesNotInstantiate(handler);

		final String closureParams = "import groovy.transform.stc.*\n" +
			"def f(@ClosureParams(" + type + ") Closure c) { 1 }\n" +
			"f { x -> x }\n";
		assertDoesNotInstantiate(closureParams);

		// Groovy's own classes still work.
		final String simpleBuilder = "import groovy.transform.builder.*\n" +
			"@Builder(builderStrategy=SimpleStrategy)\n" +
			"class A { int size }\n" +
			"new A().setSi";
		assertTrue(complete(simpleBuilder).contains("setSize"), simpleBuilder);

		final String fromString = "import groovy.transform.stc.*\n" +
			"def f(@ClosureParams(value=FromString, options='String') Closure c) " +
			"{ 1 }\n" +
			"f { it.toUpp";
		assertTrue(complete(fromString).contains("toUpperCase"), fromString);
	}

	/** Transformations not known to be safe are replaced by one doing nothing. */
	@Test
	public void testTransformLoaderAllowlist() throws Exception {
		try (final TransformLoader loader = new TransformLoader(getClass()
			.getClassLoader(), new CompilerConfiguration()))
		{
			assertEquals(TransformLoader.NoOp.class, loader.loadClass(
				"groovy.grape.GrabAnnotationTransformation"));
		}
	}

	/**
	 * Grabbed classes are not available for the analysis. Scripts that use
	 * grabbed classes should not be given diagnoses for using grabbed classes.
	 */
	@Test
	public void testDiagnoseGrabbedClasses() throws Exception {
		final String plainGrab = "@Grab('com.example:foo:1.0')\n" +
			"import com.example.Foo\n" +
			"Foo f = new Foo()\n" +
			"f.go()\n" +
			"Foo.bar()\n";
		assertEquals(Collections.emptyList(), problems(plainGrab), plainGrab);

		final String grapes = "@Grapes([@Grab('com.example:foo:1.0')])\n" +
			"import com.example.Foo\n" +
			"Foo f = new Foo()\n" +
			"f.go()\n" +
			"Foo.bar()\n";
		assertEquals(Collections.emptyList(), problems(grapes), grapes);

		final String aliasedGrab = "import groovy.lang.Grab as G\n" +
			"@G('com.example:foo:1.0')\n" +
			"import com.example.Foo\n" +
			"Foo f = new Foo()\n" +
			"f.go()\n" +
			"Foo.bar()\n";
		assertEquals(Collections.emptyList(), problems(aliasedGrab), aliasedGrab);

		// The annotation need not be on an import.
		final String grabOnMethod = "import com.example.Foo\n" +
			"@Grab('com.example:foo:1.0')\n" +
			"def go() { new Foo() }\n";
		assertEquals(Collections.emptyList(), problems(grabOnMethod), grabOnMethod);

		// Classes need not be imported by name
		final String starImport = "@Grab('com.example:foo:1.0')\n" +
			"import com.example.*\n" +
			"def f = new Foo()\n" +
			"f.go()\n" +
			"Foo.bar()\n";
		assertEquals(Collections.emptyList(), problems(starImport), starImport);

		// Classes need not be imported at all.
		final String qualifiedName = "@Grab('com.example:foo:1.0')\n" +
			"def f = new com.example.Foo()\n" +
			"f.go()\n" +
			"f.name\n";
		assertEquals(Collections.emptyList(), problems(qualifiedName), qualifiedName);
		final String staticImport = "@Grab('com.example:foo:1.0')\n" +
			"import static com.example.Foo.*\n" +
			"bar(1)\n";
		assertEquals(Collections.emptyList(), problems(staticImport), staticImport);

		// Problems that have nothing to do with grabbed classes remain.
		final String unrelated = "@Grab('com.example:foo:1.0')\n" +
			"import com.example.*\n" +
			"'abc'.fooBar()\n" +
			"println missing\n";
		assertEquals(Arrays.asList(
			"Warning@2:0-14 Cannot find matching method java.lang.String#fooBar().",
			"Error@3:8-15 The variable [missing] is undeclared."), problems(
				unrelated), unrelated);
	}

	/**
	 * Ensure callables identified by the language server are returned as
	 * snippets, including parameters ({@code ${1:...}})
	 */
	@Test
	public void testCompleteCallablesAsSnippets() {
		// No parameters: the whole call is inserted, e.g. "toUpperCase()".
		final CompletionItem upper = items("def s = 'x'\ns.toUpp").stream().filter(
			c -> c.getLabelDetails() != null && "()".equals(c.getLabelDetails()
				.getDetail())).findFirst().orElse(null);
		assertTrue(upper != null);
		assertEquals("toUpperCase()", upper.getTextEdit().getLeft().getNewText());
		// A parameter: a tab stop for it, "toUpperCase(${1:...})".
		final CompletionItem locale = items("def s = 'x'\ns.toUpp").stream().filter(
			c -> "(java.util.Locale arg0)".equals(c.getLabelDetails().getDetail()) ||
				c.getLabelDetails().getDetail().startsWith("(java.util.Locale "))
			.findFirst().orElse(null);
		assertTrue(locale != null);
		assertTrue(locale.getTextEdit().getLeft().getNewText().startsWith(
			"toUpperCase(${1:"));
	}

	@Test
	public void testCompleteStaticMembers() {
		final List<String> texts = complete("Math.ma");
		assertTrue(texts.contains("max"));
		// Only static members of a class.
		assertTrue(complete("Integer.parseI").contains("parseInt"));
		// Integer.intValue is not static
		assertFalse(complete("Integer.intV").contains("intValue"));
	}

	/**
	 * The Groovy SDK adds some methods - ensure a small sampling show up in
	 * autocomplete
	 */
	@Test
	public void testCompleteGdkMethods() {
		assertTrue(complete("[1, 2, 3].coll").contains("collect"));
		assertTrue(complete("def s = 'abc'\ns.rev").contains("reverse"));
		assertTrue(complete("new File('x').eachL").contains("eachLine"));
		final CompletionItem each = items("[1, 2, 3].eac").stream().filter(
			c -> c.getLabel().equals("each")).findFirst().orElse(null);
		assertTrue(each != null && each.getDetail().startsWith("GDK"));
	}

	@Test
	public void testCompleteMembersOfClassesDefinedInScript() {
		final List<String> texts = complete("class Foo {\n" + //
			"  int bar\n" + //
			"  String baz() { 'x' }\n" + //
			"}\n" + //
			"def f = new Foo()\n" + //
			"f.ba");
		assertTrue(texts.contains("bar"), texts.toString());
		assertTrue(texts.contains("baz"), texts.toString());
		// Including what they inherit: from classes the script declares, however
		// far up...
		final String classes = "class A { def quux() {} }\n" +
			"class B extends A {}\nclass C extends B {}\ndef c = new C()\n";
		final List<String> declared = complete(classes + "c.quu");
		assertTrue(declared.contains("quux"), declared.toString());
		// ...and from compiled classes, Object included
		final String list = "class A extends ArrayList {}\n" +
			"class B extends A {}\ndef b = new B()\n";
		final List<String> compiled = complete(list + "b.ensureCap");
		assertTrue(compiled.contains("ensureCapacity"), compiled.toString());
		final List<String> object = complete(classes + "c.toStr");
		assertTrue(object.contains("toString"), object.toString());
		// But only public methods, as they're called from outside the class
		final List<String> hidden = complete(list + "b.removeRa");
		assertFalse(hidden.contains("removeRange"), hidden.toString());
	}

	@Test
	public void testCompleteVariablesInScope() {
		assertTrue(complete("def greeting = 'hi'\ndef x = gree").contains(
			"greeting"));
		// Closure parameters are visible inside the closure...
		assertTrue(complete("[1].each { item ->\n  ite").contains("item"));
		// ...but not variables declared in a closure that has ended.
		assertFalse(complete("[1].each { def inner = it }\ninn").contains(
			"inner"));
		// Nor variables declared after the caret.
		assertFalse(complete("def a = lat").contains("later"));
		// For loop variables are visible in the loop.
		assertTrue(complete("for (element in [1, 2]) {\n  elem").contains(
			"element"));
	}

	@Test
	public void testCompleteInIncompleteCode() {
		// Unclosed brackets before the caret.
		assertTrue(complete("def s = 'x'\nif (true) {\n  s.toUpp").contains(
			"toUpperCase"));
		assertTrue(complete("def s = 'x'\nprintln(s.toUpp").contains(
			"toUpperCase"));
		// Unresolvable classes do not prevent type inference.
		assertTrue(complete("def z = new NoSuchClass()\ndef s = 'x'\ns.toUpp")
			.contains("toUpperCase"));
		// A syntax error above the caret: the caret's line is still analyzed.
		assertTrue(complete("def a = (]\n'abc'.toUpp").contains("toUpperCase"));
	}

	@Test
	public void testCompleteKeywords() {
		// keywords get completed
		assertTrue(complete("ret").contains("return"));
		// primitives get completed
		assertTrue(complete("tr").contains("true"));
		assertTrue(complete("do").contains("double"));
	}

	@Test
	public void testCompleteAfterNumbers() {
		// A decimal being typed is not completed.
		assertTrue(complete("def x = 1.").isEmpty());
		assertTrue(complete("def x = 1.5").isEmpty());
		// But numbers are objects, whose members are.
		assertTrue(complete("5.ti").contains("times"));
		assertTrue(complete("def x = 1.5.ro").contains("round"));
	}

	@Test
	public void testCompleteClassNamesWithAutoImport() {
		ClassIndex.ensureCache();
		final CompletionItem atomic = items("def a = new AtomicInt").stream()
			.filter(c -> c.getLabel().equals("AtomicInteger")).findFirst().orElseThrow();
		assertEquals(1, atomic.getAdditionalTextEdits().size());
		assertEquals("import java.util.concurrent.atomic.AtomicInteger\n", atomic
			.getAdditionalTextEdits().get(0).getNewText());
		// Already imported (or imported by default): no edit.
		final CompletionItem list = items("def a = new ArrayLis").stream().filter(
			c -> c.getLabel().equals("ArrayList")).findFirst().orElse(null);
		assertTrue(list != null && list.getAdditionalTextEdits() == null);
		assertEquals(null, importAt("import java.util.concurrent.atomic.*\n" +
			"def a = new AtomicInt"));
		// Inserted after the last import, or else at the top (after a shebang).
		assertEquals("1:0", importAt("import java.io.File\nx = 1\n" +
			"def a = new AtomicInt"));
		assertEquals("0:0", importAt("x = 1\ndef a = new AtomicInt"));
		assertEquals("1:0", importAt("#!/usr/bin/env groovy\n" +
			"def a = new AtomicInt"));
	}

	@Test
	public void testCompleteImports() {
		ClassIndex.ensureCache();
		// The whole name is completed, as it's replaced.
		assertTrue(complete("import java.util.concurrent.atomic.AtomicInt")
			.contains("java.util.concurrent.atomic.AtomicInteger"));
	}

	@Test
	public void testCompleteQualifiedClassNames() {
		ClassIndex.ensureCache();
		// In code: a package's classes, by their names in it.
		assertTrue(complete("java.util.concurrent.atomic.AtomicInt").contains(
			"AtomicInteger"));
	}

	@Test
	public void testCompleteNothingInStringsAndComments() {
		assertTrue(complete("def s = 'a.b.").isEmpty());
		assertTrue(complete("// s.toUpp").isEmpty());
		assertTrue(complete("/* x.").isEmpty());
	}

	@Test
	public void testCompleteInterpreterBindings() throws Exception {
		// Code typed into a running interpreter: its variables, by their values'
		// types.
		final ScriptContext live = new SimpleScriptContext();
		live.setAttribute("injected", new ArrayList<String>(),
			ScriptContext.ENGINE_SCOPE);
		final List<String> texts = labels(items(session(new Environment().withLive(
			live)), "injected.si"));
		assertTrue(texts.contains("size"), texts.toString());
		// Variables it gains later, though the code is the same.
		try (ScriptSession session = session(new Environment().withLive(live))) {
			final String code = "later.si";
			assertFalse(labels(session.completion(code, code.length()).get(30,
				TimeUnit.SECONDS).getItems()).contains("size"));
			live.setAttribute("later", new ArrayList<String>(),
				ScriptContext.ENGINE_SCOPE);
			assertTrue(labels(session.completion(code, code.length()).get(30,
				TimeUnit.SECONDS).getItems()).contains("size"));
		}
	}

	@Test
	public void testSignatureHelpRanksOverloads() {
		// A decimal (a BigDecimal) fits the floating-point overloads, which come
		// first; the integral ones do not. The caret is in the second argument.
		final SignatureHelp max = help("Math.max(1.5, ");
		assertEquals(Integer.valueOf(1), max.getActiveParameter());
		assertEquals("[double, float, int, long]", describe(max));
		// An integer fits the integral overloads, and converts to the others.
		assertEquals("[int, long, double, float]", describe(help(
			"Math.max(1, 2")));
		// Nothing typed yet: all overloads.
		assertEquals(4, help("Math.max(").getSignatures().size());
		// Arguments' types come from the analysis, e.g. of variables.
		final SignatureHelp indexOf = help("def s = 'abc'\ndef c = 'b'\n" +
			"s.indexOf(c, ");
		assertEquals("java.lang.String", describe(indexOf).replaceAll(
			"^\\[([^,]*),.*", "$1"));
		// Constructors, and the script's own functions.
		assertTrue(describe(help("new StringBuilder(")).contains(
			"java.lang.String"));
		final SignatureHelp area = help("def area(int w, int h) { w * h }\n" +
			"area(3, ");
		assertEquals("[int]", describe(area));
		// The innermost call, and none outside calls.
		assertEquals(Integer.valueOf(0), help("Math.max(Math.abs(")
			.getActiveParameter());
		assertNull(help("def x = 1"));
	}

	@Test
	public void testCompleteArguments() {
		// In a call's arguments: the variables fitting the parameter first.
		final List<CompletionItem> items = items(
			"def a = new ArrayList()\ndef s = 'x'\nCollections.sort(");
		assertEquals("a", items.get(0).getLabel());
		assertEquals(Boolean.TRUE, items.get(0).getPreselect());
		// Ensure variables that do not fit show up later
		assertTrue(labels(items).contains("s"));
	}

	@Test
	public void testCompleteScriptFunctions() {
		final String foo = "def foo() {\n  println 'hi'\n}\n";
		// Completable after declaration
		final List<String> after = complete(foo + "x = 1\nfo");
		assertTrue(after.contains("foo"), String.valueOf(after));
		// Completable within its own body (e.g. a recursive call)
		final List<String> inside = complete("def foo() {\n  fo");
		assertTrue(inside.contains("foo"), String.valueOf(inside));
		// Completable before its declaration, as Groovy can call it from there
		final List<String> before = completeAt("fo|\n" + foo);
		assertTrue(before.contains("foo"), String.valueOf(before));
		// ...including inside a block
		final List<String> block = completeAt("if (true) {\n  fo|\n}\n" + foo);
		assertTrue(block.contains("foo"), String.valueOf(block));
		// ...but not if what follows the caret doesn't parse
		final List<String> broken = completeAt("fo|\n" + foo + "x = (1 +]\n");
		assertFalse(broken.contains("foo"), String.valueOf(broken));
		// Completable when its whole name is typed, as the snippet still adds the
		// call's arguments
		final CompletionItem whole = items("def foo(int n) { n }\nfoo").stream()
			.filter(c -> c.getLabel().equals("foo")).findFirst().orElse(null);
		assertTrue(whole != null);
		assertTrue(whole.getTextEdit().getLeft().getNewText().startsWith(
			"foo(${1:"), whole.getTextEdit().getLeft().getNewText());
		// Completable on its own line
		final List<String> same = completeAt("def foo() { fo| }\n");
		assertTrue(same.contains("foo"), String.valueOf(same));
		// Completable after its declaration, even if the caret's line is
		// unfinished (so the whole script doesn't parse)
		final List<String> open = completeAt(foo +
			"println(fo|\ndef bar() {}\n");
		assertTrue(open.contains("foo"), String.valueOf(open));
		assertFalse(open.contains("bar"), String.valueOf(open));
		// Deliberately don't offer `run` and `main` completions
		final List<String> generated = items(foo + "ru").stream().filter(
			c -> c.getLabel().equals("run")).map(c -> c.getLabelDetails()
				.getDetail()).collect(Collectors.toList());
		assertFalse(generated.contains("()"), String.valueOf(generated));
		final List<String> main = complete(foo + "mai");
		assertFalse(main.contains("main"), String.valueOf(main));
		// But what the script class inherits from groovy.lang.Script is offered
		final List<String> inherited = complete(foo + "printl");
		assertTrue(inherited.contains("println"), String.valueOf(inherited));
		// Not completable within a class's methods: the class is not the script
		// class, so calling a script function from there fails when it runs
		final List<String> inClass = completeAt(foo +
			"class C {\n  def bar() {\n    fo|\n  }\n}\n");
		assertFalse(inClass.contains("foo"), String.valueOf(inClass));
		// ...even when the class is declared before the function
		final List<String> classBefore = completeAt(
			"class C {\n  def bar() {\n    fo|\n  }\n}\n" + foo);
		assertFalse(classBefore.contains("foo"), String.valueOf(classBefore));
		// But completable within an anonymous class in the script, whose outer
		// class is the script class...
		final String anon = "def r = new Runnable() {\n  void run() {\n" +
			"    %s|\n  }\n}\n";
		final List<String> inAnon = completeAt(foo + String.format(anon, "fo"));
		assertTrue(inAnon.contains("foo"), String.valueOf(inAnon));
		// ...though still without the methods Groovy generates for the script
		final List<String> anonMain = completeAt(foo + String.format(anon, "ma"));
		assertFalse(anonMain.contains("main"), String.valueOf(anonMain));
	}

	@Test
	public void testCompleteNothingInDeclaredNames() {
		// The name a declaration declares is new: nothing completes it.
		final String foo = "def foo() {}\n";
		for (final String keyword : new String[] { "class", "interface", "enum",
			"trait", "record", "@interface" })
		{
			final List<String> texts = completeAt(foo + keyword + " fo|");
			assertTrue(texts.isEmpty(), keyword + ": " + texts);
		}
		// ...whether of a type, a method, or a variable
		final List<String> method = completeAt(foo + "def fo|() {}\n");
		assertTrue(method.isEmpty(), String.valueOf(method));
		final List<String> variable = completeAt(foo + "def fo|");
		assertTrue(variable.isEmpty(), String.valueOf(variable));
		final List<String> modified = completeAt(foo + "static def fo|");
		assertTrue(modified.isEmpty(), String.valueOf(modified));
		// Even if the declaration is indented, or nested in another
		final List<String> nested = completeAt(foo + "class C {\n  class Fo|");
		assertTrue(nested.isEmpty(), String.valueOf(nested));
		// But the types it extends or implements are completed
		final List<String> parent = completeAt("class C extends ArrayLis|");
		assertTrue(parent.contains("ArrayList"), String.valueOf(parent));
	}

	@Test
	public void testCompleteClassMethodsWithinClass() {
		// A class's methods are completable within its own methods...
		final List<String> own = completeAt("class C {\n  def baz() {}\n" +
			"  def bar() {\n    ba|\n  }\n}\n");
		assertTrue(own.contains("baz"), String.valueOf(own));
		// ...including those declared after the caret...
		final List<String> later = completeAt("class C {\n  def bar() {\n" +
			"    ba|\n  }\n  def baz() {}\n}\n");
		assertTrue(later.contains("baz"), String.valueOf(later));
		// ...and those inherited from classes the script declares...
		final List<String> inherited = completeAt("class A { def qux() {} }\n" +
			"class B extends A {\n  def bar() {\n    qu|\n  }\n}\n");
		assertTrue(inherited.contains("qux"), String.valueOf(inherited));
		// ...and those inherited from compiled classes, Object included,
		// protected ones too (they're called from within the class)...
		final String list = "class B extends ArrayList {\n  def bar() {\n" +
			"    %s|\n  }\n}\n";
		final List<String> compiled = completeAt(String.format(list, "ensureCap"));
		assertTrue(compiled.contains("ensureCapacity"), String.valueOf(compiled));
		final List<String> object = completeAt(String.format(list, "toStr"));
		assertTrue(object.contains("toString"), String.valueOf(object));
		final List<String> prot = completeAt(String.format(list, "removeRa"));
		assertTrue(prot.contains("removeRange"), String.valueOf(prot));
		// ...but not their private ones...
		final List<String> priv = completeAt(String.format(list, "grow"));
		assertFalse(priv.contains("grow"), String.valueOf(priv));
		// ...but not in the script's own code.
		final List<String> outside = completeAt("class C { def baz() {} }\nba|\n");
		assertFalse(outside.contains("baz"), String.valueOf(outside));
	}

	@Test
	public void testSignatureHelpForCallsWithinClasses() {
		// A class's own methods...
		assertEquals("[int]", describe(help("class C {\n  def baz(int a) {}\n" +
			"  def bar() {\n    baz(")));
		// ...and those it inherits from compiled classes...
		assertEquals("[int]", describe(help("class B extends ArrayList {\n" +
			"  def bar() {\n    ensureCapacity(")));
		// ...also when called on an instance...
		assertEquals("[int]", describe(help("class B extends ArrayList {}\n" +
			"def b = new B()\nb.ensureCapacity(")));
		// ...but not the script's functions, which it cannot call.
		assertNull(help("def foo(int a) {}\nclass C {\n  def bar() {\n    foo("));
	}

	@Test
	public void testHoverVariable() {
		final String text = "a = \"abc\"";
		Hover hover = hover(text, new Position(0, 0));
		assertEquals(new Range(new Position(0, 0), new Position(0, 1)), hover.getRange());
		assertEquals("java.lang.String a", declaration(hover));
	}

	@Test
	public void testHoverMultipleAssignment() {
		final String text = "def (a, b) = [1, \"x\"]\na\nb\n";
		// ...Test the hover of each variable...
		assertEquals("int a", declaration(hover(text, new Position(0, 5))));
		assertEquals("java.lang.String b", declaration(hover(text, new Position(0, 8))));
		// ...and the code after them.
		assertEquals("int a", declaration(hover(text, new Position(1, 0))));
		assertEquals("java.lang.String b", declaration(hover(text, new Position(2,
				0))));
	}

	@Test
	public void testHoverMultipleAssignmentOfBindings() {
		final String text = "(a, b) = [1, \"x\"]\na\nb\n";
		assertEquals("int a", declaration(hover(text, new Position(0, 1))));
		assertEquals("java.lang.String b", declaration(hover(text, new Position(0,
				4))));
		assertEquals("int a", declaration(hover(text, new Position(1, 0))));
		assertEquals("java.lang.String b", declaration(hover(text, new Position(2,
				0))));
		// NB: Swapped, each takes the other's type.
		final String swapped = "a = 1\nb = 'x'\n(a, b) = [b, a]\na\nb\n";
		assertEquals("java.lang.String a", declaration(hover(swapped,
			new Position(3, 0))));
		assertEquals("int b", declaration(hover(swapped, new Position(4, 0))));
		// Assert no hover information given on erroneous bindings
		assertNull(hover("(a, b) = [1]\nb\n", new Position(1, 0)));
		assertNull(hover("(a, b) = [*[1, 2], 'x']\nb\n", new Position(1, 0)));
		assertNull(hover("l = [1, 2]\na = 'x'\n(a, b) = l\na\n", new Position(3,
			0)));
	}

	@Test
	public void testHoverClass() {
		final String text = "import java.util.List\na=List.of(1, 2)";
		final Hover hover = hover(text, new Position(1, 3)); // On top of "List"
		assertEquals(new Range(new Position(1, 2), new Position(1, 6)), hover.getRange());
		final List<String> expected = Arrays.asList(
			"public interface java.util.List<E>\nextends java.util.Collection<E>", // Java 20-
			"public interface java.util.List<E>\nextends java.util.SequencedCollection<E>" // Java 21+
		);
		final String actual = declaration(hover);
		assertTrue(expected.stream().anyMatch(actual::equals));
	}

	@Test
	public void testHoverClassDefinedInScript() {
		final String text = "class C {}\nC c = new C()";
		Hover hover = hover(text, new Position(1, 0)); // On top of "C" declaration
		assertEquals(new Range(new Position(1, 0), new Position(1, 1)), hover.getRange());
		assertEquals("public class C", declaration(hover));
	}

	@Test
	public void testHoverMethod() {
		final String text = "'abc'.toUpperCase()";
		final Hover hover = hover(text, new Position(0, 8));
		assertEquals(new Range(new Position(0, 6), new Position(0, 17)), hover
			.getRange());
		assertEquals("public java.lang.String java.lang.String.toUpperCase()",
			declaration(hover));
	}

	@Test
	public void testHoverMethodOfGroovy() {
		// NB: A GDK method, on the type it extends.
		final Hover hover = hover("[1, 2].each { }", new Position(0, 8));
		assertEquals("public java.util.List<T> java.util.List.each(" +
			"groovy.lang.Closure)", declaration(hover));
	}

	@Test
	public void testHoverFunctionOfScript() {
		final String text = "def area(int w, h) { w * h }\narea(1, 2)\n";
		final Hover hover = hover(text, new Position(1, 1));
		assertEquals(new Range(new Position(1, 0), new Position(1, 4)), hover
			.getRange());
		assertEquals("def area(int w, h)", declaration(hover));
	}

	@Test
	public void testHoverStaticallyImportedMethod() {
		final String text = "import static java.lang.Math.max\nmax(1, 2)\n";
		final Hover hover = hover(text, new Position(1, 1));
		assertEquals(new Range(new Position(1, 0), new Position(1, 3)), hover
			.getRange());
		assertEquals("public static int java.lang.Math.max(int, int)", declaration(hover));
	}

	@Test
	public void testHoverMethodUnresolved() {
		// NB: Neither the call's method, nor the blanks between its arguments.
		assertNull(hover("x.foo()", new Position(0, 3)));
		assertNull(hover("'abc'.split( ',' )", new Position(0, 12)));
	}

	@Test
	public void testHoverProperty() {
		final String text = "class Shape { String name }\ns = new Shape()\n" +
			"println s.name\n";
		final Hover hover = hover(text, new Position(2, 11));
		assertEquals(new Range(new Position(2, 10), new Position(2, 14)), hover
			.getRange());
		assertEquals("java.lang.String Shape.name", declaration(hover));
	}

	@Test
	public void testHoverPropertyOfGetter() {
		final Hover hover = hover("'abc'.bytes", new Position(0, 7));
		assertEquals("byte[] java.lang.String.bytes", declaration(hover));
	}

	@Test
	public void testHoverStaticField() {
		final Hover hover = hover("x = Math.PI", new Position(0, 9));
		assertEquals("double java.lang.Math.PI", declaration(hover));
	}

	@Test
	public void testHoverPropertyUnresolved() {
		assertNull(hover("x.foo", new Position(0, 3)));
	}

	@Test
	public void testHoverConstructor() {
		final String text = "class Square { Square(int n) {} }\n" +
			"s = new Square(4)\n";
		final Hover hover = hover(text, new Position(1, 5)); // On "new"
		assertEquals(new Range(new Position(1, 4), new Position(1, 14)), hover
			.getRange());
		assertEquals("public Square(int n)", declaration(hover));
		// NB: On the class's name, the class.
		assertEquals("public class Square", declaration(hover(text, new Position(1, 10))));
	}

	@Test
	public void testHoverConstructorOfJava() {
		final Hover hover = hover("x = new ArrayList(3)", new Position(0, 4));
		assertEquals("public java.util.ArrayList(int)", declaration(hover));
	}

	@Test
	public void testHoverParameter() {
		final String text = "def area(int w, h) { w * h }";
		final Hover hover = hover(text, new Position(0, 13)); // On "w"
		assertEquals(new Range(new Position(0, 9), new Position(0, 14)), hover
			.getRange());
		assertEquals("int w", declaration(hover));
		// NB: Untyped, so nothing to say.
		assertNull(hover(text, new Position(0, 16)));
	}

	@Test
	public void testHoverParameterOfClosure() {
		// NB: Its type inferred from what the closure is given to.
		final Hover hover = hover("['a'].each { x -> println x }",
			new Position(0, 13));
		assertEquals("java.lang.String x", declaration(hover));
	}

	@Test
	public void testHoverVariableOfForLoop() {
		final Hover hover = hover("for (String y in ['a']) {}",
			new Position(0, 12));
		assertEquals("java.lang.String y", declaration(hover));
	}

	@Test
	public void testHoverFunctionDeclaration() {
		final String text = "def area(int w, h) {\n  w * h\n}\n";
		final Hover hover = hover(text, new Position(0, 5));
		assertEquals(new Range(new Position(0, 4), new Position(0, 8)), hover
			.getRange());
		assertEquals("def area(int w, h)", declaration(hover));
		// NB: Not anywhere in the method, e.g. its body's blanks.
		assertNull(hover(text, new Position(1, 0)));
	}

	@Test
	public void testHoverMethodDeclaration() {
		final String text = "class Square {\n  String describe(int n) { 'x' }\n" +
			"  Square(int n) {}\n}\n";
		assertEquals("public java.lang.String Square.describe(int n)",
			declaration(hover(text, new Position(1, 12))));
		assertEquals("public Square(int n)", declaration(hover(text,
			new Position(2, 3))));
	}

	@Test
	public void testHoverTypes() {
		final String string = "public final class java.lang.String";
		// NB: A generic argument, within the type it is of.
		assertStarts(string, "List<String> xs = []", 0, 6);
		assertStarts("public interface java.util.List<E>", "List<String> xs = []",
			0, 1);
		assertStarts(string, "x = new ArrayList<String>()", 0, 19);
		assertStarts(string, "def greet(String name) {}", 0, 11);
		assertStarts(string, "String greet() { 'hi' }", 0, 2);
		assertStarts(string, "for (String y in ['a']) {}", 0, 6);
		assertStarts(string, "class Shape { String name }", 0, 15);
		assertStarts(string, "String[] xs = []", 0, 2);
		assertStarts("public abstract class java.lang.Number", "x = (Number) 1", 0,
			6);
		assertStarts("public final class java.lang.Long", "x = 2 as Long", 0, 10);
		assertStarts("public class java.io.IOException",
			"try {} catch (IOException e) {}", 0, 16);
		final String supers = "class Shape {}\ninterface Named {}\n" +
			"class Square extends Shape implements Named {}\n";
		assertStarts("public class Shape", supers, 2, 22);
		assertStarts("public interface Named", supers, 2, 40);
	}

	@Test
	public void testHoverJavadoc() {
		// NB: Javadoc can only be added when we can reach javadoc.scijava.org
		assumeTrue(canReachJavadoc(), "javadoc.scijava.org is unreachable");
		final String value = hover("x = ArrayList", new Position(0, 4))
			.getContents().getRight().getValue();
		assertTrue(value.contains("\n---\nResizable-array implementation"), value);
	}

	@Test
	public void testHoverMethodJavadoc() {
		// NB: The docs come from javadoc.scijava.org, so need it reachable.
		assumeTrue(canReachJavadoc(), "javadoc.scijava.org is unreachable");
		// Methods, by their parameters' erased types (e.g. E as Object)...
		assertDocs("Appends the specified element", hover(
			"x = new ArrayList<String>()\nx.add('y')", new Position(1, 3)));
		// ...varargs included...
		assertDocs("Returns a formatted string", hover("String.format('%s', 1)",
			new Position(0, 9)));
		// ...and constructors.
		assertDocs("Constructs an empty list with the specified initial capacity",
			hover("x = new ArrayList(3)", new Position(0, 4)));
	}

	@Test
	public void testHoverPropertyJavadoc() {
		// NB: The docs come from javadoc.scijava.org, so need it reachable.
		assumeTrue(canReachJavadoc(), "javadoc.scijava.org is unreachable");
		// Fields, by their name...
		assertDocs("The `double` value that is closer than any other to", hover(
			"x = Math.PI", new Position(0, 9)));
		// ...and properties, by their getter.
		assertDocs("Encodes this `String` into a sequence of bytes", hover(
			"'abc'.bytes", new Position(0, 7)));
	}

	@Test
	public void testHoverPropertyJavadocLink() {
		assertJavadocLink(Math.class, hover("x = Math.PI", new Position(0, 9)));
		assertJavadocLink(String.class, hover("'abc'.bytes", new Position(0,
			7)));
		// NB: Inherited, so on the page of the class declaring it.
		assertJavadocLink(Object.class, hover("x = new ArrayList()\nx.class",
			new Position(1, 3)));
		// NB: A map's key, not isEmpty(); and a property the script declares.
		assertFalse(hover("Map<String, Integer> m = [:]\nm.empty", new Position(
			1, 3)).getContents().getRight().getValue().contains("Javadoc"));
		assertFalse(hover("class Shape { String name }\nnew Shape().name",
			new Position(1, 13)).getContents().getRight().getValue().contains(
				"Javadoc"));
	}

	@Test
	public void testHoverJavadocLink() {
		final String value = hover("x = ArrayList", new Position(0, 4))
			.getContents().getRight().getValue();
		assertTrue(value.endsWith("\n\n[Javadoc](" + ClassIndex.javadocURL(
			java.util.ArrayList.class) + ")"), value);
		// NB: Nor for a GDK method, nor a class the script declares.
		assertFalse(hover("[1, 2].each { }", new Position(0, 8)).getContents()
			.getRight().getValue().contains("Javadoc"));
		assertFalse(hover("class C {}\nC c = null", new Position(1, 0))
			.getContents().getRight().getValue().contains("Javadoc"));
	}

	@Test
	public void testHoverAbstractClass() {
		final String text = "x = AbstractList";
		final Hover hover = hover(text, new Position(0, 4));
		assertEquals("public abstract class java.util.AbstractList<E>\n" +
			"extends java.util.AbstractCollection<E>\n" +
			"implements java.util.List<E>", declaration(hover));
	}

	@Test
	public void testHoverInterfaceDefinedInScript() {
		final String text = "interface Shape {}\nShape s = null";
		final Hover hover = hover(text, new Position(1, 0));
		assertEquals("public interface Shape", declaration(hover));
	}

	// -- Helper methods --

	/** Asserts the hover at a position of the code starts as expected. */
	private static void assertStarts(final String expected, final String code,
		final int line, final int character)
	{
		final Hover hover = hover(code, new Position(line, character));
		assertTrue(hover != null && declaration(hover).startsWith(expected), () ->
			code + " @" + line + ":" + character + ": " + (hover == null ? null
				: declaration(hover)));
	}

	/** Asserts a hover's documentation starts as expected. */
	private static void assertDocs(final String expected, final Hover hover) {
		final String value = hover.getContents().getRight().getValue();
		assertTrue(value.contains("\n---\n" + expected), value);
	}

	private static void assertJavadocLink(final Class<?> expected,
		final Hover hover)
	{
		final String value = hover.getContents().getRight().getValue();
		assertTrue(value.endsWith("\n\n[Javadoc](" + ClassIndex.javadocURL(
			expected) + ")"), value);
	}

	/** A hover's text before any javadoc link that follows it. */
	private static String declaration(final Hover hover) {
		final String value = hover.getContents().getRight().getValue();
		final String open = "```groovy\n";
		assertTrue(value.startsWith(open), value);
		return value.substring(open.length(), value.indexOf("\n```", open
			.length()));
	}

	/** A session about plain Groovy, with a server of its own. */
	private static ScriptSession session(final Environment env) {
		final LanguageServerService servers = context.service(
			LanguageServerService.class);
		return env.live().map(live -> new ScriptSession(servers, TEST_LANGUAGE,
			live)).orElseGet(() -> new ScriptSession(servers, TEST_LANGUAGE));
	}

	/**
	 * Asserts that analyzing the code finds no problems, and does not set the
	 * system property {@code scijava.scriptRan}, which the code would if run.
	 */
	private static void assertDoesNotRun(final String code) throws Exception {
		System.clearProperty("scijava.scriptRan");
		try {
			assertEquals(Collections.emptyList(), problems(code), code);
			assertNull(System.getProperty("scijava.scriptRan"), code);
		}
		finally {
			System.clearProperty("scijava.scriptRan");
		}
	}

	/** Asserts that analyzing the code does not create a {@link ConstructorProbe}. */
	private static void assertDoesNotInstantiate(final String code)
		throws Exception
	{
		ConstructorProbe.constructed = false;
		problems(code);
		assertFalse(ConstructorProbe.constructed, code);
	}

	/** The problems found in a script, e.g. {@code Error@0:4-6 message}. */
	private static List<String> problems(final String code) throws Exception {
		return problems(new Environment(), code);
	}

	/** As {@link #problems(String)}, of a script run where given. */
	private static List<String> problems(final Environment env,
		final String code) throws Exception
	{
		final CompletableFuture<List<Diagnostic>> heard =
			new CompletableFuture<>();
		final List<Diagnostic> found;
		try (ScriptSession session = session(env)) {
			session.setDiagnosticsListener(heard::complete);
			session.update(code);
			found = heard.get(20, TimeUnit.SECONDS);
		}
		return found.stream().map(d -> d.getSeverity() + "@" + d.getRange().getStart()
				.getLine() + ":" + d.getRange().getStart().getCharacter() + "-" + d
					.getRange().getEnd().getCharacter() + " " + d.getMessage().getLeft())
			.collect(Collectors.toList());
	}

	/**
	 * Where completing {@code AtomicInteger} at the end of the code imports it
	 * ({@code line:character}), or null if it doesn't.
	 */
	private static String importAt(final String code) {
		ClassIndex.ensureCache();
		final CompletionItem atomic = items(code).stream().filter(c -> c
			.getLabel().equals("AtomicInteger")).findFirst().orElseThrow();
		if (atomic.getAdditionalTextEdits() == null) return null;
		final Position at = atomic.getAdditionalTextEdits().get(0).getRange()
			.getStart();
		return at.getLine() + ":" + at.getCharacter();
	}

	private static SignatureHelp help(final String code) {
		try (ScriptSession session = session(new Environment())) {
			return session.signatureHelp(code, code.length()).get(30,
				TimeUnit.SECONDS);
		}
		catch (final Exception exc) {
			throw new RuntimeException(exc);
		}
	}

	private static Hover hover(final String code, final Position caret) {
		try (ScriptSession session = session(new Environment())) {
			return session.hover(code, Positions.offset(code, caret)).get(30,
					TimeUnit.SECONDS);
		}
		catch (final Exception exc) {
			throw new RuntimeException(exc);
		}
	}

	/** Each signature's first parameter type, in order. */
	private static String describe(final SignatureHelp help) {
		return help.getSignatures().stream().map(s -> {
			final String first = s.getParameters().isEmpty() ? "()" : s
				.getParameters().get(0).getLabel().getLeft();
			final String type = first.contains(" ") ? first.substring(0, first
				.lastIndexOf(' ')) : first;
			return type;
		}).collect(Collectors.toList()).toString();
	}

	private static List<CompletionItem> items(final String code) {
		return items(session(new Environment()), code);
	}

	private static List<CompletionItem> items(final ScriptSession session,
		final String code)
	{
		return items(session, code, code.length());
	}

	private static List<CompletionItem> items(final ScriptSession session,
		final String code, final int caret)
	{
		try (ScriptSession s = session) {
			final List<CompletionItem> items = new ArrayList<>(s.completion(
				code, caret).get(30, TimeUnit.SECONDS).getItems());
			items.sort((a, b) -> a.getSortText().compareTo(b.getSortText()));
			return items;
		}
		catch (final Exception exc) {
			throw new RuntimeException(exc);
		}
	}

	private static List<String> complete(final String code) {
		return labels(items(code));
	}

	/** Completes at the caret, marked in the code by {@code |}. */
	private static List<String> completeAt(final String marked) {
		final int caret = marked.indexOf('|');
		final String code = marked.substring(0, caret) + marked.substring(caret +
			1);
		return labels(items(session(new Environment()), code, caret));
	}

	private static List<String> labels(final List<CompletionItem> items) {
		return items.stream().map(CompletionItem::getLabel).collect(Collectors
			.toList());
	}

	private static boolean canReachJavadoc() {
		try (Socket s = new Socket()) {
			s.connect(new InetSocketAddress("javadoc.scijava.org", 443), 2000);
			return true;
		}
		catch (final IOException exc) {
			return false;
		}
	}

	@Plugin(type = ScriptDialect.class)
	public static class TestDialect implements ScriptDialect {

		@Override
		public boolean supports(final ScriptLanguage language) {
			return language == TEST_LANGUAGE;
		}

		@Override
		public String outputLanguage() {
			return "test";
		}

		@Override
		public Header header(final Map<String, Variable> variables) {
			// NB: As scripting-groovy's dialect does: full names need no imports.
			final List<String> declarations = new ArrayList<>();
			variables.forEach((name, v) -> declarations.add(GroovyLanguageServer
				.typeName(v.type()) + " " + name));
			return new Header(String.join("; ", declarations), Collections
				.emptySet());
		}
	}

	@Plugin(type = LanguageServerPlugin.class)
	public static class TestServers implements LanguageServerPlugin {

		@Override
		public boolean supports(final String language) {
			return "test".equals(language);
		}

		@Override
		public LanguageServer create(final String language,
			final Environment environment)
		{
			return new GroovyLanguageServer(environment);
		}
	}
}
