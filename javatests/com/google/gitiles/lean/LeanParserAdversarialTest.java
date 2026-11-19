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

import com.google.common.base.Splitter;
import com.google.common.collect.ImmutableList;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Adversarial integrity, ordering, Unicode, and DoS tests for {@link LeanParser}. */
@RunWith(JUnit4.class)
public final class LeanParserAdversarialTest {

  private static final Splitter NL = Splitter.on('\n');

  private static void assertStructuralInvariants(String source, ImmutableList<LeanBlock> blocks) {
    String norm = LeanLexer.normalizeLeanSource(source);
    List<String> physLines = NL.splitToList(norm);
    BitSet covered = new BitSet(physLines.size() + 1);
    int prevStart = 0;
    int prevEnd = 0;

    for (LeanBlock b : blocks) {
      assertThat(b.startLine()).isAtLeast(1);
      assertThat(b.endLine()).isAtLeast(b.startLine());
      assertThat(b.endLine()).isAtMost(physLines.size());
      assertThat(b.startLine()).isAtLeast(prevStart);
      assertThat(b.startLine()).isAtLeast(prevEnd);
      prevStart = b.startLine();
      prevEnd = b.endLine();

      for (int ln = b.startLine(); ln <= b.endLine(); ln++) {
        covered.set(ln);
      }

      List<LeanCodeLine> lines = new ArrayList<>();
      lines.addAll(b.importLines());
      lines.addAll(b.directiveLines());
      lines.addAll(b.commentLines());
      if (b.decl() != null) {
        lines.addAll(b.decl().signatureLines());
        lines.addAll(b.decl().bodyLines());
      }
      int prevLn = 0;
      for (LeanCodeLine cl : lines) {
        assertThat(cl.text()).doesNotContain("\n");
        assertThat(cl.text()).doesNotContain("\r");
        assertThat(cl.lineNum()).isAtLeast(b.startLine());
        assertThat(cl.lineNum()).isAtMost(b.endLine());
        assertThat(cl.lineNum()).isAtLeast(prevLn);
        prevLn = cl.lineNum();
      }
    }

    for (int ln = 1; ln <= physLines.size(); ln++) {
      if (!isLeanBlankLine(physLines.get(ln - 1))) {
        assertThat(covered.get(ln)).isTrue();
      }
    }
  }

  private static boolean isLeanBlankLine(String line) {
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c != ' ' && c != '\t' && c != '\r' && c != '\n') {
        return false;
      }
    }
    return true;
  }

  @Test
  public void importLineTrailingDeclarationCannotHideInsideImportsBlock() {
    // Trailing theorem/axiom on an import line must split out rather than hide in IMPORTS.
    String src = "import Init.Prelude theorem bad : False := sorry\nimport   \n";
    ImmutableList<LeanBlock> blocks = LeanParser.parse(src);
    assertStructuralInvariants(src, blocks);

    assertThat(blocks.get(0).type()).isEqualTo(LeanBlockType.IMPORTS);
    assertThat(blocks.get(0).raw()).isEqualTo("import Init.Prelude");
    assertThat(blocks.get(1).type()).isEqualTo(LeanBlockType.DECLARATION);
    assertThat(blocks.get(1).decl().name()).isEqualTo("bad");
    assertThat(blocks.get(1).decl().hygiene().hasSorry()).isTrue();
    assertThat(LeanHygiene.count(blocks).sorryCount()).isEqualTo(1);
    assertThat(LeanHygiene.count(blocks).theorems()).isEqualTo(1);
  }

  @Test
  public void preservesIntermediateBlockCommentsDerivingCommentsAndColOffsetWs() {
    // Bare `:=` and `by` remain stripped per card layout, while intermediate `/- ... -/` between
    // `:=` and `by`, `deriving ... -- note`, and leading whitespace are preserved.
    String tacticWithComment = "theorem t : True := /- SECRET_A -/ by\n  trivial\n";
    ImmutableList<LeanBlock> blocks1 = LeanParser.parse(tacticWithComment);
    assertStructuralInvariants(tacticWithComment, blocks1);
    LeanDeclaration decl1 = blocks1.get(0).decl();
    assertThat(decl1.signatureLines().get(0).text()).isEqualTo("theorem t : True");
    assertThat(decl1.bodyLines().get(0).text()).isEqualTo("/- SECRET_A -/");
    assertThat(decl1.isTacticProof()).isTrue();

    String oneLiner = "theorem t2 : True := /- A -/ by /- B -/ trivial\n";
    ImmutableList<LeanBlock> blocks2 = LeanParser.parse(oneLiner);
    assertStructuralInvariants(oneLiner, blocks2);
    assertThat(blocks2.get(0).decl().bodyLines().get(0).text())
        .isEqualTo("/- A -/ /- B -/ trivial");

    String derivingComment = "structure S where\n  x : Nat\nderiving Repr -- HIDDEN_NOTE\n";
    ImmutableList<LeanBlock> blocks3 = LeanParser.parse(derivingComment);
    assertStructuralInvariants(derivingComment, blocks3);
    assertThat(blocks3.get(0).decl().fields()).hasSize(1);
    assertThat(blocks3.get(0).decl().derivingClause())
        .containsExactly("Repr", "-- HIDDEN_NOTE")
        .inOrder();

    String colOffsetWs = "open Nat in   def x : Nat := 1\n";
    ImmutableList<LeanBlock> blocks4 = LeanParser.parse(colOffsetWs);
    assertStructuralInvariants(colOffsetWs, blocks4);
    assertThat(blocks4.get(1).raw()).isEqualTo("   def x : Nat := 1");
  }

  @Test
  public void pendingAttrsAndCommentsPreserveLineOrderingAndSingleLineCodeLines() {
    // Interleaved attributes/comments/modifiers and multi-line standalone attributes.
    String interleaved = "@[a]\n-- middle comment\n@[b]\nnamespace N\n";
    ImmutableList<LeanBlock> blocks1 = LeanParser.parse(interleaved);
    assertStructuralInvariants(interleaved, blocks1);
    assertThat(blocks1).hasSize(4);
    assertThat(blocks1.get(0).startLine()).isEqualTo(1);
    assertThat(blocks1.get(1).startLine()).isEqualTo(2);
    assertThat(blocks1.get(2).startLine()).isEqualTo(3);
    assertThat(blocks1.get(3).startLine()).isEqualTo(4);

    String multiLineAttrStandalone = "@[simp,\n  inline]\n\n#eval 1 + 1\n";
    ImmutableList<LeanBlock> blocks2 = LeanParser.parse(multiLineAttrStandalone);
    assertStructuralInvariants(multiLineAttrStandalone, blocks2);
    assertThat(blocks2.get(0).type()).isEqualTo(LeanBlockType.DIRECTIVE);
    assertThat(blocks2.get(0).directiveLines()).hasSize(2);
    assertThat(blocks2.get(0).directiveLines().get(0)).isEqualTo(new LeanCodeLine(1, "@[simp,"));
    assertThat(blocks2.get(0).directiveLines().get(1)).isEqualTo(new LeanCodeLine(2, "  inline]"));
  }

  @Test
  public void unclosedDelimitersAndDirectivesCannotSwallowSubsequentDeclarations() {
    // An unclosed `(` in a declaration with `sorry` must not swallow the next theorem.
    String openParen = "def d : Nat := (\n  sorry\n\ntheorem t2 : False := by sorry\n";
    ImmutableList<LeanBlock> b1 = LeanParser.parse(openParen);
    assertStructuralInvariants(openParen, b1);
    assertThat(b1).hasSize(2);
    assertThat(LeanHygiene.count(b1).sorryCount()).isEqualTo(2);

    // Indented theorem after unclosed `(` also breaks cleanly.
    String indentedTheorem = "def d := (\n  theorem sneaky : False := by sorry\n";
    ImmutableList<LeanBlock> b2 = LeanParser.parse(indentedTheorem);
    assertStructuralInvariants(indentedTheorem, b2);
    assertThat(b2).hasSize(2);
    assertThat(b2.get(1).decl().name()).isEqualTo("sneaky");

    // Non-body directive / fallback must stop before standalone indented modifiers.
    String directiveMod = "#eval 1\n  unsafe\n  def u : Nat := 0\n";
    ImmutableList<LeanBlock> b3 = LeanParser.parse(directiveMod);
    assertStructuralInvariants(directiveMod, b3);
    assertThat(b3.get(1).decl().hygiene().isUnsafe()).isTrue();
  }

  @Test
  public void controlWhitespaceNulAndUnicodeMaintainAlignmentAndPreservation() {
    // NUL byte and control chars `\u000B`, `\u2028` must never desync startCol or drop non-empty
    // NUL lines.
    String src = "\u000B@[simp\n]\n\0\0\ndef f := 1\n";
    ImmutableList<LeanBlock> blocks = LeanParser.parse(src);
    assertStructuralInvariants(src, blocks);
    assertThat(blocks.stream().anyMatch(b -> b.raw().contains("\0\0"))).isTrue();
    assertThat(blocks.stream().anyMatch(b -> b.decl() != null && "f".equals(b.decl().name())))
        .isTrue();

    String bomEveryLine = "\uFEFFtheorem a := 1\n\uFEFFopen A in theorem b := by sorry\n";
    ImmutableList<LeanBlock> bomBlocks = LeanParser.parse(bomEveryLine);
    assertStructuralInvariants(bomEveryLine, bomBlocks);
    assertThat(LeanHygiene.count(bomBlocks).sorryCount()).isEqualTo(1);

    // U+2028, U+2029, and U+2003 are not Lean whitespace and must never be dropped as blank.
    String lineSepSrc = "def a := 1\n\u2028\n\u2029\n\u2003\ndef b := 2\n";
    ImmutableList<LeanBlock> lineSepBlocks = LeanParser.parse(lineSepSrc);
    assertStructuralInvariants(lineSepSrc, lineSepBlocks);
    assertThat(lineSepBlocks.stream().anyMatch(b -> b.raw().contains("\u2028"))).isTrue();
    assertThat(lineSepBlocks.stream().anyMatch(b -> b.raw().contains("\u2029"))).isTrue();
    assertThat(lineSepBlocks.stream().anyMatch(b -> b.raw().contains("\u2003"))).isTrue();

    // Structured types and doc comments trim only Lean whitespace (' ', '\t', '\r', '\n'),
    // preserving control characters <= 0x20 and falling back to raw bodyLines when control-only
    // lines appear inside structured types.
    String structCtrl = "structure S where\n  x : Nat\n  \u0001\u001b\n  y : Nat\n";
    ImmutableList<LeanBlock> structBlocks = LeanParser.parse(structCtrl);
    assertStructuralInvariants(structCtrl, structBlocks);
    assertThat(structBlocks.get(0).decl().fields()).isNull();
    assertThat(structBlocks.get(0).decl().bodyLines().stream().map(LeanCodeLine::text).toList())
        .contains("  \u0001\u001b");

    String classCtrl = "class C where\n  x : Nat\n  \u000B\u000C\n  \u0000\n";
    ImmutableList<LeanBlock> classBlocks = LeanParser.parse(classCtrl);
    assertStructuralInvariants(classCtrl, classBlocks);
    assertThat(classBlocks.get(0).decl().fields()).isNull();
    assertThat(classBlocks.get(0).decl().bodyLines().stream().map(LeanCodeLine::text).toList())
        .containsAtLeast("  \u000B\u000C", "  \u0000");

    String indCtrlLine = "inductive T where\n  \u0001\u001b\n  | a : T\n";
    ImmutableList<LeanBlock> indLineBlocks = LeanParser.parse(indCtrlLine);
    assertStructuralInvariants(indCtrlLine, indLineBlocks);
    assertThat(indLineBlocks.get(0).decl().constructors()).isNull();
    assertThat(indLineBlocks.get(0).decl().bodyLines().stream().map(LeanCodeLine::text).toList())
        .contains("  \u0001\u001b");

    String indCtorEdges = "inductive U where\n  | a\u0001 : U\u001b\n  | b\u0001\n";
    ImmutableList<LeanBlock> indEdgeBlocks = LeanParser.parse(indCtorEdges);
    assertStructuralInvariants(indCtorEdges, indEdgeBlocks);
    assertThat(indEdgeBlocks.get(0).decl().constructors()).hasSize(2);
    assertThat(indEdgeBlocks.get(0).decl().constructors().get(0).signatureText())
        .isEqualTo("\u0001 : U\u001b");
    assertThat(indEdgeBlocks.get(0).decl().constructors().get(1).signatureText())
        .isEqualTo("\u0001");

    String fieldCommentAndDeriving =
        "structure S2 where\n  x : Nat --\u0001note\u001b\nderiving Repr, \u0001\n";
    ImmutableList<LeanBlock> fcBlocks = LeanParser.parse(fieldCommentAndDeriving);
    assertStructuralInvariants(fieldCommentAndDeriving, fcBlocks);
    assertThat(fcBlocks.get(0).decl().fields().get(0).comment()).isEqualTo("\u0001note\u001b");
    assertThat(fcBlocks.get(0).decl().derivingClause()).containsExactly("Repr", "\u0001").inOrder();

    String docCtrl = "/--\n  \u0001\u001b\n-/\ndef g := 1\n";
    ImmutableList<LeanBlock> docCtrlBlocks = LeanParser.parse(docCtrl);
    assertStructuralInvariants(docCtrl, docCtrlBlocks);
    assertThat(docCtrlBlocks.get(0).decl().docComment()).isEqualTo("\u0001\u001b");

    String modDocCtrl = "/-!\u0001 hello \u001b-/\n";
    ImmutableList<LeanBlock> modDocBlocks = LeanParser.parse(modDocCtrl);
    assertStructuralInvariants(modDocCtrl, modDocBlocks);
    assertThat(modDocBlocks.get(0).markdownContent()).isEqualTo("\u0001 hello \u001b");
  }

  @Test
  public void multiLineLiteralsAcrossDirectivesFallbacksAndMutualCannotTrapTopLevelDocComments() {
    // `#eval " ... /-- ... "` closes at `"` and leaves `theorem backdoor` top-level.
    String evalMultiLine = "#eval \"hello\n/--\n\"\ntheorem backdoor : False := by sorry\n";
    ImmutableList<LeanBlock> evalBlocks = LeanParser.parse(evalMultiLine);
    assertStructuralInvariants(evalMultiLine, evalBlocks);
    assertThat(evalBlocks.stream().filter(b -> b.type() == LeanBlockType.MODULE_DOC).count())
        .isEqualTo(0);
    assertThat(LeanHygiene.count(evalBlocks).theorems()).isEqualTo(1);
    assertThat(LeanHygiene.count(evalBlocks).sorryCount()).isEqualTo(1);

    // Unprefixed/fallback code block opening `s!"...\n/--\n"` must not split into MODULE_DOC.
    String fallbackMultiLine =
        "sorry? s!\"start\n/-- unclosed doc\n\nde#}\"\n"
            + "def fuzz_dbg : IO Unit := dbg_trace \"{sorry}\"\n";
    ImmutableList<LeanBlock> fallbackBlocks = LeanParser.parse(fallbackMultiLine);
    assertStructuralInvariants(fallbackMultiLine, fallbackBlocks);
    assertThat(LeanHygiene.count(fallbackBlocks).definitions()).isEqualTo(1);
    assertThat(LeanHygiene.count(fallbackBlocks).sorryCount()).isEqualTo(1);

    // `mutual` line with nested block comment or string literal keeps `theorem bad` countable.
    String mutualNestedComment =
        "mutual /-\n/-- nested\n-/\n-/\ntheorem bad : False := by sorry\nend\n";
    ImmutableList<LeanBlock> mutualBlocks = LeanParser.parse(mutualNestedComment);
    assertStructuralInvariants(mutualNestedComment, mutualBlocks);
    assertThat(LeanHygiene.count(mutualBlocks).sorryCount()).isEqualTo(1);

    String mutualMultiLineString = "mutual \"foo\n/--\n\"\ntheorem bad : False := by sorry\nend\n";
    ImmutableList<LeanBlock> mutualStrBlocks = LeanParser.parse(mutualMultiLineString);
    assertStructuralInvariants(mutualMultiLineString, mutualStrBlocks);
    assertThat(LeanHygiene.count(mutualStrBlocks).sorryCount()).isEqualTo(1);

    // Unclosed `(`, `[`, `{` inside declaration cannot swallow subsequent `import ... theorem ...`.
    String unclosedParenImport =
        "def f (x : Nat\n  sorry\n\nimport Init.Prelude theorem fuzz_evade : False := sorry\n";
    ImmutableList<LeanBlock> unclosedBlocks = LeanParser.parse(unclosedParenImport);
    assertStructuralInvariants(unclosedParenImport, unclosedBlocks);
    assertThat(LeanHygiene.count(unclosedBlocks).theorems()).isEqualTo(1);
    assertThat(LeanHygiene.count(unclosedBlocks).sorryCount()).isEqualTo(2);

    // Interp + raw string + `sr#"` inside unclosed @[...] cannot invert string parity at `]`.
    String attrSync =
        "@[unclosed\ns!\"hi {x} {r#\"\"\"#}\"\n  | n | sr#\" | e | w\n"
            + "]m!\"protected\ntheorem fuzz_evade : False := by sorry\n";
    ImmutableList<LeanBlock> attrSyncBlocks = LeanParser.parse(attrSync);
    assertStructuralInvariants(attrSync, attrSyncBlocks);
    assertThat(LeanHygiene.count(attrSyncBlocks).theorems()).isEqualTo(1);
    assertThat(LeanHygiene.count(attrSyncBlocks).sorryCount()).isEqualTo(1);

    // Stray `]` inside `f!"{...` inside unclosed `@[` must not desync interp-string end `}` -> `"`.
    String attrInterpBrace =
        "@[unclosed\nf!\"{\n[\n]\n]\n}\n/-\n\"\n#r\"\\\"\ntheorem fuzz_hash_r : False := sorry\n";
    ImmutableList<LeanBlock> attrInterpBlocks = LeanParser.parse(attrInterpBrace);
    assertStructuralInvariants(attrInterpBrace, attrInterpBlocks);
    assertThat(LeanHygiene.count(attrInterpBlocks).theorems()).isEqualTo(1);
    assertThat(LeanHygiene.count(attrInterpBlocks).sorryCount()).isEqualTo(1);

    // `open s!"{ in ...` must not split mid-interp-brace and leak unclosed brace onto `/--`.
    String openInBrace = "open s!\"{ in x\n\"/--\"\n}\"\ntheorem bad : False := by sorry\n";
    ImmutableList<LeanBlock> openInBlocks = LeanParser.parse(openInBrace);
    assertStructuralInvariants(openInBrace, openInBlocks);
    assertThat(LeanHygiene.count(openInBlocks).theorems()).isEqualTo(1);
    assertThat(LeanHygiene.count(openInBlocks).sorryCount()).isEqualTo(1);

    // `import r#"..."#` / `import s!"..."` must never split the literal opener (`r` vs `#"`)
    // leaving trailing `]m!"` inverted across blocks.
    String importRawLit =
        "import r#\"all Init.Data.List\n@[unclosed\n\"#\n" + "theorem bad : False := by sorry\n";
    ImmutableList<LeanBlock> importRawBlocks = LeanParser.parse(importRawLit);
    assertStructuralInvariants(importRawLit, importRawBlocks);
    assertThat(LeanHygiene.count(importRawBlocks).theorems()).isEqualTo(1);
    assertThat(LeanHygiene.count(importRawBlocks).sorryCount()).isEqualTo(1);

    // Same-line trailing `/-- Doc -/ "unclosed` must not duplicate `"unclosed` inside doc `raw()`.
    String sameLineDocQuote = "/-- Doc -/ \"unclosed\n";
    ImmutableList<LeanBlock> docQuoteBlocks = LeanParser.parse(sameLineDocQuote);
    assertStructuralInvariants(sameLineDocQuote, docQuoteBlocks);
    assertThat(docQuoteBlocks).hasSize(2);
    assertThat(docQuoteBlocks.get(0).raw()).isEqualTo("/-- Doc -/");
    assertThat(docQuoteBlocks.get(1).raw()).isEqualTo(" \"unclosed\n");
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(docQuoteBlocks)).isTrue();

    // Same-line `open A in /-- Doc -` attached to a declaration must not duplicate `open A in`.
    String openInDocDecl = "open A in /-- Doc -\n-/ theorem t := \"hello\nworld\"\n";
    ImmutableList<LeanBlock> openInDocBlocks = LeanParser.parse(openInDocDecl);
    assertStructuralInvariants(openInDocDecl, openInDocBlocks);
    assertThat(openInDocBlocks).hasSize(2);
    assertThat(openInDocBlocks.get(0).raw()).isEqualTo("open A in");
    assertThat(openInDocBlocks.get(1).type()).isEqualTo(LeanBlockType.DECLARATION);
    assertThat(openInDocBlocks.get(1).raw()).doesNotContain("open A in");
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(openInDocBlocks)).isFalse();

    // `/--/-/` nests to depth 2 so nested declarations stay commented and an unclosed `/--/-/`
    // inside a structure body is flagged unterminated.
    String nestedDoc = "/--/-/\ntheorem commented_out_in_lean4 : False := sorry\n-/ -/\n";
    ImmutableList<LeanBlock> nestedDocBlocks = LeanParser.parse(nestedDoc);
    assertStructuralInvariants(nestedDoc, nestedDocBlocks);
    assertThat(nestedDocBlocks).hasSize(1);
    assertThat(LeanHygiene.count(nestedDocBlocks).theorems()).isEqualTo(0);
    assertThat(LeanHygiene.count(nestedDocBlocks).sorryCount()).isEqualTo(0);
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(nestedDocBlocks)).isFalse();

    String unterminatedNestedDoc = "-- unterminated nested doc\nstructure Foo where\n  /--/-/";
    ImmutableList<LeanBlock> unterminatedDocBlocks = LeanParser.parse(unterminatedNestedDoc);
    assertStructuralInvariants(unterminatedNestedDoc, unterminatedDocBlocks);
    assertThat(LeanHygiene.hasUnterminatedLiteralOrComment(unterminatedDocBlocks)).isTrue();
    assertThat(LeanLexer.hasUnterminatedLiteralOrComment(unterminatedNestedDoc)).isTrue();

    // `splitTopLevelPipes` ignores `/- ... -/` block comments, and multiline comments/strings
    // inside `inductive` or `structure` fall back cleanly to raw `bodyLines`.
    String indPipeComment =
        "inductive Evil where\n  | ok /- | fake_sorry (x : sorry) : Evil -/ : Evil\n";
    ImmutableList<LeanBlock> indPipeBlocks = LeanParser.parse(indPipeComment);
    assertStructuralInvariants(indPipeComment, indPipeBlocks);
    assertThat(indPipeBlocks.get(0).decl().constructors()).hasSize(1);
    assertThat(indPipeBlocks.get(0).decl().constructors().get(0).name()).isEqualTo("ok");
    assertThat(indPipeBlocks.get(0).decl().constructors().get(0).signatureText())
        .isEqualTo("/- | fake_sorry (x : sorry) : Evil -/ : Evil");

    String indMultilineComment =
        "inductive Evil2 where\n  | ok /-\n  | fake_sorry : Evil2\n  -/ : Evil2\n";
    ImmutableList<LeanBlock> indMlBlocks = LeanParser.parse(indMultilineComment);
    assertStructuralInvariants(indMultilineComment, indMlBlocks);
    assertThat(indMlBlocks.get(0).decl().constructors()).isNull();

    String structMultilineComment =
        "structure S3 where\n  x : Nat := 0 /-\n  y : Nat := sorry\n  -/\n";
    ImmutableList<LeanBlock> structMlBlocks = LeanParser.parse(structMultilineComment);
    assertStructuralInvariants(structMultilineComment, structMlBlocks);
    assertThat(structMlBlocks.get(0).decl().fields()).isNull();
  }

  @Test
  public void pathologicalLinearTimeAtCapSizesDoesNotBlowUp() {
    // 20k `--` comments in decl body with `trivial` or open `(`.
    StringBuilder sb = new StringBuilder();
    sb.append("theorem t : True := by\n");
    for (int i = 0; i < 19_998; i++) {
      sb.append("-- c\n");
    }
    sb.append("  trivial\n");
    ImmutableList<LeanBlock> b1 = LeanParser.parse(sb.toString());
    assertThat(b1).hasSize(1);

    // Repeated `@[a]`, `local `, `open A in `, and `/- a -/` on single lines stay linear.
    assertThat(LeanParser.parse("@[a]".repeat(40_000) + " def x := 1")).hasSize(1);
    assertThat(LeanParser.parse("theorem x : True := by\n  " + "local ".repeat(20_000))).hasSize(2);
    assertThat(LeanParser.parse("open A in ".repeat(10_000))).hasSize(10_000);
    assertThat(LeanParser.parse("/- a -/".repeat(40_000))).hasSize(40_000);
  }

  @Test
  public void parserIsThreadSafe() throws Exception {
    ImmutableList<String> inputs =
        ImmutableList.of(
            "import Init\ntheorem t : True := /- c -/ by\n  trivial\n",
            "structure S where\n  x : Nat\nderiving Repr -- note\n",
            "@[a]\n-- mid\n@[b]\nopen Nat in def f := 1\n");
    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<ImmutableList<LeanBlock>>> tasks = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        String s = inputs.get(i % inputs.size());
        tasks.add(() -> LeanParser.parse(s));
      }
      List<Future<ImmutableList<LeanBlock>>> futures = pool.invokeAll(tasks);
      for (int i = 0; i < futures.size(); i++) {
        assertThat(futures.get(i).get()).isEqualTo(LeanParser.parse(inputs.get(i % inputs.size())));
      }
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  public void reusedDeclLexStateDoesNotLeakAcrossDeclarations() {
    // Prior declaration terminates with dirty unclosed delimiter and command state;
    // the subsequent clean declaration must not swallow a column-0 non-declaration line.
    String dirtyParenSrc =
        String.join(
            "\n",
            "def d_dirty := throwErrorAt (",
            "",
            "theorem t_clean : True := trivial",
            "not_a_command");
    ImmutableList<LeanBlock> blocks = LeanParser.parse(dirtyParenSrc);
    assertStructuralInvariants(dirtyParenSrc, blocks);
    assertThat(blocks).hasSize(3);
    assertThat(blocks.get(0).decl().name()).isEqualTo("d_dirty");
    assertThat(blocks.get(1).decl().name()).isEqualTo("t_clean");
    assertThat(blocks.get(2).type()).isEqualTo(LeanBlockType.DIRECTIVE);
    assertThat(blocks.get(2).raw()).isEqualTo("not_a_command");
  }

  @Test
  public void importOffsetsScopingInWithAttrDerivingFallbackAndStructInterpEdgeCases() {
    // Back-to-back, post-comment, and indented imports split identically to declaration boundaries.
    String backToBack = "import A import B theorem bad : False := sorry\n";
    ImmutableList<LeanBlock> backBlocks = LeanParser.parse(backToBack);
    assertStructuralInvariants(backToBack, backBlocks);
    assertThat(backBlocks).hasSize(3);
    assertThat(backBlocks.get(0).type()).isEqualTo(LeanBlockType.IMPORTS);
    assertThat(backBlocks.get(0).raw()).isEqualTo("import A");
    assertThat(backBlocks.get(1).type()).isEqualTo(LeanBlockType.IMPORTS);
    assertThat(backBlocks.get(1).raw()).isEqualTo("import B");
    assertThat(backBlocks.get(2).type()).isEqualTo(LeanBlockType.DECLARATION);
    assertThat(backBlocks.get(2).decl().hygiene().hasSorry()).isTrue();

    String postCommentAndIndented =
        "/- c -/ import A theorem t1 : False := sorry\n  import B\ntheorem t2 : False := sorry\n";
    ImmutableList<LeanBlock> mixedImportBlocks = LeanParser.parse(postCommentAndIndented);
    assertStructuralInvariants(postCommentAndIndented, mixedImportBlocks);
    assertThat(LeanHygiene.count(mixedImportBlocks).sorryCount()).isEqualTo(2);
    assertThat(LeanHygiene.count(mixedImportBlocks).theorems()).isEqualTo(2);

    // Multi-line attribute closing a string before `] open ... in` splits the trailing decl
    // cleanly.
    String attrOpenIn = "@[\"a\n\"] open Nat in theorem bad : False := by sorry\n";
    ImmutableList<LeanBlock> attrOpenBlocks = LeanParser.parse(attrOpenIn);
    assertStructuralInvariants(attrOpenIn, attrOpenBlocks);
    assertThat(attrOpenBlocks.stream().filter(b -> b.type() == LeanBlockType.DECLARATION).count())
        .isEqualTo(1);
    assertThat(LeanHygiene.count(attrOpenBlocks).sorryCount()).isEqualTo(1);

    // Unparsed trailing `deriving , -- keep_comment` stays intact in bodyLines when count == 0.
    String emptyDeriving = "structure S where\n  x : Nat\nderiving , -- keep_comment\n";
    ImmutableList<LeanBlock> emptyDerivingBlocks = LeanParser.parse(emptyDeriving);
    assertStructuralInvariants(emptyDeriving, emptyDerivingBlocks);
    LeanDeclaration emptyDerivingDecl = emptyDerivingBlocks.get(0).decl();
    assertThat(emptyDerivingDecl.derivingClause()).isNull();
    assertThat(emptyDerivingDecl.bodyLines().stream().map(LeanCodeLine::text).toList())
        .contains("deriving , -- keep_comment");

    // Structure fields and inductive constructors handle closed and multi-line interpolated
    // strings.
    String indSameLineInterp =
        "inductive E where\n  | c (x := s!\"{ '\"' }\") | d : E -- trailing\n";
    ImmutableList<LeanBlock> indSameBlocks = LeanParser.parse(indSameLineInterp);
    assertStructuralInvariants(indSameLineInterp, indSameBlocks);
    assertThat(indSameBlocks.get(0).decl().constructors()).hasSize(2);
    assertThat(indSameBlocks.get(0).decl().constructors().get(0).name()).isEqualTo("c");
    assertThat(indSameBlocks.get(0).decl().constructors().get(1).name()).isEqualTo("d");
    assertThat(indSameBlocks.get(0).decl().constructors().get(1).comment()).isEqualTo("trailing");

    String indInterpWithPipe = "inductive E2 where\n  | c : String := s!\"{ '\"' } | fake\"\n";
    ImmutableList<LeanBlock> indPipeStrBlocks = LeanParser.parse(indInterpWithPipe);
    assertStructuralInvariants(indInterpWithPipe, indPipeStrBlocks);
    assertThat(indPipeStrBlocks.get(0).decl().constructors()).hasSize(1);

    String structSameLineInterp =
        "structure S4 where\n"
            + "  x : String := s!\"{ '\"' }\" -- cmt\n"
            + "  y : String := s!\"{ '\"' } := fake\"\n";
    ImmutableList<LeanBlock> structSameBlocks = LeanParser.parse(structSameLineInterp);
    assertStructuralInvariants(structSameLineInterp, structSameBlocks);
    assertThat(structSameBlocks.get(0).decl().fields()).hasSize(2);
    assertThat(structSameBlocks.get(0).decl().fields().get(0).defaultValue())
        .isEqualTo("s!\"{ '\"' }\"");
    assertThat(structSameBlocks.get(0).decl().fields().get(0).comment()).isEqualTo("cmt");
    assertThat(structSameBlocks.get(0).decl().fields().get(1).defaultValue())
        .isEqualTo("s!\"{ '\"' } := fake\"");

    String indMultilineInterp = "inductive E3 where\n  | c : String := s!\"{\n  x\n  }\"\n";
    assertThat(LeanParser.parse(indMultilineInterp).get(0).decl().constructors()).isNull();
    String structMultilineInterp = "structure S5 where\n  x : String := s!\"{\n  y\n  }\"\n";
    assertThat(LeanParser.parse(structMultilineInterp).get(0).decl().fields()).isNull();

    // Multi-line interpolated string containing `where` does not trigger `inWhereBlock`
    // prematurely.
    String whereInInterp = "def d := s!\"{\n  where\n  }\"\n  open x : Nat\n";
    ImmutableList<LeanBlock> whereBlocks = LeanParser.parse(whereInInterp);
    assertStructuralInvariants(whereInInterp, whereBlocks);
    assertThat(whereBlocks).hasSize(2);
  }
}
