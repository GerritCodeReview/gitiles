// Copyright 2026 Google Inc. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.gitiles;

import static com.google.common.truth.Truth.assertThat;
import static javax.servlet.http.HttpServletResponse.SC_OK;

import com.google.common.collect.ImmutableList;
import com.google.common.net.HttpHeaders;
import java.io.IOException;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import javax.servlet.ServletConfig;
import javax.servlet.ServletContext;
import javax.servlet.ServletException;
import org.eclipse.jgit.errors.RepositoryNotFoundException;
import org.eclipse.jgit.internal.storage.dfs.DfsRepository;
import org.eclipse.jgit.internal.storage.dfs.DfsRepositoryDescription;
import org.eclipse.jgit.internal.storage.dfs.InMemoryRepository;
import org.eclipse.jgit.junit.MockSystemReader;
import org.eclipse.jgit.junit.TestRepository;
import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.transport.resolver.ServiceNotAuthorizedException;
import org.eclipse.jgit.transport.resolver.ServiceNotEnabledException;
import org.eclipse.jgit.util.SystemReader;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/**
 * Verification test that compares HTML outputs rendered by Soy vs Thymeleaf engines across all
 * standard Gitiles endpoints to verify structural and content parity.
 */
@RunWith(JUnit4.class)
public class SoyVsThymeleafGoldenTest {
  private static final Pattern FILE_ROW =
      Pattern.compile("<tr class=\"u-pre u-monospace FileContents-line\">.*?</tr>", Pattern.DOTALL);
  private static final Pattern FILE_SEARCH_TRIGGER =
      Pattern.compile("<button[^>]*FileSearch-trigger[^>]*>.*?</button>", Pattern.DOTALL);
  private static final Pattern REF_LIST_ITEMS =
      Pattern.compile("<ul class=\"RefList-items\">.*?</ul>", Pattern.DOTALL);
  private static final Pattern TAG = Pattern.compile("<[^>]+>");

  private TestRepository<DfsRepository> repo;
  private GitilesServlet soyServlet;
  private GitilesServlet thymeleafServlet;

  static GitilesServlet createServlet(TestRepository<DfsRepository> repo, Renderer renderer)
      throws ServletException {
    return createServlet(repo, renderer, new Config(), new TestGitilesAccess(repo.getRepository()));
  }

  static GitilesServlet createServlet(
      TestRepository<DfsRepository> repo,
      Renderer renderer,
      Config config,
      GitilesAccess.Factory accessFactory)
      throws ServletException {
    String repoName = repo.getRepository().getDescription().getRepositoryName();
    GitilesServlet servlet =
        new GitilesServlet(
            config,
            renderer,
            TestGitilesUrls.URLS,
            accessFactory,
            (req, name) -> {
              if (!repoName.equals(name)) {
                throw new RepositoryNotFoundException(name);
              }
              return repo.getRepository();
            },
            null,
            null,
            null,
            new GitwebRedirectFilter(),
            new BranchRedirect());
    servlet.init(
        new ServletConfig() {
          @Override
          @Nullable
          public String getInitParameter(String name) {
            return null;
          }

          @Override
          public Enumeration<String> getInitParameterNames() {
            return Collections.enumeration(ImmutableList.<String>of());
          }

          @Override
          @Nullable
          public ServletContext getServletContext() {
            return null;
          }

          @Override
          public String getServletName() {
            return TestGitilesServlet.class.getName();
          }
        });
    return servlet;
  }

  @Before
  public void setUp() throws Exception {
    MockSystemReader mockSystemReader = new MockSystemReader();
    SystemReader.setInstance(mockSystemReader);
    DfsRepository r = new InMemoryRepository(new DfsRepositoryDescription("repo"));
    repo = new TestRepository<>(r, new RevWalk(r), mockSystemReader);

    // Create commits, branches, tags, and markdown docs
    RevCommit c1 =
        repo.branch("master")
            .commit()
            .message("Initial commit with README and Main")
            .add("README.md", "# Title\n\nWelcome to the repository.\n")
            .add(
                "src/Main.java",
                "public class Main { public static void main(String[] args) {} }\n")
            .create();

    RevCommit c2 =
        repo.branch("master")
            .commit()
            .parent(c1)
            .message("Update README and add navbar")
            .add("README.md", "# Title\n\nWelcome to the repository.\nUpdated text.\n")
            .add("docs/navbar.md", "# Site Navbar\n\n* [Home](/)\n")
            .create();

    repo.branch("feature")
        .commit()
        .parent(c2)
        .message("Feature commit")
        .add("feature.txt", "Feature content\n")
        .create();
    repo.branch("empty-readme")
        .commit()
        .parent(c2)
        .message("Empty README")
        .add("README.md", "")
        .add("src/Main.java", "public class Main {}\n")
        .create();
    repo.update("refs/tags/v1.0", c1);

    Renderer soyRenderer =
        new DefaultRenderer(
            GitilesServlet.STATIC_PREFIX, ImmutableList.<URL>of(), "repo test site");
    Renderer thymeleafRenderer =
        new ThymeleafRenderer(
            GitilesServlet.STATIC_PREFIX, ImmutableList.<URL>of(), "repo test site");

    soyServlet = createServlet(repo, soyRenderer);
    thymeleafServlet = createServlet(repo, thymeleafRenderer);
  }

  @After
  public void tearDown() {
    SystemReader.setInstance(null);
  }

  private String renderWithServlet(GitilesServlet servlet, String path) throws Exception {
    return renderWithServlet(servlet, path, null);
  }

  private String renderWithServlet(GitilesServlet servlet, String path, @Nullable String query)
      throws Exception {
    FakeHttpServletRequest req = FakeHttpServletRequest.newRequest();
    req.setHeader(HttpHeaders.ORIGIN, "http://localhost");
    req.setPathInfo(path);
    if (query != null) {
      req.setQueryString(query);
    }
    FakeHttpServletResponse res = new FakeHttpServletResponse();
    servlet.service(req, res);
    assertThat(res.getStatus()).isEqualTo(SC_OK);
    assertThat(res.getHeader(HttpHeaders.CONTENT_TYPE)).isEqualTo("text/html");
    return res.getActualBodyString();
  }

  /**
   * Returns the markup between {@code open} (inclusive) and {@code close} (inclusive) with
   * inter-tag whitespace removed, so that Soy's line-joined output can be compared with Thymeleaf's
   * indented source.
   */
  private static String snippet(String html, String open, String close) {
    int start = html.indexOf(open);
    assertThat(start).isAtLeast(0);
    int end = html.indexOf(close, start);
    assertThat(end).isAtLeast(0);
    return html.substring(start, end + close.length()).replaceAll(">\\s+<", "><").trim();
  }

  /**
   * Returns the parts of {@code html} that match {@code pattern}. Whitespace inside tags is
   * normalized, since browsers ignore it, but whitespace between tags is kept.
   */
  private static ImmutableList<String> findAll(Pattern pattern, String html) {
    ImmutableList.Builder<String> found = ImmutableList.builder();
    Matcher m = pattern.matcher(html);
    while (m.find()) {
      found.add(
          TAG.matcher(m.group())
              .replaceAll(tag -> Matcher.quoteReplacement(tag.group().replaceAll("\\s+", " "))));
    }
    return found.build();
  }

  @Test
  public void testHostIndexParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/");

    assertThat(soyHtml).contains("<!DOCTYPE html>");
    assertThat(thymeleafHtml).contains("<!DOCTYPE html>");
    assertThat(thymeleafHtml).contains("repo");
    assertThat(thymeleafHtml).contains("Git repositories");
  }

  @Test
  public void testRepositoryIndexParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo");

    assertThat(soyHtml).contains("<!DOCTYPE html>");
    assertThat(thymeleafHtml).contains("<!DOCTYPE html>");
    assertThat(thymeleafHtml).contains("git clone");
    assertThat(thymeleafHtml).contains("Branches");
    assertThat(thymeleafHtml).contains("Tags");
  }

  @Test
  public void testLogDetailParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+log/master");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+log/master");

    assertThat(soyHtml).contains("CommitLog");
    assertThat(thymeleafHtml).contains("CommitLog");
    assertThat(thymeleafHtml).contains("Initial commit");
    assertThat(thymeleafHtml).contains("Update README");
  }

  @Test
  public void testRevisionDetailParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+/master");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+/master");

    assertThat(soyHtml).contains("Metadata");
    assertThat(thymeleafHtml).contains("Metadata");
    assertThat(thymeleafHtml).contains("commit");
    assertThat(thymeleafHtml).contains("author");
    assertThat(thymeleafHtml).contains("tree");
  }

  @Test
  public void testPathDetailBlobParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+/master/src/Main.java");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+/master/src/Main.java");

    assertThat(soyHtml).contains("FileContents");
    assertThat(thymeleafHtml).contains("FileContents");
    assertThat(thymeleafHtml).contains("Main");
  }

  @Test
  public void testLeanBlobParity() throws Exception {
    repo.branch("lean-blob")
        .commit()
        .message("Add Lean blob")
        .add(
            "Math/Basic.lean",
            "/-! Module doc -/\ntheorem add_zero (n : Nat) : n + 0 = n := by simp\n")
        .create();

    String path = "/repo/+/refs/heads/lean-blob/Math/Basic.lean";
    String soyRendered = renderWithServlet(soyServlet, path);
    String thymeleafRendered = renderWithServlet(thymeleafServlet, path);
    for (String html : ImmutableList.of(soyRendered, thymeleafRendered)) {
      assertThat(html).contains("lean.css");
      assertThat(html).contains("doc.css");
      assertThat(html).contains("prettify.css");
      assertThat(html).contains("class=\"LeanView\"");
      assertThat(html).contains("add_zero");
      assertThat(html)
          .contains(
              "[Rendered | <a href=\"/b/repo/+/refs/heads/lean-blob/Math/Basic.lean?lean=0\">Plain"
                  + " text</a>]");
    }
    assertThat(snippet(thymeleafRendered, "<div class=\"u-sha1 u-monospace BlobSha1\">", "</div>"))
        .isEqualTo(snippet(soyRendered, "<div class=\"u-sha1 u-monospace BlobSha1\">", "</div>"));

    String soyPlain = renderWithServlet(soyServlet, path, "lean=0");
    String thymeleafPlain = renderWithServlet(thymeleafServlet, path, "lean=0");
    for (String html : ImmutableList.of(soyPlain, thymeleafPlain)) {
      assertThat(html).doesNotContain("lean.css");
      assertThat(html).doesNotContain("class=\"LeanView\"");
      assertThat(html).contains("<table class=\"FileContents\">");
      assertThat(html)
          .contains(
              "[<a href=\"/b/repo/+/refs/heads/lean-blob/Math/Basic.lean\">Rendered</a> | Plain"
                  + " text]");
    }
    assertThat(snippet(thymeleafPlain, "<div class=\"u-sha1 u-monospace BlobSha1\">", "</div>"))
        .isEqualTo(snippet(soyPlain, "<div class=\"u-sha1 u-monospace BlobSha1\">", "</div>"));
  }

  @Test
  public void testLeanDiffParity() throws Exception {
    RevCommit d1 =
        repo.branch("lean-diff")
            .commit()
            .message("Add Lean file")
            .add("Math/Diff.lean", "theorem t : True := by sorry\n")
            .create();
    repo.branch("lean-diff")
        .commit()
        .parent(d1)
        .message("Finish Lean proof")
        .add("Math/Diff.lean", "theorem t : True := by trivial\n")
        .create();

    String path = "/repo/+/refs/heads/lean-diff^!/Math/Diff.lean";
    String soyRendered = renderWithServlet(soyServlet, path);
    String thymeleafRendered = renderWithServlet(thymeleafServlet, path);
    for (String html : ImmutableList.of(soyRendered, thymeleafRendered)) {
      assertThat(html).contains("lean.css");
      assertThat(html).contains("doc.css");
      assertThat(html).contains("prettify.css");
      assertThat(html).contains("class=\"LeanDiff\"");
      assertThat(html)
          .contains(
              "[Rendered | <a"
                  + " href=\"/b/repo/+/refs/heads/lean-diff%5E%21/Math/Diff.lean?lean=0\">Plain"
                  + " text</a>]");
    }
    assertThat(snippet(thymeleafRendered, "<pre class=\"u-pre u-monospace Diff\">", "</pre>"))
        .isEqualTo(snippet(soyRendered, "<pre class=\"u-pre u-monospace Diff\">", "</pre>"));

    String soyPlain = renderWithServlet(soyServlet, path, "lean=0");
    String thymeleafPlain = renderWithServlet(thymeleafServlet, path, "lean=0");
    for (String html : ImmutableList.of(soyPlain, thymeleafPlain)) {
      assertThat(html).doesNotContain("lean.css");
      assertThat(html).doesNotContain("class=\"LeanDiff\"");
      assertThat(html)
          .contains(
              "[<a href=\"/b/repo/+/refs/heads/lean-diff%5E%21/Math/Diff.lean\">Rendered</a> |"
                  + " Plain text]");
    }
    assertThat(snippet(thymeleafPlain, "<pre class=\"u-pre u-monospace Diff\">", "</pre>"))
        .isEqualTo(snippet(soyPlain, "<pre class=\"u-pre u-monospace Diff\">", "</pre>"));
  }

  @Test
  public void testPathDetailBlobRowsParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+/master/src/Main.java");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+/master/src/Main.java");

    // Rows are styled with white-space: pre, so whitespace between their tags would be rendered.
    ImmutableList<String> soyRows = findAll(FILE_ROW, soyHtml);
    assertThat(soyRows).isNotEmpty();
    assertThat(findAll(FILE_ROW, thymeleafHtml)).isEqualTo(soyRows);
  }

  @Test
  public void testFileSearchTriggerParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+/master/src/Main.java");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+/master/src/Main.java");

    // Whitespace between the tags inside the button would be rendered as a space.
    ImmutableList<String> soyTrigger = findAll(FILE_SEARCH_TRIGGER, soyHtml);
    assertThat(soyTrigger).hasSize(1);
    assertThat(findAll(FILE_SEARCH_TRIGGER, thymeleafHtml)).isEqualTo(soyTrigger);
  }

  @Test
  public void testRefListItemsParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo");

    // On narrow screens the items are inline-block, so whitespace between them would be
    // rendered as a space.
    ImmutableList<String> soyLists = findAll(REF_LIST_ITEMS, soyHtml);
    assertThat(soyLists).isNotEmpty();
    assertThat(findAll(REF_LIST_ITEMS, thymeleafHtml)).isEqualTo(soyLists);
  }

  @Test
  public void testPathDetailTreeParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+/master/src/");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+/master/src/");

    assertThat(soyHtml).contains("FileList");
    assertThat(thymeleafHtml).contains("FileList");
    assertThat(thymeleafHtml).contains("Main.java");
    // Both engines expose the same [path history] [search] links in the tree header.
    assertThat(snippet(soyHtml, "<div class=\"u-sha1 u-monospace TreeDetail-sha1\">", "</div>"))
        .isEqualTo(
            snippet(thymeleafHtml, "<div class=\"u-sha1 u-monospace TreeDetail-sha1\">", "</div>"));
    assertThat(thymeleafHtml).contains("+grep/master/src\">search</a>]");
  }

  @Test
  public void testGrepDetailEmptyFormParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+grep/master");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+grep/master");

    assertThat(snippet(soyHtml, "<form method=\"GET\" class=\"GrepSearch\">", "</form>"))
        .isEqualTo(snippet(thymeleafHtml, "<form method=\"GET\" class=\"GrepSearch\">", "</form>"));
    assertThat(soyHtml).doesNotContain("GrepResults");
    assertThat(thymeleafHtml).doesNotContain("GrepResults");
    assertThat(soyHtml).doesNotContain("GrepSearch-path");
    assertThat(thymeleafHtml).doesNotContain("GrepSearch-path");
  }

  @Test
  public void testGrepDetailMatchesParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+grep/master/src", "s=class");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+grep/master/src", "s=class");

    assertThat(snippet(soyHtml, "<form method=\"GET\" class=\"GrepSearch\">", "</form>"))
        .isEqualTo(snippet(thymeleafHtml, "<form method=\"GET\" class=\"GrepSearch\">", "</form>"));
    assertThat(snippet(soyHtml, "<p class=\"GrepSearch-path\">", "</p>"))
        .isEqualTo(snippet(thymeleafHtml, "<p class=\"GrepSearch-path\">", "</p>"));
    assertThat(snippet(soyHtml, "<ol class=\"GrepResults\">", "</ol>"))
        .isEqualTo(snippet(thymeleafHtml, "<ol class=\"GrepResults\">", "</ol>"));
    assertThat(thymeleafHtml).contains("src/Main.java");
    assertThat(thymeleafHtml).contains("1: public class Main");
  }

  @Test
  public void testGrepDetailNoMatchesParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+grep/master", "s=nosuchneedle");
    String thymeleafHtml =
        renderWithServlet(thymeleafServlet, "/repo/+grep/master", "s=nosuchneedle");

    assertThat(snippet(soyHtml, "<p class=\"GrepResults-empty\">", "</p>"))
        .isEqualTo(snippet(thymeleafHtml, "<p class=\"GrepResults-empty\">", "</p>"));
    assertThat(thymeleafHtml).contains("No matches.");
    assertThat(thymeleafHtml).doesNotContain("<ol class=\"GrepResults\">");
  }

  @Test
  public void testDiffDetailParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+diff/master^..master");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+diff/master^..master");

    assertThat(soyHtml).contains("Diff");
    assertThat(thymeleafHtml).contains("Diff");
    assertThat(thymeleafHtml).contains("README.md");
  }

  @Test
  public void testBlameDetailParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+blame/master/README.md");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+blame/master/README.md");

    assertThat(soyHtml).contains("Blame");
    assertThat(thymeleafHtml).contains("Blame");
    assertThat(thymeleafHtml).contains("README.md");
  }

  @Test
  public void testRefListParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+refs");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+refs");

    assertThat(soyHtml).contains("RefList");
    assertThat(thymeleafHtml).contains("RefList");
    assertThat(thymeleafHtml).contains("master");
    assertThat(thymeleafHtml).contains("v1.0");
  }

  @Test
  public void testDocParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+doc/master/README.md");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+doc/master/README.md");

    assertThat(soyHtml).contains("Site-Content--markdown");
    assertThat(thymeleafHtml).contains("Site-Content--markdown");
    assertThat(thymeleafHtml).contains("Welcome to the repository.");
  }

  @Test
  public void testEmptyReadmeTreeParity() throws Exception {
    String soyHtml = renderWithServlet(soyServlet, "/repo/+/empty-readme/");
    String thymeleafHtml = renderWithServlet(thymeleafServlet, "/repo/+/empty-readme/");

    assertThat(soyHtml).contains("InlineReadme");
    assertThat(thymeleafHtml).contains("InlineReadme");
    assertThat(soyHtml).contains("doc.css");
    assertThat(thymeleafHtml).contains("doc.css");
  }

  @Test
  public void testUnsafeUriSchemeSanitizationParity() throws Exception {
    String unsafeUrl = "javascript:alert(document.domain)";
    Config cfg = new Config();
    cfg.setString("commentlink", "poc", "match", "(POC-[0-9]+)");
    cfg.setString("commentlink", "poc", "link", unsafeUrl);
    RevCommit pocCommit =
        repo.branch("poc-branch")
            .commit()
            .message("Security regression check for POC-1")
            .add("poc.txt", "poc\n")
            .create();
    GitilesAccess.Factory access = mirroredFromAccess(unsafeUrl);
    GitilesServlet soy =
        createServlet(
            repo,
            new DefaultRenderer(
                GitilesServlet.STATIC_PREFIX, ImmutableList.<URL>of(), "repo test site"),
            cfg,
            access);
    GitilesServlet thymeleaf =
        createServlet(
            repo,
            new ThymeleafRenderer(
                GitilesServlet.STATIC_PREFIX, ImmutableList.<URL>of(), "repo test site"),
            cfg,
            access);

    // RepositoryIndex mirroredFromUrl.
    String mirroredFrom = "Mirrored from <a href=\"about:invalid#zSoyz\">" + unsafeUrl + "</a>";
    String soyRepoHtml = renderWithServlet(soy, "/repo");
    String thymeleafRepoHtml = renderWithServlet(thymeleaf, "/repo");
    assertThat(soyRepoHtml).doesNotContain("href=\"javascript:");
    assertThat(thymeleafRepoHtml).doesNotContain("href=\"javascript:");
    assertThat(soyRepoHtml).contains(mirroredFrom);
    assertThat(thymeleafRepoHtml).contains(mirroredFrom);

    // Commit message commentlinks in RevisionDetail and DiffDetail.
    for (String path :
        ImmutableList.of("/repo/+/" + pocCommit.name(), "/repo/+/" + pocCommit.name() + "^!")) {
      String soyHtml = renderWithServlet(soy, path);
      String thymeleafHtml = renderWithServlet(thymeleaf, path);
      assertThat(soyHtml).doesNotContain("href=\"javascript:");
      assertThat(thymeleafHtml).doesNotContain("href=\"javascript:");
      assertThat(soyHtml).contains("<a href=\"about:invalid#zSoyz\">POC-1</a>");
      assertThat(thymeleafHtml).contains("<a href=\"about:invalid#zSoyz\">POC-1</a>");
    }
  }

  /** Returns access whose repository description has the given {@code mirroredFromUrl}. */
  private GitilesAccess.Factory mirroredFromAccess(String mirroredFromUrl) {
    GitilesAccess.Factory testAccess = new TestGitilesAccess(repo.getRepository());
    return req -> {
      GitilesAccess delegate = testAccess.forRequest(req);
      return new GitilesAccess() {
        @Override
        public Map<String, RepositoryDescription> listRepositories(
            String prefix, Set<String> branches)
            throws ServiceNotEnabledException, ServiceNotAuthorizedException, IOException {
          return delegate.listRepositories(prefix, branches);
        }

        @Override
        public Object getUserKey() {
          return delegate.getUserKey();
        }

        @Override
        public String getRepositoryName() {
          return delegate.getRepositoryName();
        }

        @Override
        public RepositoryDescription getRepositoryDescription() throws IOException {
          RepositoryDescription desc = delegate.getRepositoryDescription();
          desc.mirroredFromUrl = mirroredFromUrl;
          return desc;
        }

        @Override
        public Config getConfig() throws IOException {
          return delegate.getConfig();
        }
      };
    };
  }
}
