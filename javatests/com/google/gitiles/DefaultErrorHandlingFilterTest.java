package com.google.gitiles;

import static com.google.common.truth.Truth.assertThat;
import static javax.servlet.http.HttpServletResponse.SC_BAD_REQUEST;
import static javax.servlet.http.HttpServletResponse.SC_INTERNAL_SERVER_ERROR;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.gitiles.GitilesRequestFailureException.FailureReason;
import java.io.IOException;
import java.net.URL;
import java.util.Map;
import java.util.Set;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import org.eclipse.jgit.http.server.glue.MetaFilter;
import org.eclipse.jgit.lib.Config;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class DefaultErrorHandlingFilterTest {
  private final MetaFilter mf = new MetaFilter();

  @Before
  public void setUp() {
    mf.serve("*")
        .through(
            new DefaultErrorHandlingFilter(
                new DefaultRenderer(
                    GitilesServlet.STATIC_PREFIX, ImmutableList.<URL>of(), "test site")))
        .with(new TestServlet());
  }

  @Test
  public void renderError() throws Exception {
    FakeHttpServletRequest req = FakeHttpServletRequest.newRequest();
    req.setPathInfo("/");
    FakeHttpServletResponse resp = new FakeHttpServletResponse();
    mf.doFilter(req, resp, (unusedReq, unusedResp) -> {});

    assertThat(resp.getStatus()).isEqualTo(SC_BAD_REQUEST);
    assertThat(resp.getHeader(DefaultErrorHandlingFilter.GITILES_ERROR))
        .isEqualTo("INCORRECT_PARAMETER");
  }

  @Test
  public void ioExceptionWhileRenderingIsInternalServerError() throws Exception {
    assertInternalServerErrorOnIOException(
        new DefaultRenderer(GitilesServlet.STATIC_PREFIX, ImmutableList.<URL>of(), "test site"));
  }

  @Test
  public void ioExceptionWhileRenderingWithThymeleafIsInternalServerError() throws Exception {
    assertInternalServerErrorOnIOException(
        new DefaultRenderer(
            GitilesServlet.STATIC_PREFIX,
            ImmutableList.<URL>of(),
            "test site",
            RendererFactory.RENDERER_THYMELEAF));
  }

  private static void assertInternalServerErrorOnIOException(Renderer renderer) throws Exception {
    MetaFilter filter = new MetaFilter();
    filter
        .serve("*")
        .through(new DefaultErrorHandlingFilter(renderer))
        .with(new RenderingServlet(renderer));

    FakeHttpServletRequest req = FakeHttpServletRequest.newRequest();
    req.setPathInfo("/");
    req.setAttribute(GitilesAccess.class.getName(), new FailsOnceAccess());
    FakeHttpServletResponse resp = new FakeHttpServletResponse();
    filter.doFilter(req, resp, (unusedReq, unusedResp) -> {});

    assertThat(resp.getStatus()).isEqualTo(SC_INTERNAL_SERVER_ERROR);
    assertThat(resp.getHeader(DefaultErrorHandlingFilter.GITILES_ERROR))
        .isEqualTo("INTERNAL_SERVER_ERROR");
  }

  private static class RenderingServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    private final Renderer renderer;

    RenderingServlet(Renderer renderer) {
      this.renderer = renderer;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
      renderer.renderHtml(
          req, res, "com.google.gitiles.templates.Error.error", ImmutableMap.of("title", "ok"));
    }
  }

  /** Access whose config cannot be read on the first attempt, as after a storage error. */
  private static class FailsOnceAccess implements GitilesAccess {
    private boolean failed;

    @Override
    public Config getConfig() throws IOException {
      if (!failed) {
        failed = true;
        throw new IOException("config unavailable");
      }
      return new Config();
    }

    @Override
    public Map<String, RepositoryDescription> listRepositories(
        String prefix, Set<String> branches) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Object getUserKey() {
      throw new UnsupportedOperationException();
    }

    @Override
    public String getRepositoryName() {
      throw new UnsupportedOperationException();
    }

    @Override
    public RepositoryDescription getRepositoryDescription() {
      throw new UnsupportedOperationException();
    }
  }

  private static class TestServlet extends HttpServlet {
    private static final long serialVersionUID = 1L;

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) {
      throw new GitilesRequestFailureException(FailureReason.INCORRECT_PARAMETER);
    }
  }
}
