package com.a2ui.springboot.service;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Declarative specification for a single A2UI component property.
 */
public record A2uiPropSpec(
        String name,
        String alias,
        PropType type,
        boolean required,
        boolean nonBlank,
        boolean allowNewlines,
        Integer maxLength,
        Integer minInt,
        Integer maxInt,
        Integer maxItems,
        List<String> allowedValues,
        Map<String, String> enumAliases,
        Object defaultValue
) {
    public enum PropType {
        STRING,
        IDENTIFIER,
        BOOLEAN,
        INTEGER,
        ENUM,
        OPTIONS,
        STRING_MAP,
        TABLE_COLUMNS,
        TABLE_ROWS,
        LABEL_NUMBER_PAIRS
    }

    public static final Pattern ALIAS_PATTERN = Pattern.compile("^[a-z][a-z0-9]{0,7}$");

    public static final Set<String> RESERVED_NAMES = Set.of(
            "type", "id", "children",
            "v", "r", "t", "c", "version", "root",
            "__proto__", "constructor", "prototype",
            "toString", "valueOf", "hasOwnProperty", "isPrototypeOf",
            "toLocaleString", "propertyIsEnumerable"
    );

    public A2uiPropSpec(
            String name,
            PropType type,
            boolean required,
            boolean nonBlank,
            boolean allowNewlines,
            Integer maxLength,
            Integer minInt,
            Integer maxInt,
            Integer maxItems,
            List<String> allowedValues,
            Object defaultValue
    ) {
        this(
                name, null, type, required, nonBlank, allowNewlines,
                maxLength, minInt, maxInt, maxItems, allowedValues, Map.of(), defaultValue
        );
    }

    public A2uiPropSpec {
        Objects.requireNonNull(name, "prop name must not be null");
        Objects.requireNonNull(type, "prop type must not be null");
        if (!name.matches("^[a-z][A-Za-z0-9]{0,31}$")) {
            throw new IllegalArgumentException("Invalid prop name: " + name);
        }
        if (RESERVED_NAMES.contains(name)) {
            throw new IllegalArgumentException("Reserved prop name: " + name);
        }
        if (alias != null) {
            if (!ALIAS_PATTERN.matcher(alias).matches()) {
                throw new IllegalArgumentException("Invalid prop alias: " + alias);
            }
            if (RESERVED_NAMES.contains(alias)) {
                throw new IllegalArgumentException("Reserved prop alias: " + alias);
            }
            if (alias.equals(name)) {
                throw new IllegalArgumentException("Prop alias must differ from prop name: " + alias);
            }
        }
        allowedValues = allowedValues == null ? List.of() : List.copyOf(allowedValues);
        enumAliases = validateAndCopyEnumAliases(type, allowedValues, enumAliases);
    }

    private static Map<String, String> validateAndCopyEnumAliases(
            PropType type,
            List<String> allowedValues,
            Map<String, String> rawEnumAliases
    ) {
        if (rawEnumAliases == null || rawEnumAliases.isEmpty()) {
            return Map.of();
        }
        if (type != PropType.ENUM) {
            throw new IllegalArgumentException("enumAliases is only supported on ENUM properties");
        }
        Set<String> allowedSet = new HashSet<>(allowedValues);
        Set<String> usedAliases = new HashSet<>();
        Map<String, String> copy = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : rawEnumAliases.entrySet()) {
            String full = entry.getKey();
            String shortVal = entry.getValue();
            if (full == null || !allowedSet.contains(full)) {
                throw new IllegalArgumentException("Enum alias key not in allowedValues: " + full);
            }
            if (shortVal == null || !ALIAS_PATTERN.matcher(shortVal).matches()) {
                throw new IllegalArgumentException("Invalid enum alias: " + shortVal);
            }
            if (!usedAliases.add(shortVal)) {
                throw new IllegalArgumentException("Duplicate enum alias: " + shortVal);
            }
            if (!shortVal.equals(full) && allowedSet.contains(shortVal)) {
                throw new IllegalArgumentException("Enum alias collides with full enum value: " + shortVal);
            }
            copy.put(full, shortVal);
        }
        return Collections.unmodifiableMap(copy);
    }

    public A2uiPropSpec withAlias(String alias) {
        return new A2uiPropSpec(
                name, alias, type, required, nonBlank, allowNewlines,
                maxLength, minInt, maxInt, maxItems, allowedValues, enumAliases, defaultValue
        );
    }

    public A2uiPropSpec withEnumAliases(Map<String, String> enumAliases) {
        return new A2uiPropSpec(
                name, alias, type, required, nonBlank, allowNewlines,
                maxLength, minInt, maxInt, maxItems, allowedValues, enumAliases, defaultValue
        );
    }

    public Map<String, String> reverseEnumAliases() {
        if (enumAliases.isEmpty()) {
            return Map.of();
        }
        Map<String, String> rev = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : enumAliases.entrySet()) {
            rev.put(entry.getValue(), entry.getKey());
        }
        return Collections.unmodifiableMap(rev);
    }

    public static A2uiPropSpec string(
            String name,
            boolean required,
            boolean nonBlank,
            boolean allowNewlines,
            int maxLength
    ) {
        return new A2uiPropSpec(
                name, null, PropType.STRING, required, nonBlank, allowNewlines,
                maxLength, null, null, null, List.of(), Map.of(), null
        );
    }

    public static A2uiPropSpec identifier(String name, boolean required) {
        return new A2uiPropSpec(
                name, null, PropType.IDENTIFIER, required, true, false,
                32, null, null, null, List.of(), Map.of(), null
        );
    }

    public static A2uiPropSpec bool(String name, boolean defaultValue) {
        return new A2uiPropSpec(
                name, null, PropType.BOOLEAN, false, false, false,
                null, null, null, null, List.of(), Map.of(), defaultValue
        );
    }

    public static A2uiPropSpec integer(String name, int min, int max, int defaultValue) {
        return new A2uiPropSpec(
                name, null, PropType.INTEGER, false, false, false,
                null, min, max, null, List.of(), Map.of(), defaultValue
        );
    }

    public static A2uiPropSpec requiredInteger(String name, int min, int max) {
        return new A2uiPropSpec(
                name, null, PropType.INTEGER, true, false, false,
                null, min, max, null, List.of(), Map.of(), null
        );
    }

    public static A2uiPropSpec enumOf(String name, String defaultValue, String... values) {
        return new A2uiPropSpec(
                name, null, PropType.ENUM, false, true, false,
                null, null, null, null, List.of(values), Map.of(), defaultValue
        );
    }

    public static A2uiPropSpec options(String name, boolean required, int maxItems, int maxItemLength) {
        return new A2uiPropSpec(
                name, null, PropType.OPTIONS, required, true, false,
                maxItemLength, null, null, maxItems, List.of(), Map.of(), null
        );
    }

    public static A2uiPropSpec stringMap(String name, int maxItems, int maxValueLength) {
        return new A2uiPropSpec(
                name, null, PropType.STRING_MAP, false, true, false,
                maxValueLength, null, null, maxItems, List.of(), Map.of(), null
        );
    }

    public static A2uiPropSpec tableColumns(String name, int maxCols, int maxColNameLength) {
        return new A2uiPropSpec(
                name, null, PropType.TABLE_COLUMNS, true, true, false,
                maxColNameLength, null, null, maxCols, List.of(), Map.of(), null
        );
    }

    public static A2uiPropSpec tableRows(String name, int maxRows, int maxCellLength) {
        return new A2uiPropSpec(
                name, null, PropType.TABLE_ROWS, true, false, true,
                maxCellLength, null, null, maxRows, List.of(), Map.of(), null
        );
    }

    public static A2uiPropSpec labelNumberPairs(String name, int maxItems, int maxLabelLength, int maxValue) {
        return new A2uiPropSpec(
                name, null, PropType.LABEL_NUMBER_PAIRS, true, true, false,
                maxLabelLength, 0, maxValue, maxItems, List.of(), Map.of(), null
        );
    }
}
