package com.a2ui.springboot.service;

import com.a2ui.springboot.entity.ChatConstraints;
import com.a2ui.springboot.service.A2uiComponentSpec.ChildPolicy;
import com.a2ui.springboot.service.A2uiComponentSpec.InputKind;
import com.a2ui.springboot.service.LlmException.ErrorCode;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

/**
 * Immutable, fail-fast registry of all allowed A2UI components (11 core primitives + custom providers).
 */
@Service
public class A2uiCatalog {

    private static final Set<String> CORE_COMPONENT_NAMES = Set.of(
            "Column", "Row", "Card", "Text", "TextInput",
            "Button", "Divider", "Switch", "Select", "Badge", "Spacer"
    );

    private final Map<String, A2uiComponentSpec> components;
    private final Map<String, A2uiComponentSpec> componentsByAlias;
    private final Map<String, Map<String, A2uiPropSpec>> propByAliasByComponent;

    public A2uiCatalog(List<A2uiComponentProvider> providers) {
        Map<String, A2uiComponentSpec> registry = new LinkedHashMap<>();
        registerCoreComponents(registry);

        if (providers != null) {
            for (A2uiComponentProvider provider : providers) {
                for (A2uiComponentSpec spec : provider.components()) {
                    register(registry, spec);
                }
            }
        }

        Map<String, A2uiComponentSpec> aliasIndex = new LinkedHashMap<>();
        Map<String, String> lowerNameOwner = new LinkedHashMap<>();
        for (A2uiComponentSpec spec : registry.values()) {
            String lowerName = spec.name().toLowerCase(Locale.ROOT);
            String existingOwner = lowerNameOwner.putIfAbsent(lowerName, spec.name());
            if (existingOwner != null) {
                throw new IllegalStateException(
                        "Case-insensitive duplicate A2UI component name: " + spec.name() + " vs " + existingOwner
                );
            }
        }

        Map<String, Map<String, A2uiPropSpec>> propAliasMap = new LinkedHashMap<>();
        for (A2uiComponentSpec spec : registry.values()) {
            if (spec.alias() != null) {
                A2uiComponentSpec prevAlias = aliasIndex.putIfAbsent(spec.alias(), spec);
                if (prevAlias != null) {
                    throw new IllegalStateException(
                            "Duplicate A2UI component alias '" + spec.alias()
                                    + "' for " + spec.name() + " and " + prevAlias.name()
                    );
                }
                String collidingComponent = lowerNameOwner.get(spec.alias().toLowerCase(Locale.ROOT));
                if (collidingComponent != null && !collidingComponent.equals(spec.name())) {
                    throw new IllegalStateException(
                            "Component alias '" + spec.alias() + "' collides with component " + collidingComponent
                    );
                }
            }

            Set<String> usedPropIdentifiers = new HashSet<>();
            Map<String, A2uiPropSpec> byAlias = new LinkedHashMap<>();
            for (A2uiPropSpec prop : spec.props().values()) {
                if (!usedPropIdentifiers.add(prop.name())) {
                    throw new IllegalStateException(
                            "Duplicate property name '" + prop.name() + "' on " + spec.name()
                    );
                }
                if (prop.alias() != null) {
                    if (!usedPropIdentifiers.add(prop.alias())) {
                        throw new IllegalStateException(
                                "Property alias '" + prop.alias() + "' collides on " + spec.name()
                        );
                    }
                    byAlias.put(prop.alias(), prop);
                }
            }
            propAliasMap.put(spec.name(), Collections.unmodifiableMap(byAlias));
        }

        this.components = Collections.unmodifiableMap(registry);
        this.componentsByAlias = Collections.unmodifiableMap(aliasIndex);
        this.propByAliasByComponent = Collections.unmodifiableMap(propAliasMap);
    }

    public A2uiComponentSpec require(String type) {
        A2uiComponentSpec spec = components.get(type);
        if (spec == null) {
            throw new LlmException(ErrorCode.INVALID_OUTPUT, "Unsupported primitive type: " + type);
        }
        return spec;
    }

    public A2uiComponentSpec findByAlias(String alias) {
        return componentsByAlias.get(alias);
    }

    public A2uiComponentSpec findByName(String name) {
        return components.get(name);
    }

    public Map<String, A2uiPropSpec> propAliasesFor(String componentName) {
        return propByAliasByComponent.getOrDefault(componentName, Map.of());
    }

    public Collection<A2uiComponentSpec> all() {
        return components.values();
    }

    public List<A2uiComponentSpec> customComponents() {
        return components.values().stream()
                .filter(spec -> !CORE_COMPONENT_NAMES.contains(spec.name()) && !spec.serverOnly())
                .sorted(Comparator.comparing(A2uiComponentSpec::name))
                .toList();
    }

    private static void register(Map<String, A2uiComponentSpec> registry, A2uiComponentSpec spec) {
        if (registry.containsKey(spec.name())) {
            throw new IllegalStateException("Duplicate or core-override A2UI component: " + spec.name());
        }
        registry.put(spec.name(), spec);
    }

    private static void registerCoreComponents(Map<String, A2uiComponentSpec> registry) {
        register(registry, new A2uiComponentSpec(
                "Column",
                "col",
                "Vertical container",
                false,
                ChildPolicy.OPTIONAL,
                20,
                InputKind.NONE,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.enumOf("gap", "sm", "none", "sm", "md", "lg").withAlias("g")
                ),
                null
        ));

        register(registry, new A2uiComponentSpec(
                "Row",
                "row",
                "Horizontal container",
                false,
                ChildPolicy.OPTIONAL,
                20,
                InputKind.NONE,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.enumOf("gap", "sm", "none", "sm", "md", "lg").withAlias("g")
                ),
                null
        ));

        register(registry, new A2uiComponentSpec(
                "Card",
                "card",
                "Bordered card container (1..20 children)",
                false,
                ChildPolicy.REQUIRED,
                20,
                InputKind.NONE,
                false,
                Map.of(),
                null
        ));

        register(registry, new A2uiComponentSpec(
                "Text",
                "txt",
                "Text display",
                false,
                ChildPolicy.NONE,
                0,
                InputKind.NONE,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.string("text", false, false, true, 1000).withAlias("x"),
                        A2uiPropSpec.enumOf("variant", "body", "body", "title", "caption")
                                .withAlias("vr")
                                .withEnumAliases(Map.of("body", "b", "title", "t", "caption", "c")),
                        A2uiPropSpec.identifier("bind", false).withAlias("b"),
                        A2uiPropSpec.stringMap("map", ChatConstraints.MAX_BIND_MAP_ENTRIES, 60).withAlias("m")
                ),
                props -> {
                    boolean hasText = props.containsKey("text") && !props.get("text").isNull();
                    boolean hasBind = props.containsKey("bind") && !props.get("bind").isNull();
                    if (!hasText && !hasBind) {
                        throw new LlmException(ErrorCode.INVALID_OUTPUT, "Text requires either 'text' or 'bind'");
                    }
                    if (props.containsKey("map") && !hasBind) {
                        throw new LlmException(ErrorCode.INVALID_OUTPUT, "Text 'map' requires 'bind'");
                    }
                }
        ));

        register(registry, new A2uiComponentSpec(
                "TextInput",
                "inp",
                "Text input field",
                true,
                ChildPolicy.NONE,
                0,
                InputKind.STRING,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.string("label", false, false, false, 80).withAlias("l"),
                        A2uiPropSpec.string("placeholder", false, false, false, 120).withAlias("ph"),
                        A2uiPropSpec.bool("multiline", false).withAlias("ml"),
                        A2uiPropSpec.integer("maxLength", 1, 500, 200).withAlias("mx"),
                        A2uiPropSpec.string("value", false, false, true, 500).withAlias("val"),
                        A2uiPropSpec.identifier("stateKey", false).withAlias("k")
                ),
                null
        ));

        register(registry, new A2uiComponentSpec(
                "Button",
                "btn",
                "Interactive action button",
                true,
                ChildPolicy.NONE,
                0,
                InputKind.NONE,
                true,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.string("label", true, true, false, 40).withAlias("l"),
                        A2uiPropSpec.identifier("action", true).withAlias("act"),
                        A2uiPropSpec.bool("once", false).withAlias("onc"),
                        A2uiPropSpec.bool("disabled", false).withAlias("dis")
                ),
                null
        ));

        register(registry, new A2uiComponentSpec(
                "Divider",
                "hr",
                "Horizontal divider line",
                false,
                ChildPolicy.NONE,
                0,
                InputKind.NONE,
                false,
                Map.of(),
                null
        ));

        register(registry, new A2uiComponentSpec(
                "Switch",
                "sw",
                "Boolean toggle switch",
                true,
                ChildPolicy.NONE,
                0,
                InputKind.BOOLEAN,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.string("label", true, true, false, 80).withAlias("l"),
                        A2uiPropSpec.bool("value", false).withAlias("val"),
                        A2uiPropSpec.identifier("stateKey", false).withAlias("k")
                ),
                null
        ));

        register(registry, new A2uiComponentSpec(
                "Select",
                "sel",
                "Single-choice selector from options",
                true,
                ChildPolicy.NONE,
                0,
                InputKind.OPTION,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.string("label", false, false, false, 80).withAlias("l"),
                        A2uiPropSpec.options("options", true, 20, 60).withAlias("opt"),
                        A2uiPropSpec.string("value", false, true, false, 60).withAlias("val"),
                        A2uiPropSpec.identifier("stateKey", false).withAlias("k")
                ),
                props -> {
                    JsonNode optionsNode = props.get("options");
                    Set<String> optionSet = new HashSet<>();
                    if (optionsNode != null && optionsNode.isArray()) {
                        for (JsonNode opt : optionsNode) {
                            String val = opt.asString();
                            if (!optionSet.add(val)) {
                                throw new LlmException(ErrorCode.INVALID_OUTPUT, "Duplicate Select option: " + val);
                            }
                        }
                    }
                    JsonNode valueNode = props.get("value");
                    if (valueNode != null && valueNode.isString()) {
                        if (!optionSet.contains(valueNode.asString())) {
                            throw new LlmException(ErrorCode.INVALID_OUTPUT, "Select default value not in options");
                        }
                    }
                }
        ));

        register(registry, new A2uiComponentSpec(
                "Badge",
                "tag",
                "Status badge",
                false,
                ChildPolicy.NONE,
                0,
                InputKind.NONE,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.string("label", false, true, false, 32).withAlias("l"),
                        A2uiPropSpec.enumOf("tone", "default", "default", "success", "warning", "danger")
                                .withAlias("tn")
                                .withEnumAliases(Map.of("default", "d", "success", "s", "warning", "w", "danger", "e")),
                        A2uiPropSpec.identifier("bind", false).withAlias("b"),
                        A2uiPropSpec.stringMap("map", ChatConstraints.MAX_BIND_MAP_ENTRIES, 32).withAlias("m")
                ),
                props -> {
                    boolean hasLabel = props.containsKey("label") && !props.get("label").isNull();
                    boolean hasBind = props.containsKey("bind") && !props.get("bind").isNull();
                    if (!hasLabel && !hasBind) {
                        throw new LlmException(ErrorCode.INVALID_OUTPUT, "Badge requires either 'label' or 'bind'");
                    }
                    if (props.containsKey("map") && !hasBind) {
                        throw new LlmException(ErrorCode.INVALID_OUTPUT, "Badge 'map' requires 'bind'");
                    }
                }
        ));

        register(registry, new A2uiComponentSpec(
                "Spacer",
                "spc",
                "Vertical/horizontal spacing",
                false,
                ChildPolicy.NONE,
                0,
                InputKind.NONE,
                false,
                A2uiComponentSpec.propMap(
                        A2uiPropSpec.enumOf("size", "md", "sm", "md", "lg").withAlias("sz")
                ),
                null
        ));
    }
}
