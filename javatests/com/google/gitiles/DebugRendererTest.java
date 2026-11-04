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
import com.google.common.io.Resources;
import com.google.template.soy.jbcsrc.api.SoySauce;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class DebugRendererTest {
  @Rule public final TemporaryFolder tempFolder = new TemporaryFolder();

  @Test
  public void recompilesOnlyWhenTemplatesChange() throws Exception {
    Path root = tempFolder.newFolder("soy_root").toPath();
    ImmutableList<String> soyFiles =
        ImmutableList.of(
            "BlameDetail.soy",
            "Common.soy",
            "DiffDetail.soy",
            "Doc.soy",
            "Error.soy",
            "GrepDetail.soy",
            "HostIndex.soy",
            "LogDetail.soy",
            "ObjectDetail.soy",
            "PathDetail.soy",
            "RefList.soy",
            "RevisionDetail.soy",
            "RepositoryIndex.soy");
    for (String name : soyFiles) {
      String content =
          Resources.toString(Resources.getResource(Renderer.class, "templates/" + name), UTF_8);
      Files.writeString(root.resolve(name), content, UTF_8);
    }
    DebugRenderer renderer =
        new DebugRenderer("/static/", ImmutableList.of(), root.toString(), "Gitiles");

    SoySauce compiled = renderer.getSauce();
    assertThat(renderer.getSauce()).isSameInstanceAs(compiled);

    Path errorTemplate = root.resolve("Error.soy");
    Files.writeString(
        errorTemplate,
        Files.readString(errorTemplate, UTF_8).replace("<h1>", "<h1 class=\"edited\">"),
        UTF_8);

    assertThat(renderer.getSauce()).isNotSameInstanceAs(compiled);
    assertThat(
            renderer.render(
                "com.google.gitiles.templates.Error.error",
                ImmutableMap.of("title", "Debug Error")))
        .contains("<h1 class=\"edited\">");
  }
}
