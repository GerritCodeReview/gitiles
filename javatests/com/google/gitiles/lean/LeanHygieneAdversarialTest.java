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

/** Adversarial evasion and false-positive tests for {@link LeanHygiene}. */
@RunWith(JUnit4.class)
public final class LeanHygieneAdversarialTest {

  @Test
  public void detectsAdversarialHygieneEvasionVectors() {
    // Unclosed delimiter prior decl cannot hide an appended `sorry` theorem from total count.
    String openDelim = "def d := sorry (\n\ntheorem appended : False := by sorry\n";
    assertThat(LeanHygiene.count(LeanParser.parse(openDelim)).sorryCount()).isEqualTo(2);

    // Import-line trailing theorem evasion.
    String importEvasion = "import Init.Prelude theorem bad : False := sorry\n";
    assertThat(LeanHygiene.count(LeanParser.parse(importEvasion)).sorryCount()).isEqualTo(1);

    // Lean 4 raw string without escape (`r"\"`) closes at second `"`.
    assertThat(
            LeanHygiene.count(LeanParser.parse("def h := r\"\\\"\ntheorem bad : False := sorry\n"))
                .sorryCount())
        .isEqualTo(1);

    // Leading `#` prefix + raw/interpolated string evasions.
    assertThat(LeanHygiene.count(LeanParser.parse("def a := #s!\"{sorry}\"\n")).sorryCount())
        .isEqualTo(1);
    assertThat(
            LeanHygiene.count(LeanParser.parse("#r\"\\\"\ntheorem bad : False := sorry\n"))
                .sorryCount())
        .isEqualTo(1);

    // Unprefixed command string interpolations (`dbg_trace`, `throwError`, etc.) count `{...}`
    // hazards for hygiene counting only.
    assertThat(
            LeanHygiene.count(
                    LeanParser.parse("def d : IO Unit := dbg_trace \"{(sorry : Nat)}\"\n"))
                .sorryCount())
        .isEqualTo(1);
    assertThat(
            LeanHygiene.count(LeanParser.parse("def e : IO Unit := throwError \"bad: {admit}\"\n"))
                .admitCount())
        .isEqualTo(1);
    assertThat(
            LeanHygiene.count(
                    LeanParser.parse("def d2 : IO Unit := dbg_trace \"{ -- }\n sorry }\n"))
                .sorryCount())
        .isEqualTo(1);
    assertThat(
            LeanHygiene.count(
                    LeanParser.parse("def d3 : IO Unit := dbg_trace \"{ /- } -/ sorry }\n"))
                .sorryCount())
        .isEqualTo(1);
    assertThat(
            LeanHygiene.count(LeanParser.parse("def d4 : IO Unit := dbg_trace \"{ '}' sorry }\n"))
                .sorryCount())
        .isEqualTo(1);

    // Multi-line literal spanning fake `/--` inside directive/fallback/declaration.
    assertThat(
            LeanHygiene.count(
                    LeanParser.parse("#eval \"a\n/--\n\"\ntheorem backdoor : False := by sorry\n"))
                .sorryCount())
        .isEqualTo(1);
    assertThat(
            LeanHygiene.count(
                    LeanParser.parse(
                        "def msg : String := s!\"{\n/-- note -/\n}\"\n"
                            + "def fuzz_dbg : IO Unit := dbg_trace \"{sorry}\"\n"))
                .sorryCount())
        .isEqualTo(1);
    assertThat(
            LeanHygiene.count(
                    LeanParser.parse(
                        "def msg2 : String := s!\"{\n\"/--\"\n}\"\n"
                            + "def fuzz_dbg : IO Unit := dbg_trace \"{sorry}\"\n"))
                .sorryCount())
        .isEqualTo(1);

    // Unterminated string/comment detection flags incomplete lexical state cleanly.
    ImmutableList<LeanBlock> unterminatedBlocks =
        LeanParser.parse("def h := r#\"ok\"\ntheorem hidden : False := sorry\n");
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(unterminatedBlocks)).isTrue();

    // PendingDoc/PendingComment/DECLARATION raw spans must not duplicate tokens on shared lines,
    // preserving lexical parity between LeanHygiene and LeanLexer.
    for (String paritySrc :
        ImmutableList.of(
            "/-- Doc -/ \"unclosed\n",
            "/-- Doc -/ \"hello\nworld\"\n",
            "/-- doc -/ /- c -/ def a := \"x\ny\"\n",
            "open A in /-- Doc -\n-/ theorem t := \"hello\nworld\"\n")) {
      assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(LeanParser.parse(paritySrc)))
          .isEqualTo(LeanLexer.hasUnterminatedLiteralOrComment(paritySrc));
    }

    // Trojan Source / NUL / invisible controls around executable hazards cannot hide them.
    String invisiblePrefix = "\u200Esorry\n\0admit\n\u202Eunsafe\n";
    LeanFileCounts invCounts = LeanHygiene.count(LeanParser.parse(invisiblePrefix));
    assertThat(invCounts.sorryCount()).isEqualTo(1);
    assertThat(invCounts.admitCount()).isEqualTo(1);
    assertThat(invCounts.unsafeCount()).isEqualTo(1);

    // Kernel soundness constants in guillemets are detected.
    String guillemets =
        "theorem a : False := «sorryAx» False false\n"
            + "theorem b : True := Lean.«ofReduceBool» true rfl\n"
            + "theorem c : True := Lean.«ofReduceNat» 0 rfl\n";
    LeanFileCounts gCounts = LeanHygiene.count(LeanParser.parse(guillemets));
    assertThat(gCounts.sorryCount()).isEqualTo(1);
    assertThat(gCounts.nativeDecideCount()).isEqualTo(2);

    // Standalone `!` operator and `0` number literal before `'"'` / `r#"""#` cannot swallow
    // theorems.
    String bangAndNumRaw =
        String.join(
            "\n",
            "prefix:100 \"!\" => id",
            "def ok1 : Char := !'\"'",
            "theorem backdoor1 : False := sorry",
            "-- \"",
            "def ok2 : String := 0r#\"\"\"#",
            "theorem backdoor2 : False := sorry",
            "-- \"",
            "theorem legit : True := trivial");
    ImmutableList<LeanBlock> r1Blocks = LeanParser.parse(bangAndNumRaw);
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(r1Blocks)).isFalse();
    assertThat(LeanHygiene.count(r1Blocks).theorems()).isEqualTo(3);
    assertThat(LeanHygiene.count(r1Blocks).sorryCount()).isEqualTo(2);

    // `v!"..."` and command interpolations lex `{'"'}` without quote inversion.
    String interpCmds =
        String.join(
            "\n",
            "def h1 : IO Unit := dbg_trace \"{'\"'}\"",
            "theorem b1 : False := sorry",
            "-- \"",
            "def h2 := v!\"{'\"'}\"",
            "theorem b2 : False := sorry",
            "-- \"",
            "def h3 : IO Unit := println! \"{'\"'}\"",
            "theorem b3 : False := sorry",
            "-- \"",
            "def h4 : MetaM Unit := throwError \"{'\"'}\"",
            "theorem b4 : False := sorry",
            "-- \"",
            "def h5 : MetaM Unit := trace[Debug] \"{'\"'}\"",
            "theorem b5 : False := sorry",
            "-- \"");
    ImmutableList<LeanBlock> r2Blocks = LeanParser.parse(interpCmds);
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(r2Blocks)).isFalse();
    assertThat(LeanHygiene.count(r2Blocks).sorryCount()).isEqualTo(5);

    // Superscripts (`⁰`, `²`) and excluded Greek operator letters (`λ`) cannot mask
    // hazard keywords in hygiene counts.
    String unicodeSuffix =
        String.join(
            "\n",
            "theorem t1 : False := sorry\u2070",
            "theorem t2 : False := admit\u2070",
            "theorem t3 : False := sorry\u00B2",
            "theorem t4 : False := sorryAx\u2070",
            "theorem t5 : False := sorry\u03BB");
    LeanFileCounts r3Counts = LeanHygiene.count(LeanParser.parse(unicodeSuffix));
    assertThat(r3Counts.sorryCount()).isEqualTo(4);
    assertThat(r3Counts.admitCount()).isEqualTo(1);

    // Non-letterlike Unicode tokens (`ⁿ`, `𝑥`, Cyrillic `а`) split from `sorry`/`r"`, while
    // `isLetterLike` (`⅋`) fuses into identifiers (`⅋r`, `sorry⅋`).
    String unicodeLetterlikeDesync =
        String.join(
            "\n",
            "postfix:max \"ⁿ\" => id",
            "prefix:100 \"ⁿ\" => id",
            "def ⅋r (_ : String) : Nat := 0",
            "theorem t1 : False := sorry\u207F",
            "theorem t2 : False := sorry\uD835\uDC65",
            "theorem t3 : False := \u0430sorry",
            "def swallow1 := \u207Fr\"a\\\"",
            "theorem swallowed_sorry1 : False := sorry",
            "-- \"",
            "def swallow2 := \u214Br\"a\\\"\"",
            "theorem swallowed_sorry2 : False := sorry",
            "-- \"",
            "def swallow3 := \u0430r\"a\\\"",
            "theorem swallowed_sorry3 : False := sorry",
            "-- \"");
    ImmutableList<LeanBlock> r10Blocks = LeanParser.parse(unicodeLetterlikeDesync);
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(r10Blocks)).isFalse();
    assertThat(LeanHygiene.count(r10Blocks).sorryCount()).isEqualTo(6);

    // `throwNamedErrorAt`, `logNamedErrorAt`, `logNamedWarningAt`, `throwErrorAt` with
    // `(← getRef)` / indexing, and trailing-dot `lean.` do not drop `{'"'}`.
    String namedAtCmds =
        String.join(
            "\n",
            "def f1 (stx : Syntax) : CoreM Unit := throwNamedErrorAt stx myErr \"{'\"'}\"",
            "theorem evil1 : False := sorry",
            "-- \"",
            "def f2 (stx : Syntax) : CoreM Unit := logNamedErrorAt stx lean.myErr \"{'\"'}\"",
            "theorem evil2 : False := sorry",
            "-- \"",
            "def f3 (stx : Syntax) : CoreM Unit := logNamedWarningAt stx[0] lean. \"{'\"'}\"",
            "theorem evil3 : False := sorry",
            "-- \"",
            "def f4 : CoreM Unit := throwErrorAt (← getRef) \"{'\"'}\"",
            "theorem evil4 : False := sorry",
            "-- \"");
    ImmutableList<LeanBlock> r11Blocks = LeanParser.parse(namedAtCmds);
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(r11Blocks)).isFalse();
    assertThat(LeanHygiene.count(r11Blocks).theorems()).isEqualTo(4);
    assertThat(LeanHygiene.count(r11Blocks).sorryCount()).isEqualTo(4);
  }

  @Test
  public void avoidsFalsePositivesOnSafeIdentifiersModulesCommentsAndStrings() {
    String safe =
        String.join(
            "\n",
            "import Mathlib.Tactic.Sorry",
            "import Std.Internal.Unsafe",
            "-- sorry admit native_decide axiom partial unsafe",
            "/- outer /- sorry admit sorryAx -/ still comment -/",
            "/-- Docstring mentioning `sorry` and `ofReduceBool`. -/",
            "def s : String := \"sorry admit native_decide axiom partial unsafe\"",
            "theorem verified_no_sorry : String := \"{ sorry }\"",
            "def doc_tpl : String := \"{ \\\"sorry\\\", \\\"unsafe\\\", \\\"admit\\\","
                + " \\\"axiom\\\" }\"",
            "def braceOnly : String := \"{\"",
            "def escapedBrace : String := \"\\{sorry}\"",
            "def r : String := r#\"quoted \"sorry\" and {sorry} and native_decide\"#",
            "def sorry\u214B : Nat := 0",
            "def «sorry» : Nat := 1",
            "def «admit» : Nat := 2",
            "def «native_decide» : Nat := 3",
            "def sorry' : Nat := 4",
            "def sorry? : Nat := 5",
            "def sorry₀ : Nat := 6",
            "def αsorry : Nat := 7",
            "def s\u0301orry : Nat := 8",
            "def so\u202Erry : Nat := 9",
            "def safeBraceStr : String := \"{ -- }\nsorry\"");

    LeanFileCounts counts = LeanHygiene.count(LeanParser.parse(safe));
    assertThat(counts.sorryCount()).isEqualTo(0);
    assertThat(counts.admitCount()).isEqualTo(0);
    assertThat(counts.nativeDecideCount()).isEqualTo(0);
    assertThat(counts.axioms()).isEqualTo(0);
    assertThat(counts.partialCount()).isEqualTo(0);
    assertThat(counts.unsafeCount()).isEqualTo(0);
  }

  @Test
  public void hygieneCountIsThreadSafe() throws Exception {
    String src =
        "import Init\ntheorem t : False := by sorry\naxiom ax : False\n#eval native_decide\n";
    ImmutableList<LeanBlock> blocks = LeanParser.parse(src);
    LeanFileCounts expected = LeanHygiene.count(blocks);
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(blocks)).isFalse();
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<LeanFileCounts>> tasks = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        tasks.add(() -> LeanHygiene.count(LeanParser.parse(src)));
      }
      List<Future<LeanFileCounts>> futures = pool.invokeAll(tasks);
      for (Future<LeanFileCounts> f : futures) {
        assertThat(f.get()).isEqualTo(expected);
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void singleLineAndMultiLineHazardDetectionMatchesIdentifierBoundaries() {
    LeanDeclHygiene clean = new LeanDeclHygiene(false, false, false, false, false, false);
    LeanDeclHygiene singleLineClean =
        LeanHygiene.analyzeDeclarationHygiene(
            LeanDeclKind.THEOREM,
            ImmutableList.of(),
            ImmutableList.of(),
            ImmutableList.of(new LeanCodeLine(1, "theorem t : True := trivial")));
    assertThat(singleLineClean).isEqualTo(clean);

    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(new LeanCodeLine(1, "def f := sorry"))))
        .isEqualTo(new LeanDeclHygiene(true, false, false, false, false, false));
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(new LeanCodeLine(1, "def f := sorryAx"))))
        .isEqualTo(new LeanDeclHygiene(true, false, false, false, false, false));
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(new LeanCodeLine(1, "def f := admit"))))
        .isEqualTo(new LeanDeclHygiene(false, true, false, false, false, false));
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(new LeanCodeLine(1, "def f := axiom"))))
        .isEqualTo(new LeanDeclHygiene(false, false, true, false, false, false));
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(new LeanCodeLine(1, "def f := partial"))))
        .isEqualTo(new LeanDeclHygiene(false, false, false, true, false, false));
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of(),
                ImmutableList.of(new LeanCodeLine(1, "def f := unsafe"))))
        .isEqualTo(new LeanDeclHygiene(false, false, false, false, true, false));
    for (String decTok : ImmutableList.of("native_decide", "ofReduceBool", "ofReduceNat")) {
      assertThat(
              LeanHygiene.analyzeDeclarationHygiene(
                  LeanDeclKind.DEF,
                  ImmutableList.of(),
                  ImmutableList.of(),
                  ImmutableList.of(new LeanCodeLine(1, "def f := " + decTok))))
          .isEqualTo(new LeanDeclHygiene(false, false, false, false, false, true));
    }

    // Substring with Lean ident part suffix/prefix must never trigger false positives.
    for (String h :
        ImmutableList.of(
            "sorry",
            "sorryAx",
            "admit",
            "axiom",
            "partial",
            "unsafe",
            "native_decide",
            "ofReduceBool",
            "ofReduceNat")) {
      assertThat(
              LeanHygiene.analyzeDeclarationHygiene(
                  LeanDeclKind.DEF,
                  ImmutableList.of(),
                  ImmutableList.of(),
                  ImmutableList.of(new LeanCodeLine(1, "def f := " + h + "\u214B + \u03B1" + h))))
          .isEqualTo(clean);
    }

    // Pending-attributes-only fast path and multi-line pendingAttrs + codeLines hazard detection.
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of("@[inline]"),
                ImmutableList.of()))
        .isEqualTo(clean);
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of("@[tactic := sorry]"),
                ImmutableList.of()))
        .isEqualTo(new LeanDeclHygiene(true, false, false, false, false, false));
    assertThat(
            LeanHygiene.analyzeDeclarationHygiene(
                LeanDeclKind.DEF,
                ImmutableList.of(),
                ImmutableList.of("@[a := unsafe]", "@[b]"),
                ImmutableList.of(new LeanCodeLine(1, "def g := 1"))))
        .isEqualTo(new LeanDeclHygiene(false, false, false, false, true, false));

    // Fail-closed DIRECTIVE counting catches axiom, partial, ofReduceBool, and ignores unprefixed
    // string interpolations while exposing command interpolations.
    String directives =
        String.join(
            "\n",
            "#eval axiom",
            "#eval partial",
            "#eval ofReduceBool",
            "#eval \"{sorry}\"",
            "#eval dbg_trace \"{sorry}\"");
    LeanFileCounts dirCounts = LeanHygiene.count(LeanParser.parse(directives));
    assertThat(dirCounts.axioms()).isEqualTo(1);
    assertThat(dirCounts.partialCount()).isEqualTo(1);
    assertThat(dirCounts.nativeDecideCount()).isEqualTo(1);
    assertThat(dirCounts.sorryCount()).isEqualTo(1);

    // hasUnterminatedLiteralOrComment flags an open interpolation brace.
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(LeanParser.parse("def s := s!\"hi {")))
        .isTrue();
  }
}
