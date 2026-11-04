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

import com.google.common.base.Ascii;
import com.google.common.base.CharMatcher;
import com.google.common.collect.ImmutableSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.thymeleaf.context.ITemplateContext;
import org.thymeleaf.engine.AttributeDefinition;
import org.thymeleaf.engine.AttributeDefinitions;
import org.thymeleaf.engine.AttributeName;
import org.thymeleaf.engine.ElementDefinitions;
import org.thymeleaf.engine.ElementTagStructureHandler;
import org.thymeleaf.engine.IAttributeDefinitionsAware;
import org.thymeleaf.engine.IElementDefinitionsAware;
import org.thymeleaf.engine.TemplateData;
import org.thymeleaf.inline.IInliner;
import org.thymeleaf.model.AttributeValueQuotes;
import org.thymeleaf.model.IModel;
import org.thymeleaf.model.IProcessableElementTag;
import org.thymeleaf.processor.IProcessor;
import org.thymeleaf.processor.element.IElementTagProcessor;
import org.thymeleaf.processor.element.IElementTagStructureHandler;
import org.thymeleaf.processor.element.MatchingAttributeName;
import org.thymeleaf.processor.element.MatchingElementName;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.util.EscapedAttributeUtils;

/**
 * Wraps a Thymeleaf tag processor so that the attributes it sets are as safe as with Soy's
 * autoescaper: URIs go through {@link UriSanitizer}, attributes holding code ({@code on*}, {@code
 * style}, {@code srcdoc}, ...) and invalid names are removed, and values are always quoted.
 * Attributes written literally in templates are left unchanged.
 */
final class AttributeSanitizingTagProcessor
    implements IElementTagProcessor, IAttributeDefinitionsAware, IElementDefinitionsAware {
  /** How the value of an attribute is interpreted. */
  private enum AttributeType {
    /** Text, which only needs to be HTML-escaped. */
    TEXT,
    /** A URI, which is sanitized. */
    URI,
    /** JavaScript, CSS or HTML, which cannot be safely set from an HTML-escaped string. */
    UNSAFE,
    /** {@code http-equiv}, which is unsafe on {@code <meta>}. */
    HTTP_EQUIV,
    /** {@code content}, which may be a URI on {@code <meta http-equiv="refresh">}. */
    CONTENT,
    /**
     * Not a valid attribute name, so it could inject other attributes (as in {@code "x onclick"}).
     */
    INVALID_NAME
  }

  /** An attribute name with its type and engine definition. */
  private record AttributeInfo(
      String name, AttributeType type, @Nullable AttributeDefinition definition) {}

  /**
   * Lower-case local names of attributes whose value is a URI, as classified by Soy's contextual
   * autoescaper.
   */
  private static final ImmutableSet<String> URI_ATTR_NAMES =
      ImmutableSet.of(
          "action",
          "archive",
          "base",
          "background",
          "cite",
          "classid",
          "codebase",
          "data",
          "dsync",
          "entity",
          "formaction",
          "href",
          "icon",
          "longdesc",
          "manifest",
          "poster",
          "src",
          "usemap");

  /** Matches lower-case attribute local names that start or end with "url" or "uri". */
  private static final Pattern CUSTOM_URI_ATTR_NAMING_CONVENTION =
      Pattern.compile("\\bur[il]|ur[il]s?$");

  /**
   * Lower-case names of elements whose URI attributes embed other documents or set the base URI of
   * the page, which Soy only allows from {@code TrustedResourceUrl}s.
   */
  private static final ImmutableSet<String> EMBEDDING_ELEMENTS =
      ImmutableSet.of("applet", "base", "embed", "frame", "iframe", "object");

  /** Characters allowed in attribute names. */
  private static final CharMatcher ATTRIBUTE_NAME_CHARS =
      CharMatcher.inRange('a', 'z')
          .or(CharMatcher.inRange('A', 'Z'))
          .or(CharMatcher.inRange('0', '9'))
          .or(CharMatcher.anyOf("_:-"))
          .precomputed();

  /** Wraps all HTML element tag processors in {@code processors}. */
  static Set<IProcessor> wrapAll(Set<IProcessor> processors) {
    Set<IProcessor> wrapped = new LinkedHashSet<>();
    for (IProcessor processor : processors) {
      if (processor instanceof IElementTagProcessor tagProcessor
          && processor.getTemplateMode() == TemplateMode.HTML) {
        wrapped.add(new AttributeSanitizingTagProcessor(tagProcessor));
      } else {
        wrapped.add(processor);
      }
    }
    return wrapped;
  }

  private static AttributeType typeOf(String attributeName) {
    // Names set from expressions (as in th:attr="${name}=...") are written as is.
    if (attributeName.isEmpty() || !ATTRIBUTE_NAME_CHARS.matchesAllOf(attributeName)) {
      return AttributeType.INVALID_NAME;
    }
    String name = Ascii.toLowerCase(attributeName);
    // Classify by local name, so that xlink:href is a URI like href.
    String localName = name.substring(name.lastIndexOf(':') + 1);
    if (localName.startsWith("on") || localName.equals("style") || localName.equals("srcdoc")) {
      return AttributeType.UNSAFE;
    }
    if (name.equals("http-equiv")) {
      return AttributeType.HTTP_EQUIV;
    }
    if (name.equals("content")) {
      return AttributeType.CONTENT;
    }
    if (URI_ATTR_NAMES.contains(localName)
        || CUSTOM_URI_ATTR_NAMING_CONVENTION.matcher(localName).find()
        || name.equals("xmlns")
        || name.startsWith("xmlns:")) {
      return AttributeType.URI;
    }
    return AttributeType.TEXT;
  }

  private final IElementTagProcessor delegate;
  @Nullable private AttributeDefinitions attributeDefinitions;

  /** The last attribute set by {@link #delegate}, which usually sets the same attribute. */
  @Nullable private volatile AttributeInfo lastAttribute;

  private AttributeSanitizingTagProcessor(IElementTagProcessor delegate) {
    this.delegate = delegate;
  }

  @Override
  public TemplateMode getTemplateMode() {
    return delegate.getTemplateMode();
  }

  @Override
  public int getPrecedence() {
    return delegate.getPrecedence();
  }

  @Override
  public MatchingElementName getMatchingElementName() {
    return delegate.getMatchingElementName();
  }

  @Override
  public MatchingAttributeName getMatchingAttributeName() {
    return delegate.getMatchingAttributeName();
  }

  @Override
  public void setAttributeDefinitions(AttributeDefinitions attributeDefinitions) {
    this.attributeDefinitions = attributeDefinitions;
    if (delegate instanceof IAttributeDefinitionsAware aware) {
      aware.setAttributeDefinitions(attributeDefinitions);
    }
  }

  @Override
  public void setElementDefinitions(ElementDefinitions elementDefinitions) {
    if (delegate instanceof IElementDefinitionsAware aware) {
      aware.setElementDefinitions(elementDefinitions);
    }
  }

  @Override
  public void process(
      ITemplateContext context,
      IProcessableElementTag tag,
      IElementTagStructureHandler structureHandler) {
    delegate.process(context, tag, new SanitizingStructureHandler(structureHandler, tag));
  }

  @Override
  public String toString() {
    return delegate.toString();
  }

  private AttributeInfo attributeInfo(String attributeName) {
    AttributeInfo attribute = lastAttribute;
    if (attribute == null || !attribute.name().equals(attributeName)) {
      AttributeType type = typeOf(attributeName);
      attribute =
          new AttributeInfo(
              attributeName,
              type,
              attributeDefinitions != null && type != AttributeType.INVALID_NAME
                  ? attributeDefinitions.forName(TemplateMode.HTML, attributeName)
                  : null);
      lastAttribute = attribute;
    }
    return attribute;
  }

  /**
   * Structure handler that sanitizes attributes before delegating to the engine's handler, and
   * removes attributes that cannot be safely set.
   */
  private final class SanitizingStructureHandler implements IElementTagStructureHandler {
    private final IElementTagStructureHandler handler;
    private final IProcessableElementTag tag;

    SanitizingStructureHandler(IElementTagStructureHandler handler, IProcessableElementTag tag) {
      this.handler = handler;
      this.tag = tag;
    }

    private boolean isElement(String elementName) {
      return Ascii.equalsIgnoreCase(tag.getElementCompleteName(), elementName);
    }

    /** Returns whether {@code attribute} must not be set on {@link #tag}. */
    private boolean isUnsafe(AttributeInfo attribute) {
      return switch (attribute.type()) {
        case INVALID_NAME, UNSAFE -> true;
        case HTTP_EQUIV -> isElement("meta");
        // <meta http-equiv="refresh" content="0; url=..."> navigates to the URL in content.
        case CONTENT -> isElement("meta") && tag.hasAttribute("http-equiv");
        case URI -> EMBEDDING_ELEMENTS.contains(Ascii.toLowerCase(tag.getElementCompleteName()));
        case TEXT -> false;
      };
    }

    /** Sanitizes {@code escapedValue}, the HTML-escaped value of {@code attribute}. */
    @Nullable
    private String sanitize(AttributeInfo attribute, @Nullable String escapedValue) {
      if (attribute.type() != AttributeType.URI || escapedValue == null) {
        return escapedValue;
      }
      String value = EscapedAttributeUtils.unescapeAttribute(TemplateMode.HTML, escapedValue);
      String sanitized =
          Ascii.equalsIgnoreCase(attribute.name(), "src") && isElement("img")
              ? UriSanitizer.sanitizeImageSrcUri(value)
              : UriSanitizer.sanitizeUri(value);
      return sanitized.equals(value)
          ? escapedValue
          : EscapedAttributeUtils.escapeAttribute(TemplateMode.HTML, sanitized);
    }

    /**
     * Sets {@code attribute} to its sanitized value, replacing {@code oldAttributeName} if not
     * null, or removes them if {@code attribute} cannot be safely set.
     */
    private void set(
        @Nullable AttributeName oldAttributeName,
        AttributeInfo attribute,
        @Nullable String escapedValue,
        @Nullable AttributeValueQuotes quotes) {
      if (isUnsafe(attribute)) {
        if (oldAttributeName != null) {
          handler.removeAttribute(oldAttributeName);
        }
        // An invalid name cannot match an existing attribute.
        if (attribute.type() != AttributeType.INVALID_NAME) {
          handler.removeAttribute(attribute.name());
        }
        return;
      }
      String value = sanitize(attribute, escapedValue);
      // Thymeleaf keeps the quotes of the attribute being replaced unless told otherwise, and an
      // unquoted value could inject attributes (as in href=https://example.com onclick=...).
      AttributeValueQuotes valueQuotes =
          quotes == AttributeValueQuotes.SINGLE
              ? AttributeValueQuotes.SINGLE
              : AttributeValueQuotes.DOUBLE;
      // Like Thymeleaf's own processors (see StandardProcessorUtils), pass the definition to the
      // engine's handler, which saves looking it up again for every element.
      if (attribute.definition() != null
          && handler instanceof ElementTagStructureHandler engineHandler) {
        if (oldAttributeName == null) {
          engineHandler.setAttribute(attribute.definition(), attribute.name(), value, valueQuotes);
        } else {
          engineHandler.replaceAttribute(
              oldAttributeName, attribute.definition(), attribute.name(), value, valueQuotes);
        }
      } else if (oldAttributeName == null) {
        handler.setAttribute(attribute.name(), value, valueQuotes);
      } else {
        handler.replaceAttribute(oldAttributeName, attribute.name(), value, valueQuotes);
      }
    }

    @Override
    public void setAttribute(String attributeName, String attributeValue) {
      set(null, attributeInfo(attributeName), attributeValue, null);
    }

    @Override
    public void setAttribute(
        String attributeName, String attributeValue, AttributeValueQuotes attributeValueQuotes) {
      set(null, attributeInfo(attributeName), attributeValue, attributeValueQuotes);
    }

    @Override
    public void replaceAttribute(
        AttributeName oldAttributeName, String attributeName, String attributeValue) {
      set(oldAttributeName, attributeInfo(attributeName), attributeValue, null);
    }

    @Override
    public void replaceAttribute(
        AttributeName oldAttributeName,
        String attributeName,
        String attributeValue,
        AttributeValueQuotes attributeValueQuotes) {
      set(oldAttributeName, attributeInfo(attributeName), attributeValue, attributeValueQuotes);
    }

    @Override
    public void reset() {
      handler.reset();
    }

    @Override
    public void setLocalVariable(String name, Object value) {
      handler.setLocalVariable(name, value);
    }

    @Override
    public void removeLocalVariable(String name) {
      handler.removeLocalVariable(name);
    }

    @Override
    public void removeAttribute(String attributeName) {
      handler.removeAttribute(attributeName);
    }

    @Override
    public void removeAttribute(String prefix, String name) {
      handler.removeAttribute(prefix, name);
    }

    @Override
    public void removeAttribute(AttributeName attributeName) {
      handler.removeAttribute(attributeName);
    }

    @Override
    public void setSelectionTarget(Object selectionTarget) {
      handler.setSelectionTarget(selectionTarget);
    }

    @Override
    public void setInliner(IInliner inliner) {
      handler.setInliner(inliner);
    }

    @Override
    public void setTemplateData(TemplateData templateData) {
      handler.setTemplateData(templateData);
    }

    @Override
    public void setBody(CharSequence text, boolean processable) {
      handler.setBody(text, processable);
    }

    @Override
    public void setBody(IModel model, boolean processable) {
      handler.setBody(model, processable);
    }

    @Override
    public void insertBefore(IModel model) {
      handler.insertBefore(model);
    }

    @Override
    public void insertImmediatelyAfter(IModel model, boolean processable) {
      handler.insertImmediatelyAfter(model, processable);
    }

    @Override
    public void replaceWith(CharSequence text, boolean processable) {
      handler.replaceWith(text, processable);
    }

    @Override
    public void replaceWith(IModel model, boolean processable) {
      handler.replaceWith(model, processable);
    }

    @Override
    public void removeElement() {
      handler.removeElement();
    }

    @Override
    public void removeTags() {
      handler.removeTags();
    }

    @Override
    public void removeBody() {
      handler.removeBody();
    }

    @Override
    public void removeAllButFirstChild() {
      handler.removeAllButFirstChild();
    }

    @Override
    public void iterateElement(
        String iterVariableName, String iterStatusVariableName, Object iteratedObject) {
      handler.iterateElement(iterVariableName, iterStatusVariableName, iteratedObject);
    }
  }
}
