/*-
 * #%L
 * Language Server Protocol bridge for SciJava code intelligence.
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

package org.scijava.lsp.jvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Tests {@link Javadoc}'s parsing, of pages in the layouts of javadoc 17+ and
 * of javadoc 9 to 16 (trimmed from real ones).
 */
public class JavadocTest {

	/** A page as javadoc 17+ writes it. */
	private static final String MODERN = "<main>" +
		"<section class=\"class-description\" id=\"class-description\">" +
		"<dl class=\"notes\"><dt>Type Parameters:</dt><dd><code>E</code></dd></dl>" +
		"<hr><div class=\"type-signature\">public interface List</div>" +
		"<div class=\"block\">An ordered collection.<p> Unlike sets, lists " +
		"allow duplicates.</div></section>" +
		"<section class=\"summary\"><div class=\"block\">Summary.</div></section>" +
		"<section class=\"details\"><ul><li>" +
		"<section class=\"detail\" id=\"add(E)\">" +
		"<h3 id=\"add(java.lang.Object)\">add</h3>" +
		"<div class=\"member-signature\">boolean add(E e)</div>" +
		"<div class=\"block\">Appends the specified element.</div>" +
		"</section></li><li>" +
		"<section class=\"detail\" id=\"clear()\"><h3>clear</h3>" +
		"<div class=\"member-signature\">void clear()</div></section></li><li>" +
		"<section class=\"detail\" id=\"of(E...)\">" +
		"<h3 id=\"of(java.lang.Object[])\">of</h3>" +
		"<div class=\"block\">Returns a list of <code>elements</code>.</div>" +
		"</section></li></ul></section></main>";

	/** A page as javadoc 9 to 16 writes it. */
	private static final String CLASSIC = "<div class=\"contentContainer\">" +
		"<div class=\"description\"><ul class=\"blockList\"><li class=\"blockList\">" +
		"<pre>public class ImagePlus</pre>" +
		"<div class=\"block\">An ImagePlus contains an ImageProcessor.</div>" +
		"</li></ul></div><div class=\"summary\"></div><div class=\"details\">" +
		"<a id=\"&lt;init&gt;(java.lang.String,java.awt.Image)\"><!-- --></a>" +
		"<ul class=\"blockList\"><li class=\"blockList\"><h4>ImagePlus</h4>" +
		"<div class=\"block\">Constructs an ImagePlus.</div></li></ul>" +
		"<a id=\"setTemporary()\"><!-- --></a>" +
		"<ul class=\"blockList\"><li class=\"blockList\"><h4>setTemporary</h4>" +
		"<pre class=\"methodSignature\">public void setTemporary()</pre></li></ul>" +
		"<a id=\"getWidth()\"><!-- --></a>" +
		"<ul class=\"blockList\"><li class=\"blockList\"><h4>getWidth</h4>" +
		"<div class=\"block\">Returns the width <div>in pixels</div>.</div>" +
		"</li></ul>" +
		"<a id=\"format(java.lang.String,java.lang.Object...)\"><!-- --></a>" +
		"<ul class=\"blockList\"><li class=\"blockList\"><h4>format</h4>" +
		"<div class=\"block\">Formats.</div></li></ul>" +
		"<a id=\"TITLE\"><!-- --></a>" +
		"<ul class=\"blockList\"><li class=\"blockList\"><h4>TITLE</h4>" +
		"<div class=\"block\">The title's key.</div></li></ul></div></div>";

	@Test
	public void testClassDescription() {
		assertEquals("An ordered collection.<p> Unlike sets, lists allow " +
			"duplicates.", Javadoc.classDescription(MODERN));
		assertEquals("An ImagePlus contains an ImageProcessor.", Javadoc
			.classDescription(CLASSIC));
		// NB: Without one, not the summary's first block.
		assertNull(Javadoc.classDescription(
			"<section class=\"class-description\" id=\"class-description\"><hr>" +
				"</section><section class=\"summary\"><div class=\"block\">No." +
				"</div></section>"));
	}

	@Test
	public void testMemberDescription() {
		assertEquals("Appends the specified element.", Javadoc.memberDescription(
			MODERN, "add(java.lang.Object)"));
		assertEquals("Constructs an ImagePlus.", Javadoc.memberDescription(
			CLASSIC, "<init>(java.lang.String,java.awt.Image)"));
		assertEquals("The title's key.", Javadoc.memberDescription(CLASSIC,
			"TITLE"));
		// NB: A block may hold divs of its own.
		assertEquals("Returns the width <div>in pixels</div>.", Javadoc
			.memberDescription(CLASSIC, "getWidth()"));
		assertNull(Javadoc.memberDescription(MODERN, "remove(int)"));
	}

	@Test
	public void testMemberWithoutDescription() {
		// NB: Not the next member's.
		assertNull(Javadoc.memberDescription(MODERN, "clear()"));
		assertNull(Javadoc.memberDescription(CLASSIC, "setTemporary()"));
	}

	@Test
	public void testMemberVarargs() {
		// NB: Either way it is written, in either layout.
		for (final String of : new String[] { "of(java.lang.Object[])",
			"of(java.lang.Object...)" })
		{
			assertEquals("Returns a list of <code>elements</code>.", Javadoc
				.memberDescription(MODERN, of));
		}
		for (final String format : new String[] {
			"format(java.lang.String,java.lang.Object[])",
			"format(java.lang.String,java.lang.Object...)" })
		{
			assertEquals("Formats.", Javadoc.memberDescription(CLASSIC, format));
		}
	}

	@Test
	public void testToMarkdown() {
		assertEquals("The `String` class.\n\n**Note:** it is *final*.", Javadoc
			.toMarkdown("The <code>String</code>  class.\n <p>  <b>Note:</b> it " +
				"is <em>final</em>."));
		// NB: Links keep their text; other tags are dropped.
		assertEquals("See `List` for details.", Javadoc.toMarkdown(
			"See <a href=\"List.html\"><code>List</code></a> for <span>details" +
				"</span>."));
		assertEquals("A list:\n\n- one\n- two", Javadoc.toMarkdown(
			"A list:<ul><li>one</li><li>two</li></ul>"));
		assertEquals("Line one\nline two", Javadoc.toMarkdown(
			"Line one<br>line two"));
	}

	@Test
	public void testToMarkdownCode() {
		// NB: A code block keeps its lines and spaces; inline code is not doubled.
		assertEquals("For example:\n\n```\n  String s = \"abc\";\n  s.length();\n" +
			"```", Javadoc.toMarkdown("For example:<pre><code>  String s = " +
				"&quot;abc&quot;;\n  s.length();</code></pre>"));
	}

	@Test
	public void testToMarkdownEntities() {
		// NB: In code, decoded; elsewhere, those Markdown might take for tags
		// are kept.
		assertEquals("A `List<String>` of &lt;names&gt; &amp; more", Javadoc
			.toMarkdown("A <code>List&lt;String&gt;</code> of &lt;names&gt; " +
				"&amp; more"));
		assertEquals("It's \"quoted\" here", Javadoc.toMarkdown(
			"It&#39;s&nbsp;&quot;quoted&quot;&#x20;here"));
		// NB: Javadoc's zero width spaces, e.g. in signatures, are dropped.
		assertEquals("format(x)", Javadoc.toMarkdown("format&#8203;(x)"));
	}

	@Test
	public void testFirstParagraphs() {
		final String md = "One.\n\nTwo.\n\nThree.";
		assertEquals("One.", Javadoc.firstParagraphs(md, 1));
		assertEquals("One.\n\nTwo.", Javadoc.firstParagraphs(md, 2));
		// NB: A code block's blank lines do not end its paragraph.
		assertEquals("```\na\n\nb\n```", Javadoc.firstParagraphs(
			"```\na\n\nb\n```\n\nAfter.", 1));
	}

	@Test
	public void testFirstParagraphsTooLong() {
		final String word = "word ";
		final String longer = word.repeat(300);
		final String cut = Javadoc.firstParagraphs(longer + "\n\nNext.", 2);
		assertTrue(cut.endsWith("word …"), cut);
		assertTrue(cut.length() <= 802, String.valueOf(cut.length()));
		// NB: Code cut within a line, or a code block cut, is closed.
		assertTrue(Javadoc.firstParagraphs("`" + longer + "`", 1).endsWith(
			"` …"));
		assertTrue(Javadoc.firstParagraphs("```\n" + longer + "\n```", 1)
			.endsWith(" …\n```"));
	}
}
