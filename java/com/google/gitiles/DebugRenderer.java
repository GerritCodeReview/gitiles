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

import static com.google.common.base.Preconditions.checkState;
import static java.util.stream.Collectors.toList;

import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Streams;
import com.google.common.hash.HashCode;
import com.google.common.hash.Hasher;
import com.google.common.hash.Hashing;
import com.google.template.soy.SoyFileSet;
import com.google.template.soy.jbcsrc.api.SoySauce;
import java.io.File;
import java.net.URISyntaxException;
import java.net.URL;
import java.util.Map;
import javax.annotation.Nullable;

/** Renderer that reloads Soy templates from the filesystem on every request. */
public class DebugRenderer extends Renderer {
  // The templates as last compiled, and the hash of the files they were compiled from.
  @Nullable private SoySauce sauce;
  @Nullable private HashCode sauceHash;

  public DebugRenderer(
      String staticPrefix,
      Iterable<String> customTemplatesFilenames,
      final String soyTemplatesRoot,
      String siteTitle) {
    super(
        fileUrlMapper(soyTemplatesRoot + File.separator),
        ImmutableMap.<String, String>of(),
        staticPrefix,
        Streams.stream(customTemplatesFilenames).map(fileUrlMapper()).collect(toList()),
        siteTitle);
  }

  @Override
  public HashCode getTemplateHash(String soyFile) {
    return computeTemplateHash(soyFile);
  }

  /**
   * Compiles the templates from the filesystem. One page can render many templates, so the compiled
   * templates are reused until one of the files changes.
   */
  @Override
  protected synchronized SoySauce getSauce() {
    Hasher hasher = Hashing.murmur3_128().newHasher();
    for (Map.Entry<String, URL> template : templates.entrySet()) {
      URL url = template.getValue();
      try {
        checkState(new File(url.toURI()).exists(), "Missing Soy template %s", url);
      } catch (URISyntaxException e) {
        throw new IllegalStateException(e);
      }
      hasher.putBytes(computeTemplateHash(template.getKey()).asBytes());
    }
    HashCode hash = hasher.hash();
    if (!hash.equals(sauceHash)) {
      SoyFileSet.Builder builder = SoyFileSet.builder();
      for (URL url : templates.values()) {
        builder.add(url, toSoySrcPath(url));
      }
      sauce = builder.build().compileTemplates();
      sauceHash = hash;
    }
    return sauce;
  }
}
