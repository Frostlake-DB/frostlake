/*
 * Copyright 2026 MLorek
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.frostlake.executor.commands;

import java.util.ArrayList;
import java.util.List;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Reads the YAML a listing's manifest is written in: mappings and sequences by indentation, sequences and mappings in
 * brackets, plain and quoted scalars, the literal and folded blocks {@code |} and {@code >}, and comments. Every
 * scalar is read as a text. Anchors, aliases, tags, several documents and plain scalars over several lines are not
 * read: {@link IllegalArgumentException} names the line.
 */
final class YamlText {

    private final List<String> lines = new ArrayList<>();
    private int at;
    private String flow;
    private int flowAt;

    private YamlText(final String text) {
        for (final String line : text.split("\\R", -1)) {
            lines.add(line);
        }
    }

    /**
     * Reads a document.
     *
     * @param text the document
     * @return its value; an empty document is an empty mapping
     */
    static JsonNode read(final String text) {
        final YamlText reader = new YamlText(text);
        reader.skipBlank();
        if (reader.at < reader.lines.size() && "---".equals(reader.lines.get(reader.at).trim())) {
            reader.at++;
            reader.skipBlank();
        }
        if (reader.at == reader.lines.size()) {
            return JsonNodeFactory.instance.objectNode();
        }
        final JsonNode value = reader.block(indent(reader.lines.get(reader.at)));
        reader.skipBlank();
        if (reader.at < reader.lines.size()) {
            throw reader.fault("unexpected text");
        }
        return value;
    }

    private IllegalArgumentException fault(final String what) {
        return new IllegalArgumentException(what + " at line " + (Math.min(at, lines.size() - 1) + 1));
    }

    private void skipBlank() {
        while (at < lines.size() && (lines.get(at).isBlank() || lines.get(at).trim().startsWith("#"))) {
            at++;
        }
    }

    private static int indent(final String line) {
        int indent = 0;
        while (indent < line.length() && line.charAt(indent) == ' ') {
            indent++;
        }
        return indent;
    }

    private static boolean isItem(final String content) {
        return "-".equals(content) || content.startsWith("- ");
    }

    /** The mapping or the sequence whose lines stand at an indentation. */
    private JsonNode block(final int indent) {
        final String first = lines.get(at).substring(indent);
        if (isItem(first)) {
            return sequence(indent);
        }
        if (colon(first) < 0) {
            final String line = first;
            at++;
            return scalarOrFlow(line);
        }
        return mapping(indent);
    }

    private ArrayNode sequence(final int indent) {
        final ArrayNode items = JsonNodeFactory.instance.arrayNode();
        while (true) {
            skipBlank();
            if (at == lines.size() || indent(lines.get(at)) != indent
                    || !isItem(lines.get(at).substring(indent))) {
                requireOutdent(indent);
                return items;
            }
            final String rest = lines.get(at).substring(indent + 1);
            if (rest.isBlank() || rest.trim().startsWith("#")) {
                at++;
                items.add(nested(indent));
            } else if (colon(rest.trim()) >= 0 || isItem(rest.trim())) {
                // The item is a block of its own that starts on the dash's line.
                final int inner = indent + 1 + indent(rest);
                lines.set(at, " ".repeat(inner) + rest.trim());
                items.add(block(inner));
            } else {
                items.add(value(rest.trim(), indent));
            }
        }
    }

    private ObjectNode mapping(final int indent) {
        final ObjectNode entries = JsonNodeFactory.instance.objectNode();
        while (true) {
            skipBlank();
            if (at == lines.size() || indent(lines.get(at)) != indent) {
                requireOutdent(indent);
                return entries;
            }
            final String content = lines.get(at).substring(indent);
            final int colon = colon(content);
            if (colon < 0 || isItem(content)) {
                throw fault("a key and a colon are due");
            }
            final String key = scalar(content.substring(0, colon).trim());
            if (entries.has(key)) {
                throw fault("duplicate key '" + key + "'");
            }
            final String rest = content.substring(colon + 1).trim();
            if (rest.isEmpty() || rest.startsWith("#")) {
                at++;
                skipBlank();
                final boolean itemsBeside = at < lines.size() && indent(lines.get(at)) == indent
                    && isItem(lines.get(at).substring(indent));
                entries.set(key, itemsBeside ? sequence(indent) : nested(indent));
            } else {
                entries.set(key, value(rest, indent));
            }
        }
    }

    /** What stands deeper than an indentation, or null when nothing does. */
    private JsonNode nested(final int indent) {
        skipBlank();
        if (at == lines.size() || indent(lines.get(at)) <= indent) {
            return JsonNodeFactory.instance.nullNode();
        }
        return block(indent(lines.get(at)));
    }

    private void requireOutdent(final int indent) {
        if (at < lines.size() && (indent(lines.get(at)) > indent || lines.get(at).startsWith("\t"))) {
            throw fault("wrong indentation");
        }
    }

    /** A value written on its key's line, or a block it opens there. */
    private JsonNode value(final String written, final int indent) {
        at++;
        final char first = written.charAt(0);
        return first == '|' || first == '>' ? JsonNodeFactory.instance.stringNode(blockText(written, indent))
            : scalarOrFlow(written);
    }

    private JsonNode scalarOrFlow(final String written) {
        final char first = written.charAt(0);
        if (first != '[' && first != '{') {
            return JsonNodeFactory.instance.stringNode(scalar(written));
        }
        // Brackets may close on a later line.
        final StringBuilder text = new StringBuilder(written);
        while (!closes(text) && at < lines.size()) {
            text.append(' ').append(lines.get(at).trim());
            at++;
        }
        flow = text.toString();
        flowAt = 0;
        final JsonNode value = flowValue();
        flowBlank();
        if (flowAt < flow.length() && flow.charAt(flowAt) != '#') {
            at--;
            throw fault("unexpected text");
        }
        return value;
    }

    private static boolean closes(final CharSequence text) {
        int depth = 0;
        char quote = 0;
        for (int i = 0; i < text.length(); i++) {
            final char c = text.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"') {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '[' || c == '{') {
                depth++;
            } else if (c == ']' || c == '}') {
                depth--;
            }
        }
        return depth <= 0;
    }

    private void flowBlank() {
        while (flowAt < flow.length() && flow.charAt(flowAt) == ' ') {
            flowAt++;
        }
    }

    private JsonNode flowValue() {
        flowBlank();
        if (flowAt == flow.length()) {
            throw fault("a value is due");
        }
        final char open = flow.charAt(flowAt);
        if (open != '[' && open != '{') {
            return JsonNodeFactory.instance.stringNode(scalar(flowScalar()));
        }
        final char close = open == '[' ? ']' : '}';
        final ArrayNode items = JsonNodeFactory.instance.arrayNode();
        final ObjectNode entries = JsonNodeFactory.instance.objectNode();
        flowAt++;
        while (true) {
            flowBlank();
            if (flowAt < flow.length() && flow.charAt(flowAt) == close) {
                flowAt++;
                return open == '[' ? items : entries;
            }
            if (open == '[') {
                items.add(flowValue());
            } else {
                final String key = scalar(flowScalar());
                flowBlank();
                if (flowAt == flow.length() || flow.charAt(flowAt) != ':') {
                    throw fault("a colon is due");
                }
                flowAt++;
                entries.set(key, flowValue());
            }
            flowBlank();
            if (flowAt == flow.length() || flow.charAt(flowAt) != ',' && flow.charAt(flowAt) != close) {
                throw fault("a comma or a closing bracket is due");
            }
            if (flow.charAt(flowAt) == ',') {
                flowAt++;
            }
        }
    }

    private String flowScalar() {
        final int start = flowAt;
        final char quote = flow.charAt(start);
        if (quote == '"' || quote == '\'') {
            flowAt = closing(flow, start) + 1;
            return flow.substring(start, flowAt);
        }
        while (flowAt < flow.length() && ",]}".indexOf(flow.charAt(flowAt)) < 0
                && !(flow.charAt(flowAt) == ':' && (flowAt + 1 == flow.length() || flow.charAt(flowAt + 1) == ' '))) {
            flowAt++;
        }
        return flow.substring(start, flowAt).trim();
    }

    /** The place of the quote that closes the one at a place. */
    private int closing(final String text, final int start) {
        final char quote = text.charAt(start);
        for (int i = start + 1; i < text.length(); i++) {
            if (quote == '"' && text.charAt(i) == '\\') {
                i++;
            } else if (text.charAt(i) == quote) {
                if (quote == '\'' && i + 1 < text.length() && text.charAt(i + 1) == quote) {
                    i++;
                } else {
                    return i;
                }
            }
        }
        throw fault("a quote does not close");
    }

    /** The colon that ends a line's key, or -1 when the line has none. */
    private int colon(final String content) {
        int i = 0;
        if (content.startsWith("\"") || content.startsWith("'")) {
            i = closing(content, 0) + 1;
        } else if (content.startsWith("[") || content.startsWith("{")) {
            return -1;
        }
        for (; i < content.length(); i++) {
            if (content.charAt(i) == ':' && (i + 1 == content.length() || content.charAt(i + 1) == ' ')) {
                return i;
            }
            if (content.charAt(i) == '#' && i > 0 && content.charAt(i - 1) == ' ') {
                return -1;
            }
        }
        return -1;
    }

    /** A scalar's text: quotes read, a comment after it dropped. */
    private String scalar(final String written) {
        if (written.isEmpty()) {
            return "";
        }
        final char first = written.charAt(0);
        if (first != '"' && first != '\'') {
            if ("&*!%@`".indexOf(first) >= 0) {
                throw fault("'" + first + "' is not read");
            }
            final int comment = written.indexOf(" #");
            return (comment < 0 ? written : written.substring(0, comment)).trim();
        }
        final int end = closing(written, 0);
        final String rest = written.substring(end + 1).trim();
        if (!rest.isEmpty() && !rest.startsWith("#")) {
            throw fault("unexpected text after a quoted value");
        }
        final String body = written.substring(1, end);
        if (first == '\'') {
            return body.replace("''", "'");
        }
        final StringBuilder out = new StringBuilder();
        for (int i = 0; i < body.length(); i++) {
            final char c = body.charAt(i);
            if (c != '\\') {
                out.append(c);
                continue;
            }
            i++;
            final char escaped = body.charAt(i);
            switch (escaped) {
                case 'n':
                    out.append('\n');
                    break;
                case 't':
                    out.append('\t');
                    break;
                case 'r':
                    out.append('\r');
                    break;
                case '"':
                case '\\':
                case '/':
                    out.append(escaped);
                    break;
                default:
                    throw fault("the escape '\\" + escaped + "' is not read");
            }
        }
        return out.toString();
    }

    /** The text of a literal or a folded block, whose lines stand deeper than the key's. */
    private String blockText(final String header, final int indent) {
        final boolean folded = header.charAt(0) == '>';
        final String chomping = scalar(header.substring(1).trim());
        if (!chomping.isEmpty() && !"-".equals(chomping) && !"+".equals(chomping)) {
            at--;
            throw fault("the block's header is not read");
        }
        final List<String> text = new ArrayList<>();
        int inner = -1;
        while (at < lines.size()) {
            final String line = lines.get(at);
            if (!line.isBlank()) {
                if (indent(line) <= indent) {
                    break;
                }
                if (inner < 0) {
                    inner = indent(line);
                }
                if (indent(line) < inner) {
                    throw fault("wrong indentation");
                }
            }
            text.add(line.isBlank() ? "" : line.substring(inner));
            at++;
        }
        int end = text.size();
        while (end > 0 && text.get(end - 1).isEmpty()) {
            end--;
        }
        final StringBuilder out = new StringBuilder();
        for (int i = 0; i < end; i++) {
            if (i > 0) {
                out.append(folded && !text.get(i).isEmpty() && !text.get(i - 1).isEmpty() ? ' ' : '\n');
            }
            out.append(text.get(i));
        }
        if (end > 0 && !"-".equals(chomping)) {
            out.append('\n');
        }
        return out.toString();
    }
}
