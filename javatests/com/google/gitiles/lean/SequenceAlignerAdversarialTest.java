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
import com.google.gitiles.lean.SequenceAligner.Anchor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public final class SequenceAlignerAdversarialTest {

  private static void assertSequenceDiffIntegrity(
      List<String> seqA, List<String> seqB, List<InlineDiffSegment> diff) {
    List<String> recA = new ArrayList<>();
    List<String> recB = new ArrayList<>();
    for (InlineDiffSegment seg : diff) {
      switch (seg.type()) {
        case COMMON -> {
          recA.add(seg.text());
          recB.add(seg.text());
        }
        case DELETED -> recA.add(seg.text());
        case ADDED -> recB.add(seg.text());
      }
    }
    assertThat(recA).isEqualTo(seqA);
    assertThat(recB).isEqualTo(seqB);
  }

  @Test
  public void computeSequenceDiff_capBoundaryEndsEditedLongLineAndSelfDiff() {
    // 500x500 exact DP boundary vs 501x501 linear fallback both reconstruct inputs losslessly.
    List<String> dpA = new ArrayList<>(500);
    List<String> dpB = new ArrayList<>(500);
    for (int i = 0; i < 500; i++) {
      dpA.add("a_" + i);
      dpB.add("b_" + i);
    }
    assertSequenceDiffIntegrity(dpA, dpB, SequenceAligner.computeSequenceDiff(dpA, dpB));

    // >250,000 cells after trimming: 1,000 tokens (> 500x500) with start & end changed.
    List<String> longA = new ArrayList<>(1_002);
    List<String> longB = new ArrayList<>(1_002);
    longA.add("HEAD_A");
    longB.add("HEAD_B");
    for (int i = 0; i < 1_000; i++) {
      String tok = "t" + (i % 64);
      longA.add(tok);
      longB.add(tok);
    }
    longA.add("TAIL_A");
    longB.add("TAIL_B");
    assertSequenceDiffIntegrity(longA, longB, SequenceAligner.computeSequenceDiff(longA, longB));

    // Self-diff always produces zero ADDED/DELETED segments.
    ImmutableList<InlineDiffSegment> self = SequenceAligner.computeSequenceDiff(longA, longA);
    assertThat(self.stream().allMatch(s -> s.type() == InlineDiffSegment.Type.COMMON)).isTrue();
  }

  @Test
  public void computeNormalizedEditDistance_1dLcsSymmetryAndLargeBounds() {
    List<String> a = List.of("have", "h1", ":", "x", "+", "1", "=", "y");
    List<String> b = List.of("have", "h2", ":", "x", "+", "2", "=", "y");
    double dAb = SequenceAligner.computeNormalizedEditDistance(a, b);
    double dBa = SequenceAligner.computeNormalizedEditDistance(b, a);
    assertThat(dAb).isWithin(1e-12).of(dBa);
    assertThat(dAb).isGreaterThan(0.0);
    assertThat(dAb).isLessThan(1.0);
    assertThat(SequenceAligner.computeNormalizedEditDistance(a, a)).isEqualTo(0.0);

    // >40,000 cells triggers multiset fallback cleanly and stays symmetric in [0.0, 1.0].
    List<String> hugeA = new ArrayList<>(300);
    List<String> hugeB = new ArrayList<>(300);
    for (int i = 0; i < 300; i++) {
      hugeA.add(i < 150 ? "common_" + (i % 20) : "onlyA_" + i);
      hugeB.add(i < 150 ? "common_" + (i % 20) : "onlyB_" + i);
    }
    double hdAb = SequenceAligner.computeNormalizedEditDistance(hugeA, hugeB);
    double hdBa = SequenceAligner.computeNormalizedEditDistance(hugeB, hugeA);
    assertThat(hdAb).isWithin(1e-12).of(hdBa);
    assertThat(hdAb).isAtLeast(0.0);
    assertThat(hdAb).isAtMost(1.0);
  }

  @Test
  public void computeLinearExactAnchors_deepPatienceAndMaxLinesNoUniqueKeys() {
    // Alternating identical tokens (> MAX_PATIENCE_DEPTH = 32) with zero unique anchors stays
    // linear.
    int count = 2_000;
    List<String> noUniqA = new ArrayList<>(count);
    List<String> noUniqB = new ArrayList<>(count);
    for (int i = 0; i < count; i++) {
      noUniqA.add(i % 2 == 0 ? "k0" : "k1");
      noUniqB.add(i % 2 == 0 ? "k1" : "k0");
    }
    ImmutableList<Anchor> anchors = SequenceAligner.computeLinearExactAnchors(noUniqA, noUniqB);
    assertThat(anchors).hasSize(count - 1);
    int prevA = -1;
    int prevB = -1;
    for (Anchor anc : anchors) {
      assertThat(anc.aIdx()).isGreaterThan(prevA);
      assertThat(anc.bIdx()).isGreaterThan(prevB);
      assertThat(noUniqA.get(anc.aIdx())).isEqualTo(noUniqB.get(anc.bIdx()));
      prevA = anc.aIdx();
      prevB = anc.bIdx();
    }
  }

  @Test
  public void alignHomologousItems_nearDuplicatesStayBoundedAndOrderPreserving() {
    StringBuilder shared = new StringBuilder();
    for (int t = 0; t < 200; t++) {
      shared.append(" tok").append(t);
    }
    String tail = shared.toString();

    List<String> itemsA = new ArrayList<>(100);
    List<String> itemsB = new ArrayList<>(100);
    for (int i = 0; i < 100; i++) {
      itemsA.add("have old_" + i + " :=" + tail + " a" + i);
      itemsB.add("have new_" + i + " :=" + tail + " b" + i);
    }

    ImmutableList<AlignedHomologousItem> aligned =
        SequenceAligner.alignHomologousItems(itemsA, itemsB);
    int nextA = 0;
    int nextB = 0;
    for (AlignedHomologousItem item : aligned) {
      switch (item.type()) {
        case UNCHANGED -> {
          assertThat(item.aIdx()).isEqualTo(nextA);
          assertThat(item.bIdx()).isEqualTo(nextB);
          assertThat(itemsA.get(nextA)).isEqualTo(itemsB.get(nextB));
          nextA++;
          nextB++;
        }
        case MODIFIED -> {
          assertThat(item.aIdx()).isEqualTo(nextA);
          assertThat(item.bIdx()).isEqualTo(nextB);
          assertThat(item.textA()).isEqualTo(itemsA.get(nextA));
          assertThat(item.textB()).isEqualTo(itemsB.get(nextB));
          nextA++;
          nextB++;
        }
        case DELETED -> {
          assertThat(item.aIdx()).isEqualTo(nextA);
          assertThat(item.textA()).isEqualTo(itemsA.get(nextA));
          nextA++;
        }
        case ADDED -> {
          assertThat(item.bIdx()).isEqualTo(nextB);
          assertThat(item.textB()).isEqualTo(itemsB.get(nextB));
          nextB++;
        }
      }
    }
    assertThat(nextA).isEqualTo(100);
    assertThat(nextB).isEqualTo(100);
  }

  @Test
  public void concurrentAlignment_hasNoSharedMutableState() throws Exception {
    List<String> base = List.of("def a := 1", "def b := 2", "def c := 3");
    List<String> rev = List.of("def a := 1", "def b := 20", "def d := 4");
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int t = 0; t < 8; t++) {
        tasks.add(() -> {
          for (int i = 0; i < 100; i++) {
            ImmutableList<AlignedHomologousItem> aligned =
                SequenceAligner.alignHomologousItems(base, rev);
            if (aligned.size() != 4 || aligned.get(0).type() != DiffBlockStatus.UNCHANGED) {
              return false;
            }
          }
          return true;
        });
      }
      for (Future<Boolean> f : pool.invokeAll(tasks)) {
        assertThat(f.get()).isTrue();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void alignHomologousItems_asymmetricManyTinyVsOneHuge_staysLinear() {
    // 2,500 tiny items x 1 huge 20k-token item (2,500 < 10k MAX_ALIGN_ITEMS_CELLS), fwd & rev.
    List<String> tinySide = new ArrayList<>(2_500);
    for (int i = 0; i < 2_500; i++) {
      tinySide.add("foo_" + (i % 7) + " bar");
    }
    StringBuilder hugeSb = new StringBuilder();
    for (int t = 0; t < 20_000; t++) {
      hugeSb.append(t == 0 ? "tok" : " tok").append(t % 97);
    }
    List<String> hugeSide = List.of(hugeSb.toString());

    ImmutableList<AlignedHomologousItem> fwd =
        SequenceAligner.alignHomologousItems(tinySide, hugeSide);
    assertThat(fwd).hasSize(2_501);

    ImmutableList<AlignedHomologousItem> rev =
        SequenceAligner.alignHomologousItems(hugeSide, tinySide);
    assertThat(rev).hasSize(2_501);

    // Exercise GapEditScorer.overlapBinarySearch across hits, misses (< minLongId, mid-range,
    // > maxLongId, lo >= lenL), and pairing via maxDistance = 1.0 where midA * midB > 40k.
    StringBuilder bigVocabSb = new StringBuilder("hitA hitB");
    for (int t = 0; t < 4_500; t++) {
      bigVocabSb.append(" vocab_").append(t);
    }
    bigVocabSb.append(" hitEnd");
    List<String> bigVocab = List.of(bigVocabSb.toString());
    List<String> smallProbes =
        List.of(
            "missLow hitA missMid hitB missMid2 pad0 pad1 pad2 pad3 pad4 hitEnd",
            "hitB zSuperHigh0 zSuperHigh1 zSuperHigh2 zSuperHigh3 zSuperHigh4 zSuperHigh5"
                + " zSuperHigh6 zSuperHigh7 zSuperHigh8 zSuperHigh9",
            "hitEnd vocab_4499 afterEnd0 afterEnd1 afterEnd2 afterEnd3 afterEnd4 afterEnd5"
                + " afterEnd6 afterEnd7 afterEnd8 afterEnd9");
    ImmutableList<AlignedHomologousItem> binarySearchAligned =
        SequenceAligner.alignHomologousItems(
            smallProbes,
            bigVocab,
            SequenceAligner::tokenizeSimpleWords,
            1.0,
            SequenceAligner::defaultIsContentToken);
    assertThat(
            binarySearchAligned.stream().anyMatch(item -> item.type() == DiffBlockStatus.MODIFIED))
        .isTrue();

    // Overlap-budget exhaustion on GapEditScorer short-circuits cleanly and bounds prefix trimming.
    List<String> longPrefixA = new ArrayList<>();
    List<String> longPrefixB = new ArrayList<>();
    StringBuilder sharedPrefix = new StringBuilder();
    for (int t = 0; t < 250; t++) {
      sharedPrefix.append("shared_").append(t).append(' ');
    }
    for (int i = 0; i < 10; i++) {
      longPrefixA.add(sharedPrefix + "left_" + i);
      longPrefixB.add(sharedPrefix + "right_" + i);
    }
    SequenceAligner.HomologousBudget tightBudget =
        new SequenceAligner.HomologousBudget(10_000L, 0L, 100L, 600L);
    ImmutableList<AlignedHomologousItem> budgeted =
        SequenceAligner.alignHomologousItems(
            longPrefixA,
            longPrefixB,
            SequenceAligner::tokenizeSimpleWords,
            1.0,
            SequenceAligner::defaultIsContentToken,
            tightBudget);
    assertThat(budgeted).isNotEmpty();
    assertThat(tightBudget.remainingOverlapWork).isEqualTo(0L);

    // Direct GapEditScorer exhaustion and abort inside prefix-trimming loop.
    List<String> longToksA = new ArrayList<>();
    List<String> longToksB = new ArrayList<>();
    for (int t = 0; t < 3_000; t++) {
      longToksA.add("p" + t);
      longToksB.add("p" + t);
    }
    longToksA.add("tailA");
    longToksB.add("tailB");
    SequenceAligner.GapEditScorer scorer = new SequenceAligner.GapEditScorer(1, 1);
    SequenceAligner.AbortChecker failOnTick = new SequenceAligner.AbortChecker(() -> true);
    SequenceAligner.HomologousBudget exhausted =
        new SequenceAligner.HomologousBudget(0L, 0L, 0L, 0L, failOnTick);
    assertThat(
            SequenceAligner.computeNormalizedEditDistance(
                SequenceAligner.filterTokens(longToksA, SequenceAligner::defaultIsContentToken),
                SequenceAligner.filterTokens(longToksB, SequenceAligner::defaultIsContentToken),
                1.0,
                exhausted,
                scorer,
                0,
                0))
        .isEqualTo(1.0);

    // Exhausted overlap budget with remaining edit cells short-circuits without burning edit cells
    // or running computeMultisetOverlap on 1x1 singleton gaps (scorer == null).
    SequenceAligner.HomologousBudget overlapOnlyExhausted =
        new SequenceAligner.HomologousBudget(10_000L, 40_000L, 100L, 0L);
    assertThat(
            SequenceAligner.computeNormalizedEditDistance(
                SequenceAligner.filterTokens(longToksA, SequenceAligner::defaultIsContentToken),
                SequenceAligner.filterTokens(longToksB, SequenceAligner::defaultIsContentToken),
                1.0,
                overlapOnlyExhausted,
                /* scorer= */ null,
                -1,
                -1))
        .isEqualTo(1.0);
    assertThat(overlapOnlyExhausted.remainingEditCells).isEqualTo(40_000L);

    int[] tickCount = new int[1];
    SequenceAligner.AbortChecker prefixAbort =
        new SequenceAligner.AbortChecker(() -> ++tickCount[0] >= 2);
    SequenceAligner.HomologousBudget abortBudget =
        new SequenceAligner.HomologousBudget(10_000L, 1_500_000L, 100L, 4_000_000L, prefixAbort);
    assertThrows(
        SequenceAligner.AbortException.class,
        () ->
            SequenceAligner.computeNormalizedEditDistance(
                SequenceAligner.filterTokens(longToksA, SequenceAligner::defaultIsContentToken),
                SequenceAligner.filterTokens(longToksB, SequenceAligner::defaultIsContentToken),
                1.0,
                abortBudget,
                scorer,
                0,
                0));
  }
}
