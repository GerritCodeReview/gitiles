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
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.html.types.SafeHtml;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.thymeleaf.templateresolver.ITemplateResolver;

@RunWith(JUnit4.class)
public class ThymeleafRendererTest {
  private static final String URI_ATTRIBUTES_TEMPLATE =
      """
      <!DOCTYPE html>
      <html xmlns:th="http://www.thymeleaf.org">
      <body>
        <a id="attr" th:attr="href=${url}">attr</a>
        <a id="append" href="java" th:attrappend="href=${suffix}">append</a>
        <a id="prepend" href="alert(1)" th:attrprepend="href=${prefix}">prepend</a>
        <video id="poster" th:poster="${url}"></video>
        <blockquote id="cite" th:cite="${url}"></blockquote>
        <div id="xmlbase" th:xmlbase="${url}"></div>
        <div id="default" th:data-tree-url="${url}"></div>
        <div id="multi" th:attr="data-worker-url=${url}, data-kind=${url}, aria-label=${url}"></div>
        <svg><a id="xlink" th:attr="'xlink:href'=${url}">xlink</a></svg>
        <img id="img" th:attr="src=${img}">
      </body>
      </html>\
      """;

  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void renderWithFileTemplateResolverAndCustomTemplates() throws Exception {
    Path root = tempFolder.newFolder("templates").toPath();
    Files.writeString(
        root.resolve("Error.html"),
        "<!DOCTYPE html><html xmlns:th=\"http://www.thymeleaf.org\"><body>"
            + "<div th:fragment=\"error\">"
            + "<div th:replace=\"~{CustomTemplates :: customHeader}\"></div>"
            + "<h1 th:text=\"${title}\"></h1>"
            + "</div></body></html>",
        UTF_8);
    Path customHtmlFile = root.resolve("Custom.html");
    Files.writeString(
        customHtmlFile,
        "<html xmlns:th=\"http://www.thymeleaf.org\"><body>"
            + "<div th:fragment=\"customHeader\" class=\"CustomHeaderBanner\">Custom Banner</div>"
            + "</body></html>",
        UTF_8);
    Path customSoyFallback = root.resolve("Custom.soy");

    ThymeleafRenderer renderer =
        new ThymeleafRenderer(
            ImmutableMap.of(),
            "/static/",
            ImmutableList.of(customSoyFallback.toUri().toURL()),
            "Gitiles",
            root.toString());
    assertThat(
            renderer.getTemplateEngine().getTemplateResolvers().stream()
                .map(ITemplateResolver::getOrder))
        .containsExactly(1, 2);

    String html =
        renderer.render(
            "com.google.gitiles.templates.Error.error",
            ImmutableMap.of("title", "Reloaded Error"));
    assertThat(html).contains("Custom Banner");
    assertThat(html).contains("Reloaded Error");

    StringBuilder sb = new StringBuilder();
    renderer.render(
        sb,
        "com.google.gitiles.templates.Error.error",
        ImmutableMap.of("title", "Streamed Error"));
    assertThat(sb.toString()).contains("Custom Banner");
    assertThat(sb.toString()).contains("Streamed Error");

    // Verify fileResolver is non-caching (mutations on disk are reflected immediately).
    Files.writeString(
        root.resolve("Error.html"),
        "<!DOCTYPE html><html xmlns:th=\"http://www.thymeleaf.org\"><body>"
            + "<div th:fragment=\"error\">"
            + "<p>RELOADED_DISK_TEMPLATE</p><h1 th:text=\"${title}\"></h1>"
            + "</div></body></html>",
        UTF_8);
    String updatedHtml =
        renderer.render(
            "com.google.gitiles.templates.Error.error",
            ImmutableMap.of("title", "Updated Error"));
    assertThat(updatedHtml).contains("RELOADED_DISK_TEMPLATE");
    assertThat(updatedHtml).doesNotContain("Custom Banner");
    assertThat(updatedHtml).contains("Updated Error");
  }

  @Test
  public void renderWithSafeTypesCspNonceAndAllTemplateSpecs() throws Exception {
    Path root = tempFolder.newFolder("custom").toPath();
    Path directHtml = root.resolve("Direct.html");
    Files.writeString(
        directHtml,
        """
        <div th:fragment="customView">
          <script th:attr="nonce=${csp_nonce}" th:utext="${THEME_INIT_SCRIPT}"></script>
          <link rel="stylesheet" th:href="${staticUrls['BASE_CSS_URL']}">
          <span th:text="${SITE_TITLE}"></span>
          <div th:text="(${nested.sanitized.equals('')} ? 'SanitizedVal' : 'UNWRAPPED_FAILED') + ' | ' + (${items[5].equals('')} ? 'SafeTitleVal' : 'UNWRAPPED_FAILED')"></div>
          <script th:attr="nonce=${csp_nonce}" th:utext="${THEME_TOGGLE_SCRIPT}"></script>
        </div>\
        """,
        UTF_8);
    Path missingSoy = root.resolve("Missing.soy");
    Path ignoredTxt = root.resolve("Ignored.txt");
    Files.writeString(ignoredTxt, "ignored", UTF_8);

    ThymeleafRenderer renderer =
        new ThymeleafRenderer(
            ImmutableMap.of(),
            "/static/",
            ImmutableList.of(
                directHtml.toUri().toURL(), missingSoy.toUri().toURL(), ignoredTxt.toUri().toURL()),
            "Gitiles",
            /* templatesRoot= */ null);
    assertThat(
            renderer.getTemplateEngine().getTemplateResolvers().stream()
                .map(ITemplateResolver::getOrder))
        .containsExactly(1, 2);

    FakeHttpServletRequest req = FakeHttpServletRequest.newRequest();
    req.setAttribute("nonce", "csp-nonce-xyz");

    ImmutableMap<String, Object> data =
        ImmutableMap.of(
            "title",
            SafeHtml.EMPTY,
            "nested",
            ImmutableMap.of("sanitized", SafeHtml.EMPTY),
            "items",
            ImmutableList.of("0", "1", "2", "3", "4", SafeHtml.EMPTY));

    String html =
        renderer.render(
            "com.google.gitiles.templates.CustomTemplates.customView", Optional.of(req), data);
    assertThat(html).contains("<script nonce=\"csp-nonce-xyz\">");
    assertThat(html).contains("SanitizedVal | SafeTitleVal");
    assertThat(html).contains("Gitiles");
    assertThat(html).contains("/static/base.css");
    assertThat(html).contains(Renderer.THEME_INIT_SCRIPT_STRING);
    assertThat(html).contains(Renderer.THEME_TOGGLE_SCRIPT_STRING);

    for (String fullTemplate :
        ImmutableList.of(
            "com.google.gitiles.templates.HostIndex.hostIndex",
            "com.google.gitiles.templates.RepositoryIndex.repositoryIndex",
            "com.google.gitiles.templates.RevisionDetail.revisionDetail",
            "com.google.gitiles.templates.ObjectDetail.objectDetail",
            "com.google.gitiles.templates.PathDetail.pathDetail",
            "com.google.gitiles.templates.DiffDetail.diffDetail",
            "com.google.gitiles.templates.LogDetail.logDetail",
            "com.google.gitiles.templates.BlameDetail.blameDetail",
            "com.google.gitiles.templates.RefList.refsDetail",
            "com.google.gitiles.templates.Doc.markdownDoc",
            "com.google.gitiles.templates.Error.error",
            "com.google.gitiles.templates.CustomView.customFragment",
            "SimpleTemplate")) {
      assertThat(renderer.toTemplateSpec(fullTemplate)).isNotNull();
    }
  }

  @Test
  public void renderStreamingPartials() throws Exception {
    Path root = tempFolder.newFolder("streaming").toPath();
    Files.writeString(
        root.resolve("LogDetail.html"),
        """
        <!DOCTYPE html>
        <html xmlns:th="http://www.thymeleaf.org">
        <body>
          <th:block th:fragment="logEntriesHeader">
            <a th:if="${previousUrl != null}" th:href="${previousUrl}">Previous</a>
            <ol class="CommitLog">
          </th:block>
          <th:block th:fragment="logEntryWrapper">
            <li class="CommitLog-item">
              <a th:href="${entry.url}" th:text="${entry.abbrevSha}"></a>
              <span th:text="${entry.shortMessage}"></span>
            </li>
          </th:block>
          <th:block th:fragment="logEntriesFooter">
            </ol>
            <a th:if="${nextUrl != null}" th:href="${nextUrl}" th:text="${nextText}"></a>
          </th:block>
        </body>
        </html>\
        """,
        UTF_8);

    ThymeleafRenderer renderer =
        new ThymeleafRenderer(
            ImmutableMap.of(), "/static/", ImmutableList.of(), "Gitiles", root.toString());

    StringWriter headerWriter = new StringWriter();
    renderer.render(
        headerWriter,
        "com.google.gitiles.templates.LogDetail.logEntriesHeader",
        ImmutableMap.of("previousUrl", "/log?start=prev"));
    assertThat(headerWriter.toString()).contains("<ol class=\"CommitLog\">");
    assertThat(headerWriter.toString()).contains("Previous");

    StringWriter entryWriter = new StringWriter();
    renderer.render(
        entryWriter,
        "com.google.gitiles.templates.LogDetail.logEntryWrapper",
        ImmutableMap.of(
            "variant",
            "oneline",
            "entry",
            ImmutableMap.of(
                "abbrevSha", "abcdef1",
                "sha", "abcdef1234567890",
                "url", "/commit/abcdef1",
                "shortMessage", "Initial commit")));
    assertThat(entryWriter.toString()).contains("CommitLog-item");
    assertThat(entryWriter.toString()).contains("abcdef1");
    assertThat(entryWriter.toString()).contains("Initial commit");

    StringWriter footerWriter = new StringWriter();
    renderer.render(
        footerWriter,
        "com.google.gitiles.templates.LogDetail.logEntriesFooter",
        ImmutableMap.of("nextUrl", "/log?start=next", "nextText", "Next"));
    assertThat(footerWriter.toString()).contains("</ol>");
    assertThat(footerWriter.toString()).contains("Next");
  }

  @Test
  public void sanitizesDangerousUriSchemesAcrossTemplatesAndPreservesSafeUris() throws Exception {
    ThymeleafRenderer renderer = new ThymeleafRenderer();

    String repoIndexJs =
        renderer.render(
            "com.google.gitiles.templates.RepositoryIndex.repositoryIndex",
            ImmutableMap.of(
                "repositoryName", "repo",
                "menuEntries", ImmutableList.of(),
                "breadcrumbs", ImmutableList.of(),
                "mirroredFromUrl", "javascript:alert(document.domain)",
                "cloneUrl", "https://example.com/repo.git",
                "hasLog", false));
    assertThat(repoIndexJs).doesNotContain("href=\"javascript:");
    assertThat(repoIndexJs).contains("href=\"about:invalid#zSoyz\"");

    String repoIndexGit =
        renderer.render(
            "com.google.gitiles.templates.RepositoryIndex.repositoryIndex",
            ImmutableMap.of(
                "repositoryName", "repo",
                "menuEntries", ImmutableList.of(),
                "breadcrumbs", ImmutableList.of(),
                "mirroredFromUrl", "git://git.kernel.org/pub/scm/git/git.git",
                "cloneUrl", "https://example.com/repo.git",
                "hasLog", false));
    assertThat(repoIndexGit).contains("href=\"git://git.kernel.org/pub/scm/git/git.git\"");

    String diffHeaderHtml =
        renderer.render(
            "com.google.gitiles.templates.DiffDetail.diffHeader",
            ImmutableMap.of(
                "fileIndex",
                0,
                "firstParts",
                ImmutableList.of(
                    ImmutableMap.of("text", "diff --git"),
                    ImmutableMap.of("text", "a/foo", "url", "javascript:alert(1)"),
                    ImmutableMap.of("text", "b/foo", "url", "/repo/+/HEAD/foo")),
                "rest",
                "index 111..222 100644"));
    assertThat(diffHeaderHtml).doesNotContain("href=\"javascript:");
    assertThat(diffHeaderHtml).contains("<a href=\"about:invalid#zSoyz\">a/foo</a>");
    assertThat(diffHeaderHtml).contains("<a href=\"/repo/+/HEAD/foo\">b/foo</a>");

    String symlinkHtml =
        renderer.render(
            "com.google.gitiles.templates.PathDetail.pathDetail",
            ImmutableMap.of(
                "title", "link",
                "repositoryName", "repo",
                "menuEntries", ImmutableList.of(),
                "breadcrumbs", ImmutableList.of(),
                "type", "SYMLINK",
                "data",
                    ImmutableMap.of(
                        "target", "evil",
                        "targetUrl", "data:text/html,<script>alert(1)</script>")));
    assertThat(symlinkHtml).doesNotContain("href=\"data:");
    assertThat(symlinkHtml).contains("<a href=\"about:invalid#zSoyz\">evil</a>");

    String gitlinkHtml =
        renderer.render(
            "com.google.gitiles.templates.PathDetail.pathDetail",
            ImmutableMap.of(
                "title", "submod",
                "repositoryName", "repo",
                "menuEntries", ImmutableList.of(),
                "breadcrumbs", ImmutableList.of(),
                "type", "GITLINK",
                "data",
                    ImmutableMap.of(
                        "sha", "deadbeef",
                        "remoteUrl", "javascript:alert(1)",
                        "httpUrl", "javascript:alert(1)")));
    assertThat(gitlinkHtml).doesNotContain("href=\"javascript:");
    assertThat(gitlinkHtml).contains("<a href=\"about:invalid#zSoyz\">javascript:alert(1)</a>");

    String validPngBlob = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAUA==";
    String blobSafeImgHtml =
        renderer.render(
            "com.google.gitiles.templates.PathDetail.pathDetail",
            ImmutableMap.of(
                "title", "logo.png",
                "repositoryName", "repo",
                "menuEntries", ImmutableList.of(),
                "breadcrumbs", ImmutableList.of(),
                "type", "REGULAR_FILE",
                "data", ImmutableMap.of("sha", "1234567", "imgBlob", validPngBlob, "size", "20")));
    assertThat(blobSafeImgHtml).contains("src=\"" + validPngBlob + "\"");

    String blobSvgImgHtml =
        renderer.render(
            "com.google.gitiles.templates.PathDetail.pathDetail",
            ImmutableMap.of(
                "title", "bad.svg",
                "repositoryName", "repo",
                "menuEntries", ImmutableList.of(),
                "breadcrumbs", ImmutableList.of(),
                "type", "REGULAR_FILE",
                "data",
                    ImmutableMap.of(
                        "sha",
                        "1234567",
                        "imgBlob",
                        "data:image/svg+xml;base64,PHN2ZyBvbmxvYWQ9YWxlcnQoMSk+PC9zdmc+",
                        "size",
                        "42")));
    assertThat(blobSvgImgHtml).doesNotContain("data:image/svg+xml");
    assertThat(blobSvgImgHtml).contains("src=\"about:invalid#zSoyz\"");
  }

  @Test
  public void blocksDataUriOnNonImgSrcAndSanitizesFormAction() throws Exception {
    Path root = tempFolder.newFolder("custom-security").toPath();
    Files.writeString(
        root.resolve("Sec.html"),
        """
        <!DOCTYPE html>
        <html xmlns:th="http://www.thymeleaf.org">
        <body>
          <script th:src="${scriptSrc}"></script>
          <form th:action="${formAction}">
            <button th:formaction="${btnAction}">Go</button>
            <button th:formaction="${emptyAction}">Empty</button>
          </form>
        </body>
        </html>\
        """,
        UTF_8);

    ThymeleafRenderer renderer =
        new ThymeleafRenderer(
            ImmutableMap.of(), "/static/", ImmutableList.of(), "Gitiles", root.toString());
    String html =
        renderer.render(
            "Sec",
            ImmutableMap.of(
                "scriptSrc", "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAUA==",
                "formAction", "javascript:alert(1)",
                "btnAction", "vbscript:msgbox(1)",
                "emptyAction", ""));
    assertThat(html).contains("<script src=\"about:invalid#zSoyz\"></script>");
    assertThat(html).contains("<form action=\"about:invalid#zSoyz\">");
    assertThat(html).contains("<button formaction=\"about:invalid#zSoyz\">Go</button>");
    assertThat(html).contains("<button>Empty</button>");
  }

  @Test
  public void sanitizesUriAttributesSetByAnyProcessor() throws Exception {
    ThymeleafRenderer renderer = rendererForTemplate("UriAttrs.html", URI_ATTRIBUTES_TEMPLATE);

    String html =
        renderer.render(
            "UriAttrs",
            ImmutableMap.of(
                "url", "javascript:alert(1)",
                "suffix", "script:alert(1)",
                "prefix", "javascript:",
                "img", "javascript:alert(1)"));
    assertThat(html).contains("<a id=\"attr\" href=\"about:invalid#zSoyz\">attr</a>");
    assertThat(html).contains("<a id=\"append\" href=\"about:invalid#zSoyz\">append</a>");
    assertThat(html).contains("<a id=\"prepend\" href=\"about:invalid#zSoyz\">prepend</a>");
    assertThat(html).contains("<video id=\"poster\" poster=\"about:invalid#zSoyz\"></video>");
    assertThat(html).contains("<blockquote id=\"cite\" cite=\"about:invalid#zSoyz\"></blockquote>");
    assertThat(html).contains("<div id=\"xmlbase\" xml:base=\"about:invalid#zSoyz\"></div>");
    assertThat(html).contains("<div id=\"default\" data-tree-url=\"about:invalid#zSoyz\"></div>");
    assertThat(html)
        .contains(
            "<div id=\"multi\" data-worker-url=\"about:invalid#zSoyz\""
                + " data-kind=\"javascript:alert(1)\" aria-label=\"javascript:alert(1)\"></div>");
    assertThat(html).contains("<a id=\"xlink\" xlink:href=\"about:invalid#zSoyz\">xlink</a>");
    assertThat(html).contains("<img id=\"img\" src=\"about:invalid#zSoyz\">");
  }

  @Test
  public void preservesSafeUriAttributesSetByAnyProcessor() throws Exception {
    ThymeleafRenderer renderer = rendererForTemplate("UriAttrs.html", URI_ATTRIBUTES_TEMPLATE);

    String html =
        renderer.render(
            "UriAttrs",
            ImmutableMap.of(
                "url", "https://example.com/a?b=1&c=2",
                "suffix", "/x",
                "prefix", "/",
                "img", "data:image/png;base64,iVBORw0KGgo="));
    String url = "https://example.com/a?b=1&amp;c=2";
    assertThat(html).contains("<a id=\"attr\" href=\"" + url + "\">attr</a>");
    assertThat(html).contains("<a id=\"append\" href=\"java/x\">append</a>");
    assertThat(html).contains("<a id=\"prepend\" href=\"/alert(1)\">prepend</a>");
    assertThat(html).contains("<div id=\"default\" data-tree-url=\"" + url + "\"></div>");
    assertThat(html).contains("<a id=\"xlink\" xlink:href=\"" + url + "\">xlink</a>");
    assertThat(html).contains("<img id=\"img\" src=\"data:image/png;base64,iVBORw0KGgo=\">");
  }

  @Test
  public void removesScriptStyleAndHtmlAttributesSetByAnyProcessor() throws Exception {
    ThymeleafRenderer renderer =
        rendererForTemplate(
            "UnsafeAttrs.html",
            """
            <!DOCTYPE html>
            <html xmlns:th="http://www.thymeleaf.org">
            <head>
              <meta http-equiv="refresh" th:content="${value}">
              <meta name="description" th:content="${value}">
            </head>
            <body>
              <a id="onclick" onclick="go()" th:attr="onclick=${value}">onclick</a>
              <a id="ondefault" th:onpointerdown="${value}">ondefault</a>
              <div id="style" th:style="${value}"></div>
              <div id="attrstyle" style="color: red" th:attr="style=${value}"></div>
              <iframe id="srcdoc" th:attr="srcdoc=${value}"></iframe>
            </body>
            </html>\
            """);

    String html = renderer.render("UnsafeAttrs", ImmutableMap.of("value", "alert(1)"));
    assertThat(html).contains("<meta http-equiv=\"refresh\">");
    assertThat(html).contains("<meta name=\"description\" content=\"alert(1)\">");
    assertThat(html).contains("<a id=\"onclick\">onclick</a>");
    assertThat(html).contains("<a id=\"ondefault\">ondefault</a>");
    assertThat(html).contains("<div id=\"style\"></div>");
    assertThat(html).contains("<div id=\"attrstyle\"></div>");
    assertThat(html).contains("<iframe id=\"srcdoc\"></iframe>");
  }

  @Test
  public void removesUriAttributesOfEmbeddingElements() throws Exception {
    ThymeleafRenderer renderer =
        rendererForTemplate(
            "EmbedAttrs.html",
            """
            <!DOCTYPE html>
            <html xmlns:th="http://www.thymeleaf.org">
            <head>
              <base th:href="${url}">
            </head>
            <body>
              <iframe id="iframe" th:src="${url}" th:title="${title}"></iframe>
              <iframe id="iframeattr" th:attr="src=${url}"></iframe>
              <object id="object" th:data="${url}"></object>
              <embed id="embed" th:src="${url}">
              <applet id="applet" th:codebase="${url}"></applet>
            </body>
            </html>\
            """);

    String html =
        renderer.render(
            "EmbedAttrs", ImmutableMap.of("url", "https://example.com/page", "title", "Example"));
    assertThat(html).doesNotContain("example.com");
    assertThat(html).contains("<base>");
    assertThat(html).contains("<iframe id=\"iframe\" title=\"Example\"></iframe>");
    assertThat(html).contains("<iframe id=\"iframeattr\"></iframe>");
    assertThat(html).contains("<object id=\"object\"></object>");
    assertThat(html).contains("<embed id=\"embed\">");
    assertThat(html).contains("<applet id=\"applet\"></applet>");
  }

  @Test
  public void dropsAttributesWithInvalidNames() throws Exception {
    ThymeleafRenderer renderer =
        rendererForTemplate(
            "AttrNames.html",
            """
            <!DOCTYPE html>
            <html xmlns:th="http://www.thymeleaf.org">
            <body>
              <a id="names" th:attr="${a}=${value}, ${b}=${value}, ${c}=${value}">names</a>
            </body>
            </html>\
            """);

    String html =
        renderer.render(
            "AttrNames",
            ImmutableMap.of(
                "a", "x onclick",
                "b", " onclick",
                "c", "href ",
                "value", "alert(1)"));
    assertThat(html).contains("<a id=\"names\">names</a>");
  }

  @Test
  public void quotesAttributeValuesReplacingUnquotedAttributes() throws Exception {
    ThymeleafRenderer renderer =
        rendererForTemplate(
            "Unquoted.html",
            """
            <!DOCTYPE html>
            <html xmlns:th="http://www.thymeleaf.org">
            <body>
              <a id="href" th:href=${url}>href</a>
              <a id="title" title=x th:attr="title=${title}">title</a>
            </body>
            </html>\
            """);

    String html =
        renderer.render(
            "Unquoted",
            ImmutableMap.of(
                "url", "https://example.com/ onclick=alert(1)",
                "title", "y onmouseover=alert(1)"));
    assertThat(html)
        .contains("<a id=\"href\" href=\"https://example.com/ onclick=alert(1)\">href</a>");
    assertThat(html).contains("<a id=\"title\" title=\"y onmouseover=alert(1)\">title</a>");
  }

  private ThymeleafRenderer rendererForTemplate(String fileName, String template) throws Exception {
    Path root = tempFolder.newFolder().toPath();
    Files.writeString(root.resolve(fileName), template, UTF_8);
    return new ThymeleafRenderer(
        ImmutableMap.of(), "/static/", ImmutableList.of(), "Gitiles", root.toString());
  }
}
