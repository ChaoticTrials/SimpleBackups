package de.melanx.simplebackups.sbk;

import java.util.Arrays;

/**
 * Removes the whitespace between the tokens of a JSON file and nothing else. Strings, numbers and literals are copied
 * byte for byte, so a restored file differs from the original only in that whitespace.
 *
 * <p>Only strict JSON (RFC 8259, UTF-8 without BOM) is accepted. Anything else, such as an empty file, comments,
 * {@code NaN}, single quotes, trailing commas or invalid UTF-8, throws {@link SbkUnconvertibleException}, so the
 * caller stores the file unmodified. Parsing leniently and writing the parsed result instead would change such files.
 *
 * <p>Works directly on the bytes without building a tree, and keeps the nesting on its own stack instead of
 * recursing, so deeply nested files cannot overflow the thread's stack.
 */
@Deprecated(forRemoval = true)
final class JsonMinifier {

    private final byte[] in;
    private final byte[] out;
    private int pos;
    private int outPos;
    // open containers, innermost last: true for an object, false for an array
    private boolean[] stack = new boolean[16];
    private int depth;

    private JsonMinifier(byte[] in) {
        this.in = in;
        this.out = new byte[in.length];
    }

    static byte[] minify(byte[] json) throws SbkUnconvertibleException {
        JsonMinifier minifier = new JsonMinifier(json);
        minifier.document();
        return minifier.outPos == json.length ? json : Arrays.copyOf(minifier.out, minifier.outPos);
    }

    private void document() throws SbkUnconvertibleException {
        // alternates between reading a value and reading what may follow it, so nesting needs no recursion
        boolean valueExpected = true;
        while (true) {
            this.skipWhitespace();
            if (valueExpected) {
                valueExpected = this.value();
                continue;
            }

            if (this.depth == 0) {
                if (this.pos != this.in.length) {
                    throw JsonMinifier.invalid("content after the end of the document");
                }

                return;
            }

            // after a value inside a container: either the next element or the end of the container
            int b = this.next();
            boolean inObject = this.stack[this.depth - 1];
            if (b == ',') {
                this.emit(b);
                if (inObject) {
                    this.skipWhitespace();
                    this.key();
                }

                valueExpected = true;
            } else if (b == (inObject ? '}' : ']')) {
                this.emit(b);
                this.depth--;
            } else {
                throw JsonMinifier.invalid("expected ',' or the end of the " + (inObject ? "object" : "array"));
            }
        }
    }

    /**
     * Reads one value. Scalars are copied completely; of an object or array only the opening bracket (and the first
     * key) is read.
     *
     * @return whether a value follows next, i.e. a non-empty object or array was opened
     */
    private boolean value() throws SbkUnconvertibleException {
        int b = this.peek();
        switch (b) {
            case '{', '[' -> {
                boolean object = b == '{';
                this.emit(this.next());
                this.push(object);
                this.skipWhitespace();
                if (this.peek() == (object ? '}' : ']')) {
                    this.emit(this.next());
                    this.depth--;
                    return false;
                }

                if (object) {
                    this.key();
                }

                return true;
            }
            case '"' -> this.string();
            case 't' -> this.literal("true");
            case 'f' -> this.literal("false");
            case 'n' -> this.literal("null");
            default -> {
                if (b == '-' || (b >= '0' && b <= '9')) {
                    this.number();
                } else {
                    throw JsonMinifier.invalid(b == -1 ? "unexpected end of the document" : "unexpected character");
                }
            }
        }

        return false;
    }

    // "key" :   (the value is read by the caller)
    private void key() throws SbkUnconvertibleException {
        if (this.peek() != '"') {
            throw JsonMinifier.invalid("expected a quoted key");
        }

        this.string();
        this.skipWhitespace();
        if (this.next() != ':') {
            throw JsonMinifier.invalid("expected ':'");
        }

        this.emit(':');
    }

    private void string() throws SbkUnconvertibleException {
        this.emit(this.next()); // opening quote
        while (true) {
            int b = this.next();
            if (b == -1) {
                throw JsonMinifier.invalid("unterminated string");
            } else if (b == '"') {
                this.emit(b);
                return;
            } else if (b == '\\') {
                this.emit(b);
                int escaped = this.next();
                switch (escaped) {
                    case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> this.emit(escaped);
                    case 'u' -> {
                        this.emit(escaped);
                        for (int i = 0; i < 4; i++) {
                            int hex = this.next();
                            if (Character.digit(hex, 16) < 0) {
                                throw JsonMinifier.invalid("invalid \\u escape");
                            }

                            this.emit(hex);
                        }
                    }
                    default -> throw JsonMinifier.invalid("invalid escape");
                }
            } else if (b < 0x20) {
                throw JsonMinifier.invalid("unescaped control character in string");
            } else if (b < 0x80) {
                this.emit(b);
            } else {
                this.utf8Sequence(b);
            }
        }
    }

    /**
     * Copies one multibyte UTF-8 character after checking it: no overlong forms, no surrogates, nothing above
     * U+10FFFF. Decoding replaces invalid bytes, so they would not come back as they were.
     */
    private void utf8Sequence(int lead) throws SbkUnconvertibleException {
        int length;
        int codePoint;
        int min;
        if ((lead & 0xE0) == 0xC0) {
            length = 2;
            codePoint = lead & 0x1F;
            min = 0x80;
        } else if ((lead & 0xF0) == 0xE0) {
            length = 3;
            codePoint = lead & 0x0F;
            min = 0x800;
        } else if ((lead & 0xF8) == 0xF0) {
            length = 4;
            codePoint = lead & 0x07;
            min = 0x10000;
        } else {
            throw JsonMinifier.invalid("invalid UTF-8");
        }

        this.emit(lead);
        for (int i = 1; i < length; i++) {
            int b = this.next();
            if ((b & 0xC0) != 0x80) { // also catches the end of the document (-1)
                throw JsonMinifier.invalid("invalid UTF-8");
            }

            codePoint = (codePoint << 6) | (b & 0x3F);
            this.emit(b);
        }

        if (codePoint < min || codePoint > 0x10FFFF || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            throw JsonMinifier.invalid("invalid UTF-8");
        }
    }

    // -? (0 | [1-9][0-9]*) (\.[0-9]+)? ([eE][+-]?[0-9]+)?
    private void number() throws SbkUnconvertibleException {
        if (this.peek() == '-') {
            this.emit(this.next());
        }

        if (this.peek() == '0') {
            this.emit(this.next());
        } else {
            this.digits();
        }

        if (this.peek() == '.') {
            this.emit(this.next());
            this.digits();
        }

        if (this.peek() == 'e' || this.peek() == 'E') {
            this.emit(this.next());
            if (this.peek() == '+' || this.peek() == '-') {
                this.emit(this.next());
            }

            this.digits();
        }
    }

    // one or more digits
    private void digits() throws SbkUnconvertibleException {
        if (!JsonMinifier.isDigit(this.peek())) {
            throw JsonMinifier.invalid("invalid number");
        }

        while (JsonMinifier.isDigit(this.peek())) {
            this.emit(this.next());
        }
    }

    private void literal(String literal) throws SbkUnconvertibleException {
        for (int i = 0; i < literal.length(); i++) {
            if (this.next() != literal.charAt(i)) {
                throw JsonMinifier.invalid("invalid literal");
            }

            this.emit(literal.charAt(i));
        }
    }

    private void skipWhitespace() {
        while (this.pos < this.in.length) {
            byte b = this.in[this.pos];
            if (b != ' ' && b != '\t' && b != '\n' && b != '\r') {
                return;
            }

            this.pos++;
        }
    }

    private void push(boolean object) {
        if (this.depth == this.stack.length) {
            this.stack = Arrays.copyOf(this.stack, this.depth * 2);
        }

        this.stack[this.depth++] = object;
    }

    private int peek() {
        return this.pos < this.in.length ? this.in[this.pos] & 0xFF : -1;
    }

    private int next() {
        return this.pos < this.in.length ? this.in[this.pos++] & 0xFF : -1;
    }

    private void emit(int b) {
        this.out[this.outPos++] = (byte) b;
    }

    private static boolean isDigit(int b) {
        return b >= '0' && b <= '9';
    }

    private static SbkUnconvertibleException invalid(String reason) {
        return new SbkUnconvertibleException("it is not strict JSON: " + reason);
    }
}
