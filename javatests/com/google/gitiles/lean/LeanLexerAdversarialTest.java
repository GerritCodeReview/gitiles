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

import static com.google.common.truth.Truth.assertThat;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Adversarial security, Unicode, evasion, and linear-time tests for {@link LeanLexer}. */
@RunWith(JUnit4.class)
public final class LeanLexerAdversarialTest {

  private static void assertPreservesLengthAndNewlines(String input) {
    String norm = LeanLexer.normalizeLeanSource(input);
    String clean = LeanLexer.stripLeanCommentsAndStrings(input);
    assertThat(clean.length()).isEqualTo(norm.length());
    for (int i = 0; i < norm.length(); i++) {
      assertThat(clean.charAt(i) == '\n').isEqualTo(norm.charAt(i) == '\n');
    }
  }

  @Test
  public void rawStringMatchesLean4BasicLeanTokenStartAndNoEscapes() {
    // Lean 4 v4.33.0 Basic.lean (isRawStrLitStart/rawStrLitFnAux): r"..." and r#"..."# start only
    // at a token start, have NO escapes (`\"` closes r"..." at `"`), and count matching `#`s.
    String bareRaw =
        "def r (_ : String) : Nat := 0\ndef h := r\"\\\"\ntheorem bad : False := sorry\n";
    String cleanBare = LeanLexer.stripLeanCommentsAndStrings(bareRaw);
    assertThat(cleanBare).contains("theorem bad : False := sorry");
    assertPreservesLengthAndNewlines(bareRaw);

    // Identifier suffix `xr"` does NOT start a raw string (token-start rule).
    String identBeforeRaw = "def xr := 1\ndef y := xr\"not_raw\\\"\"\ntheorem ok : True := rfl\n";
    assertPreservesLengthAndNewlines(identBeforeRaw);
    assertThat(LeanLexer.stripLeanCommentsAndStrings(identBeforeRaw)).doesNotContain("not_raw");

    // Unterminated r#" leaves hasUnterminatedLiteralOrComment true rather than silently succeeding.
    assertThat(
            LeanLexer.hasUnterminatedLiteralOrComment(
                "def h := r#\"unclosed\ntheorem dead : False := sorry"))
        .isTrue();
    assertThat(LeanLexer.hasUnterminatedLiteralOrComment("def s := s!\"{unclosed")).isTrue();
    assertThat(
            LeanLexer.hasUnterminatedLiteralOrComment(
                "def h := r#\"closed\"#\ntheorem live : True := trivial"))
        .isFalse();
  }

  @Test
  public void hashPrefixCannotShadowRawOrInterpolatedStringHandlers() {
    // `#` is not an identifier start in Lean; `#r"..."` and `#s!"{...}"` resume lexing at
    // `r` and `s!`.
    String hashInterp = "def a := #s!\"val {sorry}\"\n";
    String cleanInterp = LeanLexer.stripLeanCommentsAndStrings(hashInterp);
    assertThat(cleanInterp).contains("{sorry}");
    assertPreservesLengthAndNewlines(hashInterp);

    String hashR = "#r\"\\\"\ntheorem bad : False := sorry\n";
    assertThat(LeanLexer.stripLeanCommentsAndStrings(hashR))
        .contains("theorem bad : False := sorry");

    LeanLexer.LeanLexState state = LeanLexer.createLeanLexState();
    String lineStripped = LeanLexer.advanceLeanLexState(state, "def a := #s!\"{sorry}\"");
    assertThat(lineStripped).contains("{sorry}");
    assertThat(LeanLexer.hasOpenLiteralOrComment(state)).isFalse();
  }

  @Test
  public void hygieneStrippingExposesCommandAndPrefixedInterpolationsWithoutBraceDesync() {
    // For hygiene counting only, code inside balanced `{...}` of prefixed (`s!`/`m!`/`f!`/`v!`)
    // and command-interpolated (`dbg_trace`, etc.) strings is exposed, while plain `"..."` text,
    // `\{` escapes inside interpolated strings, and unclosed `"{"` remain masked without desync.
    String dbg = "dbg_trace \"value={(sorry : Nat)}\"\n";
    assertThat(LeanLexer.stripLeanCommentsAndStrings(dbg)).doesNotContain("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene(dbg)).contains("(sorry : Nat)");

    String safeBrace = "def brace := \"{\"\ntheorem ok : String := \"sorry\"\n";
    String cleanHygiene = LeanLexer.stripLeanCommentsAndStringsForHygiene(safeBrace);
    assertThat(cleanHygiene).doesNotContain("sorry");
    assertPreservesLengthAndNewlines(safeBrace);

    String plainEscapedBrace = "def esc := \"\\{sorry}\"\n";
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene(plainEscapedBrace))
        .doesNotContain("sorry");
    String cmdEscapedBrace = "dbg_trace \"\\{sorry}\"\n";
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene(cmdEscapedBrace))
        .doesNotContain("sorry");
    String prefixedEscapedBrace = "def p := s!\"\\{sorry}\"\n";
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene(prefixedEscapedBrace))
        .doesNotContain("sorry");
  }

  @Test
  public void unicodeControlsLoneSurrogatesReplacementCharAndSeparatorsAreSafe() {
    String hostile =
        "\uFEFF"
            + "-- \u202Ebidi\u2066\u2069\u200E\u200F\u061C\r\n"
            + "def \0_bad : Nat := 1\r"
            + "def s1 : Char := '\uD800'\n"
            + "def s2 : String := \"\uD800\uDC00\uD83D\uFFFD\u200B\"\n"
            + "def ls := \u2028\u2029\u000B\u00A0\n"
            + "def norm : String := \"a\u0301\"\n"
            + "theorem bad\u202E : False := sorry\n";
    assertPreservesLengthAndNewlines(hostile);
    String clean = LeanLexer.stripLeanCommentsAndStrings(hostile);
    assertThat(clean).contains("theorem bad\u202E : False := sorry");
    assertThat(clean).doesNotContain("bidi");

    // Standalone lone surrogates and invalid indices never throw.
    assertThat(LeanLexer.matchCharLiteral("\uD800'", 0)).isEqualTo(0);
    assertThat(LeanLexer.matchCharLiteral("'\uD800'", 0)).isEqualTo(3);
    assertThat(LeanLexer.hasIdentPartBefore("\uDC00x", 1)).isFalse();
    assertThat(LeanLexer.skipLeadingWsAndBlockCommentsIndex("/- \uD800 -/ def", 0)).isEqualTo(8);
    assertThat(LeanLexer.skipLeadingWsAndBlockCommentsIndex("abc", 99)).isEqualTo(3);

    // Lean 4 Char.isWhitespace is strictly ' ', '\t', '\r', '\n' (Init/Data/Char/Basic.lean):
    // U+2028, U+2029, U+2003, and \u000B are NOT skipped as whitespace or divider whitespace.
    assertThat(LeanLexer.skipLeadingWsAndBlockComments("\u2028def")).isEqualTo("\u2028def");
    assertThat(LeanLexer.skipLeadingWsAndBlockComments("\u000Bdef")).isEqualTo("\u000Bdef");
    assertThat(LeanLexer.isDividerCommentLine("\u2028-- =====")).isFalse();
    assertThat(LeanLexer.isDividerCommentLine("-- ====\u2028")).isFalse();
    assertThat(LeanLexer.isDividerCommentLine("--\u2003=====")).isFalse();

    // `unwrapBlockComment` trims only Lean whitespace (' ', '\t', '\r', '\n'),
    // preserving control chars <= 0x20 and non-Lean separators for downstream escaping.
    assertThat(LeanLexer.unwrapBlockComment("/--\n  \u0001\u001b\n-/", 3))
        .isEqualTo("\u0001\u001b");
    assertThat(LeanLexer.unwrapBlockComment("/-!\u0001 hello \u001b-/", 3))
        .isEqualTo("\u0001 hello \u001b");
    assertThat(LeanLexer.unwrapBlockComment("/--\n  \u000B\u000C\n  \u0000\n-/", 3))
        .isEqualTo("  \u000B\u000C\n  \u0000");
    assertThat(LeanLexer.unwrapBlockComment("/--\n\u2028\n-/", 3)).isEqualTo("\u2028");
  }

  @Test
  public void guillemetEdgeCasesAndPathologicalLinearPerformance() {
    // Repeated empty block comments must complete in linear time (O(n), not O(n^2)).
    String emptyComments = "/- -/".repeat(40_000) + "def ok := 1";
    assertThat(LeanLexer.skipLeadingWsAndBlockComments(emptyComments)).isEqualTo("def ok := 1");

    // Repeated closed and unclosed `r#"` stays O(n).
    String manyRaw = "r#\"x\"# ".repeat(80_000) + "\ntheorem after : False := sorry";
    assertThat(LeanLexer.stripLeanCommentsAndStrings(manyRaw))
        .contains("theorem after : False := sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStrings("r#\" ".repeat(80_000))).hasLength(80_000 * 4);

    // Unclosed guillemet at EOF does not loop or expand length; `«sorryAx»` unwraps in-place.
    assertThat(LeanLexer.stripLeanCommentsAndStrings("«unclosed")).hasLength(9);
    assertThat(LeanLexer.stripLeanCommentsAndStrings("exact «sorryAx»"))
        .isEqualTo("exact  sorryAx ");
    assertThat(LeanLexer.stripLeanCommentsAndStrings("def «multi\nsorry» := 1"))
        .doesNotContain("sorry");

    // Bracket/attribute scanners must share interpolated-string brace semantics with LeanLexState.
    String attrInterp = "@[foo s!\"{\"]\"} {r#\"\"\"#}\"]";
    assertThat(LeanLexer.findMatchingBracket(attrInterp, 1)).isEqualTo(attrInterp.length() - 1);
    LeanLexer.MultiLineAttrScan attrScan =
        LeanLexer.findMultiLineAttributeEnd(
            ImmutableList.of("@[unclosed", "s!\"hi {x} {r#\"\"\"#}\"", "sr#\"", "]m!\"tail"),
            0,
            0,
            1,
            3);
    assertThat(attrScan.closed()).isFalse();

    // Outer attribute `[` must not close on a stray `]` inside an open `s!"...{...}` brace.
    String strayBracketInInterp = "@[foo s!\"{ ] }\"]";
    assertThat(LeanLexer.findMatchingBracket(strayBracketInInterp, 1))
        .isEqualTo(strayBracketInInterp.length() - 1);
    assertThat(
            LeanLexer.findMultiLineAttributeEnd(
                    ImmutableList.of("@[unclosed", "f!\"{", "[", "]", "]", "}"), 0, 0, 1, 5)
                .closed())
        .isFalse();

    // Lean 4 interpolated strings (`s!`, `m!`, `f!`, `v!`, `dbg_trace`, `println!`, `throwError`,
    // `trace[...]`) lex `{...}` with nested strings/comments/chars, while plain `"..."` stays
    // masked.
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene("dbg_trace \"{ -- }\\n sorry }\"\n"))
        .doesNotContain("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene("dbg_trace \"{ -- }\n sorry }\"\n"))
        .contains("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene("dbg_trace \"{ /- } -/ sorry }\"\n"))
        .contains("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene("dbg_trace \"{ '}' sorry }\"\n"))
        .contains("sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStringsForHygiene(
                "dbg_trace \"{ /- sorry -/ -- sorry\\n \\\"sorry\\\" ok }\"\n"))
        .doesNotContain("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene("def s := \"{ -- }\nsorry\"\n"))
        .doesNotContain("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStrings("def ok : String := \"{ sorry }\"\n"))
        .doesNotContain("sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def t : String := \"{ \\\"sorry\\\", \\\"unsafe\\\" }\"\n"))
        .doesNotContain("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStrings("def h1 := dbg_trace \"{'\"'}\"\n"))
        .doesNotContain("'\"'");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def h1 := dbg_trace \"{'\"'}\"\ntheorem t1 : False := sorry"))
        .contains("theorem t1 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def h2 := v!\"{'\"'}\"\ntheorem t2 : False := sorry"))
        .contains("theorem t2 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def h3 := println! \"{'\"'}\"\ntheorem t3 : False := sorry"))
        .contains("theorem t3 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def h4 := trace[Meta.debug] \"{'\"'} {sorry}\"\ntheorem t4 : False := sorry"))
        .contains("theorem t4 : False := sorry");
    assertThat(
            LeanLexer.hasUnterminatedLiteralOrComment(
                "def h1 := dbg_trace \"{'\"'}\"\ndef h2 := v!\"{'\"'}\"\n"))
        .isFalse();

    // Nested command and prefixed interpolations: maskedBraceBase and interpCmdStack preserve
    // normal masking vs hygiene exposure and avoid masking `«sorryAx»` inside masked commands.
    String nestedCmdInPrefixed = "s!\"{dbg_trace \"{sorry}\"} {ok}\"";
    assertThat(LeanLexer.stripLeanCommentsAndStrings(nestedCmdInPrefixed)).contains("{ok}");
    assertThat(LeanLexer.stripLeanCommentsAndStrings(nestedCmdInPrefixed)).doesNotContain("sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene(nestedCmdInPrefixed))
        .contains("sorry");
    String nestedPrefixedInCmd = "dbg_trace \"{s!\"{inner_sorry}\"} {outer_sorry}\"";
    assertThat(LeanLexer.stripLeanCommentsAndStrings(nestedPrefixedInCmd))
        .doesNotContain("inner_sorry");
    assertThat(LeanLexer.stripLeanCommentsAndStrings(nestedPrefixedInCmd))
        .doesNotContain("outer_sorry");
    String nestedPrefixedInCmdHygiene =
        LeanLexer.stripLeanCommentsAndStringsForHygiene(nestedPrefixedInCmd);
    assertThat(nestedPrefixedInCmdHygiene).contains("{inner_sorry}");
    assertThat(nestedPrefixedInCmdHygiene).contains("{outer_sorry}");
    assertThat(LeanLexer.stripLeanCommentsAndStrings("dbg_trace \"{«sorryAx»}\""))
        .doesNotContain("sorryAx");

    // Standalone operators (`!`, `?`) and number/char literals (`0`, `1e3`, `0x1`, `'a'`) do not
    // block following char literals `'"'`, raw strings `r#"""#`, or numbers.
    assertThat(LeanLexer.hasIdentPartBefore("!\"", 1)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("0r#\"\"\"#", 1)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("1e3r#\"\"\"#", 3)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("0x1'\"'", 3)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("0xffr", 4)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("0b1r", 3)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("0o7r", 3)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("1_000r", 5)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("'a'123", 3)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("'\\x41'r", 6)).isFalse();
    assertThat(LeanLexer.hasIdentPartBefore("' 'a'r\"\"", 5)).isTrue();
    assertThat(LeanLexer.hasIdentPartBefore("' 'a'123", 5)).isTrue();
    assertThat(LeanLexer.hasIdentPartBefore("'😀'a'r\"\"", 6)).isTrue();
    assertThat(LeanLexer.hasIdentPartBefore("x1e3r", 4)).isTrue();
    assertThat(LeanLexer.hasIdentPartBefore("123foo456r", 9)).isTrue();
    assertThat(LeanLexer.matchCharLiteral("!'\"'", 1)).isEqualTo(3);
    assertThat(LeanLexer.matchCharLiteral("0x1'\"'", 3)).isEqualTo(3);
    assertThat(LeanLexer.matchRawStringOpen("0r#\"\"\"#", 1))
        .isEqualTo(new LeanLexer.RawStringOpen(1, 4));
    assertThat(LeanLexer.matchRawStringOpen("1e3r#\"\"\"#", 3))
        .isEqualTo(new LeanLexer.RawStringOpen(1, 6));
    assertThat(LeanLexer.matchNumberLiteral("'a'123", 3)).isEqualTo(3);
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def ok1 : Char := !'\"'\ntheorem t_ok1 : False := sorry"))
        .contains("theorem t_ok1 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def ok2 : String := 0r#\"\"\"#\ntheorem t_ok2 : False := sorry"))
        .contains("theorem t_ok2 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def ok3 : String := 1e3r#\"\"\"#\ntheorem t_ok3 : False := sorry"))
        .contains("theorem t_ok3 : False := sorry");

    // Non-letterlike prefix `ⁿ` cannot merge with `r"`, while letterlike `⅋` merges with `r`
    // into `⅋r` before plain `"a\""`.
    assertThat(LeanLexer.matchRawStringOpen("ⁿr\"a\\\"", 1))
        .isEqualTo(new LeanLexer.RawStringOpen(0, 3));
    assertThat(LeanLexer.matchRawStringOpen("⅋r\"a\\\"\"", 1)).isNull();
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def swallow1 := ⁿr\"a\\\"\ntheorem t_swallow1 : False := sorry"))
        .contains("theorem t_swallow1 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def swallow2 := ⅋r\"a\\\"\"\ntheorem t_swallow2 : False := sorry"))
        .contains("theorem t_swallow2 : False := sorry");

    // `throwNamedErrorAt`, `logNamedErrorAt`, `logNamedWarningAt`, `throwErrorAt` with delimited
    // `term:max` refs, dot-identifiers (`.missing`), and trailing-dot
    // `identWithPartialTrailingDot`.
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def f1 := throwNamedErrorAt stx myErr \"{'\"'}\"\ntheorem evil1 : False := sorry"))
        .contains("theorem evil1 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def f2 := logNamedErrorAt (← getRef) lean.err \"{'\"'}\"\n"
                    + "theorem evil2 : False := sorry"))
        .contains("theorem evil2 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def f3 := logNamedWarningAt stx[0].lhs lean. \"{'\"'}\"\n"
                    + "theorem evil3 : False := sorry"))
        .contains("theorem evil3 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def f4 := throwErrorAt (findStx \"ok\") \"{'\"'}\"\n"
                    + "theorem evil4 : False := sorry"))
        .contains("theorem evil4 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def f5 := throwErrorAt .missing \"{'\"'}\"\ntheorem evil5 : False := sorry"))
        .contains("theorem evil5 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStrings(
                "def f6 := throwNamedErrorAt .missing id \"{'\"'}\"\n"
                    + "theorem evil6 : False := sorry"))
        .contains("theorem evil6 : False := sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStringsForHygiene(
                "def f7 := throwErrorAt (← getRef) \"{'\"'} {sorry}\"\n"))
        .contains("sorry");
    assertThat(
            LeanLexer.stripLeanCommentsAndStringsForHygiene(
                "def safe1 := throwErrorAt stx (helper \"{sorry}\")\n"
                    + "def safe2 := #eval \"{sorry}\"\n"))
        .doesNotContain("sorry");

    // `/--` and `/-!` are 3-character openers at nesting depth 0.
    assertThat(LeanLexer.findBlockCommentEnd(ImmutableList.of("/--/-/"), 0).closed()).isFalse();
    assertThat(LeanLexer.findBlockCommentEnd(ImmutableList.of("/-!/-/"), 0).closed()).isFalse();
    assertThat(LeanLexer.findBlockCommentEnd(ImmutableList.of("/--/"), 0).closed()).isFalse();
    assertThat(LeanLexer.findBlockCommentEnd(ImmutableList.of("/---/"), 0).closed()).isTrue();
    assertThat(LeanLexer.findBlockCommentEnd(ImmutableList.of("/--/-/", "-/ -/"), 0))
        .isEqualTo(new LeanLexer.BlockCommentEnd(1, 5, true));
    assertThat(LeanLexer.hasUnterminatedLiteralOrComment("structure Foo where\n  /--/-/")).isTrue();
    assertThat(LeanLexer.skipLeadingWsAndBlockComments("/--/-/ def hidden := 1"))
        .isEqualTo("/--/-/ def hidden := 1");
  }

  @Test
  public void interpCmdStateTracksCommandsWithoutKeywordDuplication() {
    LeanLexer.InterpCmdState s = LeanLexer.InterpCmdState.INITIAL;
    assertThat(s.expectsQuote()).isFalse();
    assertThat(s.inTraceBracket()).isFalse();

    // `dbg_trace`, `println!`, `throwError` expect quote across spaces/newlines.
    LeanLexer.InterpCmdState dbg = s.onIdent("dbg_trace").onPunct(' ').onNewline();
    assertThat(dbg.expectsQuote()).isTrue();
    assertThat(dbg.inTraceBracket()).isFalse();
    assertThat(dbg.onPunct('+').expectsQuote()).isFalse();

    // `trace[Meta.debug]` and nested `trace[[Meta].debug]`, resetting on newline if unclosed.
    LeanLexer.InterpCmdState tr =
        s.onIdent("trace").onPunct('[').onIdent("Meta").onPunct('.').onIdent("debug");
    assertThat(tr.inTraceBracket()).isTrue();
    assertThat(tr.expectsQuote()).isFalse();
    assertThat(tr.onNewline()).isEqualTo(LeanLexer.InterpCmdState.INITIAL);
    assertThat(tr.onPunct(']').expectsQuote()).isTrue();
    assertThat(
            s.onIdent("trace_goal")
                .onPunct('[')
                .onPunct('[')
                .onIdent("a")
                .onPunct(']')
                .inTraceBracket())
        .isTrue();
    assertThat(
            s.onIdent("trace_goal")
                .onPunct('[')
                .onPunct('[')
                .onIdent("a")
                .onPunct(']')
                .onPunct(']')
                .expectsQuote())
        .isTrue();

    // `throwErrorAt x.y "..."`, `throwNamedError `a "..."`, `logNamedWarning «a».«b» "..."`,
    // `throwNamedError lean. "..."`, `throwErrorAt (← getRef) "..."`, and `*Named*At ref id "..."`.
    LeanLexer.InterpCmdState named =
        s.onIdent("throwErrorAt").onPunct(' ').onIdent("stx").onPunct('.').onIdent("arg");
    assertThat(named.expectsQuote()).isTrue();
    assertThat(
            s.onIdent("throwErrorAt")
                .onPunct(' ')
                .onPunct('(')
                .onPunct('←')
                .onIdent("getRef")
                .inTermDelimiter())
        .isTrue();
    assertThat(
            s.onIdent("throwErrorAt")
                .onPunct(' ')
                .onPunct('(')
                .onIdent("findStx")
                .onPunct(' ')
                .onQuote()
                .inTermDelimiter())
        .isTrue();
    assertThat(
            s.onIdent("throwErrorAt")
                .onPunct(' ')
                .onPunct('(')
                .onIdent("getRef")
                .onPunct(')')
                .onPunct(' ')
                .expectsQuote())
        .isTrue();
    assertThat(
            s.onIdent("throwErrorAt")
                .onPunct(' ')
                .onIdent("stx")
                .onPunct('[')
                .onNumber()
                .onPunct(']')
                .onPunct('.')
                .onIdent("lhs")
                .onPunct(' ')
                .expectsQuote())
        .isTrue();
    assertThat(
            s.onIdent("throwErrorAt")
                .onPunct(' ')
                .onPunct('#')
                .onIdent("eval")
                .onPunct(' ')
                .expectsQuote())
        .isFalse();
    assertThat(
            s.onIdent("throwErrorAt")
                .onPunct(' ')
                .onPunct('#')
                .onPunct('[')
                .onIdent("a")
                .onPunct(']')
                .onPunct(' ')
                .expectsQuote())
        .isTrue();
    assertThat(s.onIdent("throwNamedError").onPunct(' ').onPunct('`').onIdent("tag").expectsQuote())
        .isTrue();
    assertThat(
            s.onIdent("throwNamedError")
                .onPunct(' ')
                .onIdent("lean")
                .onPunct('.')
                .onPunct(' ')
                .expectsQuote())
        .isTrue();
    assertThat(
            s.onIdent("throwNamedErrorAt")
                .onPunct(' ')
                .onPunct('(')
                .onIdent("getRef")
                .onPunct(')')
                .onPunct(' ')
                .expectsQuote())
        .isFalse();
    assertThat(
            s.onIdent("logNamedWarningAt")
                .onPunct(' ')
                .onPunct('(')
                .onIdent("getRef")
                .onPunct(')')
                .onPunct(' ')
                .onIdent("lean")
                .onPunct('.')
                .expectsQuote())
        .isTrue();
    assertThat(
            s.onIdent("logNamedWarning")
                .onPunct(' ')
                .onGuillemet()
                .onPunct('.')
                .onGuillemet()
                .expectsQuote())
        .isTrue();
  }

  @Test
  public void lexerOperationsAreThreadSafe() throws Exception {
    ImmutableList<String> samples =
        ImmutableList.of(
            "\uFEFF/- a /- b -/ -/ def x := r#\"s\"# + s!\"{sorry}\"",
            "«sorryAx» + r\"\\\"\ntheorem t := sorry",
            "/-- doc -/ @[simp,\n inline] def y := '\uD83D\uDE00'");
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<String>> tasks = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        String s = samples.get(i % samples.size());
        tasks.add(() -> {
          LeanLexer.LeanLexState st = LeanLexer.createLeanLexState();
          LeanLexer.advanceLeanLexState(st, s);
          return LeanLexer.stripLeanCommentsAndStrings(s);
        });
      }
      List<Future<String>> futures = pool.invokeAll(tasks);
      for (int i = 0; i < futures.size(); i++) {
        String expected = LeanLexer.stripLeanCommentsAndStrings(samples.get(i % samples.size()));
        assertThat(futures.get(i).get()).isEqualTo(expected);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void cleanLineFastPathPreservesStateAndResetClearsAllFields() {
    ImmutableList<String> cleanSamples =
        ImmutableList.of(
            "",
            "theorem t_0_0 : True := trivial",
            "x -",
            "x /",
            "a » b",
            "def f (x : Nat) : α\uD835\uDC00 := x + 1",
            "dbg_trace",
            "throwErrorAt (ref)");
    for (String sample : cleanSamples) {
      assertThat(LeanLexer.stripLeanCommentsAndStrings(sample)).isEqualTo(sample);
      assertThat(LeanLexer.stripLeanCommentsAndStringsForHygiene(sample)).isEqualTo(sample);
    }
    // Quote-free BOM and CR inputs must bypass the clean fast path so normalization runs.
    assertThat(LeanLexer.stripLeanCommentsAndStrings("\uFEFFtheorem t : True := trivial"))
        .isEqualTo("theorem t : True := trivial");
    assertThat(LeanLexer.stripLeanCommentsAndStrings("a\rb")).isEqualTo("a\nb");

    // Command-expecting state set on a clean line (fast-path candidate) must carry to next line.
    LeanLexer.LeanLexState st = LeanLexer.createLeanLexState();
    assertThat(LeanLexer.advanceLeanLexState(st, "logNamedWarningAt (getRef) lean."))
        .isEqualTo("logNamedWarningAt (getRef) lean.");
    assertThat(LeanLexer.advanceLeanLexState(st, "\"x {sorry}\"")).isEqualTo("   {sorry} ");
    assertThat(st.hasOpenLiteralOrComment()).isFalse();
    assertThat(st.hasOpenInterpBrace()).isFalse();

    // Multi-line open interp brace must disable the fast path when returning on quote-free `}`.
    assertThat(LeanLexer.advanceLeanLexState(st, "dbg_trace \"a {")).isEqualTo("dbg_trace    {");
    assertThat(st.hasOpenInterpBrace()).isTrue();
    assertThat(st.hasOpenLiteralOrComment()).isTrue();
    assertThat(st.hasOpenDelimiters()).isTrue();
    assertThat(LeanLexer.advanceLeanLexState(st, "x} hidden")).isEqualTo("x}       ");
    assertThat(st.hasOpenInterpBrace()).isFalse();
    assertThat(st.inInterpString()).isTrue();
    assertThat(LeanLexer.advanceLeanLexState(st, "\"")).isEqualTo(" ");
    assertThat(st.hasOpenLiteralOrComment()).isFalse();

    // Pollute every state field (including mutually exclusive literal/comment states and
    // interpCmd), reset after each, and confirm every field clears cleanly.
    ImmutableList<String> dirtyLines =
        ImmutableList.of(
            "dbg_trace",
            "([{/-\"",
            "\"unclosed",
            "r##\"unclosed",
            "«unclosed",
            "s!\"{ unclosed",
            "s!\"unclosed");
    for (String dirty : dirtyLines) {
      LeanLexer.advanceLeanLexState(st, dirty);
      st.reset();
      assertThat(st.blockDepth()).isEqualTo(0);
      assertThat(st.inString()).isFalse();
      assertThat(st.inInterpString()).isFalse();
      assertThat(st.rawStringHashes()).isEqualTo(-1);
      assertThat(st.inGuillemet()).isFalse();
      assertThat(st.paren()).isEqualTo(0);
      assertThat(st.bracket()).isEqualTo(0);
      assertThat(st.brace()).isEqualTo(0);
      assertThat(st.hasOpenLiteralOrComment()).isFalse();
      assertThat(st.hasOpenInterpBrace()).isFalse();
      assertThat(st.hasOpenDelimiters()).isFalse();
      // Verifies interpCmd was also reset (plain `"ok"` does not enter interpolation).
      assertThat(LeanLexer.advanceLeanLexState(st, "\"{ok}\"")).isEqualTo("      ");
      assertThat(st.hasOpenLiteralOrComment()).isFalse();
    }
  }

  @Test
  public void supplementaryMaskNestedInterpBracketFloorAndMultilineCmdStates() {
    // Supplementary Unicode code point inside command interpolation preserves 1:1 UTF-16 length.
    String sup = "dbg_trace \"{😀} {sorry}\"";
    String supClean = LeanLexer.stripLeanCommentsAndStringsForHygiene(sup);
    assertThat(supClean).hasLength(sup.length());
    assertThat(supClean.indexOf("sorry")).isEqualTo(sup.indexOf("sorry"));
    String supMasked = LeanLexer.stripLeanCommentsAndStrings(sup);
    assertThat(supMasked).hasLength(sup.length());
    assertThat(supMasked).doesNotContain("sorry");

    // Braced terms inside interpolation and interpolated strings inside command refs keep quote
    // parity without resetting interpCmd prematurely.
    String bracedInInterp = "s!\"{throwErrorAt { a := 1 } \"{'\"'}\"} {r}\"";
    assertPreservesLengthAndNewlines(bracedInInterp);
    assertThat(LeanLexer.hasUnterminatedLiteralOrComment(bracedInInterp)).isFalse();
    String interpInCmdRef =
        "def f := throwErrorAt (← mkRef s!\"{x}\") \"bad {sorry}\"\ntheorem t : False := sorry";
    String interpInCmdRefHygiene = LeanLexer.stripLeanCommentsAndStringsForHygiene(interpInCmdRef);
    assertThat(interpInCmdRefHygiene).contains("{sorry}");
    assertThat(interpInCmdRefHygiene).doesNotContain("bad ");
    assertThat(LeanLexer.stripLeanCommentsAndStrings(interpInCmdRef)).doesNotContain("bad ");
    assertThat(LeanLexer.hasUnterminatedLiteralOrComment(interpInCmdRef)).isFalse();

    // Nested brackets and unclosed brackets inside attribute interpolations use a bracket floor.
    String nestedAttr = "@[foo [bar, s!\"{ ] }\"]]";
    assertThat(LeanLexer.findMatchingBracket(nestedAttr, 1)).isEqualTo(nestedAttr.length() - 1);
    String unclosedInAttr = "@[foo s!\"{ [ }\"]";
    assertThat(LeanLexer.findMatchingBracket(unclosedInAttr, 1))
        .isEqualTo(unclosedInAttr.length() - 1);
    String nestedUnclosedInAttr = "@[foo s!\"{ [ s!\"{ ] }\" }\"]";
    assertThat(LeanLexer.findMatchingBracket(nestedUnclosedInAttr, 1))
        .isEqualTo(nestedUnclosedInAttr.length() - 1);
    assertThat(
            LeanLexer.findMultiLineAttributeEnd(
                    ImmutableList.of("@[foo", "  s!\"{", "  [", "  }\"]"), 0, 0, 1, 3)
                .closed())
        .isTrue();

    // advanceLeanLexState emits end-of-line transitions identically across multi-line commands.
    LeanLexer.LeanLexState stNamed = LeanLexer.createLeanLexState();
    LeanLexer.advanceLeanLexState(stNamed, "throwNamedErrorAt stx");
    LeanLexer.advanceLeanLexState(stNamed, "myErr \"{'\"'}\"");
    assertThat(stNamed.hasOpenLiteralOrComment()).isFalse();

    LeanLexer.LeanLexState stTrace = LeanLexer.createLeanLexState();
    LeanLexer.advanceLeanLexState(stTrace, "trace");
    assertThat(LeanLexer.advanceLeanLexState(stTrace, "[1] \"open {")).isEqualTo("[1]        ");
    assertThat(stTrace.inString()).isTrue();
    assertThat(stTrace.hasOpenInterpBrace()).isFalse();

    LeanLexer.LeanLexState stTraceInInterp = LeanLexer.createLeanLexState();
    LeanLexer.advanceLeanLexState(stTraceInInterp, "s!\"{ trace[a");
    assertThat(LeanLexer.advanceLeanLexState(stTraceInInterp, "] \"open {")).isEqualTo("]        ");
    assertThat(stTraceInInterp.inString()).isTrue();

    // Shared hygiene guillemet extractor ignores comments, plain strings, and raw strings while
    // collecting unmasked and command/prefixed-interpolated guillemets.
    String guillemetSrc =
        String.join(
            "\n",
            "-- «ignored_comment»",
            "/- «ignored_block» -/",
            "def s := \"«ignored_str»\"",
            "def r := r#\"«ignored_raw»\"#",
            "def «top_id» := s!\"{«interp_id»}\" + dbg_trace \"{'\"'} {«cmd_id»}\"");
    assertThat(LeanLexer.extractGuillemetIdentifiersForHygiene(guillemetSrc))
        .containsExactly("top_id", "interp_id", "cmd_id")
        .inOrder();
  }
}
