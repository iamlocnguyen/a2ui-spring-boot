package com.a2ui.springboot.service;

import com.a2ui.springboot.dto.PatchUiRequest.UiPatchOp;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.representer.Representer;
import org.yaml.snakeyaml.resolver.Resolver;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Bidirectional codec translating between compact Block-style YAML (used exclusively with Gemini
 * to save tokens and eliminate {@code {}} / {@code []} syntax errors) and canonical JSON used by
 * {@code chat_ui}, {@code chat_state}, {@link UiValidator}, and {@link UiPatcher}.
 *
 * <p>Uses SnakeYAML's {@link SafeConstructor} with a strict YAML 1.2-style {@link Resolver} so
 * strings like {@code yes}, {@code no}, {@code 0912345678}, and {@code 2026-12-10} remain literal
 * strings instead of being coerced into booleans, numbers, or {@code java.util.Date}.
 */
@Component
@RequiredArgsConstructor
public class A2uiYamlCodec {

    private static final Pattern A2UI_FENCE =
            Pattern.compile("(?ms)^```a2ui-yaml[ \\t]*\\R(.*?)^```[ \\t]*$");
    private static final long MAX_SAFE_JS_INT = 9_007_199_254_740_991L;
    private static final JsonNodeFactory NODE_FACTORY = JsonNodeFactory.instance;

    private static final Map<String, String> SHORT_TO_TYPE = Map.of(
            "col", "column",
            "row", "row",
            "card", "card",
            "txt", "text",
            "ip", "textInput",
            "btn", "button",
            "sw", "switch",
            "sel", "select",
            "lst", "list",
            "img", "image");

    private static final Map<String, String> TYPE_TO_SHORT = Map.of(
            "column", "col",
            "row", "row",
            "card", "card",
            "text", "txt",
            "textInput", "ip",
            "button", "btn",
            "switch", "sw",
            "select", "sel",
            "list", "lst",
            "image", "img");

    private final JsonMapper jsonMapper;

    /** Mode of a decoded {@code /edit-ui} YAML block. */
    public enum UiMode {
        CREATE,
        PATCH
    }

    /**
     * Split result separating clean user-facing prose from an optional {@code a2ui-yaml} block.
     *
     * @param prose user-facing message text with the YAML fence removed
     * @param yamlContent raw YAML body inside the fence, or {@code null} if no fence was present
     */
    public record SplitReply(String prose, String yamlContent) {
    }

    /**
     * Decoded {@code /edit-ui} YAML block in canonical JSON format ready for
     * {@link UiValidator} and {@link UiPatcher}.
     *
     * @param mode {@link UiMode#CREATE} or {@link UiMode#PATCH}
     * @param ui canonical UI JSON ({@code v}, {@code root}, {@code nodes}) when {@code CREATE}, else {@code null}
     * @param ops canonical patch operations when {@code PATCH}, else empty list
     * @param statePart optional initial state ({@code CREATE}) or state merge patch ({@code PATCH})
     */
    public record DecodedUiBlock(
            UiMode mode,
            ObjectNode ui,
            List<UiPatchOp> ops,
            ObjectNode statePart) {
    }

    /** Checked-style runtime exception raised when LLM YAML output violates the A2UI YAML contract. */
    public static final class CodecException extends RuntimeException {

        /**
         * Creates a codec exception with an actionable repair message for LLM retry.
         *
         * @param message concise description of the syntax or schema violation
         */
        public CodecException(String message) {
            super(message);
        }
    }

    /**
     * Splits a raw LLM response into clean prose and the raw body of a single
     * {@code ```a2ui-yaml ... ```} fenced block.
     *
     * @param rawReply raw text returned by Gemini
     * @param truncated whether Gemini hit {@code MAX_TOKENS}
     * @param defaultProse fallback prose if the model returned only a YAML block
     * @return split prose and optional YAML body
     * @throws CodecException if the YAML block is truncated, unclosed, or duplicated
     */
    public SplitReply splitReply(String rawReply, boolean truncated, String defaultProse) {
        String text = rawReply == null ? "" : rawReply;
        boolean hasOpenFence = text.contains("```a2ui-yaml");
        if (truncated && hasOpenFence) {
            throw new CodecException("Phản hồi bị cắt cụt giữa khối a2ui-yaml, hãy viết ngắn gọn hơn");
        }
        Matcher matcher = A2UI_FENCE.matcher(text);
        if (!matcher.find()) {
            if (hasOpenFence) {
                throw new CodecException("Khối a2ui-yaml chưa được đóng bằng ```");
            }
            return new SplitReply(text.strip(), null);
        }
        String yamlBody = matcher.group(1).strip();
        String prose = (text.substring(0, matcher.start()) + text.substring(matcher.end())).strip();
        if (prose.contains("```a2ui-yaml")) {
            throw new CodecException("Chỉ được phép trả về đúng 1 khối a2ui-yaml");
        }
        if (yamlBody.isEmpty()) {
            throw new CodecException("Khối a2ui-yaml không được rỗng");
        }
        String finalProse = prose.isEmpty() ? defaultProse : prose;
        return new SplitReply(finalProse, yamlBody);
    }

    /**
     * Decodes a compact {@code /edit-ui} YAML block ({@code m: c} or {@code m: p}) into canonical
     * JSON structures compatible with {@link UiValidator} and {@link UiPatcher}.
     *
     * @param yamlText raw YAML content from inside {@code ```a2ui-yaml}
     * @return decoded canonical UI creation or patch payload
     * @throws CodecException if YAML syntax or abbreviated schema rules are violated
     */
    public DecodedUiBlock decodeUiBlock(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        ObjectNode root = requireObject(rootNode, "root", Set.of("m", "u", "s", "o"));

        ObjectNode statePart = null;
        if (root.has("s") && !root.get("s").isNull()) {
            statePart = requireObject(root.get("s"), "s", Set.of());
        }

        String mode = requireString(root, "m", "root");
        return switch (mode) {
            case "c" -> {
                if (root.has("o")) {
                    throw new CodecException("Khi m: c không được chứa trường o");
                }
                ObjectNode u = requireObject(root.get("u"), "u", Set.of("r", "n"));
                String rootId = requireString(u, "r", "u");
                ObjectNode rawNodes = requireObject(u.get("n"), "u.n", Set.of());

                ObjectNode canonicalUi = NODE_FACTORY.objectNode();
                canonicalUi.put("v", UiValidator.SUPPORTED_UI_VERSION);
                canonicalUi.put("root", rootId);
                ObjectNode canonicalNodes = canonicalUi.putObject("nodes");

                for (Map.Entry<String, JsonNode> entry : rawNodes.properties()) {
                    canonicalNodes.set(entry.getKey(), decodeNode(entry.getValue(), "u.n." + entry.getKey()));
                }
                yield new DecodedUiBlock(UiMode.CREATE, canonicalUi, List.of(), statePart);
            }
            case "p" -> {
                if (root.has("u")) {
                    throw new CodecException("Khi m: p không được chứa trường u");
                }
                JsonNode rawOps = root.get("o");
                if (rawOps == null || !rawOps.isArray() || rawOps.isEmpty()) {
                    throw new CodecException("Khi m: p phải có danh sách thao tác o không rỗng");
                }
                List<UiPatchOp> ops = new ArrayList<>(rawOps.size());
                int idx = 0;
                for (JsonNode rawOp : rawOps) {
                    ops.add(decodeOp(rawOp, "o[" + idx++ + "]"));
                }
                yield new DecodedUiBlock(UiMode.PATCH, null, ops, statePart);
            }
            default -> throw new CodecException("Trường m chỉ nhận c (create) hoặc p (patch)");
        };
    }

    /**
     * Decodes a compact {@code /edit-state} YAML block into an RFC 7386 JSON Merge Patch object.
     *
     * @param yamlText raw YAML content representing state keys to merge or delete ({@code null})
     * @return JSON object ready for {@link UiPatcher#applyStateMergePatch(JsonNode, JsonNode)}
     * @throws CodecException if YAML syntax is invalid or the root is not a YAML mapping
     */
    public ObjectNode decodeStatePatch(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        ObjectNode obj = requireObject(rootNode, "state", Set.of());
        if (obj.isEmpty()) {
            throw new CodecException("Khối YAML trạng thái không được rỗng");
        }
        return obj;
    }

    /**
     * Compresses canonical {@code chat_ui} and {@code chat_state} JSON into pure Block-style YAML
     * (no {@code {}} or {@code []}) using abbreviated keys for injection into Gemini prompts.
     *
     * @param canonicalUi canonical UI JSON ({@code root}, {@code nodes})
     * @param canonicalState canonical state JSON object
     * @return Block-style YAML snapshot string
     */
    public String encodeSnapshot(JsonNode canonicalUi, JsonNode canonicalState) {
        Map<String, Object> rootMap = new LinkedHashMap<>();
        if (canonicalUi != null && canonicalUi.isObject()) {
            Map<String, Object> uMap = new LinkedHashMap<>();
            uMap.put("r", canonicalUi.get("root").asString());
            Map<String, Object> nMap = new LinkedHashMap<>();
            JsonNode nodes = canonicalUi.get("nodes");
            if (nodes != null && nodes.isObject()) {
                for (Map.Entry<String, JsonNode> entry : nodes.properties()) {
                    nMap.put(entry.getKey(), encodeNodeToMap(entry.getValue()));
                }
            }
            uMap.put("n", nMap);
            rootMap.put("u", uMap);
        }
        if (canonicalState != null && canonicalState.isObject()) {
            rootMap.put("s", jsonMapper.convertValue(canonicalState, Object.class));
        }
        return newYaml().dump(rootMap).stripTrailing();
    }

    private ObjectNode decodeNode(JsonNode rawNode, String path) {
        ObjectNode compact = requireObject(rawNode, path, Set.of("t", "c", "p", "b", "a"));
        String shortType = requireString(compact, "t", path);
        String canonicalType = SHORT_TO_TYPE.get(shortType);
        if (canonicalType == null) {
            throw new CodecException(path + ".t không hợp lệ, chỉ dùng: " + SHORT_TO_TYPE.keySet());
        }

        ObjectNode out = NODE_FACTORY.objectNode();
        out.put("type", canonicalType);
        copyIfPresent(compact, "c", out, "children");
        copyIfPresent(compact, "p", out, "props");
        copyIfPresent(compact, "b", out, "bind");
        copyIfPresent(compact, "a", out, "action");
        return out;
    }

    private UiPatchOp decodeOp(JsonNode rawOp, String path) {
        ObjectNode compact = requireObject(rawOp, path, Set.of("op", "id", "pid", "i", "p", "nd"));
        String opCode = requireString(compact, "op", path);

        return switch (opCode) {
            case "u" -> {
                String targetId = requireString(compact, "id", path);
                ObjectNode props = requireObject(compact.get("p"), path + ".p", Set.of());
                yield new UiPatchOp("update", targetId, null, null, props, null);
            }
            case "a" -> {
                String parentId = requireString(compact, "pid", path);
                Integer index = optionalInt(compact, "i", path);
                ObjectNode rawNewNode = requireObject(
                        compact.get("nd"), path + ".nd", Set.of("id", "t", "c", "p", "b", "a"));
                String newId = requireString(rawNewNode, "id", path + ".nd");
                ObjectNode withoutId = rawNewNode.deepCopy();
                withoutId.remove("id");
                ObjectNode canonicalNode = decodeNode(withoutId, path + ".nd");
                canonicalNode.put("id", newId);
                yield new UiPatchOp("add", null, parentId, index, null, canonicalNode);
            }
            case "d" -> {
                String targetId = requireString(compact, "id", path);
                yield new UiPatchOp("remove", targetId, null, null, null, null);
            }
            case "mv" -> {
                String targetId = requireString(compact, "id", path);
                String parentId = requireString(compact, "pid", path);
                Integer index = optionalInt(compact, "i", path);
                yield new UiPatchOp("move", targetId, parentId, index, null, null);
            }
            default -> throw new CodecException(path + ".op chỉ nhận a, u, d hoặc mv");
        };
    }

    private Map<String, Object> encodeNodeToMap(JsonNode fullNode) {
        Map<String, Object> compact = new LinkedHashMap<>();
        String fullType = fullNode.get("type").asString();
        compact.put("t", TYPE_TO_SHORT.getOrDefault(fullType, fullType));
        if (fullNode.has("children") && !fullNode.get("children").isNull()) {
            compact.put("c", jsonMapper.convertValue(fullNode.get("children"), Object.class));
        }
        if (fullNode.has("bind") && !fullNode.get("bind").isNull()) {
            compact.put("b", fullNode.get("bind").asString());
        }
        if (fullNode.has("props") && !fullNode.get("props").isNull()) {
            compact.put("p", jsonMapper.convertValue(fullNode.get("props"), Object.class));
        }
        if (fullNode.has("action") && !fullNode.get("action").isNull()) {
            compact.put("a", jsonMapper.convertValue(fullNode.get("action"), Object.class));
        }
        return compact;
    }

    private JsonNode parseStrictYaml(String yamlText) {
        try {
            Object loaded = newYaml().load(yamlText);
            return toStrictJson(loaded);
        } catch (CodecException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new CodecException("YAML sai cú pháp: " + ex.getMessage());
        }
    }

    private JsonNode toStrictJson(Object value) {
        return switch (value) {
            case null -> NODE_FACTORY.nullNode();
            case String s -> NODE_FACTORY.stringNode(requireNoNul(s));
            case Boolean b -> NODE_FACTORY.booleanNode(b);
            case Integer i -> NODE_FACTORY.numberNode(i.intValue());
            case Long l when l >= -MAX_SAFE_JS_INT && l <= MAX_SAFE_JS_INT ->
                    NODE_FACTORY.numberNode(l.longValue());
            case Double d when Double.isFinite(d) -> NODE_FACTORY.numberNode(d.doubleValue());
            case BigInteger b -> throw new CodecException("Số quá lớn, hãy bọc trong dấu nháy kép");
            case List<?> list -> {
                ArrayNode array = NODE_FACTORY.arrayNode();
                for (Object item : list) {
                    array.add(toStrictJson(item));
                }
                yield array;
            }
            case Map<?, ?> map -> {
                ObjectNode obj = NODE_FACTORY.objectNode();
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!(entry.getKey() instanceof String key)) {
                        throw new CodecException("Key YAML phải là chuỗi hợp lệ");
                    }
                    obj.set(requireNoNul(key), toStrictJson(entry.getValue()));
                }
                yield obj;
            }
            default -> throw new CodecException("Kiểu giá trị YAML không được hỗ trợ: "
                    + value.getClass().getSimpleName());
        };
    }

    private static Yaml newYaml() {
        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setAllowDuplicateKeys(false);
        loaderOptions.setAllowRecursiveKeys(false);
        loaderOptions.setMaxAliasesForCollections(0);

        DumperOptions dumperOptions = new DumperOptions();
        dumperOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumperOptions.setAllowUnicode(true);
        dumperOptions.setSplitLines(false);
        dumperOptions.setIndent(2);

        return new Yaml(
                new SafeConstructor(loaderOptions),
                new Representer(dumperOptions),
                dumperOptions,
                loaderOptions,
                new StrictResolver());
    }

    private static ObjectNode requireObject(JsonNode node, String path, Set<String> allowedKeys) {
        if (!(node instanceof ObjectNode obj)) {
            throw new CodecException(path + " phải là YAML mapping (object)");
        }
        if (!allowedKeys.isEmpty()) {
            for (String key : obj.propertyNames()) {
                if (!allowedKeys.contains(key)) {
                    throw new CodecException(path + " chứa key lạ '" + key + "', chỉ dùng " + allowedKeys);
                }
            }
        }
        return obj;
    }

    private static String requireString(ObjectNode obj, String key, String path) {
        JsonNode val = obj.get(key);
        if (val == null || !val.isString() || val.asString().isBlank()) {
            throw new CodecException(path + "." + key + " phải là chuỗi không rỗng");
        }
        return val.asString();
    }

    private static Integer optionalInt(ObjectNode obj, String key, String path) {
        JsonNode val = obj.get(key);
        if (val == null || val.isNull()) {
            return null;
        }
        if (!val.isInt()) {
            throw new CodecException(path + "." + key + " phải là số nguyên");
        }
        return val.asInt();
    }

    private static void copyIfPresent(ObjectNode from, String shortKey, ObjectNode to, String fullKey) {
        if (from.has(shortKey)) {
            to.set(fullKey, from.get(shortKey));
        }
    }

    private static String requireNoNul(String text) {
        if (text.indexOf('\u0000') >= 0) {
            throw new CodecException("YAML chứa ký tự NUL không hợp lệ");
        }
        return text;
    }

    /**
     * Strict YAML 1.2-like resolver that disables YAML 1.1 quirks:
     * only {@code true}/{@code false} become booleans (not {@code yes}/{@code no}/{@code on}/{@code off}),
     * numbers with leading zeros (e.g. phone numbers {@code 0912345678}) stay strings,
     * and ISO dates are never auto-converted into {@code java.util.Date}.
     */
    private static final class StrictResolver extends Resolver {
        @Override
        protected void addImplicitResolvers() {
            addImplicitResolver(Tag.BOOL, Pattern.compile("^(?:true|false)$"), "tf");
            addImplicitResolver(Tag.INT, Pattern.compile("^-?(?:0|[1-9][0-9]*)$"), "-0123456789");
            addImplicitResolver(
                    Tag.FLOAT,
                    Pattern.compile("^-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)(?:[eE][-+]?[0-9]+)?$"),
                    "-0123456789");
            addImplicitResolver(Tag.NULL, Pattern.compile("^(?:~|null|Null|NULL|)$"), "~nN\0");
        }
    }
}
