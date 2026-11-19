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

import com.google.common.html.types.SafeHtml;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.jgit.lib.Config;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Adversarial security and rendering-integrity tests for {@link LeanHtml#renderDiff}. */
@RunWith(JUnit4.class)
public class LeanDiffAdversarialTest {

  @Test
  public void blankLineOnlyDiffBetweenBlocksFallsBackToNullInsteadOfHidingChanges() {
    String left = "def keepA : Nat := 1\n\ndef keepB : Nat := 2\n";
    String right = "\n\ndef keepA : Nat := 1\n\n\n\ndef keepB : Nat := 2\n\n";
    assertThat(LeanHtml.renderDiff(left, right, new Config(), null, null, "BlankLines.lean"))
        .isNull();
  }

  @Test
  public void crlfOnlyLineEndingDiffFallsBackToNullInsteadOfHidingChanges() {
    String lf = "def a := 1\ndef b := 2\n";
    String crlf = "def a := 1\r\ndef b := 2\r\n";
    String cr = "def a := 1\rdef b := 2\r";
    assertThat(LeanHtml.renderDiff(crlf, lf, new Config(), null, null, "Crlf.lean")).isNull();
    assertThat(LeanHtml.renderDiff(cr, lf, new Config(), null, null, "Cr.lean")).isNull();
  }

  @Test
  public void delimiterOnlyBannerAndModuleDocDiffsRenderRawChanges() {
    String left =
        """
        /-! Title -/
        -- ====
        -- Section
        -- ====
        def x : Nat := 1
        """;
    String right =
        """
        /-!
        Title
        -/
        -- ----
        -- Section
        -- ----
        def x : Nat := 1
        """;
    SafeHtml safe = LeanHtml.renderDiff(left, right, new Config(), null, null, "Delims.lean");
    assertThat(safe).isNotNull();
    String html = safe.getSafeHtmlString();
    assertThat(html).contains("LeanCode-line--deleted");
    assertThat(html).contains("LeanCode-line--added");
    assertThat(html).contains("-- ====");
    assertThat(html).contains("-- ----");
  }

  @Test
  public void movedAndRenamedDeclarationsShowHeaderAndBodyChanges() {
    String left =
        """
        theorem helper_old : True := by
          trivial

        theorem anchor_one : 1 = 1 := by
          rfl

        theorem anchor_two : 2 = 2 := by
          rfl
        """;
    String right =
        """
        theorem anchor_one : 1 = 1 := by
          rfl

        theorem anchor_two : 2 = 2 := by
          rfl

        theorem helper_new : True := by
          sorry
        """;
    SafeHtml safe = LeanHtml.renderDiff(left, right, new Config(), null, null, "Moved.lean");
    assertThat(safe).isNotNull();
    String html = safe.getSafeHtmlString();
    assertThat(html).contains("helper_old");
    assertThat(html).contains("helper_new");
    assertThat(html).contains("sorry");
    assertThat(html).contains("LeanDecl-badge--error");
  }

  @Test
  public void diffStrategyChangeWithoutBodyOrSigChangeNeverHidesDiff() {
    String left = "theorem t : True := trivial\n";
    String right = "theorem t : True := by trivial\n";
    SafeHtml safe = LeanHtml.renderDiff(left, right, new Config(), null, null, "Tactic.lean");
    assertThat(safe).isNotNull();
    String html = safe.getSafeHtmlString();
    assertThat(html).contains("LeanCode-line--deleted");
    assertThat(html).contains("LeanCode-line--added");
    assertThat(html).contains("trivial");
  }

  @Test
  public void diffNeutralizesTrojanBidiControlsAndHomoglyphs() {
    String left = "theorem ok : True := by\n  trivial\n";
    String right = "theorem \u043ek : True := by\n  -- \u202Ehide\u200B\n  trivial\n";
    SafeHtml safe = LeanHtml.renderDiff(left, right, new Config(), null, null, "Trojan.lean");
    assertThat(safe).isNotNull();
    String html = safe.getSafeHtmlString();
    assertThat(html).contains("<div class=\"LeanTrojanBanner\" role=\"alert\">");
    assertThat(html).contains("<span class=\"LeanTrojanChar\">U+202E</span>");
    assertThat(html).contains("<span class=\"LeanTrojanChar\">U+200B</span>");
    assertThat(html).contains("homoglyph");
    assertThat(LeanSecurity.containsHiddenOrSurrogate(html)).isFalse();
  }

  @Test
  public void diffOutputCapAbortsEarlyOnExpandingTokens() {
    String expanding = ("-- " + "\u200B".repeat(150) + "\n").repeat(5);
    LeanRequestBudget tightOutput =
        LeanRequestBudget.forTesting(
            LeanRequestBudget.MAX_REQUEST_INPUT_BYTES, 4_000, 50, 750_000_000L, () -> 0L);
    assertThat(
            LeanHtml.renderDiff(
                "def x := 1\n".length(),
                "def x := 1\n",
                expanding.getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                expanding,
                new Config(),
                null,
                null,
                "Cap.lean",
                tightOutput))
        .isNull();
  }

  @Test
  public void perRequestBudgetEnforcesCumulativeOutputCharsAndCpuDeadlineDeterministically() {
    // Cumulative output char budget across calls: first diff succeeds, second exceeds remaining.
    LeanRequestBudget outputBudget =
        LeanRequestBudget.forTesting(
            LeanRequestBudget.MAX_REQUEST_INPUT_BYTES, 4_000, 50, 750_000_000L, () -> 0L);
    String smallLeft = "def a : Nat := 1\n";
    String smallRight = "def a : Nat := 2\n";
    SafeHtml first =
        LeanHtml.renderDiff(
            smallLeft.length(),
            smallLeft,
            smallRight.length(),
            smallRight,
            new Config(),
            null,
            null,
            "One.lean",
            outputBudget);
    assertThat(first).isNotNull();
    assertThat(outputBudget.filesRendered()).isEqualTo(1);
    assertThat(outputBudget.outputCharsUsed()).isEqualTo(first.getSafeHtmlString().length());

    StringBuilder largerRight = new StringBuilder();
    for (int i = 0; i < 40; i++) {
      largerRight.append("def f").append(i).append(" : Nat := ").append(i + 1).append('\n');
    }
    SafeHtml second =
        LeanHtml.renderDiff(
            smallLeft.length(),
            smallLeft,
            largerRight.length(),
            largerRight.toString(),
            new Config(),
            null,
            null,
            "Two.lean",
            outputBudget);
    assertThat(second).isNull();
    assertThat(outputBudget.filesRendered()).isEqualTo(1);

    // Cooperative CPU deadline check via deterministic fake clock.
    AtomicLong ticks = new AtomicLong(0L);
    LeanRequestBudget cpuBudget =
        LeanRequestBudget.forTesting(
            LeanRequestBudget.MAX_REQUEST_INPUT_BYTES,
            LeanRequestBudget.MAX_REQUEST_OUTPUT_CHARS,
            50,
            750_000_000L,
            () -> ticks.getAndAdd(300_000_000L));
    StringBuilder multiLineLeft = new StringBuilder();
    StringBuilder multiLineRight = new StringBuilder();
    for (int i = 0; i < 120; i++) {
      multiLineLeft.append("def d").append(i).append(" : Nat := ").append(i).append('\n');
      multiLineRight.append("def d").append(i).append(" : Nat := ").append(i + 1).append('\n');
    }
    SafeHtml aborted =
        LeanHtml.renderDiff(
            multiLineLeft.length(),
            multiLineLeft.toString(),
            multiLineRight.length(),
            multiLineRight.toString(),
            new Config(),
            null,
            null,
            "Cpu.lean",
            cpuBudget);
    assertThat(aborted).isNull();
    assertThat(cpuBudget.isExhausted()).isTrue();
    assertThat(
            LeanHtml.renderDiff(
                smallLeft.length(),
                smallLeft,
                smallRight.length(),
                smallRight,
                new Config(),
                null,
                null,
                "AfterCpu.lean",
                cpuBudget))
        .isNull();
  }

  @Test
  public void renderDiffAbortsCooperativelyInsideAlignLeanBlocks() {
    StringBuilder left = new StringBuilder();
    StringBuilder right = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      left.append("def f").append(i).append(" (x : Nat) : Nat :=\n  x + ").append(i).append("\n\n");
      right
          .append("def f")
          .append(i)
          .append(" (y : Nat) : Nat :=\n  y * 2 + ")
          .append(i + 1)
          .append("\n\n");
    }

    // Calls 1..4 (ctor, beginOperation, post-parse check, align entry) stay under 750 ms;
    // call 5 (inside alignLeanBlocks loops) crosses the CPU deadline and aborts cleanly.
    AtomicInteger clockCalls = new AtomicInteger();
    LeanRequestBudget midAlignBudget =
        LeanRequestBudget.forTesting(
            LeanRequestBudget.MAX_REQUEST_INPUT_BYTES,
            LeanRequestBudget.MAX_REQUEST_OUTPUT_CHARS,
            50,
            750_000_000L,
            () -> clockCalls.incrementAndGet() >= 5 ? 900_000_000L : 100_000_000L);

    SafeHtml aborted =
        LeanHtml.renderDiff(
            left.length(),
            left.toString(),
            right.length(),
            right.toString(),
            new Config(),
            null,
            null,
            "MidAlignAbort.lean",
            midAlignBudget);
    assertThat(aborted).isNull();
    assertThat(midAlignBudget.isExhausted()).isTrue();
    assertThat(midAlignBudget.filesRendered()).isEqualTo(0);
    assertThat(clockCalls.get()).isAtLeast(5);
    assertThat(clockCalls.get()).isLessThan(15);
  }

  @Test
  public void renderDiffChecksBudgetAfterLeftParseAndRejectsMicroBlockBomb() {
    String microBlocks = ("open A in ".repeat(10) + "\n").repeat(2_600);
    assertThat(
            LeanHtml.renderDiff(
                microBlocks, "def x := 1\n", new Config(), null, null, "MicroDiff.lean"))
        .isNull();

    // Call 1 = beginOperation (< deadline), Call 2 = right after parse(leftSource) (>= deadline),
    // Call 3 = finally recordOutcome; parse(rightSource) and alignment never run.
    AtomicInteger clockCalls = new AtomicInteger();
    LeanRequestBudget postLeftBudget =
        LeanRequestBudget.forTesting(
            LeanRequestBudget.MAX_REQUEST_INPUT_BYTES,
            LeanRequestBudget.MAX_REQUEST_OUTPUT_CHARS,
            50,
            750_000_000L,
            () -> clockCalls.incrementAndGet() >= 2 ? 900_000_000L : 100_000_000L);
    assertThat(
            LeanHtml.renderDiff(
                12,
                "def a := 1\n",
                12,
                "def a := 2\n",
                new Config(),
                null,
                null,
                "LeftAbort.lean",
                postLeftBudget))
        .isNull();
    assertThat(postLeftBudget.isExhausted()).isTrue();
    assertThat(clockCalls.get()).isEqualTo(3);
  }

  @Test
  public void renderDiffEnforcesCumulativeRequestBlockBudgetAcrossFiles() {
    StringBuilder left = new StringBuilder();
    StringBuilder right = new StringBuilder();
    for (int i = 0; i < 5_800; i++) {
      left.append("def t").append(i).append(" : Nat := 1\n");
      right.append("def t").append(i).append(" : Nat := ").append(i == 0 ? 2 : 1).append('\n');
    }
    String leftStr = left.toString();
    String rightStr = right.toString();
    LeanRequestBudget budget = LeanRequestBudget.forRequest();

    assertThat(
            LeanHtml.renderDiff(
                leftStr.length(),
                leftStr,
                rightStr.length(),
                rightStr,
                new Config(),
                null,
                null,
                "Dense0.lean",
                budget))
        .isNotNull();
    assertThat(
            LeanHtml.renderDiff(
                leftStr.length(),
                leftStr,
                rightStr.length(),
                rightStr,
                new Config(),
                null,
                null,
                "Dense1.lean",
                budget))
        .isNotNull();
    assertThat(budget.filesRendered()).isEqualTo(2);
    assertThat(budget.blocksUsed()).isEqualTo(23_200);

    // 3rd file (5,800 left + 5,800 right) exceeds 32,000 cumulative blocks; right side fails
    // without exhausting the budget so smaller remaining diffs still succeed.
    assertThat(
            LeanHtml.renderDiff(
                leftStr.length(),
                leftStr,
                rightStr.length(),
                rightStr,
                new Config(),
                null,
                null,
                "Dense2.lean",
                budget))
        .isNull();
    assertThat(budget.isExhausted()).isFalse();
    assertThat(budget.canAttempt(128, 128)).isTrue();
    assertThat(budget.blocksUsed()).isEqualTo(29_000);

    String smallLeft = "def s : Nat := 1\n".repeat(1_500);
    String smallRight = "def s : Nat := 1\n".repeat(1_499) + "def s : Nat := 2\n";
    assertThat(
            LeanHtml.renderDiff(
                smallLeft.length(),
                smallLeft,
                smallRight.length(),
                smallRight,
                new Config(),
                null,
                null,
                "SmallFit.lean",
                budget))
        .isNotNull();
    assertThat(budget.blocksUsed()).isEqualTo(32_000);
  }

  @Test
  public void renderDiffChargesOverMaxRenderBlocksDiffAgainstCumulativeBudget() {
    String micro26k = ("open A in ".repeat(10) + "\n").repeat(2_600);
    String micro7k = ("open B in ".repeat(10) + "\n").repeat(700);
    LeanRequestBudget budget = LeanRequestBudget.forRequest();

    // 26,000 blocks exceeds MAX_RENDER_BLOCKS (25,000) and still charges blocksUsed() == 26,000
    // so only 6,000 blocks remain out of MAX_REQUEST_BLOCKS (32,000).
    assertThat(
            LeanHtml.renderDiff(
                micro26k.length(),
                micro26k,
                16,
                "def b : Nat := 2\n",
                new Config(),
                null,
                null,
                "TooManyBlocks.lean",
                budget))
        .isNull();
    assertThat(budget.blocksUsed()).isEqualTo(26_000);
    assertThat(budget.isExhausted()).isFalse();

    assertThat(
            LeanHtml.renderDiff(
                micro7k.length(),
                micro7k,
                16,
                "def c : Nat := 2\n",
                new Config(),
                null,
                null,
                "OverflowBlocks.lean",
                budget))
        .isNull();
    assertThat(budget.blocksUsed()).isEqualTo(26_000);
  }

  @Test
  public void structureWhitespaceOnlyAndEmptyCommentEditsFallBackToRawLines() {
    String leftWs = "structure S where\n  x : Nat := 0\n";
    String rightWs = "structure S where\n  x   :   Nat   :=   0\n";
    SafeHtml wsSafe =
        LeanHtml.renderDiff(leftWs, rightWs, new Config(), null, null, "StructWs.lean");
    assertThat(wsSafe).isNotNull();
    String wsHtml = wsSafe.getSafeHtmlString();
    assertThat(wsHtml).doesNotContain("LeanTable");
    assertThat(wsHtml).contains("LeanCode-line--deleted");
    assertThat(wsHtml).contains("LeanCode-line--added");
    assertThat(wsHtml)
        .contains(
            "x   :   <span class=\"LeanTok--type\">Nat</span>   <span"
                + " class=\"LeanTok--operator\">:=</span>   <span"
                + " class=\"LeanTok--number\">0</span>");

    String leftEmptyComment = "structure S where\n  x : Nat --\n";
    String rightNoComment = "structure S where\n  x : Nat\n";
    SafeHtml commentSafe =
        LeanHtml.renderDiff(
            leftEmptyComment, rightNoComment, new Config(), null, null, "StructEmptyComment.lean");
    assertThat(commentSafe).isNotNull();
    String commentHtml = commentSafe.getSafeHtmlString();
    assertThat(commentHtml).doesNotContain("LeanTable");
    assertThat(commentHtml).contains("LeanCode-line--deleted");
    assertThat(commentHtml).contains("LeanCode-line--added");
    assertThat(commentHtml)
        .contains(
            "  x : <span class=\"LeanTok--type\">Nat</span> <span"
                + " class=\"LeanTok--comment\">--</span>");
  }
}
