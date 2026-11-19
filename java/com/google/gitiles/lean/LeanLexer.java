// Copyright (C) 2026 Google Inc. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.gitiles.lean;

import static java.util.Objects.requireNonNull;

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.annotation.Nullable;

/**
 * Stateless Lean 4 lexical helpers: source normalization, literal matchers, bracket/attribute
 * scanning, comment/string stripping, block-comment helpers, and per-parse incremental lexical
 * state.
 */
public final class LeanLexer {

  private static final Splitter NEWLINE_SPLITTER = Splitter.on('\n');
  private static final int MAX_IDENT_SUFFIX_LOOKBACK = 256;

  /** Raw string opener metadata ({@code r"..."}/{@code r#"..."#}). */
  public record RawStringOpen(int hashes, int contentStart) {}

  /** Result of scanning a multi-line {@code @[...]} attribute across lines. */
  public record MultiLineAttrScan(
      boolean closed, int endRow, int closeColExclusive, String text, int scannedLines) {}

  /** Result of scanning for the closing {@code -/} of a nested block comment. */
  public record BlockCommentEnd(int endRow, int endCol, boolean closed) {}

  /**
   * Immutable tracker for Lean 4 commands whose immediately following string literal is
   * interpolated ({@code dbg_trace "..."}, {@code trace[...] "..."}, {@code throwErrorAt ref
   * "..."}, {@code throwNamedErrorAt ref id "..."}).
   */
  record InterpCmdState(Kind kind, int delimDepth) {
    private enum Kind {
      NONE,
      EXPECT_QUOTE,
      EXPECT_IDENT,
      EXPECT_TRACE_OPEN,
      IN_TRACE_BRACKET,
      EXPECT_DOT_OR_QUOTE,
      EXPECT_IDENT_OR_QUOTE,
      EXPECT_TERM_THEN_QUOTE,
      IN_TERM_THEN_QUOTE,
      EXPECT_TERM_THEN_IDENT,
      IN_TERM_THEN_IDENT,
      EXPECT_HASH_OPEN_QUOTE,
      EXPECT_HASH_OPEN_IDENT
    }

    static final InterpCmdState INITIAL = new InterpCmdState(Kind.NONE, 0);
    private static final InterpCmdState EXPECT_QUOTE = new InterpCmdState(Kind.EXPECT_QUOTE, 0);
    private static final InterpCmdState EXPECT_IDENT = new InterpCmdState(Kind.EXPECT_IDENT, 0);
    private static final InterpCmdState EXPECT_TRACE_OPEN =
        new InterpCmdState(Kind.EXPECT_TRACE_OPEN, 0);
    private static final InterpCmdState IN_TRACE_BRACKET_1 =
        new InterpCmdState(Kind.IN_TRACE_BRACKET, 1);
    private static final InterpCmdState EXPECT_DOT_OR_QUOTE =
        new InterpCmdState(Kind.EXPECT_DOT_OR_QUOTE, 0);
    private static final InterpCmdState EXPECT_IDENT_OR_QUOTE =
        new InterpCmdState(Kind.EXPECT_IDENT_OR_QUOTE, 0);
    private static final InterpCmdState EXPECT_TERM_THEN_QUOTE =
        new InterpCmdState(Kind.EXPECT_TERM_THEN_QUOTE, 0);
    private static final InterpCmdState IN_TERM_THEN_QUOTE_0 =
        new InterpCmdState(Kind.IN_TERM_THEN_QUOTE, 0);
    private static final InterpCmdState EXPECT_TERM_THEN_IDENT =
        new InterpCmdState(Kind.EXPECT_TERM_THEN_IDENT, 0);
    private static final InterpCmdState IN_TERM_THEN_IDENT_0 =
        new InterpCmdState(Kind.IN_TERM_THEN_IDENT, 0);
    private static final InterpCmdState EXPECT_HASH_OPEN_QUOTE =
        new InterpCmdState(Kind.EXPECT_HASH_OPEN_QUOTE, 0);
    private static final InterpCmdState EXPECT_HASH_OPEN_IDENT =
        new InterpCmdState(Kind.EXPECT_HASH_OPEN_IDENT, 0);

    boolean expectsQuote() {
      return kind == Kind.EXPECT_QUOTE
          || kind == Kind.EXPECT_DOT_OR_QUOTE
          || kind == Kind.EXPECT_IDENT_OR_QUOTE
          || (kind == Kind.IN_TERM_THEN_QUOTE && delimDepth == 0);
    }

    boolean inTraceBracket() {
      return kind == Kind.IN_TRACE_BRACKET;
    }

    boolean inTermDelimiter() {
      return (kind == Kind.IN_TERM_THEN_QUOTE || kind == Kind.IN_TERM_THEN_IDENT) && delimDepth > 0;
    }

    private boolean inDelimited() {
      return kind == Kind.IN_TRACE_BRACKET || inTermDelimiter();
    }

    InterpCmdState onIdent(String ident) {
      requireNonNull(ident, "ident");
      return onIdent(ident, 0, ident.length());
    }

    InterpCmdState onIdent(String source, int start, int end) {
      if (inDelimited()) {
        return this;
      }
      return switch (kind) {
        case EXPECT_TERM_THEN_QUOTE, IN_TERM_THEN_QUOTE -> IN_TERM_THEN_QUOTE_0;
        case EXPECT_TERM_THEN_IDENT, IN_TERM_THEN_IDENT -> IN_TERM_THEN_IDENT_0;
        case EXPECT_IDENT, EXPECT_IDENT_OR_QUOTE -> EXPECT_DOT_OR_QUOTE;
        case NONE,
            EXPECT_QUOTE,
            EXPECT_TRACE_OPEN,
            IN_TRACE_BRACKET,
            EXPECT_DOT_OR_QUOTE,
            EXPECT_HASH_OPEN_QUOTE,
            EXPECT_HASH_OPEN_IDENT -> {
          Kind cmd = interpExpectForIdent(source, start, end);
          yield switch (cmd) {
            case EXPECT_QUOTE -> EXPECT_QUOTE;
            case EXPECT_IDENT -> EXPECT_IDENT;
            case EXPECT_TRACE_OPEN -> EXPECT_TRACE_OPEN;
            case EXPECT_TERM_THEN_QUOTE -> EXPECT_TERM_THEN_QUOTE;
            case EXPECT_TERM_THEN_IDENT -> EXPECT_TERM_THEN_IDENT;
            default -> INITIAL;
          };
        }
      };
    }

    InterpCmdState onPunct(char ch) {
      return switch (kind) {
        case NONE -> this;
        case IN_TRACE_BRACKET -> {
          if (ch == '\r' || ch == '\n') {
            yield INITIAL;
          }
          if (isLeanWhitespace(ch)) {
            yield this;
          }
          if (ch == '[') {
            int nextDepth = delimDepth < Integer.MAX_VALUE ? delimDepth + 1 : delimDepth;
            yield new InterpCmdState(Kind.IN_TRACE_BRACKET, nextDepth);
          }
          if (ch == ']') {
            int nextDepth = delimDepth - 1;
            yield nextDepth <= 0
                ? EXPECT_QUOTE
                : new InterpCmdState(Kind.IN_TRACE_BRACKET, nextDepth);
          }
          yield ch == '.' ? this : INITIAL;
        }
        case EXPECT_TERM_THEN_QUOTE, EXPECT_TERM_THEN_IDENT -> {
          boolean thenIdent = kind == Kind.EXPECT_TERM_THEN_IDENT;
          if (isLeanWhitespace(ch) || ch == '`' || ch == '.') {
            yield this;
          }
          if (isTermOpenDelim(ch)) {
            yield new InterpCmdState(
                thenIdent ? Kind.IN_TERM_THEN_IDENT : Kind.IN_TERM_THEN_QUOTE, 1);
          }
          if (ch == '#') {
            yield thenIdent ? EXPECT_HASH_OPEN_IDENT : EXPECT_HASH_OPEN_QUOTE;
          }
          yield INITIAL;
        }
        case EXPECT_HASH_OPEN_QUOTE, EXPECT_HASH_OPEN_IDENT -> {
          if (ch == '[') {
            yield new InterpCmdState(
                kind == Kind.EXPECT_HASH_OPEN_IDENT
                    ? Kind.IN_TERM_THEN_IDENT
                    : Kind.IN_TERM_THEN_QUOTE,
                1);
          }
          yield INITIAL;
        }
        case IN_TERM_THEN_QUOTE, IN_TERM_THEN_IDENT -> {
          boolean thenIdent = kind == Kind.IN_TERM_THEN_IDENT;
          if (delimDepth > 0) {
            if (isTermOpenDelim(ch)) {
              int nextDepth = delimDepth < Integer.MAX_VALUE ? delimDepth + 1 : delimDepth;
              yield new InterpCmdState(kind, nextDepth);
            }
            if (isTermCloseDelim(ch)) {
              int nextDepth = delimDepth - 1;
              if (nextDepth <= 0) {
                yield thenIdent ? IN_TERM_THEN_IDENT_0 : IN_TERM_THEN_QUOTE_0;
              }
              yield new InterpCmdState(kind, nextDepth);
            }
            yield this;
          }
          if (isLeanWhitespace(ch)) {
            yield thenIdent ? EXPECT_IDENT : EXPECT_QUOTE;
          }
          if (isTermOpenDelim(ch)) {
            yield new InterpCmdState(kind, 1);
          }
          yield ch == '.' ? this : INITIAL;
        }
        case EXPECT_TRACE_OPEN -> {
          if (ch == '[') {
            yield IN_TRACE_BRACKET_1;
          }
          if (isLeanWhitespace(ch)) {
            yield (ch == '\r' || ch == '\n') ? INITIAL : this;
          }
          yield INITIAL;
        }
        case EXPECT_IDENT -> (isLeanWhitespace(ch) || ch == '`') ? this : INITIAL;
        case EXPECT_DOT_OR_QUOTE -> {
          if (ch == '.') {
            yield EXPECT_IDENT_OR_QUOTE;
          }
          yield isLeanWhitespace(ch) ? this : INITIAL;
        }
        case EXPECT_IDENT_OR_QUOTE -> isLeanWhitespace(ch) ? EXPECT_QUOTE : INITIAL;
        case EXPECT_QUOTE -> isLeanWhitespace(ch) ? this : INITIAL;
      };
    }

    InterpCmdState onGuillemet() {
      if (inDelimited()) {
        return this;
      }
      return switch (kind) {
        case EXPECT_IDENT, EXPECT_IDENT_OR_QUOTE -> EXPECT_DOT_OR_QUOTE;
        case EXPECT_TERM_THEN_QUOTE, IN_TERM_THEN_QUOTE -> IN_TERM_THEN_QUOTE_0;
        case EXPECT_TERM_THEN_IDENT, IN_TERM_THEN_IDENT -> IN_TERM_THEN_IDENT_0;
        case NONE,
            EXPECT_QUOTE,
            EXPECT_TRACE_OPEN,
            IN_TRACE_BRACKET,
            EXPECT_DOT_OR_QUOTE,
            EXPECT_HASH_OPEN_QUOTE,
            EXPECT_HASH_OPEN_IDENT ->
            INITIAL;
      };
    }

    InterpCmdState onNumber() {
      return switch (kind) {
        case IN_TRACE_BRACKET -> this;
        case IN_TERM_THEN_QUOTE, IN_TERM_THEN_IDENT -> this;
        case NONE,
            EXPECT_QUOTE,
            EXPECT_IDENT,
            EXPECT_TRACE_OPEN,
            EXPECT_DOT_OR_QUOTE,
            EXPECT_IDENT_OR_QUOTE,
            EXPECT_TERM_THEN_QUOTE,
            EXPECT_TERM_THEN_IDENT,
            EXPECT_HASH_OPEN_QUOTE,
            EXPECT_HASH_OPEN_IDENT ->
            INITIAL;
      };
    }

    InterpCmdState onQuote() {
      return inDelimited() ? this : INITIAL;
    }

    InterpCmdState onNonInterpLiteral() {
      return inDelimited() ? this : INITIAL;
    }

    InterpCmdState onNewline() {
      return onPunct('\n');
    }

    private static boolean isTermOpenDelim(char ch) {
      return ch == '(' || ch == '[' || ch == '{' || ch == '\u27E8';
    }

    private static boolean isTermCloseDelim(char ch) {
      return ch == ')' || ch == ']' || ch == '}' || ch == '\u27E9';
    }
  }

  /** Mutable incremental lexical and delimiter state across consecutive Lean source lines. */
  public static final class LeanLexState {
    private int blockDepth;
    private boolean inString;
    private boolean inInterpString;
    private InterpCmdState interpCmd = InterpCmdState.INITIAL;
    @Nullable private int[] interpBraceDepths;
    @Nullable private int[] interpBracketFloors;
    @Nullable private InterpCmdState[] savedInterpCmds;
    private int interpBraceTop;
    private int rawStringHashes = -1;
    private boolean inGuillemet;
    private int paren;
    private int bracket;
    private int brace;

    private LeanLexState() {}

    public int blockDepth() {
      return blockDepth;
    }

    public boolean inString() {
      return inString;
    }

    public boolean inInterpString() {
      return inInterpString;
    }

    public int rawStringHashes() {
      return rawStringHashes;
    }

    public boolean inGuillemet() {
      return inGuillemet;
    }

    public int paren() {
      return paren;
    }

    public int bracket() {
      return bracket;
    }

    public int brace() {
      return brace;
    }

    public boolean hasOpenLiteralOrComment() {
      return inLiteralOrCommentBody() || interpBraceTop > 0;
    }

    private boolean inLiteralOrCommentBody() {
      return blockDepth > 0 || inString || inInterpString || rawStringHashes >= 0 || inGuillemet;
    }

    public boolean hasOpenInterpBrace() {
      return interpBraceTop > 0;
    }

    public boolean hasOpenDelimiters() {
      return paren > 0 || bracket > 0 || brace > 0 || interpBraceTop > 0;
    }

    void reset() {
      blockDepth = 0;
      inString = false;
      inInterpString = false;
      interpCmd = InterpCmdState.INITIAL;
      if (savedInterpCmds != null && interpBraceTop > 0) {
        Arrays.fill(savedInterpCmds, 0, interpBraceTop, null);
      }
      interpBraceTop = 0;
      rawStringHashes = -1;
      inGuillemet = false;
      paren = 0;
      bracket = 0;
      brace = 0;
    }

    private void pushInterpFrame() {
      if (interpBraceDepths == null) {
        interpBraceDepths = new int[8];
        interpBracketFloors = new int[8];
        savedInterpCmds = new InterpCmdState[8];
      } else if (interpBraceTop == interpBraceDepths.length) {
        int newLen = interpBraceDepths.length * 2;
        interpBraceDepths = Arrays.copyOf(interpBraceDepths, newLen);
        interpBracketFloors = Arrays.copyOf(interpBracketFloors, newLen);
        savedInterpCmds = Arrays.copyOf(savedInterpCmds, newLen);
      }
      interpBraceDepths[interpBraceTop] = 1;
      interpBracketFloors[interpBraceTop] = bracket;
      savedInterpCmds[interpBraceTop] = interpCmd;
      interpBraceTop++;
      interpCmd = InterpCmdState.INITIAL;
    }

    private void popInterpFrame() {
      interpBraceTop--;
      bracket = interpBracketFloors[interpBraceTop];
      interpCmd = savedInterpCmds[interpBraceTop];
      savedInterpCmds[interpBraceTop] = null;
    }

    private int currentInterpBracketFloor() {
      return interpBracketFloors[interpBraceTop - 1];
    }

    private boolean advanceInterpCmdOnQuote() {
      boolean interp = interpCmd.expectsQuote();
      interpCmd = interpCmd.onQuote();
      return interp;
    }

    private void advanceInterpCmdOnNonInterpLiteral() {
      interpCmd = interpCmd.onNonInterpLiteral();
    }

    private void advanceInterpCmdOnNumber() {
      interpCmd = interpCmd.onNumber();
    }

    private void advanceInterpCmdOnIdent(String source, int start, int end) {
      interpCmd = interpCmd.onIdent(source, start, end);
    }

    private void advanceInterpCmdOnPunct(char ch) {
      interpCmd = interpCmd.onPunct(ch);
    }

    private void advanceInterpCmdOnGuillemet() {
      interpCmd = interpCmd.onGuillemet();
    }

    private void advanceInterpCmdOnNewline() {
      interpCmd = interpCmd.onNewline();
    }
  }

  private LeanLexer() {}

  public static boolean isLeanContentToken(@Nullable String tok) {
    return LeanSyntax.isLeanContentToken(tok);
  }

  /** Strips a single leading UTF-8 BOM and normalizes CRLF/CR line endings to LF. */
  public static String normalizeLeanSource(String source) {
    requireNonNull(source, "source");
    int start = (!source.isEmpty() && source.charAt(0) == '\uFEFF') ? 1 : 0;
    int firstCr = source.indexOf('\r', start);
    if (firstCr < 0) {
      return start == 0 ? source : source.substring(start);
    }
    int len = source.length();
    StringBuilder out = new StringBuilder(len - start);
    for (int i = start; i < len; i++) {
      char c = source.charAt(i);
      if (c == '\r') {
        out.append('\n');
        if (i + 1 < len && source.charAt(i + 1) == '\n') {
          i++;
        }
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  /**
   * Returns whether UTF-16 index {@code i} sits inside or immediately after an identifier token
   * (never treating standalone operators like {@code '!'} or standalone numbers like {@code '0'} as
   * identifier prefixes), without splitting surrogate pairs.
   */
  public static boolean hasIdentPartBefore(String text, int i) {
    requireNonNull(text, "text");
    if (i <= 0 || i > text.length() || !LeanSyntax.isIdentPart(text.codePointBefore(i))) {
      return false;
    }
    int runStart = i;
    for (int steps = 0; runStart > 0 && steps < MAX_IDENT_SUFFIX_LOOKBACK; steps++) {
      int cp = text.codePointBefore(runStart);
      if (LeanSyntax.isIdentPart(cp)) {
        runStart -= Character.charCount(cp);
      } else if (cp == '\\' && runStart >= 2 && text.charAt(runStart - 2) == '\'') {
        runStart -= 2;
      } else if (runStart < i && text.charAt(runStart) == '\'') {
        if (runStart >= 2
            && text.charAt(runStart - 2) == '\''
            && matchCharLiteralAt(text, runStart - 2, false) == 3) {
          runStart -= 2;
        } else if (runStart >= 3
            && text.charAt(runStart - 3) == '\''
            && matchCharLiteralAt(text, runStart - 3, false) == 4) {
          runStart -= 3;
        } else {
          break;
        }
      } else {
        break;
      }
    }
    int pos = runStart;
    boolean lastWasIdent = false;
    while (pos < i) {
      char c = text.charAt(pos);
      if (c >= '0' && c <= '9') {
        int nLen = matchNumberLiteralAt(text, pos, false);
        pos += Math.max(1, nLen);
        lastWasIdent = false;
        continue;
      }
      if (c == '\'') {
        int cLen = matchCharLiteralAt(text, pos, false);
        if (cLen > 0) {
          pos += cLen;
          lastWasIdent = false;
          continue;
        }
        pos++;
        lastWasIdent = false;
        continue;
      }
      int cp = text.codePointAt(pos);
      int cpLen = Character.charCount(cp);
      if (LeanSyntax.isIdentStart(cp)) {
        int end = pos + cpLen;
        while (end < i) {
          int partCp = text.codePointAt(end);
          if (!LeanSyntax.isIdentPart(partCp)) {
            break;
          }
          end += Character.charCount(partCp);
        }
        pos = end;
        lastWasIdent = (pos == i);
        continue;
      }
      pos += cpLen;
      lastWasIdent = false;
    }
    return lastWasIdent;
  }

  /**
   * Matches a Lean 4 character literal ({@code 'a'}, {@code '"'}, {@code '\''}, {@code '\n'},
   * {@code '\x41'}, {@code '\u0041'}, {@code '😀'}) at index {@code i}, ensuring prime suffixes on
   * identifiers ({@code hlt'}, {@code x'}) are never misread. Returns matched UTF-16 length or 0.
   */
  public static int matchCharLiteral(String text, int i) {
    requireNonNull(text, "text");
    return matchCharLiteralAt(text, i, true);
  }

  static int matchCharLiteralAt(String text, int i, boolean checkIdentBefore) {
    int len = text.length();
    if (i < 0
        || i >= len
        || text.charAt(i) != '\''
        || (checkIdentBefore && hasIdentPartBefore(text, i))) {
      return 0;
    }
    int pos = i + 1;
    if (pos >= len) {
      return 0;
    }
    char c = text.charAt(pos);
    if (c == '\\') {
      if (pos + 1 >= len) {
        return 0;
      }
      int escCp = text.codePointAt(pos + 1);
      if (escCp == '\n') {
        return 0;
      }
      if (escCp == 'x'
          && pos + 4 < len
          && isHexDigit(text.charAt(pos + 2))
          && isHexDigit(text.charAt(pos + 3))
          && text.charAt(pos + 4) == '\'') {
        return 6;
      }
      if (escCp == 'u'
          && pos + 6 < len
          && isHexDigit(text.charAt(pos + 2))
          && isHexDigit(text.charAt(pos + 3))
          && isHexDigit(text.charAt(pos + 4))
          && isHexDigit(text.charAt(pos + 5))
          && text.charAt(pos + 6) == '\'') {
        return 8;
      }
      int afterEsc = pos + 1 + Character.charCount(escCp);
      if (afterEsc < len && text.charAt(afterEsc) == '\'') {
        return afterEsc + 1 - i;
      }
      return 0;
    }
    if (c == '\'' || c == '\n') {
      return 0;
    }
    int cp = text.codePointAt(pos);
    int afterChar = pos + Character.charCount(cp);
    if (afterChar < len && text.charAt(afterChar) == '\'') {
      return afterChar + 1 - i;
    }
    return 0;
  }

  /**
   * Matches a Lean 4 raw string opener ({@code r"..."}, {@code r#"..."#}, {@code r##"..."##}) at
   * index {@code i}, or returns {@code null}.
   */
  @Nullable
  public static RawStringOpen matchRawStringOpen(String text, int i) {
    requireNonNull(text, "text");
    return matchRawStringOpenAt(text, i, true);
  }

  @Nullable
  static RawStringOpen matchRawStringOpenAt(String text, int i, boolean checkIdentBefore) {
    int len = text.length();
    if (i < 0
        || i >= len
        || text.charAt(i) != 'r'
        || (checkIdentBefore && hasIdentPartBefore(text, i))) {
      return null;
    }
    int hashes = 0;
    while (i + 1 + hashes < len && text.charAt(i + 1 + hashes) == '#') {
      hashes++;
    }
    if (i + 1 + hashes < len && text.charAt(i + 1 + hashes) == '"') {
      return new RawStringOpen(hashes, i + 2 + hashes);
    }
    return null;
  }

  /**
   * Checks whether {@code text} at index {@code i} closes a raw string with {@code hashes} trailing
   * {@code #} characters.
   */
  public static boolean matchRawStringCloseAt(String text, int i, int hashes) {
    requireNonNull(text, "text");
    int len = text.length();
    if (hashes < 0 || i < 0 || hashes >= len - i || text.charAt(i) != '"') {
      return false;
    }
    for (int k = 1; k <= hashes; k++) {
      if (text.charAt(i + k) != '#') {
        return false;
      }
    }
    return true;
  }

  /**
   * Matches a Lean 4 number literal (hex {@code 0x...}, binary {@code 0b...}, octal {@code 0o...},
   * decimal/scientific) at index {@code i}. Returns matched length or 0.
   */
  public static int matchNumberLiteral(String text, int i) {
    requireNonNull(text, "text");
    return matchNumberLiteralAt(text, i, true);
  }

  static int matchNumberLiteralAt(String text, int i, boolean checkIdentBefore) {
    int len = text.length();
    if (i < 0 || i >= len) {
      return 0;
    }
    char ch = text.charAt(i);
    if (ch < '0' || ch > '9' || (checkIdentBefore && hasIdentPartBefore(text, i))) {
      return 0;
    }
    if (ch == '0' && i + 2 < len) {
      char prefix = text.charAt(i + 1);
      if ((prefix == 'x' || prefix == 'X') && isHexDigitOrUnderscore(text.charAt(i + 2))) {
        int j = i + 3;
        while (j < len && isHexDigitOrUnderscore(text.charAt(j))) {
          j++;
        }
        return j - i;
      }
      if ((prefix == 'b' || prefix == 'B') && isBinaryDigitOrUnderscore(text.charAt(i + 2))) {
        int j = i + 3;
        while (j < len && isBinaryDigitOrUnderscore(text.charAt(j))) {
          j++;
        }
        return j - i;
      }
      if ((prefix == 'o' || prefix == 'O') && isOctalDigitOrUnderscore(text.charAt(i + 2))) {
        int j = i + 3;
        while (j < len && isOctalDigitOrUnderscore(text.charAt(j))) {
          j++;
        }
        return j - i;
      }
    }
    int j = i + 1;
    while (j < len && isDecimalDigitOrUnderscore(text.charAt(j))) {
      j++;
    }
    if (j + 1 < len && text.charAt(j) == '.' && isDecimalDigitOrUnderscore(text.charAt(j + 1))) {
      j += 2;
      while (j < len && isDecimalDigitOrUnderscore(text.charAt(j))) {
        j++;
      }
    }
    if (j < len && (text.charAt(j) == 'e' || text.charAt(j) == 'E')) {
      int expPos = j + 1;
      if (expPos < len && (text.charAt(expPos) == '+' || text.charAt(expPos) == '-')) {
        expPos++;
      }
      if (expPos < len && text.charAt(expPos) >= '0' && text.charAt(expPos) <= '9') {
        j = expPos + 1;
        while (j < len && isDecimalDigitOrUnderscore(text.charAt(j))) {
          j++;
        }
      }
    }
    return j - i;
  }

  /**
   * Finds the matching {@code ]} for {@code [} at {@code openIdx}, respecting nested brackets,
   * comments ({@code --} and nested {@code /- ... -/}), strings, raw strings, char literals, and
   * guillemet identifiers.
   */
  public static int findMatchingBracket(String text, int openIdx) {
    requireNonNull(text, "text");
    int len = text.length();
    if (openIdx < 0 || openIdx >= len || text.charAt(openIdx) != '[') {
      return -1;
    }
    LeanLexState state = createLeanLexState();
    state.bracket = 1;
    return advanceLeanLexStateCore(state, text, openIdx + 1, null, true);
  }

  /**
   * Incrementally scans a multi-line {@code @[...]} attribute in a single forward pass without
   * re-concatenating or rescanning prior lines.
   */
  public static MultiLineAttrScan findMultiLineAttributeEnd(
      List<String> lines, int startRow, int attrStartCol, int openBracketCol, int maxEndRow) {
    requireNonNull(lines, "lines");
    int limitRow = Math.min(lines.size() - 1, maxEndRow);
    if (startRow < 0 || startRow > limitRow) {
      return new MultiLineAttrScan(false, -1, -1, "", Math.max(1, limitRow - startRow + 1));
    }
    LeanLexState state = createLeanLexState();
    state.bracket = 1;

    for (int row = startRow; row <= limitRow; row++) {
      String line = lines.get(row);
      int startCol = row == startRow ? Math.max(0, openBracketCol + 1) : 0;
      int closeCol = advanceLeanLexStateCore(state, line, startCol, null, true);
      if (closeCol >= 0) {
        int clampedAttrStart = Math.max(0, Math.min(attrStartCol, lines.get(startRow).length()));
        String text;
        if (row == startRow) {
          text = line.substring(Math.min(clampedAttrStart, closeCol + 1), closeCol + 1);
        } else {
          StringBuilder sb = new StringBuilder();
          sb.append(lines.get(startRow), clampedAttrStart, lines.get(startRow).length());
          for (int r = startRow + 1; r < row; r++) {
            sb.append('\n').append(lines.get(r));
          }
          sb.append('\n').append(line, 0, closeCol + 1);
          text = sb.toString();
        }
        return new MultiLineAttrScan(true, row, closeCol + 1, text, row - startRow + 1);
      }
    }

    return new MultiLineAttrScan(false, -1, -1, "", Math.max(1, limitRow - startRow + 1));
  }

  /**
   * Strips Lean 4 comments (including nested block comments), string literals (including raw {@code
   * r#"..."#}, multi-line strings, and stack-aware interpolated strings {@code s!"...{expr}..."}),
   * char literals, and non-soundness guillemet-escaped identifiers ({@code «...»}) while preserving
   * exact 1:1 UTF-16 character offsets and newlines.
   */
  public static String stripLeanCommentsAndStrings(String rawCode) {
    return stripLeanCommentsAndStrings(rawCode, false);
  }

  /**
   * Like {@link #stripLeanCommentsAndStrings(String)}, but for proof-hygiene counting also exposes
   * code inside {@code {...}} interpolations of unprefixed Lean interpolated-string commands
   * ({@code dbg_trace}, {@code throwError}, {@code println!}, {@code trace[...]}, etc.), while
   * keeping plain string literals masked.
   */
  public static String stripLeanCommentsAndStringsForHygiene(String rawCode) {
    return stripLeanCommentsAndStrings(rawCode, true);
  }

  /**
   * Extracts the inner text of every guillemet-quoted identifier ({@code «...»}) occurring in Lean
   * code or exposed interpolations (ignoring comments, plain strings, and raw strings).
   */
  public static ImmutableList<String> extractGuillemetIdentifiersForHygiene(String rawCode) {
    requireNonNull(rawCode, "rawCode");
    if (rawCode.indexOf('«') < 0) {
      return ImmutableList.of();
    }
    List<String> guillemetsOut = new ArrayList<>();
    scanLeanCommentsAndStrings(rawCode, true, null, guillemetsOut);
    return ImmutableList.copyOf(guillemetsOut);
  }

  private static String stripLeanCommentsAndStrings(String rawCode, boolean exposeCommandInterps) {
    requireNonNull(rawCode, "rawCode");
    if (hasNoCommentsOrLiterals(rawCode, true)) {
      return rawCode;
    }
    StringBuilder out = new StringBuilder(rawCode.length());
    scanLeanCommentsAndStrings(rawCode, exposeCommandInterps, out, null);
    return out.toString();
  }

  private static void scanLeanCommentsAndStrings(
      String rawCode,
      boolean exposeCommandInterps,
      @Nullable StringBuilder out,
      @Nullable List<String> guillemetsOut) {
    String code = normalizeLeanSource(rawCode);
    int len = code.length();
    LeanLexState state = new LeanLexState();
    boolean inLineComment = false;
    boolean currentInterpIsCmd = false;
    boolean[] interpCmdStack = null;
    int maskedBraceBase = -1;
    int i = 0;

    while (i < len) {
      char ch = code.charAt(i);
      char next = i + 1 < len ? code.charAt(i + 1) : '\0';
      boolean maskOutput = maskedBraceBase >= 0 && state.interpBraceTop > maskedBraceBase;

      if (inLineComment) {
        if (ch == '\n') {
          inLineComment = false;
          state.advanceInterpCmdOnNewline();
          if (out != null) {
            out.append('\n');
          }
        } else if (out != null) {
          out.append(' ');
        }
        i++;
        continue;
      }

      if (state.blockDepth > 0) {
        if (ch == '/' && next == '-') {
          if (state.blockDepth < Integer.MAX_VALUE) {
            state.blockDepth++;
          }
          if (out != null) {
            out.append("  ");
          }
          i += 2;
        } else if (ch == '-' && next == '/') {
          state.blockDepth--;
          if (out != null) {
            out.append("  ");
          }
          i += 2;
        } else {
          if (out != null) {
            out.append(ch == '\n' ? '\n' : ' ');
          }
          i++;
        }
        continue;
      }

      if (state.rawStringHashes >= 0) {
        if (matchRawStringCloseAt(code, i, state.rawStringHashes)) {
          int closeLen = 1 + state.rawStringHashes;
          appendSpaces(out, closeLen);
          i += closeLen;
          state.rawStringHashes = -1;
        } else {
          if (out != null) {
            out.append(ch == '\n' ? '\n' : ' ');
          }
          i++;
        }
        continue;
      }

      if (state.inInterpString) {
        if (ch == '\\' && i + 1 < len) {
          if (out != null) {
            out.append(' ').append(next == '\n' ? '\n' : ' ');
          }
          i += 2;
        } else if (ch == '"') {
          state.inInterpString = false;
          currentInterpIsCmd = false;
          if (out != null) {
            out.append(' ');
          }
          i++;
        } else if (ch == '{') {
          state.inInterpString = false;
          int frameIdx = state.interpBraceTop;
          if (!exposeCommandInterps && currentInterpIsCmd && maskedBraceBase < 0) {
            maskedBraceBase = frameIdx;
          }
          state.pushInterpFrame();
          if (interpCmdStack == null) {
            interpCmdStack = new boolean[Math.max(8, state.interpBraceDepths.length)];
          } else if (frameIdx >= interpCmdStack.length) {
            interpCmdStack = Arrays.copyOf(interpCmdStack, state.interpBraceDepths.length);
          }
          interpCmdStack[frameIdx] = currentInterpIsCmd;
          if (out != null) {
            out.append(maskedBraceBase >= 0 ? ' ' : '{');
          }
          i++;
        } else {
          if (out != null) {
            out.append(ch == '\n' ? '\n' : ' ');
          }
          i++;
        }
        continue;
      }

      if (state.inString) {
        if (ch == '\\' && i + 1 < len) {
          if (out != null) {
            out.append(' ').append(next == '\n' ? '\n' : ' ');
          }
          i += 2;
        } else if (ch == '"') {
          state.inString = false;
          if (out != null) {
            out.append(' ');
          }
          i++;
        } else {
          if (out != null) {
            out.append(ch == '\n' ? '\n' : ' ');
          }
          i++;
        }
        continue;
      }

      if (ch == '/' && next == '-') {
        int openerLen = matchBlockCommentOpenerLen(code, i);
        state.blockDepth = 1;
        appendSpaces(out, openerLen);
        i += openerLen;
        continue;
      }

      if (ch == '-' && next == '-') {
        inLineComment = true;
        if (out != null) {
          out.append("  ");
        }
        i += 2;
        continue;
      }

      if (state.interpBraceTop > 0) {
        if (ch == '{') {
          state.advanceInterpCmdOnPunct('{');
          state.interpBraceDepths[state.interpBraceTop - 1]++;
          if (out != null) {
            out.append(maskOutput ? ' ' : '{');
          }
          i++;
          continue;
        }
        if (ch == '}') {
          int nextDepth = state.interpBraceDepths[state.interpBraceTop - 1] - 1;
          if (nextDepth <= 0) {
            state.popInterpFrame();
            state.inInterpString = true;
            if (interpCmdStack != null) {
              currentInterpIsCmd = interpCmdStack[state.interpBraceTop];
            }
            if (maskedBraceBase == state.interpBraceTop) {
              maskedBraceBase = -1;
              if (out != null) {
                out.append(' ');
              }
            } else if (out != null) {
              out.append(maskOutput ? ' ' : '}');
            }
          } else {
            state.interpBraceDepths[state.interpBraceTop - 1] = nextDepth;
            state.advanceInterpCmdOnPunct('}');
            if (out != null) {
              out.append(maskOutput ? ' ' : '}');
            }
          }
          i++;
          continue;
        }
      }

      RawStringOpen rawOpen = matchRawStringOpenAt(code, i, false);
      if (rawOpen != null) {
        state.advanceInterpCmdOnNonInterpLiteral();
        appendSpaces(out, rawOpen.contentStart() - i);
        state.rawStringHashes = rawOpen.hashes();
        i = rawOpen.contentStart();
        continue;
      }

      int charLen = matchCharLiteralAt(code, i, false);
      if (charLen > 0) {
        state.advanceInterpCmdOnNonInterpLiteral();
        appendSpaces(out, charLen);
        i += charLen;
        continue;
      }

      // Multi-line guillemet identifier `«...»`.
      if (ch == '«') {
        state.advanceInterpCmdOnGuillemet();
        int j = i + 1;
        while (j < len && code.charAt(j) != '»') {
          j++;
        }
        boolean hasClose = j < len && code.charAt(j) == '»';
        int end = hasClose ? j + 1 : j;
        if (!maskOutput && (guillemetsOut != null || hasClose)) {
          String inner = code.substring(i + 1, j);
          if (guillemetsOut != null) {
            guillemetsOut.add(inner);
          } else if (LeanSyntax.SOUNDNESS_GUILLEMET_NAMES.contains(inner)) {
            out.append(' ').append(inner).append(' ');
            i = end;
            continue;
          }
        }
        if (out != null) {
          for (int k = i; k < end; k++) {
            out.append(code.charAt(k) == '\n' ? '\n' : ' ');
          }
        }
        i = end;
        continue;
      }

      if (ch >= '0' && ch <= '9') {
        state.advanceInterpCmdOnNumber();
        int numLen = matchNumberLiteralAt(code, i, false);
        if (out != null) {
          if (maskOutput) {
            appendSpaces(out, numLen);
          } else {
            out.append(code, i, i + numLen);
          }
        }
        i += numLen;
        continue;
      }

      int startCp = code.codePointAt(i);
      int startLen = Character.charCount(startCp);
      if (LeanSyntax.isIdentStart(startCp)) {
        int j = i + startLen;
        while (j < len) {
          int partCp = code.codePointAt(j);
          if (!LeanSyntax.isIdentPart(partCp)) {
            break;
          }
          j += Character.charCount(partCp);
        }
        if (j < len
            && code.charAt(j) == '"'
            && LeanSyntax.LEAN_INTERP_STRING_PREFIXES.contains(code.substring(i, j))) {
          state.advanceInterpCmdOnNonInterpLiteral();
          appendSpaces(out, j - i + 1);
          state.inInterpString = true;
          currentInterpIsCmd = false;
          i = j + 1;
          continue;
        }
        state.advanceInterpCmdOnIdent(code, i, j);
        if (out != null) {
          if (maskOutput) {
            appendSpaces(out, j - i);
          } else {
            out.append(code, i, j);
          }
        }
        i = j;
        continue;
      }

      if (ch == '"') {
        if (state.advanceInterpCmdOnQuote()) {
          state.inInterpString = true;
          currentInterpIsCmd = true;
        } else {
          state.inString = true;
        }
        if (out != null) {
          out.append(' ');
        }
        i++;
        continue;
      }

      state.advanceInterpCmdOnPunct(ch);
      if (out != null) {
        if (maskOutput) {
          if (ch == '\n') {
            out.append('\n');
          } else {
            appendSpaces(out, startLen);
          }
        } else {
          out.appendCodePoint(startCp);
        }
      }
      i += startLen;
    }
  }

  /** Scans for the closing {@code -/} starting from column 0 of {@code startIdx}. */
  public static BlockCommentEnd findBlockCommentEnd(List<String> lines, int startIdx) {
    return findBlockCommentEnd(lines, startIdx, 0);
  }

  /**
   * Scans the end position (0-based {@code endRow}, exclusive {@code endCol} after {@code -/}) for
   * nested Lean 4 block comments ({@code /-}, {@code /--}, {@code /-!}) starting at {@code
   * (startIdx, startCol)}.
   */
  public static BlockCommentEnd findBlockCommentEnd(
      List<String> lines, int startIdx, int startCol) {
    requireNonNull(lines, "lines");
    if (lines.isEmpty() || startIdx < 0 || startIdx >= lines.size()) {
      return new BlockCommentEnd(0, 0, false);
    }
    int depth = 0;
    for (int row = startIdx; row < lines.size(); row++) {
      String line = lines.get(row);
      int lineLen = line.length();
      int i = row == startIdx ? Math.max(0, startCol) : 0;
      while (i < lineLen) {
        if (i + 1 < lineLen && line.charAt(i) == '/' && line.charAt(i + 1) == '-') {
          if (depth == 0) {
            int openerLen = matchBlockCommentOpenerLen(line, i);
            depth = 1;
            i += openerLen;
          } else {
            depth++;
            i += 2;
          }
        } else if (i + 1 < lineLen && line.charAt(i) == '-' && line.charAt(i + 1) == '/') {
          depth--;
          i += 2;
          if (depth <= 0) {
            return new BlockCommentEnd(row, i, true);
          }
        } else {
          i++;
        }
      }
    }
    int endRow = lines.size() - 1;
    // Avoid attributing a phantom trailing empty line from a final newline to an unclosed EOF block
    // comment.
    if (endRow > startIdx && lines.get(endRow).isEmpty()) {
      endRow--;
    }
    return new BlockCommentEnd(endRow, lines.get(endRow).length(), false);
  }

  /** Cleans the outer delimiters ({@code /-! ... -/}, {@code /-- ... -/}, {@code /- ... -/}). */
  public static String unwrapBlockComment(String raw, int openerLen) {
    requireNonNull(raw, "raw");
    String inner = stripLeanWhitespace(raw);
    int safeOpenerLen = Math.max(0, openerLen);
    if (inner.length() >= safeOpenerLen) {
      inner = inner.substring(safeOpenerLen);
    }
    if (inner.endsWith("-/")) {
      inner = inner.substring(0, inner.length() - 2);
    }
    List<String> innerLines = NEWLINE_SPLITTER.splitToList(inner);
    int start = 0;
    int end = innerLines.size();
    while (start < end && isBlankLeanLine(innerLines.get(start))) {
      start++;
    }
    while (end > start && isBlankLeanLine(innerLines.get(end - 1))) {
      end--;
    }
    if (end - start == 1) {
      return stripLeanWhitespace(innerLines.get(start));
    }
    return String.join("\n", innerLines.subList(start, end));
  }

  /** Returns whether {@code line} is a section divider comment ({@code -- ====...}). */
  public static boolean isDividerCommentLine(String line) {
    requireNonNull(line, "line");
    int len = line.length();
    int i = skipLeadingWhitespace(line, 0, len);
    int end = len;
    while (end > i && isLeanWhitespace(line.charAt(end - 1))) {
      end--;
    }
    if (end - i < 2 || line.charAt(i) != '-' || line.charAt(i + 1) != '-') {
      return false;
    }
    i += 2;
    while (i < end && isLeanWhitespace(line.charAt(i))) {
      i++;
    }
    int dividerCount = 0;
    while (i < end) {
      char c = line.charAt(i);
      if (c == '=' || c == '-' || c == '~' || c == '*' || c == '─' || c == '━') {
        dividerCount++;
        i++;
      } else {
        break;
      }
    }
    if (dividerCount < 4) {
      return false;
    }
    while (i < end) {
      if (!isLeanWhitespace(line.charAt(i))) {
        return false;
      }
      i++;
    }
    return true;
  }

  /**
   * Returns the UTF-16 index in {@code text} at or after {@code start} past any leading Unicode
   * whitespace and closed Lean block comments ({@code /- ... -/}) in a single linear pass.
   */
  public static int skipLeadingWsAndBlockCommentsIndex(String text, int start) {
    requireNonNull(text, "text");
    int len = text.length();
    int pos = skipLeadingWhitespace(text, Math.min(len, Math.max(0, start)), len);
    while (pos + 1 < len && text.charAt(pos) == '/' && text.charAt(pos + 1) == '-') {
      int depth = 1;
      int i = pos + matchBlockCommentOpenerLen(text, pos);
      while (i < len && depth > 0) {
        if (i + 1 < len && text.charAt(i) == '/' && text.charAt(i + 1) == '-') {
          depth++;
          i += 2;
        } else if (i + 1 < len && text.charAt(i) == '-' && text.charAt(i + 1) == '/') {
          depth--;
          i += 2;
        } else {
          i++;
        }
      }
      if (depth != 0) {
        break;
      }
      pos = skipLeadingWhitespace(text, i, len);
    }
    return pos;
  }

  /** Strips leading whitespace and any leading closed Lean block comments ({@code /- ... -/}). */
  public static String skipLeadingWsAndBlockComments(String text) {
    requireNonNull(text, "text");
    return text.substring(skipLeadingWsAndBlockCommentsIndex(text, 0));
  }

  private static int skipLeadingWhitespace(String text, int pos, int len) {
    while (pos < len && isLeanWhitespace(text.charAt(pos))) {
      pos++;
    }
    return pos;
  }

  private static boolean isLeanWhitespace(int cp) {
    return cp == ' ' || cp == '\t' || cp == '\r' || cp == '\n';
  }

  private static boolean isBlankLeanLine(String s) {
    for (int idx = 0; idx < s.length(); idx++) {
      if (!isLeanWhitespace(s.charAt(idx))) {
        return false;
      }
    }
    return true;
  }

  private static String stripLeanWhitespace(String s) {
    int len = s.length();
    int start = 0;
    while (start < len && isLeanWhitespace(s.charAt(start))) {
      start++;
    }
    int end = len;
    while (end > start && isLeanWhitespace(s.charAt(end - 1))) {
      end--;
    }
    return (start == 0 && end == len) ? s : s.substring(start, end);
  }

  /** Creates a fresh {@link LeanLexState} for multi-line declaration scanning. */
  public static LeanLexState createLeanLexState() {
    return new LeanLexState();
  }

  /** Returns whether {@code state} currently has an unclosed literal or comment. */
  public static boolean hasOpenLiteralOrComment(LeanLexState state) {
    requireNonNull(state, "state");
    return state.hasOpenLiteralOrComment();
  }

  /** Returns whether {@code state} currently has unclosed {@code ()}, {@code []}, or {@code {}}. */
  public static boolean hasOpenDelimiters(LeanLexState state) {
    requireNonNull(state, "state");
    return state.hasOpenDelimiters();
  }

  /**
   * Returns whether {@code source} ends inside an unterminated string, raw/interpolated string,
   * guillemet identifier, or block comment.
   */
  public static boolean hasUnterminatedLiteralOrComment(String source) {
    requireNonNull(source, "source");
    if (source.isEmpty()) {
      return false;
    }
    LeanLexState state = createLeanLexState();
    for (String line : NEWLINE_SPLITTER.split(normalizeLeanSource(source))) {
      advanceLeanLexState(state, line);
    }
    return state.hasOpenLiteralOrComment() || state.hasOpenInterpBrace();
  }

  /**
   * Incrementally advances multi-line lexical and delimiter state across a single line and returns
   * the comment/string-stripped view of that line.
   */
  @CanIgnoreReturnValue
  public static String advanceLeanLexState(LeanLexState state, String line) {
    return advanceLeanLexState(state, line, null);
  }

  /**
   * Advances {@code state} across {@code line} and returns the masked line, optionally recording
   * the UTF-16 column of the first top-level {@code --} line comment.
   *
   * <p>If {@code outLineCommentCol} is non-null, has length at least 1, and {@code
   * outLineCommentCol[0] < 0}, the first top-level line comment column is written to {@code
   * outLineCommentCol[0]}; otherwise the array is left unchanged (callers must pre-initialize
   * element 0 to a negative value such as {@code -1} to capture a column).
   */
  @CanIgnoreReturnValue
  static String advanceLeanLexState(
      LeanLexState state, String line, @Nullable int[] outLineCommentCol) {
    requireNonNull(state, "state");
    requireNonNull(line, "line");
    if (!state.hasOpenLiteralOrComment() && hasNoCommentsOrLiterals(line, false)) {
      advanceLeanLexStateCore(state, line, 0, null, false, outLineCommentCol);
      return line;
    }
    StringBuilder out = new StringBuilder(line.length());
    advanceLeanLexStateCore(state, line, 0, out, false, outLineCommentCol);
    return out.toString();
  }

  @CanIgnoreReturnValue
  private static int advanceLeanLexStateCore(
      LeanLexState state,
      String line,
      int startIdx,
      @Nullable StringBuilder out,
      boolean stopOnBracketZero) {
    return advanceLeanLexStateCore(state, line, startIdx, out, stopOnBracketZero, null);
  }

  @CanIgnoreReturnValue
  private static int advanceLeanLexStateCore(
      LeanLexState state,
      String line,
      int startIdx,
      @Nullable StringBuilder out,
      boolean stopOnBracketZero,
      @Nullable int[] outLineCommentCol) {
    int len = line.length();
    int i = startIdx;
    while (i < len) {
      char ch = line.charAt(i);
      char next = i + 1 < len ? line.charAt(i + 1) : '\0';

      if (state.blockDepth > 0) {
        if (ch == '/' && next == '-') {
          if (state.blockDepth < Integer.MAX_VALUE) {
            state.blockDepth++;
          }
          if (out != null) {
            out.append("  ");
          }
          i += 2;
        } else if (ch == '-' && next == '/') {
          state.blockDepth--;
          if (out != null) {
            out.append("  ");
          }
          i += 2;
        } else {
          if (out != null) {
            out.append(' ');
          }
          i++;
        }
        continue;
      }

      if (state.inGuillemet) {
        if (out != null) {
          out.append(' ');
        }
        if (ch == '»') {
          state.inGuillemet = false;
        }
        i++;
        continue;
      }

      if (state.rawStringHashes >= 0) {
        if (matchRawStringCloseAt(line, i, state.rawStringHashes)) {
          int closeLen = 1 + state.rawStringHashes;
          if (out != null) {
            appendSpaces(out, closeLen);
          }
          i += closeLen;
          state.rawStringHashes = -1;
        } else {
          if (out != null) {
            out.append(' ');
          }
          i++;
        }
        continue;
      }

      if (state.inInterpString) {
        if (ch == '\\' && i + 1 < len) {
          if (out != null) {
            out.append("  ");
          }
          i += 2;
        } else if (ch == '"') {
          state.inInterpString = false;
          if (out != null) {
            out.append(' ');
          }
          i++;
        } else if (ch == '{') {
          state.inInterpString = false;
          state.pushInterpFrame();
          if (out != null) {
            out.append('{');
          }
          i++;
        } else {
          if (out != null) {
            out.append(' ');
          }
          i++;
        }
        continue;
      }

      if (state.inString) {
        if (ch == '\\' && i + 1 < len) {
          if (out != null) {
            out.append("  ");
          }
          i += 2;
        } else if (ch == '"') {
          state.inString = false;
          if (out != null) {
            out.append(' ');
          }
          i++;
        } else {
          if (out != null) {
            out.append(' ');
          }
          i++;
        }
        continue;
      }

      if (ch == '/' && next == '-') {
        int openerLen = matchBlockCommentOpenerLen(line, i);
        state.blockDepth = 1;
        if (out != null) {
          appendSpaces(out, openerLen);
        }
        i += openerLen;
        continue;
      }

      if (ch == '-' && next == '-') {
        if (outLineCommentCol != null && outLineCommentCol.length > 0 && outLineCommentCol[0] < 0) {
          outLineCommentCol[0] = i;
        }
        state.advanceInterpCmdOnNewline();
        int nl = line.indexOf('\n', i + 2);
        if (nl < 0) {
          return -1;
        }
        if (out != null) {
          appendSpaces(out, nl - i);
          out.append('\n');
        }
        i = nl + 1;
        continue;
      }

      if (state.interpBraceTop > 0) {
        if (ch == '{') {
          state.advanceInterpCmdOnPunct('{');
          state.interpBraceDepths[state.interpBraceTop - 1]++;
          if (out != null) {
            out.append('{');
          }
          i++;
          continue;
        }
        if (ch == '}') {
          int nextDepth = state.interpBraceDepths[state.interpBraceTop - 1] - 1;
          if (nextDepth <= 0) {
            state.popInterpFrame();
            state.inInterpString = true;
          } else {
            state.interpBraceDepths[state.interpBraceTop - 1] = nextDepth;
            state.advanceInterpCmdOnPunct('}');
          }
          if (out != null) {
            out.append('}');
          }
          i++;
          continue;
        }
      }

      RawStringOpen rawOpen = matchRawStringOpenAt(line, i, false);
      if (rawOpen != null) {
        state.advanceInterpCmdOnNonInterpLiteral();
        if (out != null) {
          appendSpaces(out, rawOpen.contentStart() - i);
        }
        state.rawStringHashes = rawOpen.hashes();
        i = rawOpen.contentStart();
        continue;
      }

      int charLen = matchCharLiteralAt(line, i, false);
      if (charLen > 0) {
        state.advanceInterpCmdOnNonInterpLiteral();
        if (out != null) {
          appendSpaces(out, charLen);
        }
        i += charLen;
        continue;
      }

      if (ch == '«') {
        state.advanceInterpCmdOnGuillemet();
        state.inGuillemet = true;
        if (out != null) {
          out.append(' ');
        }
        i++;
        continue;
      }

      if (ch >= '0' && ch <= '9') {
        state.advanceInterpCmdOnNumber();
        int numLen = matchNumberLiteralAt(line, i, false);
        if (out != null) {
          out.append(line, i, i + numLen);
        }
        i += numLen;
        continue;
      }

      int startCp = line.codePointAt(i);
      int startLen = Character.charCount(startCp);
      if (LeanSyntax.isIdentStart(startCp)) {
        int j = i + startLen;
        while (j < len) {
          int partCp = line.codePointAt(j);
          if (!LeanSyntax.isIdentPart(partCp)) {
            break;
          }
          j += Character.charCount(partCp);
        }
        if (j < len
            && line.charAt(j) == '"'
            && LeanSyntax.LEAN_INTERP_STRING_PREFIXES.contains(line.substring(i, j))) {
          state.advanceInterpCmdOnNonInterpLiteral();
          if (out != null) {
            appendSpaces(out, j - i + 1);
          }
          state.inInterpString = true;
          i = j + 1;
          continue;
        }
        state.advanceInterpCmdOnIdent(line, i, j);
        if (out != null) {
          out.append(line, i, j);
        }
        i = j;
        continue;
      }

      if (ch == '"') {
        if (state.advanceInterpCmdOnQuote()) {
          state.inInterpString = true;
        } else {
          state.inString = true;
        }
        if (out != null) {
          out.append(' ');
        }
        i++;
        continue;
      }

      state.advanceInterpCmdOnPunct(ch);
      if (ch == '(') {
        state.paren++;
      } else if (ch == ')' && state.paren > 0) {
        state.paren--;
      } else if (ch == '[') {
        state.bracket++;
      } else if (ch == ']') {
        if (stopOnBracketZero
            && state.interpBraceTop > 0
            && state.bracket <= state.currentInterpBracketFloor()) {
          // Outer attribute `[` opened before `s!"...{` cannot close inside this interp brace.
        } else if (state.bracket > 0) {
          state.bracket--;
          if (stopOnBracketZero && state.bracket == 0) {
            return i;
          }
        }
      } else if (ch == '{') {
        state.brace++;
      } else if (ch == '}' && state.brace > 0) {
        state.brace--;
      }

      if (out != null) {
        out.appendCodePoint(startCp);
      }
      i += startLen;
    }
    if (!state.inLiteralOrCommentBody()) {
      state.advanceInterpCmdOnNewline();
    }
    return -1;
  }

  private static int matchBlockCommentOpenerLen(String text, int openIdx) {
    int len = text.length();
    if (openIdx + 2 < len) {
      char third = text.charAt(openIdx + 2);
      if (third == '-' || third == '!') {
        return 3;
      }
    }
    return 2;
  }

  private static boolean hasNoCommentsOrLiterals(String s, boolean rejectBomAndCr) {
    int len = s.length();
    if (rejectBomAndCr && len > 0 && s.charAt(0) == '\uFEFF') {
      return false;
    }
    for (int i = 0; i < len; i++) {
      char c = s.charAt(i);
      if (c == '"' || c == '\'' || c == '«' || (rejectBomAndCr && c == '\r')) {
        return false;
      }
      if ((c == '-' || c == '/') && i + 1 < len && s.charAt(i + 1) == '-') {
        return false;
      }
    }
    return true;
  }

  private static InterpCmdState.Kind interpExpectForIdent(String source, int start, int end) {
    int len = end - start;
    return switch (len) {
      case 5 ->
          source.regionMatches(start, "trace", 0, 5)
              ? InterpCmdState.Kind.EXPECT_TRACE_OPEN
              : InterpCmdState.Kind.NONE;
      case 8 ->
          source.regionMatches(start, "println!", 0, 8)
              ? InterpCmdState.Kind.EXPECT_QUOTE
              : InterpCmdState.Kind.NONE;
      case 9 ->
          source.regionMatches(start, "dbg_trace", 0, 9)
              ? InterpCmdState.Kind.EXPECT_QUOTE
              : InterpCmdState.Kind.NONE;
      case 10 -> {
        if (source.regionMatches(start, "throwError", 0, 10)) {
          yield InterpCmdState.Kind.EXPECT_QUOTE;
        }
        yield source.regionMatches(start, "trace_goal", 0, 10)
            ? InterpCmdState.Kind.EXPECT_TRACE_OPEN
            : InterpCmdState.Kind.NONE;
      }
      case 12 -> {
        if (source.regionMatches(start, "throwErrorAt", 0, 12)) {
          yield InterpCmdState.Kind.EXPECT_TERM_THEN_QUOTE;
        }
        yield source.regionMatches(start, "reportIssue!", 0, 12)
            ? InterpCmdState.Kind.EXPECT_QUOTE
            : InterpCmdState.Kind.NONE;
      }
      case 13 ->
          source.regionMatches(start, "logNamedError", 0, 13)
              ? InterpCmdState.Kind.EXPECT_IDENT
              : InterpCmdState.Kind.NONE;
      case 15 -> {
        if (source.regionMatches(start, "throwNamedError", 0, 15)
            || source.regionMatches(start, "logNamedWarning", 0, 15)) {
          yield InterpCmdState.Kind.EXPECT_IDENT;
        }
        if (source.regionMatches(start, "logNamedErrorAt", 0, 15)) {
          yield InterpCmdState.Kind.EXPECT_TERM_THEN_IDENT;
        }
        yield source.regionMatches(start, "reportDbgIssue!", 0, 15)
            ? InterpCmdState.Kind.EXPECT_QUOTE
            : InterpCmdState.Kind.NONE;
      }
      case 17 ->
          (source.regionMatches(start, "throwNamedErrorAt", 0, 17)
                  || source.regionMatches(start, "logNamedWarningAt", 0, 17))
              ? InterpCmdState.Kind.EXPECT_TERM_THEN_IDENT
              : InterpCmdState.Kind.NONE;
      case 18 ->
          source.regionMatches(start, "reportEMatchIssue!", 0, 18)
              ? InterpCmdState.Kind.EXPECT_QUOTE
              : InterpCmdState.Kind.NONE;
      default -> InterpCmdState.Kind.NONE;
    };
  }

  private static void appendSpaces(@Nullable StringBuilder out, int count) {
    if (out == null) {
      return;
    }
    for (int k = 0; k < count; k++) {
      out.append(' ');
    }
  }

  private static boolean isHexDigit(char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }

  private static boolean isHexDigitOrUnderscore(char c) {
    return isHexDigit(c) || c == '_';
  }

  private static boolean isBinaryDigitOrUnderscore(char c) {
    return c == '0' || c == '1' || c == '_';
  }

  private static boolean isOctalDigitOrUnderscore(char c) {
    return (c >= '0' && c <= '7') || c == '_';
  }

  private static boolean isDecimalDigitOrUnderscore(char c) {
    return (c >= '0' && c <= '9') || c == '_';
  }
}
