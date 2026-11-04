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

import com.google.common.html.types.SafeUrls;
import com.google.gitiles.doc.html.HtmlBuilder;
import java.util.regex.Pattern;
import javax.annotation.Nullable;

/**
 * Sanitizes URIs bound to HTML URI attributes, replacing unsafe URIs with {@link #INNOCUOUS_URI}
 * like the Closure Templates (Soy) contextual autoescaper.
 *
 * <p>Delegates to {@link SafeUrls#sanitizeAsString(String, String)}, additionally allowing {@code
 * git://} URIs accepted by {@link HtmlBuilder#isValidGitUri(String)}. {@code data:} URIs are only
 * allowed for base64-encoded raster images in {@code <img src>}, regardless of the {@code data:}
 * MIME types allowed by the linked version of {@link SafeUrls}.
 */
final class UriSanitizer {
  /** Innocuous URI used by Soy in place of unsafe URIs. */
  static final String INNOCUOUS_URI = "about:invalid#zSoyz";

  private static final Pattern SAFE_IMAGE_DATA_URI_PATTERN =
      Pattern.compile(
          "^data:image/(?:gif|jpeg|jpg|png|tiff|webp);base64,[a-z0-9+/]+=*\\z",
          Pattern.CASE_INSENSITIVE);

  private UriSanitizer() {}

  /**
   * Returns {@code uri} if it has no scheme or a {@code http}, {@code https}, {@code mailto},
   * {@code ftp} or {@code git} scheme, or {@link #INNOCUOUS_URI} otherwise.
   */
  static String sanitizeUri(@Nullable String uri) {
    if (uri == null) {
      return "";
    }
    // Fast path for relative URIs, the most common case, which SafeUrls always allows.
    if (!uri.isEmpty() && "/?#".indexOf(uri.charAt(0)) >= 0) {
      return uri;
    }
    if (hasScheme(uri, "git") && HtmlBuilder.isValidGitUri(uri)) {
      return uri;
    }
    if (hasScheme(uri, "data")) {
      return INNOCUOUS_URI;
    }
    return SafeUrls.sanitizeAsString(uri, "zSoyz");
  }

  /**
   * Like {@link #sanitizeUri(String)}, additionally allowing base64-encoded raster {@code
   * data:image/(gif|jpeg|jpg|png|tiff|webp)} URIs produced by {@link BlobData}.
   */
  static String sanitizeImageSrcUri(@Nullable String uri) {
    if (uri != null && SAFE_IMAGE_DATA_URI_PATTERN.matcher(uri).matches()) {
      return uri;
    }
    return sanitizeUri(uri);
  }

  private static boolean hasScheme(String uri, String scheme) {
    return uri.length() > scheme.length()
        && uri.charAt(scheme.length()) == ':'
        && uri.regionMatches(/* ignoreCase= */ true, 0, scheme, 0, scheme.length());
  }
}
