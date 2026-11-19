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
import static org.junit.Assert.assertThrows;

import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class LeanDiffEngineAdversarialTest {

  private static boolean rowHasVisibleChange(AlignedLeanRow row) {
    if (row.status() == DiffBlockStatus.ADDED || row.status() == DiffBlockStatus.DELETED) {
      return true;
    }
    if (row.status() == DiffBlockStatus.UNCHANGED) {
      return false;
    }
    if (row.moduleDocDiff() != null) {
      return row.moduleDocDiff().changed()
          && !row.moduleDocDiff().leftText().equals(row.moduleDocDiff().rightText());
    }
    if (row.bannerDiff() != null) {
      return row.bannerDiff().changed()
          && !row.bannerDiff().leftText().equals(row.bannerDiff().rightText());
    }
    if (row.lineDiff() != null) {
      return row.lineDiff().stream().anyMatch(l -> l.status() != DiffBlockStatus.UNCHANGED);
    }
    if (row.declDiff() != null) {
      LeanDeclarationDiffData dd = row.declDiff();
      return dd.docChanged() || dd.signatureChanged() || dd.bodyChanged() || dd.fieldsChanged();
    }
    return false;
  }

  private static void assertAllBlocksPreservedInOrder(
      List<LeanBlock> blocksA, List<LeanBlock> blocksB, List<AlignedLeanRow> rows) {
    List<LeanBlock> gotA = new ArrayList<>();
    List<LeanBlock> gotB = new ArrayList<>();
    for (AlignedLeanRow row : rows) {
      switch (row.status()) {
        case UNCHANGED -> {
          gotA.add(row.leftBlock());
          gotB.add(row.rightBlock());
          assertThat(row.leftBlock().raw()).isEqualTo(row.rightBlock().raw());
        }
        case MODIFIED -> {
          gotA.add(row.leftBlock());
          gotB.add(row.rightBlock());
        }
        case DELETED -> gotA.add(row.leftBlock());
        case ADDED -> gotB.add(row.rightBlock());
      }
    }
    assertThat(gotA).isEqualTo(blocksA);
    assertThat(gotB).isEqualTo(blocksB);
  }

  @Test
  public void hiddenChanges_structureFieldsBannersModuleDocsAndAttributesAreDetected() {
    // 1. Structure field whitespace/comment formatting change must not stay UNCHANGED.
    String structA = String.join("\n", "structure S where", "  x : Nat := 1 -- note");
    String structB = String.join("\n", "structure S where", "    x  :  Nat := 1 --note");
    ImmutableList<AlignedLeanRow> structRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(structA), LeanParser.parse(structB));
    assertThat(structRows).hasSize(1);
    assertThat(structRows.get(0).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    assertThat(structRows.get(0).declDiff()).isNotNull();
    assertThat(structRows.get(0).declDiff().fieldsChanged()).isTrue();
    assertThat(structRows.get(0).declDiff().fields().get(0).status())
        .isEqualTo(DiffBlockStatus.MODIFIED);

    // 2. Section banner divider edit & module doc whitespace edit with identical markdownContent
    //    must fall back to a visible raw lineDiff rather than emitting identical semantic sides.
    String docBannerA =
        String.join("\n", "/-!", "Module Doc", "-/", "", "-- ====", "-- Title", "-- ====");
    String docBannerB =
        String.join("\n", "/-!   Module Doc   -/", "", "-- ----", "-- Title", "-- ----");
    ImmutableList<AlignedLeanRow> dbRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(docBannerA), LeanParser.parse(docBannerB));
    assertThat(dbRows).hasSize(2);
    assertThat(dbRows.get(0).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    assertThat(rowHasVisibleChange(dbRows.get(0))).isTrue();
    assertThat(dbRows.get(0).lineDiff()).isNotNull();
    assertThat(dbRows.get(1).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    assertThat(rowHasVisibleChange(dbRows.get(1))).isTrue();
    assertThat(dbRows.get(1).lineDiff()).isNotNull();

    // 3. Standalone @[...] attribute change falls back to lineDiff so @[simp] is never dropped.
    String attrA = String.join("\n", "@[simp]", "theorem t : True := by", "  trivial");
    String attrB = String.join("\n", "@[ext]", "theorem t : True := by", "  trivial");
    ImmutableList<LeanBlock> abA = LeanParser.parse(attrA);
    ImmutableList<LeanBlock> abB = LeanParser.parse(attrB);
    ImmutableList<AlignedLeanRow> attrRows = LeanDiffEngine.alignLeanBlocks(abA, abB);
    assertThat(attrRows).hasSize(1);
    assertThat(attrRows.get(0).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    assertThat(rowHasVisibleChange(attrRows.get(0))).isTrue();
    assertThat(LeanDiffEngine.computeLeanSummary(abA, abB, attrRows).modifiedDeclarations())
        .isEqualTo(1);

    // 4. Compact def formatting-only edit (`:=` spacing) does not vanish as zero-change MODIFIED.
    String wsDefA = "def k := 1";
    String wsDefB = "def k  :=   1";
    ImmutableList<AlignedLeanRow> wsRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(wsDefA), LeanParser.parse(wsDefB));
    assertThat(wsRows).hasSize(1);
    assertThat(wsRows.get(0).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    assertThat(rowHasVisibleChange(wsRows.get(0))).isTrue();
  }

  @Test
  public void selfDiffMovedAndRenamedDeclarations_preserveIntegrity() {
    String src =
        String.join(
            "\n\n",
            "theorem alpha (n : Nat) : n + 0 = n := by\n  omega",
            "theorem anchor (n : Nat) : n = n := by\n  rfl",
            "theorem beta (n : Nat) : n + 1 = 1 + n := by\n  simp");
    ImmutableList<LeanBlock> base = LeanParser.parse(src);

    // Self-diff has zero changes.
    ImmutableList<AlignedLeanRow> self = LeanDiffEngine.alignLeanBlocks(base, base);
    assertThat(self.stream().allMatch(r -> r.status() == DiffBlockStatus.UNCHANGED)).isTrue();
    assertAllBlocksPreservedInOrder(base, base, self);

    // Moved AND modified + renamed AND modified declarations still show content changes.
    String movedAndRenamed =
        String.join(
            "\n\n",
            "theorem anchor (n : Nat) : n = n := by\n  rfl",
            "theorem alpha (n : Nat) : n + 0 = n := by\n  sorry",
            "theorem beta_renamed (n : Nat) : n + 1 = 1 + n := by\n  omega");
    ImmutableList<LeanBlock> rev = LeanParser.parse(movedAndRenamed);
    ImmutableList<AlignedLeanRow> rows = LeanDiffEngine.alignLeanBlocks(base, rev);
    assertAllBlocksPreservedInOrder(base, rev, rows);

    assertThat(
            rows.stream()
                .anyMatch(r ->
                    r.status() != DiffBlockStatus.UNCHANGED
                        && r.leftBlock() != null
                        && "alpha".equals(r.leftBlock().decl().name())))
        .isTrue();
    assertThat(
            rows.stream()
                .anyMatch(r ->
                    r.status() != DiffBlockStatus.UNCHANGED
                        && r.rightBlock() != null
                        && r.rightBlock().raw().contains("sorry")))
        .isTrue();
    assertThat(
            rows.stream()
                .anyMatch(r ->
                    r.status() != DiffBlockStatus.UNCHANGED
                        && r.rightBlock() != null
                        && "beta_renamed".equals(r.rightBlock().decl().name())))
        .isTrue();
  }

  @Test
  public void singleOneMibLineInlineDiff_staysLinearAndLossless() {
    StringBuilder left = new StringBuilder("def a0");
    StringBuilder right = new StringBuilder("def b0");
    for (int i = 0; i < 2_000; i++) {
      left.append(" w").append(i % 400);
      right.append(" w").append(i % 400);
    }
    left.append(" tailOld");
    right.append(" tailNew");

    ImmutableList<LeanAlignedCodeLine> aligned =
        LeanDiffEngine.alignLeanCodeLines(
            List.of(new LeanCodeLine(1, left.toString())),
            List.of(new LeanCodeLine(1, right.toString())),
            false);
    assertThat(aligned).hasSize(1);
    assertThat(aligned.get(0).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    StringBuilder joinLeft = new StringBuilder();
    for (InlineEditSegment seg : aligned.get(0).leftSegments()) {
      joinLeft.append(seg.text());
    }
    StringBuilder joinRight = new StringBuilder();
    for (InlineEditSegment seg : aligned.get(0).rightSegments()) {
      joinRight.append(seg.text());
    }
    assertThat(joinLeft.toString()).isEqualTo(left.toString());
    assertThat(joinRight.toString()).isEqualTo(right.toString());
  }

  @Test
  public void adversarialMultiIntervalAndPairedDecls_stayWithinPerDiffBudget() {
    // 12 declarations x 60 lines x ~123 differing-endpoint tokens exercises all three per-diff
    // budgets: pair-cell budget (>40k), homologous edit-cell budget (>1.5M), and inline diff
    // cell budget (>2M).
    StringBuilder shared = new StringBuilder();
    for (int t = 0; t < 60; t++) {
      shared.append(" + t").append(t);
    }
    String mid = shared.toString();
    StringBuilder declsA = new StringBuilder();
    StringBuilder declsB = new StringBuilder();
    for (int d = 0; d < 12; d++) {
      declsA.append("theorem thm_").append(d).append(" : True := by\n");
      declsB.append("theorem thm_").append(d).append(" : True := by\n");
      for (int l = 0; l < 60; l++) {
        declsA
            .append("  have s_old_")
            .append(l)
            .append(" : Nat := ")
            .append(l)
            .append(mid)
            .append(" + endA_")
            .append(l)
            .append("\n");
        declsB
            .append("  have s_new_")
            .append(l)
            .append(" : Nat := ")
            .append(l)
            .append(mid)
            .append(" + endB_")
            .append(l)
            .append("\n");
      }
      declsA.append("\n");
      declsB.append("\n");
    }
    ImmutableList<LeanBlock> pbA = LeanParser.parse(declsA.toString());
    ImmutableList<LeanBlock> pbB = LeanParser.parse(declsB.toString());
    ImmutableList<AlignedLeanRow> pairedRows = LeanDiffEngine.alignLeanBlocks(pbA, pbB);
    assertAllBlocksPreservedInOrder(pbA, pbB, pairedRows);
    // Interval alignment backtracks from the tail, so the earliest declaration (index 0) runs 12th,
    // exceeds the 40k pair-cell budget, and falls back to unpaired DEL/ADD lines.
    assertThat(pairedRows.get(0).declDiff().bodyLines()).hasSize(120);
    // The 1st processed declaration (index 11) still stays within the 40k pair-cell budget,
    // while its 60th line crosses the 2M inline diff budget and is marked wholly edited.
    assertThat(pairedRows.get(11).declDiff().bodyLines()).hasSize(60);
    LeanAlignedCodeLine lateLine = pairedRows.get(11).declDiff().bodyLines().get(59);
    assertThat(lateLine.leftSegments().stream().allMatch(InlineEditSegment::edited)).isTrue();

    // 3 interleaved 70x70 anonymous block gaps separated by anchors (3 * 4,900 = 14,700 > 10k).
    StringBuilder gapsA = new StringBuilder();
    StringBuilder gapsB = new StringBuilder();
    for (int g = 0; g < 3; g++) {
      for (int i = 0; i < 70; i++) {
        gapsA.append("example : Nat := 1 + x0 + x1 + x2 + x3\n\n");
        gapsB.append("example : Nat := 2 + x0 + x1 + x2 + x3\n\n");
      }
      gapsA.append("def anc_").append(g).append(" : Nat := ").append(g).append("\n\n");
      gapsB.append("def anc_").append(g).append(" : Nat := ").append(g).append("\n\n");
    }
    ImmutableList<LeanBlock> gbA = LeanParser.parse(gapsA.toString());
    ImmutableList<LeanBlock> gbB = LeanParser.parse(gapsB.toString());
    ImmutableList<AlignedLeanRow> gapRows = LeanDiffEngine.alignLeanBlocks(gbA, gbB);
    assertAllBlocksPreservedInOrder(gbA, gbB, gapRows);
    assertThat(gapRows.stream().filter(r -> r.status() == DiffBlockStatus.UNCHANGED).count())
        .isEqualTo(3);

    // Reversed declarations (everything moved) stay exact & linear.
    List<LeanBlock> small = new ArrayList<>(gbA.subList(0, Math.min(150, gbA.size())));
    List<LeanBlock> reversed = new ArrayList<>(small);
    Collections.reverse(reversed);
    ImmutableList<AlignedLeanRow> movedRows = LeanDiffEngine.alignLeanBlocks(small, reversed);
    assertAllBlocksPreservedInOrder(small, reversed, movedRows);
  }

  @Test
  public void asymmetricManyTinyBlocksVsOneHugeBlock_staysLinear() {
    // Forward and reverse DIRECTIVE diffs use maxDistance = 0.6 and prune via length ratio before
    // GapEditScorer, while the 20k-token MODULE_DOC interval runs 74 LCS DPs before exhausting
    // the edit-cell budget and entering GapEditScorer.
    String left = "foo_bar \n\n".repeat(2_000);
    StringBuilder rightSb = new StringBuilder("in_weird");
    for (int t = 0; t < 20_000; t++) {
      rightSb.append(" tok").append(t % 97);
    }
    String right = rightSb.toString();
    ImmutableList<LeanBlock> la = LeanParser.parse(left);
    ImmutableList<LeanBlock> lb = LeanParser.parse(right);
    ImmutableList<AlignedLeanRow> rowsFwd = LeanDiffEngine.alignLeanBlocks(la, lb);
    assertAllBlocksPreservedInOrder(la, lb, rowsFwd);

    ImmutableList<AlignedLeanRow> rowsRev = LeanDiffEngine.alignLeanBlocks(lb, la);
    assertAllBlocksPreservedInOrder(lb, la, rowsRev);

    // Asymmetric MODULE_DOC interval (maxDistance = 1.0 path, hits GapEditScorer directly).
    String docMany = "/-! x -/\n\n".repeat(1_500);
    String docHuge = "/-! " + right + " -/";
    ImmutableList<LeanBlock> da = LeanParser.parse(docMany);
    ImmutableList<LeanBlock> db = LeanParser.parse(docHuge);
    ImmutableList<AlignedLeanRow> docRows = LeanDiffEngine.alignLeanBlocks(da, db);
    assertAllBlocksPreservedInOrder(da, db, docRows);
  }

  @Test
  public void alignLeanBlocks_cooperativeAbortStopsPromptlyWithoutPartialRows() {
    StringBuilder a = new StringBuilder();
    StringBuilder b = new StringBuilder();
    for (int d = 0; d < 10; d++) {
      a.append("theorem t_").append(d).append(" : True := by\n");
      b.append("theorem t_").append(d).append(" : True := by\n");
      for (int l = 0; l < 60; l++) {
        a.append("  have left_").append(l).append(" : Nat := ").append(l).append(" + x0 + x1\n");
        b.append("  have right_").append(l).append(" : Nat := ").append(l).append(" + x0 + x1\n");
      }
      a.append("\n");
      b.append("\n");
    }
    ImmutableList<LeanBlock> blocksA = LeanParser.parse(a.toString());
    ImmutableList<LeanBlock> blocksB = LeanParser.parse(b.toString());

    // Immediate abort returns empty immediately.
    assertThat(LeanDiffEngine.alignLeanBlocks(blocksA, blocksB, () -> true)).isEmpty();

    // Never-abort overload matches standard 2-arg alignment identically.
    ImmutableList<AlignedLeanRow> baseline = LeanDiffEngine.alignLeanBlocks(blocksA, blocksB);
    ImmutableList<AlignedLeanRow> withFalse =
        LeanDiffEngine.alignLeanBlocks(blocksA, blocksB, () -> false);
    assertThat(withFalse).isEqualTo(baseline);

    // Delayed trigger stops deterministically at poll 5 across interval tokenization.
    int[] polls = new int[1];
    ImmutableList<AlignedLeanRow> aborted =
        LeanDiffEngine.alignLeanBlocks(blocksA, blocksB, () -> ++polls[0] >= 5);
    assertThat(aborted).isEmpty();
    assertThat(polls[0]).isEqualTo(5);

    // Deterministic abort inside SequenceAligner loops: homologous fuzzy DP, inline LCS diff,
    // and Patience exact-anchor pass.
    List<String> dpA = new ArrayList<>();
    List<String> dpB = new ArrayList<>();
    for (int i = 0; i < 40; i++) {
      dpA.add("lhs_" + i + " shared0 shared1 shared2");
      dpB.add("rhs_" + i + " shared0 shared1 shared2");
    }
    int[] dpTicks = new int[1];
    SequenceAligner.HomologousBudget dpAbortBudget =
        new SequenceAligner.HomologousBudget(
            10_000L,
            1_500_000L,
            20_000L,
            4_000_000L,
            new SequenceAligner.AbortChecker(() -> ++dpTicks[0] >= 100));
    assertThrows(
        SequenceAligner.AbortException.class,
        () ->
            SequenceAligner.alignHomologousItems(
                dpA,
                dpB,
                SequenceAligner::tokenizeSimpleWords,
                SequenceAligner.DEFAULT_MAX_HOMOLOGOUS_DISTANCE,
                SequenceAligner::defaultIsContentToken,
                dpAbortBudget));
    assertThat(dpTicks[0]).isEqualTo(100);

    List<String> seqA = new ArrayList<>(400);
    List<String> seqB = new ArrayList<>(400);
    for (int i = 0; i < 400; i++) {
      seqA.add("a" + i);
      seqB.add("b" + i);
    }
    int[] seqTicks = new int[1];
    assertThrows(
        SequenceAligner.AbortException.class,
        () ->
            SequenceAligner.computeSequenceDiff(
                seqA,
                seqB,
                new SequenceAligner.InlineDiffBudget(
                    SequenceAligner.MAX_SEQUENCE_DIFF_CELLS,
                    new SequenceAligner.AbortChecker(() -> ++seqTicks[0] >= 2))));
    assertThat(seqTicks[0]).isEqualTo(2);

    List<String> patA = new ArrayList<>(2_000);
    List<String> patB = new ArrayList<>(2_000);
    for (int i = 0; i < 2_000; i++) {
      patA.add("k_" + i);
      patB.add("m_" + i);
    }
    int[] patTicks = new int[1];
    assertThrows(
        SequenceAligner.AbortException.class,
        () ->
            SequenceAligner.computeLinearExactAnchors(
                patA, patB, new SequenceAligner.AbortChecker(() -> ++patTicks[0] >= 2)));
    assertThat(patTicks[0]).isEqualTo(2);
  }

  @Test
  public void controlCharsAndUnrepresentedBodyLines_neverVanishInStructureDocOrBannerDiffs() {
    // 1. Adding a control-only line inside class/structure with no field edits surfaces the
    //    control line via lineDiff (when fields() omits it) or declDiff.bodyLines().
    String classBase = String.join("\n", "class C where", "  x : Nat", "  y : Nat");
    String classCtrl =
        String.join("\n", "class C where", "  x : Nat", "  \u0001\u001B", "  y : Nat");
    ImmutableList<AlignedLeanRow> classRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(classBase), LeanParser.parse(classCtrl));
    assertThat(classRows).hasSize(1);
    assertThat(classRows.get(0).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    assertRowPreservesSubstringOnRight(classRows.get(0), "\u0001\u001B");

    // 2. Adding/moving an unrepresented control line inside structure alongside another field edit
    //    must still surface the control line instead of silently dropping it.
    String structBase = String.join("\n", "structure S where", "  x : Nat", "  y : Nat");
    String structCtrl =
        String.join("\n", "structure S where", "  x : Int", "  \u000B\u000C", "  y : Nat");
    ImmutableList<AlignedLeanRow> structCtrlRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(structBase), LeanParser.parse(structCtrl));
    assertThat(structCtrlRows).hasSize(1);
    assertRowPreservesSubstringOnRight(structCtrlRows.get(0), "\u000B\u000C");

    // Benign unchanged blank line between structure fields keeps the structured field table.
    String structBlankA = String.join("\n", "structure B where", "  x : Nat", "", "  y : Nat");
    String structBlankB = String.join("\n", "structure B where", "  x : Int", "", "  y : Nat");
    ImmutableList<AlignedLeanRow> structBlankRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(structBlankA), LeanParser.parse(structBlankB));
    assertThat(structBlankRows).hasSize(1);
    assertThat(structBlankRows.get(0).declDiff()).isNotNull();
    assertThat(structBlankRows.get(0).declDiff().fieldsChanged()).isTrue();

    // Adding or deleting a blank line between structure fields forces raw lineDiff
    // (!omittedA.equals(omittedB)).
    String structNoBlank = String.join("\n", "structure B where", "  x : Nat", "  y : Nat");
    ImmutableList<AlignedLeanRow> addBlankRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(structNoBlank), LeanParser.parse(structBlankA));
    assertThat(addBlankRows).hasSize(1);
    assertThat(addBlankRows.get(0).lineDiff()).isNotNull();
    ImmutableList<AlignedLeanRow> delBlankRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(structBlankA), LeanParser.parse(structNoBlank));
    assertThat(delBlankRows).hasSize(1);
    assertThat(delBlankRows.get(0).lineDiff()).isNotNull();

    // 3. Doc-comment control chars at trimmed edges alongside a body edit remain visible either in
    //    declDiff.rightDoc() or via raw lineDiff fallback.
    String docDeclBase = String.join("\n", "/--", "  hello", "-/", "def f := 1");
    String docDeclCtrl = String.join("\n", "/--", "  \u0001\u001B", "-/", "def f := 2");
    ImmutableList<AlignedLeanRow> docDeclRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(docDeclBase), LeanParser.parse(docDeclCtrl));
    assertThat(docDeclRows).hasSize(1);
    assertThat(docDeclRows.get(0).status()).isEqualTo(DiffBlockStatus.MODIFIED);
    assertRowPreservesSubstringOnRight(docDeclRows.get(0), "\u0001\u001B");

    String docDeclEdgeCtrl = String.join("\n", "/--", "\u0001 hello \u001B", "-/", "def f := 2");
    ImmutableList<AlignedLeanRow> docDeclEdgeRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(docDeclBase), LeanParser.parse(docDeclEdgeCtrl));
    assertThat(docDeclEdgeRows).hasSize(1);
    assertRowPreservesSubstringOnRight(docDeclEdgeRows.get(0), "\u0001");
    assertRowPreservesSubstringOnRight(docDeclEdgeRows.get(0), "\u001B");

    // Empty doc comment (`""`) alongside a body edit triggers raw lineDiff fallback.
    String emptyDocA = String.join("\n", "/-- -/", "def f := 1");
    String emptyDocB = String.join("\n", "/-- -/", "def f := 2");
    ImmutableList<AlignedLeanRow> emptyDocRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(emptyDocA), LeanParser.parse(emptyDocB));
    assertThat(emptyDocRows).hasSize(1);
    assertThat(emptyDocRows.get(0).lineDiff()).isNotNull();

    // 4. Module-doc and section-banner edits with control chars or empty text never drop edits.
    String modDocBase = String.join("\n", "/-!", "  hello", "-/");
    String modDocCtrl = String.join("\n", "/-!", "  \u0001\u001B", "  hello world", "-/");
    ImmutableList<AlignedLeanRow> modAddRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(modDocBase), LeanParser.parse(modDocCtrl));
    assertThat(modAddRows).hasSize(1);
    assertRowPreservesSubstringOnRight(modAddRows.get(0), "\u0001\u001B");

    ImmutableList<AlignedLeanRow> modDelRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(modDocCtrl), LeanParser.parse(modDocBase));
    assertThat(modDelRows).hasSize(1);
    assertThat(rowHasVisibleChange(modDelRows.get(0))).isTrue();
    assertThat(
            (modDelRows.get(0).moduleDocDiff() != null
                    && modDelRows.get(0).moduleDocDiff().leftText().contains("\u0001\u001B"))
                || (modDelRows.get(0).lineDiff() != null
                    && modDelRows.get(0).lineDiff().stream()
                        .anyMatch(l ->
                            l.leftLine() != null && l.leftLine().text().contains("\u0001\u001B"))))
        .isTrue();

    // 5. Structure field trailing comment / deriving control chars remain visible regardless of
    //    whether the parser kept them in fields() or LeanDiffEngine fell back to lineDiff.
    String fieldCommentBase = String.join("\n", "structure FC where", "  x : Nat -- note");
    String fieldCommentCtrl =
        String.join("\n", "structure FC where", "  x : Int -- note\u0001\u001B");
    ImmutableList<AlignedLeanRow> fieldCommentRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(fieldCommentBase), LeanParser.parse(fieldCommentCtrl));
    assertThat(fieldCommentRows).hasSize(1);
    assertRowPreservesSubstringOnRight(fieldCommentRows.get(0), "\u0001\u001B");

    // 6. Direct LeanDiffEngine defense-in-depth: synthetic structure omitting a control body line
    //    from fields() must force raw lineDiff fallback even when another field also changed.
    LeanDeclaration omittedLeft =
        new LeanDeclaration(
            LeanDeclKind.STRUCTURE,
            "S",
            ImmutableList.of(),
            ImmutableList.of(),
            null,
            null,
            null,
            ImmutableList.of(new LeanCodeLine(1, "structure S where")),
            ImmutableList.of(new LeanCodeLine(2, "  x : Nat")),
            false,
            null,
            ImmutableList.of(new LeanStructureField("x", "Nat", null, null, 2, "  x : Nat")),
            null,
            null,
            false,
            new LeanDeclHygiene(false, false, false, false, false, false));
    LeanDeclaration omittedRight =
        new LeanDeclaration(
            LeanDeclKind.STRUCTURE,
            "S",
            ImmutableList.of(),
            ImmutableList.of(),
            null,
            null,
            null,
            ImmutableList.of(new LeanCodeLine(1, "structure S where")),
            ImmutableList.of(
                new LeanCodeLine(2, "  x : Int"), new LeanCodeLine(3, "  \u0001\u001B")),
            false,
            null,
            ImmutableList.of(new LeanStructureField("x", "Int", null, null, 2, "  x : Int")),
            null,
            null,
            false,
            new LeanDeclHygiene(false, false, false, false, false, false));
    AlignedLeanRow omittedRow =
        LeanDiffEngine.buildPairedRow(
            new LeanBlock(
                "decl-left",
                LeanBlockType.DECLARATION,
                "structure S where\n  x : Nat",
                1,
                2,
                null,
                ImmutableList.of(),
                null,
                ImmutableList.of(),
                ImmutableList.of(),
                false,
                omittedLeft),
            new LeanBlock(
                "decl-right",
                LeanBlockType.DECLARATION,
                "structure S where\n  x : Int\n  \u0001\u001B",
                1,
                3,
                null,
                ImmutableList.of(),
                null,
                ImmutableList.of(),
                ImmutableList.of(),
                false,
                omittedRight));
    assertThat(omittedRow.lineDiff()).isNotNull();
    assertRowPreservesSubstringOnRight(omittedRow, "\u0001\u001B");

    // Empty left/right module doc text forces raw lineDiff fallback in shouldFallbackTextBlock.
    ImmutableList<AlignedLeanRow> emptyModDocRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse("/-! -/"), LeanParser.parse("/-! updated -/"));
    assertThat(emptyModDocRows).hasSize(1);
    assertThat(emptyModDocRows.get(0).lineDiff()).isNotNull();

    // SECTION_BANNER control characters remain visible in bannerDiff or raw lineDiff.
    String bannerBase = String.join("\n", "-- ====", "-- Title", "-- ====");
    String bannerCtrl = String.join("\n", "-- ====", "-- Title\u0001\u001B", "-- ====");
    ImmutableList<AlignedLeanRow> bannerRows =
        LeanDiffEngine.alignLeanBlocks(LeanParser.parse(bannerBase), LeanParser.parse(bannerCtrl));
    assertThat(bannerRows).hasSize(1);
    assertRowPreservesSubstringOnRight(bannerRows.get(0), "\u0001\u001B");

    // Direct code-block fallback when lines() drops a hidden char present in raw().
    LeanBlock dirA =
        new LeanBlock(
            "dir-a",
            LeanBlockType.DIRECTIVE,
            "#eval 1",
            1,
            1,
            null,
            ImmutableList.of(),
            null,
            ImmutableList.of(new LeanCodeLine(1, "#eval 1")),
            ImmutableList.of(),
            false,
            null);
    LeanBlock dirB =
        new LeanBlock(
            "dir-b",
            LeanBlockType.DIRECTIVE,
            "#eval 2\u0001",
            1,
            1,
            null,
            ImmutableList.of(),
            null,
            ImmutableList.of(new LeanCodeLine(1, "#eval 2")),
            ImmutableList.of(),
            false,
            null);
    AlignedLeanRow dirFallback = LeanDiffEngine.buildPairedRow(dirA, dirB);
    assertThat(dirFallback.lineDiff()).isNotNull();
    assertRowPreservesSubstringOnRight(dirFallback, "\u0001");

    // Inline @[...] attributes must not double-count hidden chars across attributes() and
    // signatureLines() or cancel out a hidden char dropped from a doc comment.
    String inlineAttrA = "@[simp \u200B] def f := 1";
    String inlineAttrB = "@[simp \u200B] def f := 2";
    ImmutableList<AlignedLeanRow> intactInlineRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(inlineAttrA), LeanParser.parse(inlineAttrB));
    assertThat(intactInlineRows).hasSize(1);
    assertThat(intactInlineRows.get(0).declDiff()).isNotNull();
    assertThat(intactInlineRows.get(0).lineDiff()).isNull();

    // Use non-empty docComment() on both sides so hasEmptyDocComment is false and fallback depends
    // strictly on hiddenCharsPreservedInDecl not double-counting inline decl.attributes().
    ImmutableList<LeanBlock> baseDocA =
        LeanParser.parse(String.join("\n", "/-- note -/", "@[simp \u200B] def f := 1"));
    LeanBlock parsedBlockA = baseDocA.get(0);
    LeanBlock syntheticBlockA =
        new LeanBlock(
            parsedBlockA.id(),
            parsedBlockA.type(),
            String.join("\n", "/-- note \u200B -/", "@[simp \u200B] def f := 1"),
            parsedBlockA.startLine(),
            parsedBlockA.endLine(),
            parsedBlockA.markdownContent(),
            parsedBlockA.importLines(),
            parsedBlockA.directiveKind(),
            parsedBlockA.directiveLines(),
            parsedBlockA.commentLines(),
            parsedBlockA.isLicenseHeader(),
            parsedBlockA.decl());
    ImmutableList<LeanBlock> docB =
        LeanParser.parse(String.join("\n", "/-- note -/", "@[simp \u200B] def f := 2"));
    assertThat(syntheticBlockA.decl().docComment()).isEqualTo("note");
    assertThat(docB.get(0).decl().docComment()).isEqualTo("note");
    ImmutableList<AlignedLeanRow> maskedDocRows =
        LeanDiffEngine.alignLeanBlocks(ImmutableList.of(syntheticBlockA), docB);
    assertThat(maskedDocRows).hasSize(1);
    assertThat(maskedDocRows.get(0).lineDiff()).isNotNull();

    String standaloneAttrA = String.join("\n", "@[simp \u200B]", "def f := 1");
    String standaloneAttrB = String.join("\n", "@[simp \u200B]", "def f := 2");
    ImmutableList<AlignedLeanRow> standaloneAttrRows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(standaloneAttrA), LeanParser.parse(standaloneAttrB));
    assertThat(standaloneAttrRows).hasSize(1);
    assertThat(standaloneAttrRows.get(0).lineDiff()).isNotNull();
  }

  private static void assertRowPreservesSubstringOnRight(AlignedLeanRow row, String needle) {
    assertThat(rowHasVisibleChange(row)).isTrue();
    boolean inModuleDoc =
        row.moduleDocDiff() != null && row.moduleDocDiff().rightText().contains(needle);
    boolean inBanner = row.bannerDiff() != null && row.bannerDiff().rightText().contains(needle);
    boolean inDeclDoc =
        row.declDiff() != null
            && row.declDiff().rightDoc() != null
            && row.declDiff().rightDoc().contains(needle);
    boolean inDeclBody =
        row.declDiff() != null
            && row.declDiff().bodyLines().stream()
                .anyMatch(l ->
                    l.status() != DiffBlockStatus.UNCHANGED
                        && l.rightLine() != null
                        && l.rightLine().text().contains(needle));
    boolean inDeclFields =
        row.declDiff() != null
            && row.declDiff().fields() != null
            && row.declDiff().fields().stream()
                .anyMatch(f ->
                    f.status() != DiffBlockStatus.UNCHANGED
                        && f.rightField() != null
                        && (f.rightField().rawLine().contains(needle)
                            || f.rightField().typeText().contains(needle)
                            || (f.rightField().defaultValue() != null
                                && f.rightField().defaultValue().contains(needle))
                            || (f.rightField().comment() != null
                                && f.rightField().comment().contains(needle))));
    boolean inLineDiff =
        row.lineDiff() != null
            && row.lineDiff().stream()
                .anyMatch(l ->
                    l.status() != DiffBlockStatus.UNCHANGED
                        && l.rightLine() != null
                        && l.rightLine().text().contains(needle));
    assertThat(inModuleDoc || inBanner || inDeclDoc || inDeclBody || inDeclFields || inLineDiff)
        .isTrue();
  }

  @Test
  public void diffWordsSplitSuperscriptsAndDeclAlignmentPropagatesMultilineStringState() {
    // Superscripts and non-identifier math/letterlike symbols must not merge onto `sorry`.
    assertThat(LeanDiffEngine.tokenizeLeanDiffWords("theorem t : False := sorry⁰"))
        .containsAtLeast("sorry", "⁰")
        .inOrder();
    assertThat(LeanDiffEngine.tokenizeLeanDiffWords("admit⁰ + sorry² + sorryAx⁰"))
        .containsAtLeast("admit", "⁰", "sorry", "²", "sorryAx", "⁰")
        .inOrder();
    assertThat(LeanDiffEngine.tokenizeLeanDiffWords("sorryλ + sorryΠ + sorryΣ"))
        .containsAtLeast("sorry", "λ", "sorry", "Π", "sorry", "Σ")
        .inOrder();
    assertThat(LeanDiffEngine.tokenizeLeanDiffWords("sorryⁿ + sorry𝑥 + ⅋r"))
        .containsAtLeast("sorry", "ⁿ", "sorry", "𝑥", "⅋r")
        .inOrder();
    assertThat(LeanDiffEngine.tokenizeLeanDiffWords("def x₁' := 1"))
        .containsExactly("def", " ", "x₁'", " ", ":=", " ", "1")
        .inOrder();

    // Multiline string containing `/-` in signature or body never leaks block-comment depth.
    String sigLeakLeft =
        String.join(
            "\n", "def sigLeak (s : String := \"", "/-", "\") : False := by", "  exact sorry");
    String sigLeakRight =
        String.join(
            "\n",
            "def sigLeak (s : String := \"",
            "/-",
            "\") : False := by",
            "  have evil : False := sorry",
            "  exact evil");
    ImmutableList<AlignedLeanRow> rows =
        LeanDiffEngine.alignLeanBlocks(
            LeanParser.parse(sigLeakLeft), LeanParser.parse(sigLeakRight));
    assertThat(rows).hasSize(1);
    LeanDeclarationDiffData dd = rows.get(0).declDiff();
    assertThat(dd).isNotNull();
    // Signature line 2 ("/-") is inString and blockCommentDepth remains 0; body lines stay at 0.
    assertThat(dd.signatureLines().get(1).rightHighlightState().inString()).isTrue();
    assertThat(dd.signatureLines().get(1).rightBlockCommentDepth()).isEqualTo(0);
    for (LeanAlignedCodeLine bodyLine : dd.bodyLines()) {
      assertThat(bodyLine.rightBlockCommentDepth()).isEqualTo(0);
      assertThat(bodyLine.rightHighlightState()).isEqualTo(LeanHighlighter.HighlightState.INITIAL);
    }

    // String spanning directly from signatureLines into bodyLines carries `inString` across.
    LeanDeclaration sigToBodyA =
        new LeanDeclaration(
            LeanDeclKind.DEF,
            "s",
            ImmutableList.of(),
            ImmutableList.of(),
            null,
            null,
            null,
            ImmutableList.of(new LeanCodeLine(1, "def s := \"unclosed")),
            ImmutableList.of(new LeanCodeLine(2, "/-"), new LeanCodeLine(3, "\"")),
            false,
            null,
            null,
            null,
            null,
            false,
            new LeanDeclHygiene(false, false, false, false, false, false));
    LeanDeclaration sigToBodyB =
        new LeanDeclaration(
            LeanDeclKind.DEF,
            "s",
            ImmutableList.of(),
            ImmutableList.of(),
            null,
            null,
            null,
            ImmutableList.of(new LeanCodeLine(1, "def s := \"unclosed")),
            ImmutableList.of(new LeanCodeLine(2, "/- edited"), new LeanCodeLine(3, "\"")),
            false,
            null,
            null,
            null,
            null,
            false,
            new LeanDeclHygiene(false, false, false, false, false, false));
    LeanDeclarationDiffData spanDiff =
        LeanDiffEngine.buildDeclarationDiffData(sigToBodyA, sigToBodyB);
    assertThat(spanDiff.bodyLines().size()).isAtLeast(2);
    for (LeanAlignedCodeLine line : spanDiff.bodyLines()) {
      if (line.leftLine() != null) {
        assertThat(line.leftHighlightState().inString()).isTrue();
        assertThat(line.leftBlockCommentDepth()).isEqualTo(0);
      }
      if (line.rightLine() != null) {
        assertThat(line.rightHighlightState().inString()).isTrue();
        assertThat(line.rightBlockCommentDepth()).isEqualTo(0);
      }
    }
  }
}
