package com.a2ui.springboot.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import tools.jackson.databind.JsonNode;

/**
 * Immutable specification of an allowed A2UI component in the catalog.
 */
public record A2uiComponentSpec(
        String name,
        String alias,
        String description,
        boolean requiresId,
        ChildPolicy childPolicy,
        int maxChildren,
        InputKind inputKind,
        boolean isActionTrigger,
        boolean serverOnly,
        Map<String, A2uiPropSpec> props,
        PropsValidator propsValidator
) {
    public enum ChildPolicy {
        NONE,
        OPTIONAL,
        REQUIRED
    }

    public enum InputKind {
        NONE,
        STRING,
        BOOLEAN,
        OPTION,
        NUMBER
    }

    @FunctionalInterface
    public interface PropsValidator {
        void validate(Map<String, JsonNode> canonicalProps);
    }

    public A2uiComponentSpec(
            String name,
            String alias,
            String description,
            boolean requiresId,
            ChildPolicy childPolicy,
            int maxChildren,
            InputKind inputKind,
            boolean isActionTrigger,
            Map<String, A2uiPropSpec> props,
            PropsValidator propsValidator
    ) {
        this(
                name, alias, description, requiresId, childPolicy, maxChildren,
                inputKind, isActionTrigger, false, props, propsValidator
        );
    }

    public A2uiComponentSpec(
            String name,
            String description,
            boolean requiresId,
            ChildPolicy childPolicy,
            int maxChildren,
            InputKind inputKind,
            boolean isActionTrigger,
            Map<String, A2uiPropSpec> props,
            PropsValidator propsValidator
    ) {
        this(
                name, null, description, requiresId, childPolicy, maxChildren,
                inputKind, isActionTrigger, false, props, propsValidator
        );
    }

    public A2uiComponentSpec {
        Objects.requireNonNull(name, "component name must not be null");
        Objects.requireNonNull(description, "description must not be null");
        Objects.requireNonNull(childPolicy, "childPolicy must not be null");
        Objects.requireNonNull(inputKind, "inputKind must not be null");
        if (!name.matches("^[A-Z][A-Za-z0-9]{0,63}$")) {
            throw new IllegalArgumentException("Invalid component name: " + name);
        }
        if (alias != null) {
            if (!A2uiPropSpec.ALIAS_PATTERN.matcher(alias).matches()) {
                throw new IllegalArgumentException("Invalid component alias: " + alias);
            }
            if (A2uiPropSpec.RESERVED_NAMES.contains(alias)) {
                throw new IllegalArgumentException("Reserved component alias: " + alias);
            }
        }
        if (maxChildren < 0) {
            throw new IllegalArgumentException("maxChildren must be >= 0");
        }
        props = props == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(props));
    }

    public A2uiComponentSpec withAlias(String alias) {
        return new A2uiComponentSpec(
                name, alias, description, requiresId, childPolicy, maxChildren,
                inputKind, isActionTrigger, serverOnly, props, propsValidator
        );
    }

    public A2uiComponentSpec withServerOnly(boolean serverOnly) {
        return new A2uiComponentSpec(
                name, alias, description, requiresId, childPolicy, maxChildren,
                inputKind, isActionTrigger, serverOnly, props, propsValidator
        );
    }

    public static Map<String, A2uiPropSpec> propMap(A2uiPropSpec... specs) {
        Map<String, A2uiPropSpec> map = new LinkedHashMap<>();
        for (A2uiPropSpec spec : specs) {
            map.put(spec.name(), spec);
        }
        return map;
    }
}
