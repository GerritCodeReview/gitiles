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

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link UriSanitizer}. */
@RunWith(JUnit4.class)
public class UriSanitizerTest {
  @Test
  public void sanitizeUriAllowsSafeSchemesAndRelativeUrls() {
    assertThat(UriSanitizer.sanitizeUri(null)).isEmpty();
    assertThat(UriSanitizer.sanitizeUri("")).isEmpty();

    assertThat(UriSanitizer.sanitizeUri("https://gerrit-review.googlesource.com/c/gitiles/+/1"))
        .isEqualTo("https://gerrit-review.googlesource.com/c/gitiles/+/1");
    assertThat(UriSanitizer.sanitizeUri("HTTP://bugs.example.com/123"))
        .isEqualTo("HTTP://bugs.example.com/123");
    assertThat(UriSanitizer.sanitizeUri("mailto:security@example.com"))
        .isEqualTo("mailto:security@example.com");
    assertThat(UriSanitizer.sanitizeUri("ftp://ftp.example.com/pub/file.tar.gz"))
        .isEqualTo("ftp://ftp.example.com/pub/file.tar.gz");
    assertThat(UriSanitizer.sanitizeUri("git://git.kernel.org/pub/scm/git/git.git"))
        .isEqualTo("git://git.kernel.org/pub/scm/git/git.git");
    assertThat(UriSanitizer.sanitizeUri("GIT://git.kernel.org/pub/scm/git/git.git"))
        .isEqualTo("GIT://git.kernel.org/pub/scm/git/git.git");

    assertThat(UriSanitizer.sanitizeUri("/repo/+/main/README.md"))
        .isEqualTo("/repo/+/main/README.md");
    assertThat(UriSanitizer.sanitizeUri("/repo/+/main/dir:file.txt"))
        .isEqualTo("/repo/+/main/dir:file.txt");
    assertThat(UriSanitizer.sanitizeUri("./file:with:colon.txt"))
        .isEqualTo("./file:with:colon.txt");
    assertThat(UriSanitizer.sanitizeUri("../sibling/path")).isEqualTo("../sibling/path");
    assertThat(UriSanitizer.sanitizeUri("?format=TEXT&s=a:b")).isEqualTo("?format=TEXT&s=a:b");
    assertThat(UriSanitizer.sanitizeUri("#F0")).isEqualTo("#F0");
    assertThat(UriSanitizer.sanitizeUri("//example.com/repo")).isEqualTo("//example.com/repo");
    assertThat(UriSanitizer.sanitizeUri("README.md")).isEqualTo("README.md");
  }

  @Test
  public void sanitizeUriBlocksDangerousAndUnknownSchemes() {
    assertThat(UriSanitizer.sanitizeUri("javascript:alert(document.domain)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("JaVaScRiPt:alert(1)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("   javascript:alert(1)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("java\tscript:alert(1)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("java\nscript:alert(1)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("\u0001javascript:alert(1)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("vbscript:msgbox(1)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("file:///etc/passwd"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("blob:https://example.com/uuid"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("tel:+15555550100")).isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("git://example.com/../secret"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("git:/missing-host")).isEqualTo(UriSanitizer.INNOCUOUS_URI);
  }

  @Test
  public void sanitizeUriBlocksAllDataUris() {
    assertThat(UriSanitizer.sanitizeUri("data:text/html,<script>alert(1)</script>"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    // Allowed by some versions of SafeUrls, but never needed for links.
    assertThat(UriSanitizer.sanitizeUri("data:image/png;base64,iVBORw0KGgo="))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("DATA:image/svg+xml;base64,PHN2Zz4="))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeUri("data:video/mp4;base64,AAAAIGZ0eXA="))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
  }

  @Test
  public void sanitizeImageSrcUriAllowsRasterBase64ImagesOnly() {
    String pngDataUri = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAUA==";
    String webpDataUri = "DATA:IMAGE/WEBP;BASE64,UklGRh4AAABXRUJQVlA4TBEAAAAv";
    assertThat(UriSanitizer.sanitizeImageSrcUri(pngDataUri)).isEqualTo(pngDataUri);
    assertThat(UriSanitizer.sanitizeImageSrcUri(webpDataUri)).isEqualTo(webpDataUri);
    assertThat(UriSanitizer.sanitizeImageSrcUri("/static/logo.png")).isEqualTo("/static/logo.png");
    assertThat(UriSanitizer.sanitizeImageSrcUri("https://example.com/logo.png"))
        .isEqualTo("https://example.com/logo.png");

    assertThat(UriSanitizer.sanitizeImageSrcUri("data:image/svg+xml;base64,PHN2Zz4="))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeImageSrcUri("data:text/html;base64,PHNjcmlwdD4="))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeImageSrcUri("data:image/png,<script>alert(1)</script>"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
    assertThat(UriSanitizer.sanitizeImageSrcUri("javascript:alert(1)"))
        .isEqualTo(UriSanitizer.INNOCUOUS_URI);
  }
}
