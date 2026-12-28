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

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Grabs documentation of classes and their members from their javadoc on
 * the web.
 *
 * @author Gabriel Selzer
 */
public class Javadoc {

	/** LRU cache of HTTP request results */
    private static final Map<String, String> PAGES = new LinkedHashMap<>(16, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(final Map.Entry<String, String> eldest) {
          return size() > 8;
      }
    };

	/**
	 * Some javadocs are taken directly from the supertype. These use one of a few
	 * different blocks to denote where the javadoc came from.
	 */
	private static final String[] COPIED_FROM = {
		"<span class=\"description-from-type-label\">", // Java 18+
		"<span class=\"descfrm-type-label\">", // Java 15 to 17
		"<span class=\"descfrmTypeLabel\">" // Java 14-
	};

	/** How many characters of a description to show, at most. */
	private static final int MAX_LENGTH = 800;

	/**
	 * Gets the start of a class's description, from its javadoc: its first
	 * paragraph, as Markdown; or null if it has none known.
	 */
	public static String ofClass(final Class<?> c) {
		final String url = ClassIndex.javadocURL(c);
		if (url == null) return null;
		final String page = fetch(url);
		if (page == null) return null;
		final String html = classDescription(page);
		return html == null ? null : firstParagraphs(toMarkdown(html), 1);
	}

	/**
	 * Gets the start of a member's description, from its class's javadoc: its
	 * first two paragraphs, as Markdown; or null if it has none known.
	 *
	 * @param c The class declaring the member.
	 * @param member The member's anchor in the page: its name and erased,
	 *          fully qualified parameter types, e.g. {@code add(java.lang.Object)}
	 *          or {@code <init>(int)} for methods and constructors (varargs as
	 *          either {@code T[]} or {@code T...}); just its name for fields.
	 *          Or null, for no description.
	 */
	public static String ofMember(final Class<?> c, final String member) {
		if (member == null) return null;
		final String url = ClassIndex.javadocURL(c);
		if (url == null) return null;
		final String page = fetch(url);
		if (page == null) return null;
		final String html = memberDescription(page, member, c.getSimpleName());
		return html == null ? null : firstParagraphs(toMarkdown(html), 2);
	}

	// -- Parsing --

	/**
	 * Gets the HTML of a class's description, from its javadoc page; or null
	 * if it has none. Javadoc 17+ puts it in a section of id
	 * {@code class-description}; 8 to 16, in a div of class
	 * {@code description}.
	 */
	static String classDescription(final String page) {
		int start = page.indexOf("id=\"class-description\"");
		if (start < 0) start = page.indexOf("class=\"description\"");
		return start < 0 ? null : blockWithin(page, start);
	}

	/**
	 * Gets the HTML of a member's description, from its class's javadoc page;
	 * or null if it has none.
	 *
	 * @param member The member's anchor (see {@link #ofMember}).
	 * @param simpleName The simple name of its class, e.g. {@code ArrayList}:
	 *          javadoc 8 names constructors' anchors by it.
	 */
	static String memberDescription(final String page, final String member,
		final String simpleName)
	{
		for (final String anchor : anchors(member)) {
			// NB: Javadoc 9+ writes anchors as ids, with "<init>" escaped...
			int at = page.indexOf("id=\"" + anchor.replace("<", "&lt;").replace(
				">", "&gt;") + "\"");
			// ...and javadoc 8 as names, in its own form.
			if (at < 0) at = page.indexOf("<a name=\"" + javadoc8(anchor,
				simpleName) + "\"");
			if (at >= 0) return blockWithin(page, at);
		}
		return null;
	}

	/**
	 * An anchor as javadoc 8 writes it: its parameters between dashes, arrays
	 * as {@code :A} and constructors by their class's simple name, e.g.
	 * {@code run-java.lang.String-java.lang.Object...-} for
	 * {@code run(java.lang.String,java.lang.Object...)}, {@code size--} for
	 * {@code size()} and {@code ArrayList-int-} for {@code <init>(int)}.
	 */
	private static String javadoc8(final String anchor, final String simpleName) {
		final int open = anchor.indexOf('(');
		if (open < 0) return anchor; // NB: A field's: its name, as it is.
		final String name = anchor.substring(0, open);
		final String params = anchor.substring(open + 1, anchor.length() - 1);
		return (name.equals("<init>") ? simpleName : name) + "-" + params.replace(
			",", "-").replace("[]", ":A") + "-";
	}

	/**
	 * The ways a member's anchor may be written: as given; and, for varargs,
	 * with its last parameter's {@code []} as {@code ...} (as javadoc 8 to 16
	 * writes it) or the other way round (as 17+ does).
	 */
	private static List<String> anchors(final String member) {
		final List<String> anchors = new ArrayList<>();
		anchors.add(member);
		if (member.endsWith("[])")) {
			anchors.add(member.substring(0, member.length() - 3) + "...)");
		}
		else if (member.endsWith("...)")) {
			anchors.add(member.substring(0, member.length() - 4) + "[])");
		}
		return anchors;
	}

	/**
	 * Gets the first description block after a position (e.g. a member's
	 * anchor): its inner HTML. It must come before the end of what holds the
	 * position (a {@code </section>} in javadoc 17+, a {@code </li>} before),
	 * lest, for a member without a description, the next one's be taken.
	 */
	private static String blockWithin(final String page, final int from) {
		final String open = "<div class=\"block\">";
		final int start = page.indexOf(open, from);
		if (start < 0) return null;
		for (final String end : new String[] { "</section>", "</li>" }) {
			final int e = page.indexOf(end, from);
			if (e >= 0 && e < start) return null;
		}
		for (final String label : COPIED_FROM) {
			if (page.startsWith(label, start + open.length())) {
				// This block is denoting the method came from a supertype
				// - the next block is what we want
				return blockWithin(page, start + open.length());
			}
		}
		// NB: Blocks may hold divs of their own.
		int depth = 1;
		int i = start + open.length();
		while (depth > 0) {
			final int nextOpen = page.indexOf("<div", i);
			final int nextClose = page.indexOf("</div>", i);
			if (nextClose < 0) return null; // NB: Malformed.
			if (nextOpen >= 0 && nextOpen < nextClose) {
				depth++;
				i = nextOpen + 4;
			}
			else {
				depth--;
				i = nextClose + 6;
			}
		}
		return page.substring(start + open.length(), i - 6);
	}

	// -- Markdown --

	/**
	 * Converts javadoc HTML to Markdown: paragraphs, line breaks, lists, code
	 * (inline and blocks) and emphasis are kept; links keep their text only (as
	 * their targets are relative to the page); other tags are dropped.
	 * <p>
	 * In code, entities are decoded, as Markdown shows code as it is. Elsewhere,
	 * {@code &lt;}, {@code &gt;} and {@code &amp;} are kept: decoded, a
	 * Markdown renderer might take, e.g., {@code List<String>} for a tag.
	 * </p>
	 */
	static String toMarkdown(final String html) {
		final StringBuilder out = new StringBuilder();
		int pre = 0, code = 0;
		int i = 0;
		final int n = html.length();
		while (i < n) {
			final char c = html.charAt(i);
			if (html.startsWith("<!--", i)) {
				final int end = html.indexOf("-->", i + 4);
				i = end < 0 ? n : end + 3;
			}
			else if (c == '<') {
				final int end = html.indexOf('>', i);
				if (end < 0) break; // NB: Malformed: drop the rest.
				final String tag = html.substring(i + 1, end).trim();
				final boolean closing = tag.startsWith("/");
				final String name = tagName(closing ? tag.substring(1) : tag);
				switch (name) {
					case "p":
					case "ul":
					case "ol":
					case "dl":
					case "blockquote":
					case "table":
						if (pre == 0) paragraph(out);
						break;
					case "br":
					case "dt":
					case "dd":
					case "tr":
						if (pre == 0) newline(out);
						break;
					case "li":
						if (!closing && pre == 0) {
							newline(out);
							out.append("- ");
						}
						break;
					case "pre":
						if (!closing) {
							paragraph(out);
							out.append("```\n");
							pre++;
						}
						else if (pre > 0) {
							newline(out);
							out.append("```");
							paragraph(out);
							pre--;
						}
						break;
					case "code":
					case "tt":
						// NB: In a code block, it already is code.
						if (pre == 0) {
							out.append('`');
							code += closing ? -1 : 1;
						}
						break;
					case "b":
					case "strong":
						if (pre == 0 && code == 0) out.append("**");
						break;
					case "i":
					case "em":
						if (pre == 0 && code == 0) out.append('*');
						break;
					default:
						break; // NB: e.g. a, span: its text only.
				}
				i = end + 1;
			}
			else if (c == '&') {
				final int end = html.indexOf(';', i);
				final String entity = end > i && end - i <= 10 ? html.substring(i,
					end + 1) : null;
				if (entity == null) {
					text(out, "&", pre > 0);
					i++;
				}
				else {
					text(out, decode(entity, pre > 0 || code > 0), pre > 0);
					i = end + 1;
				}
			}
			else {
				text(out, String.valueOf(c), pre > 0);
				i++;
			}
		}
		return tidy(out.toString());
	}

	/** A tag's name, lowercased: e.g. {@code div} of {@code div class="x"}. */
	private static String tagName(final String tag) {
		int end = 0;
		while (end < tag.length() && Character.isLetterOrDigit(tag.charAt(end))) {
			end++;
		}
		return tag.substring(0, end).toLowerCase(Locale.ROOT);
	}

	/**
	 * Decodes an entity, e.g. {@code &quot;} or {@code &#39;}; but, except in
	 * code, keeps those that would make Markdown see a tag (see
	 * {@link #toMarkdown}). An unknown one is kept as it is.
	 */
	private static String decode(final String entity, final boolean inCode) {
		final String name = entity.substring(1, entity.length() - 1);
		switch (name) {
			case "lt":
				return inCode ? "<" : entity;
			case "gt":
				return inCode ? ">" : entity;
			case "amp":
				return inCode ? "&" : entity;
			case "quot":
				return "\"";
			case "apos":
				return "'";
			case "nbsp":
				return " ";
			default:
				break;
		}
		if (name.startsWith("#")) {
			try {
				final int code = name.startsWith("#x") || name.startsWith("#X")
					? Integer.parseInt(name.substring(2), 16) : Integer.parseInt(name
						.substring(1));
				// NB: Not a zero width space (e.g. javadoc's &#8203;).
				if (code == 0x200B) return "";
				final String s = new String(Character.toChars(code));
				return !inCode && (s.equals("<") || s.equals(">") || s.equals("&"))
					? entity : s;
			}
			catch (final IllegalArgumentException exc) {
				return entity;
			}
		}
		return entity;
	}

	/**
	 * Appends text: as it is in a code block; elsewhere, with runs of white
	 * space as one space (none at a line's start), as HTML shows them.
	 */
	private static void text(final StringBuilder out, final String s,
		final boolean pre)
	{
		if (pre) {
			out.append(s);
			return;
		}
		for (int i = 0; i < s.length(); i++) {
			final char c = s.charAt(i);
			if (Character.isWhitespace(c)) {
				final int len = out.length();
				if (len > 0 && out.charAt(len - 1) != ' ' && out.charAt(
					len - 1) != '\n') out.append(' ');
			}
			else out.append(c);
		}
	}

	/** Ends the line, unless it is already ended (or there is none). */
	private static void newline(final StringBuilder out) {
		trimSpaces(out);
		if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
			out.append('\n');
		}
	}

	/** Ends the paragraph: a blank line, unless there is one already. */
	private static void paragraph(final StringBuilder out) {
		newline(out);
		if (out.length() > 1 && out.charAt(out.length() - 2) != '\n') {
			out.append('\n');
		}
	}

	private static void trimSpaces(final StringBuilder out) {
		while (out.length() > 0 && out.charAt(out.length() - 1) == ' ') {
			out.setLength(out.length() - 1);
		}
	}

	/** Trims the Markdown: no blank lines in runs, nor at its ends. */
	private static String tidy(final String markdown) {
		return markdown.replaceAll("[ \\t]+\n", "\n").replaceAll("\n{3,}", "\n\n")
			.trim();
	}

	/**
	 * Keeps the first paragraphs of Markdown, at most {@link #MAX_LENGTH}
	 * characters of them: as many as fit, though at least the first, which is
	 * cut at a word if too long. NB: A code block's blank lines do not end a
	 * paragraph; one cut is closed, as is code cut within a line.
	 */
	static String firstParagraphs(final String markdown, final int count) {
		final List<String> paragraphs = new ArrayList<>();
		final StringBuilder current = new StringBuilder();
		boolean fenced = false;
		for (final String line : markdown.split("\n", -1)) {
			if (line.startsWith("```")) fenced = !fenced;
			if (!fenced && line.isEmpty() && current.length() > 0) {
				paragraphs.add(current.toString());
				current.setLength(0);
				continue;
			}
			if (current.length() > 0) current.append('\n');
			current.append(line);
		}
		if (current.length() > 0) paragraphs.add(current.toString());
		final StringBuilder out = new StringBuilder();
		for (int i = 0; i < Math.min(count, paragraphs.size()); i++) {
			final String p = paragraphs.get(i);
			if (out.length() > 0 && out.length() + 2 + p.length() > MAX_LENGTH) break;
			if (out.length() > 0) out.append("\n\n");
			out.append(p);
		}
		if (out.length() <= MAX_LENGTH) return out.toString();
		// NB: The first paragraph alone is too long: cut it at a word.
		int cut = out.lastIndexOf(" ", MAX_LENGTH);
		if (cut <= 0) cut = MAX_LENGTH;
		final String head = out.substring(0, cut);
		final long fences = head.lines().filter(l -> l.startsWith("```")).count();
		if (fences % 2 == 1) return head + " …\n```"; // NB: Cut in a code block.
		// NB: Cut in code within a line (its fences' backticks are paired).
		if (count(head, '`') % 2 == 1) return head + "` …";
		return head + " …";
	}

	private static int count(final CharSequence s, final char c) {
		int n = 0;
		for (int i = 0; i < s.length(); i++) {
			if (s.charAt(i) == c) n++;
		}
		return n;
	}


    private static String fetch(String s) {
        synchronized (PAGES) {
            if (PAGES.containsKey(s)) {
                return PAGES.get(s);
            }
        }
        HttpURLConnection conn = null;
        try {
            URL url = URI.create(s).toURL();
            conn = (HttpURLConnection) url.openConnection();

            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);

            if (conn.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            final String page;
            try (InputStream in = conn.getInputStream()) {
                page = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            synchronized (PAGES) {
                PAGES.put(s, page);
            }
            return page;
        }
        catch (final IOException | IllegalArgumentException e) {
            // NB: e.g. offline, or timed out: no docs, rather than no hover.
            return null;
        }
        finally {
            // NB: Else it stays open if the request failed, e.g. with a 404.
            if (conn != null) conn.disconnect();
        }
    }
}
