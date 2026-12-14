// Copyright 2012 Google Inc. All Rights Reserved.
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

import com.google.common.collect.ImmutableMap;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import javax.servlet.http.HttpServletRequest;
import org.eclipse.jgit.lib.Config;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link Linkifier}. */
@RunWith(JUnit4.class)
public class LinkifierTest {
  private static final HttpServletRequest REQ = FakeHttpServletRequest.newRequest();

  @Test
  public void linkifyMessageNoMatch() throws Exception {
    Config config = new Config();
    Linkifier l = new Linkifier(TestGitilesUrls.URLS, config);
    assertThat(l.linkify(FakeHttpServletRequest.newRequest(), "some message text"))
        .containsExactly(ImmutableMap.of("text", "some message text"));
  }

  @Test
  public void linkifyMessageUrl() throws Exception {
    Config config = new Config();
    Linkifier l = new Linkifier(TestGitilesUrls.URLS, config);
    assertThat(l.linkify(REQ, "http://my/url"))
        .containsExactly(ImmutableMap.of("text", "http://my/url", "url", "http://my/url"))
        .inOrder();
    assertThat(l.linkify(REQ, "https://my/url"))
        .containsExactly(ImmutableMap.of("text", "https://my/url", "url", "https://my/url"))
        .inOrder();
    assertThat(l.linkify(REQ, "foo http://my/url bar"))
        .containsExactly(
            ImmutableMap.of("text", "foo "),
            ImmutableMap.of("text", "http://my/url", "url", "http://my/url"),
            ImmutableMap.of("text", " bar"))
        .inOrder();
    assertThat(l.linkify(REQ, "foo http://my/url bar http://my/other/url baz"))
        .containsExactly(
            ImmutableMap.of("text", "foo "),
            ImmutableMap.of("text", "http://my/url", "url", "http://my/url"),
            ImmutableMap.of("text", " bar "),
            ImmutableMap.of("text", "http://my/other/url", "url", "http://my/other/url"),
            ImmutableMap.of("text", " baz"))
        .inOrder();
  }

  @Test
  public void linkifyMessageChangeIdNoGerrit() throws Exception {
    Config config = new Config();
    Linkifier l =
        new Linkifier(
            new GitilesUrls() {
              @Nullable
              @Override
              public String getBaseGerritUrl(HttpServletRequest req) {
                return null;
              }

              @Override
              public String getHostName(HttpServletRequest req) {
                throw new UnsupportedOperationException();
              }

              @Override
              public String getBaseGitUrl(HttpServletRequest req) {
                throw new UnsupportedOperationException();
              }
            },
            config);
    assertThat(l.linkify(REQ, "I0123456789"))
        .containsExactly(ImmutableMap.of("text", "I0123456789"))
        .inOrder();
    assertThat(l.linkify(REQ, "Change-Id: I0123456789"))
        .containsExactly(ImmutableMap.of("text", "Change-Id: I0123456789"))
        .inOrder();
    assertThat(l.linkify(REQ, "Change-Id: I0123456789 does not exist"))
        .containsExactly(ImmutableMap.of("text", "Change-Id: I0123456789 does not exist"))
        .inOrder();
  }

  @Test
  public void linkifyMessageChangeId() throws Exception {
    Config config = new Config();
    Linkifier l = new Linkifier(TestGitilesUrls.URLS, config);
    assertThat(l.linkify(REQ, "I0123456789"))
        .containsExactly(
            ImmutableMap.of(
                "text",
                "I0123456789",
                "url",
                "http://test-host-review/path-prefix/#/q/I0123456789"))
        .inOrder();
    assertThat(l.linkify(REQ, "Change-Id: I0123456789"))
        .containsExactly(
            ImmutableMap.of("text", "Change-Id: "),
            ImmutableMap.of(
                "text",
                "I0123456789",
                "url",
                "http://test-host-review/path-prefix/#/q/I0123456789"))
        .inOrder();
    assertThat(l.linkify(REQ, "Change-Id: I0123456789 exists"))
        .containsExactly(
            ImmutableMap.of("text", "Change-Id: "),
            ImmutableMap.of(
                "text",
                "I0123456789",
                "url",
                "http://test-host-review/path-prefix/#/q/I0123456789"),
            ImmutableMap.of("text", " exists"))
        .inOrder();
  }

  @Test
  public void linkifyMessageCommentLinks() throws Exception {
    Config config = new Config();
    config.setString("commentlink", "buglink", "match", "(bug\\s+#?)(\\d+)");
    config.setString("commentlink", "buglink", "link", "http://bugs/$2");
    config.setString("commentlink", "featurelink", "match", "(Feature:\\s+)(\\d+)");
    config.setString("commentlink", "featurelink", "link", "http://features/$2");
    Linkifier l = new Linkifier(TestGitilesUrls.URLS, config);
    assertThat(
            l.linkify(REQ, "There is a new Feature: 103, which is similar to the reported bug 100"))
        .containsExactly(
            ImmutableMap.of("text", "There is a new "),
            ImmutableMap.of("text", "Feature: 103", "url", "http://features/103"),
            ImmutableMap.of("text", ", which is similar to the reported "),
            ImmutableMap.of("text", "bug 100", "url", "http://bugs/100"))
        .inOrder();
  }

  @Test
  public void linkifyMessageUrlAndChangeId() throws Exception {
    Config config = new Config();
    Linkifier l = new Linkifier(TestGitilesUrls.URLS, config);
    assertThat(l.linkify(REQ, "http://my/url/I0123456789 is not change I0123456789"))
        .containsExactly(
            ImmutableMap.of(
                "text", "http://my/url/I0123456789", "url", "http://my/url/I0123456789"),
            ImmutableMap.of("text", " is not change "),
            ImmutableMap.of(
                "text",
                "I0123456789",
                "url",
                "http://test-host-review/path-prefix/#/q/I0123456789"))
        .inOrder();
  }

  @Test
  public void linkifyAmpersand() throws Exception {
    Config config = new Config();
    Linkifier l = new Linkifier(TestGitilesUrls.URLS, config);
    assertThat(l.linkify(REQ, "http://my/url?a&b"))
        .containsExactly(ImmutableMap.of("text", "http://my/url?a&b", "url", "http://my/url?a&b"))
        .inOrder();
    assertThat(l.linkify(REQ, "http://weird/htmlified/?url&lt;p&rt;"))
        .containsExactly(
            ImmutableMap.of(
                "text", "http://weird/htmlified/?url", "url", "http://weird/htmlified/?url"),
            ImmutableMap.of("text", "&lt;p&rt;"))
        .inOrder();
  }

  @Test
  public void invalidCommentlinkMatchRegex() throws Exception {
    Config config = new Config();
    config.setString("commentlink", "foo", "match", "bad-regex(");
    new Linkifier(TestGitilesUrls.URLS, config);
    // Must not throw an exception
  }

  @Test
  public void commentlinkSanitizesUnsafeUriSchemes() {
    Config config = new Config();
    config.setString("commentlink", "jssink", "match", "(POC-\\d+)");
    config.setString("commentlink", "jssink", "link", "javascript:alert(document.domain)//$1");
    config.setString("commentlink", "datasink", "match", "(DATA-\\d+)");
    config.setString("commentlink", "datasink", "link", "data:text/html,<script>alert(1)</script>");
    config.setString("commentlink", "dynamic", "match", "Dynamic:\\s*(\\S+)");
    config.setString("commentlink", "dynamic", "link", "$1");
    config.setString("commentlink", "mailto", "match", "mailto:([a-z]+@example\\.com)");
    config.setString("commentlink", "mailto", "link", "mailto:$1");
    config.setString("commentlink", "relative", "match", "(REL-\\d+)");
    config.setString("commentlink", "relative", "link", "/#/q/$1");

    Linkifier l = new Linkifier(TestGitilesUrls.URLS, config);

    assertThat(l.linkify(REQ, "See POC-1 and DATA-2"))
        .containsExactly(
            ImmutableMap.of("text", "See "),
            ImmutableMap.of("text", "POC-1", "url", "about:invalid#zSoyz"),
            ImmutableMap.of("text", " and "),
            ImmutableMap.of("text", "DATA-2", "url", "about:invalid#zSoyz"))
        .inOrder();

    assertThat(l.linkify(REQ, "Dynamic: JaVaScRiPt:alert(1)"))
        .containsExactly(
            ImmutableMap.of("text", "Dynamic: JaVaScRiPt:alert(1)", "url", "about:invalid#zSoyz"))
        .inOrder();

    assertThat(l.linkify(REQ, "Contact mailto:dev@example.com about REL-42"))
        .containsExactly(
            ImmutableMap.of("text", "Contact "),
            ImmutableMap.of("text", "mailto:dev@example.com", "url", "mailto:dev@example.com"),
            ImmutableMap.of("text", " about "),
            ImmutableMap.of("text", "REL-42", "url", "/#/q/REL-42"))
        .inOrder();
  }

  @Test
  public void commentLinkInfoSanitizesStaticLinksOnConstruction() {
    CommentLinkInfo unsafe =
        new CommentLinkInfo(Pattern.compile("(POC-\\d+)"), "javascript:alert('$1')");
    assertThat(unsafe.linkify("POC-1"))
        .containsExactly(ImmutableMap.of("text", "POC-1", "url", "about:invalid#zSoyz"));

    CommentLinkInfo safe = new CommentLinkInfo(Pattern.compile("bug (\\d+)"), "https://bugs/$1");
    assertThat(safe.linkify("bug 5"))
        .containsExactly(ImmutableMap.of("text", "bug 5", "url", "https://bugs/5"));
  }

  @Test
  public void commentLinkInfoSanitizesLinksExpandedFromEscapes() {
    // Matcher.replaceAll turns "\." into ".", expanding the link to git://example.com/../repo.
    CommentLinkInfo escaped =
        new CommentLinkInfo(Pattern.compile("REPO"), "git://example.com/\\../repo");
    assertThat(escaped.linkify("REPO"))
        .containsExactly(ImmutableMap.of("text", "REPO", "url", "about:invalid#zSoyz"));
  }

  @Test
  public void commentLinkInfoSanitizesLinksWithGroupReferenceSchemes() {
    CommentLinkInfo dynamic = new CommentLinkInfo(Pattern.compile("Link: (\\S+)"), "$1");
    assertThat(dynamic.linkify("Link: https://example.com/a"))
        .containsExactly(
            ImmutableMap.of("text", "Link: https://example.com/a", "url", "https://example.com/a"));
    assertThat(dynamic.linkify("Link: javascript:alert(1)"))
        .containsExactly(
            ImmutableMap.of("text", "Link: javascript:alert(1)", "url", "about:invalid#zSoyz"));

    CommentLinkInfo prefixed = new CommentLinkInfo(Pattern.compile("JS-(\\w+)"), "java$1:alert(1)");
    assertThat(prefixed.linkify("JS-script"))
        .containsExactly(ImmutableMap.of("text", "JS-script", "url", "about:invalid#zSoyz"));
  }
}
