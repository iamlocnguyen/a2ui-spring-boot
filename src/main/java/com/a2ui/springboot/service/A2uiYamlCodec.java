package com.a2ui.springboot.service;

import com.a2ui.springboot.service.UiPatcher.UiPatchOp;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * {@code chat_ui}, {@code chat_state}, and {@link UiValidator}.
 *
 * <p>Uses SnakeYAML's {@link SafeConstructor} with a strict YAML 1.2-style {@link Resolver} so
 * strings like {@code yes}, {@code no}, {@code 0912345678}, and {@code 2026-12-10} remain literal
 * strings instead of being coerced into booleans, numbers, or {@code java.util.Date}.
 */
@Component
@RequiredArgsConstructor
public class A2uiYamlCodec {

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

    /**
     * Split result separating clean user-facing prose from an optional {@code a2ui-yaml} block.
     *
     * @param prose user-facing message text with the YAML fence removed
     * @param yamlContent raw YAML body inside the fence, or {@code null} if no fence was present
     */
    public record SplitReply(String prose, String yamlContent) {
    }

    /**
     * Decoded {@code /edit-ui} YAML block in canonical full-replace JSON format ready for
     * {@link UiValidator}.
     *
     * @param ui canonical full UI JSON ({@code v}, {@code root}, {@code nodes})
     * @param statePresent {@code true} if the YAML block explicitly included the {@code s} key
     * @param state full replacement state object when {@code statePresent} is {@code true}, else {@code null}
     */
    public record DecodedUiBlock(
            ObjectNode ui,
            boolean statePresent,
            ObjectNode state) {
    }

    /**
     * Decoded incremental UI patch block ({@code ops} + optional {@code sp} state merge patch).
     *
     * @param ops ordered UI patch operations ready for {@link UiPatcher}
     * @param statePatchPresent {@code true} if {@code sp} (or {@code s}) was included
     * @param statePatch RFC 7386 JSON Merge Patch object when {@code statePatchPresent} is {@code true}
     */
    public record DecodedUiPatchBlock(
            List<UiPatchOp> ops,
            boolean statePatchPresent,
            ObjectNode statePatch) {
    }

    /**
     * Decoded YAML payload from an {@code AUTO} or {@code /edit-ui} turn, representing either a full
     * UI replacement ({@code uiBlock != null}), an incremental UI patch ({@code uiPatchBlock != null}),
     * or a state-only merge patch ({@code statePatch != null}).
     *
     * @param uiBlock decoded full UI block when the YAML root declares {@code u}, else {@code null}
     * @param uiPatchBlock decoded UI patch block when the YAML root declares {@code ops}, else {@code null}
     * @param statePatch decoded state merge patch when the YAML is state-only, else {@code null}
     */
    public record DecodedAutoBlock(
            DecodedUiBlock uiBlock,
            DecodedUiPatchBlock uiPatchBlock,
            ObjectNode statePatch) {

        /** Returns {@code true} if the payload defines a full UI layout ({@code u:}). */
        public boolean isUi() {
            return uiBlock != null;
        }

        /** Returns {@code true} if the payload defines incremental UI operations ({@code ops:}). */
        public boolean isUiPatch() {
            return uiPatchBlock != null;
        }
    }

    /**
     * Decoded payload returned by Gemini when saving a reusable UI template.
     *
     * @param prompts list of natural prompt variations for matching
     * @param ui optional normalized canonical UI JSON ({@code v}, {@code root}, {@code nodes})
     */
    public record DecodedSaveUiBlock(
            List<String> prompts,
            ObjectNode ui) {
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
        StringBuilder proseOut = new StringBuilder();
        FenceSplitter splitter = new FenceSplitter(proseOut::append);
        splitter.accept(text);
        splitter.finish();
        return finalizeSplit(proseOut.toString(), splitter, truncated, defaultProse);
    }

    /**
     * Finalizes prose and YAML extraction from a completed {@link FenceSplitter} instance so
     * streaming and batch turns enforce identical fence validation rules.
     *
     * @param streamedProse accumulated prose emitted outside the fence
     * @param splitter completed {@link FenceSplitter} holding fence state and captured YAML
     * @param truncated whether Gemini stopped due to {@code MAX_TOKENS}
     * @param defaultProse fallback prose if the model returned only a YAML block
     * @return split prose and optional YAML body
     * @throws CodecException if the YAML block is truncated, unclosed, empty, or duplicated
     */
    public SplitReply finalizeSplit(
            String streamedProse,
            FenceSplitter splitter,
            boolean truncated,
            String defaultProse) {
        if (truncated && splitter.opened()) {
            throw new CodecException("Phản hồi bị cắt cụt giữa khối a2ui-yaml, hãy viết ngắn gọn hơn");
        }
        if (splitter.duplicated()) {
            throw new CodecException("Chỉ được phép trả về đúng 1 khối a2ui-yaml");
        }
        if (splitter.opened() && !splitter.closed()) {
            throw new CodecException("Khối a2ui-yaml chưa được đóng bằng ```");
        }
        String cleanProse = streamedProse == null ? "" : streamedProse.strip();
        if (!splitter.valid()) {
            return new SplitReply(cleanProse, null);
        }
        String yamlBody = splitter.block().strip();
        if (yamlBody.isEmpty()) {
            throw new CodecException("Khối a2ui-yaml không được rỗng");
        }
        String finalProse = cleanProse.isEmpty() ? defaultProse : cleanProse;
        return new SplitReply(finalProse, yamlBody);
    }

    /**
     * Decodes a compact full-replace {@code /edit-ui} YAML block ({@code u} + optional {@code s})
     * into canonical JSON structures compatible with {@link UiValidator}.
     *
     * @param yamlText raw YAML content from inside {@code ```a2ui-yaml}
     * @return decoded canonical UI and optional full state payload
     * @throws CodecException if YAML syntax or abbreviated schema rules are violated
     */
    public DecodedUiBlock decodeUiBlock(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        return decodeUiFromRoot(rootNode);
    }

    /**
     * Decodes a compact {@code /edit-ui} YAML block supporting either a full UI replacement
     * ({@code u:} + optional {@code s:}) or an incremental UI patch ({@code ops:} + optional {@code sp:}).
     *
     * @param yamlText raw YAML content from inside {@code ```a2ui-yaml}
     * @return decoded full UI block or incremental UI patch block
     * @throws CodecException if YAML syntax, allowed keys, or patch structure rules are violated
     */
    public DecodedAutoBlock decodeEditUiBlock(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        ObjectNode root = requireObject(rootNode, "root", Set.of());
        if (root.has("u")) {
            return new DecodedAutoBlock(decodeUiFromRoot(root), null, null);
        }
        if (root.has("ops")) {
            return new DecodedAutoBlock(null, decodeUiPatchFromRoot(root), null);
        }
        throw new CodecException("Khối /edit-ui phải chứa trường u (tạo/thay toàn bộ) hoặc ops (sửa từng phần)");
    }

    /**
     * Decodes a compact {@code AUTO} YAML block in a single parse pass, dispatching between a full
     * UI block ({@code u:}), an incremental UI patch ({@code ops:}), or a state merge patch
     * ({@code sp:} or direct root state keys).
     *
     * @param yamlText raw YAML content from inside {@code ```a2ui-yaml}
     * @return decoded UI, UI patch, or state patch payload
     * @throws CodecException if YAML syntax or schema rules are violated
     */
    public DecodedAutoBlock decodeAutoBlock(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        ObjectNode root = requireObject(rootNode, "root", Set.of());
        if (root.has("u")) {
            return new DecodedAutoBlock(decodeUiFromRoot(root), null, null);
        }
        if (root.has("ops")) {
            return new DecodedAutoBlock(null, decodeUiPatchFromRoot(root), null);
        }
        if (root.size() == 1 && root.has("sp")) {
            if (root.get("sp").isNull()) {
                throw new CodecException("Trường sp không được là null");
            }
            return new DecodedAutoBlock(null, null, requireObject(root.get("sp"), "sp", Set.of()));
        }
        return new DecodedAutoBlock(null, null, root);
    }

    /**
     * Decodes a compact save-UI YAML block containing {@code prompts} (list of trigger phrases)
     * and optional {@code u} (normalized layout tree).
     *
     * @param yamlText raw YAML content from inside {@code ```a2ui-yaml}
     * @return {@link DecodedSaveUiBlock}
     * @throws CodecException if YAML syntax or schema rules are violated
     */
    public DecodedSaveUiBlock decodeSaveUiBlock(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        ObjectNode root = requireObject(rootNode, "root", Set.of("prompts", "u"));

        JsonNode promptsNode = root.get("prompts");
        if (promptsNode == null || !promptsNode.isArray() || promptsNode.isEmpty()) {
            throw new CodecException("Trường prompts phải là danh sách chuỗi không rỗng");
        }
        java.util.List<String> prompts = new java.util.ArrayList<>(promptsNode.size());
        for (JsonNode entry : promptsNode) {
            if (entry != null && entry.isString() && !entry.asString().isBlank()) {
                prompts.add(entry.asString().trim());
            }
        }
        if (prompts.isEmpty()) {
            throw new CodecException("Danh sách prompts không được rỗng");
        }

        ObjectNode canonicalUi = null;
        if (root.has("u") && !root.get("u").isNull()) {
            try {
                canonicalUi = decodeCanonicalUi(root.get("u"));
            } catch (CodecException ex) {
                // Keep valid prompts and let SavedUiService fall back to the original validated UI.
                canonicalUi = null;
            }
        }
        return new DecodedSaveUiBlock(List.copyOf(prompts), canonicalUi);
    }

    /**
     * Checks whether a decoded UI block produces the exact same canonical UI and state as the
     * current persisted snapshot so redundant no-op updates can be skipped.
     *
     * @param block candidate decoded UI block
     * @param existingUi current persisted canonical UI JSON (nullable)
     * @param existingState current persisted state JSON (nullable)
     * @return {@code true} if applying {@code block} would change nothing
     */
    public boolean isEquivalentUi(DecodedUiBlock block, JsonNode existingUi, JsonNode existingState) {
        if (block == null || existingUi == null || !Objects.equals(block.ui(), existingUi)) {
            return false;
        }
        if (!block.statePresent()) {
            return true;
        }
        return Objects.equals(block.state(), existingState);
    }

    private DecodedUiBlock decodeUiFromRoot(JsonNode rootNode) {
        ObjectNode root = requireObject(rootNode, "root", Set.of("u", "s"));

        boolean statePresent = root.has("s");
        ObjectNode state = null;
        if (statePresent) {
            if (root.get("s").isNull()) {
                throw new CodecException("Trường s không được là null");
            }
            state = requireObject(root.get("s"), "s", Set.of());
        }

        ObjectNode canonicalUi = decodeCanonicalUi(root.get("u"));
        return new DecodedUiBlock(canonicalUi, statePresent, state);
    }

    private DecodedUiPatchBlock decodeUiPatchFromRoot(ObjectNode root) {
        requireObject(root, "root", Set.of("ops", "sp", "s"));
        if (root.has("sp") && root.has("s")) {
            throw new CodecException("Chỉ dùng sp (hoặc s), không dùng cả hai cùng lúc");
        }

        JsonNode rawOps = root.get("ops");
        if (!(rawOps instanceof ArrayNode opsArray) || opsArray.isEmpty()) {
            throw new CodecException("Trường ops phải là danh sách thao tác không rỗng");
        }

        java.util.List<UiPatchOp> ops = new java.util.ArrayList<>(opsArray.size());
        for (int i = 0; i < opsArray.size(); i++) {
            ops.add(decodeSinglePatchOp(opsArray.get(i), "ops[" + i + "]"));
        }

        boolean statePatchPresent = root.has("sp") || root.has("s");
        ObjectNode statePatch = null;
        if (statePatchPresent) {
            String key = root.has("sp") ? "sp" : "s";
            if (root.get(key).isNull()) {
                throw new CodecException("Trường " + key + " không được là null");
            }
            statePatch = requireObject(root.get(key), key, Set.of());
        }

        return new DecodedUiPatchBlock(List.copyOf(ops), statePatchPresent, statePatch);
    }

    private UiPatchOp decodeSinglePatchOp(JsonNode rawOp, String path) {
        ObjectNode obj = requireObject(rawOp, path, Set.of());
        String kind = requireString(obj, "op", path);
        return switch (kind) {
            case "add" -> {
                requireObject(obj, path, Set.of("op", "par", "idx", "id", "node", "r", "n"));
                String parentId = requireString(obj, "par", path);
                Integer index = optionalNonNegativeInt(obj, "idx", path);
                if (obj.has("id")) {
                    if (obj.has("r") || obj.has("n")) {
                        throw new CodecException(path + " cho op=add chỉ dùng (id + node) hoặc (r + n)");
                    }
                    String singleId = requireString(obj, "id", path);
                    if (!obj.has("node") || obj.get("node").isNull()) {
                        throw new CodecException(path + " cho op=add cần trường node");
                    }
                    ObjectNode canonicalSingle = decodeNode(obj.get("node"), path + ".node");
                    yield new UiPatchOp(
                            "add", parentId, index, null, singleId, Map.of(singleId, canonicalSingle),
                            null, false, null, false, null);
                }
                if (obj.has("r")) {
                    String subtreeRoot = requireString(obj, "r", path);
                    ObjectNode rawNodes = requireObject(obj.get("n"), path + ".n", Set.of());
                    Map<String, ObjectNode> decodedNodes = new LinkedHashMap<>();
                    for (Map.Entry<String, JsonNode> entry : rawNodes.properties()) {
                        decodedNodes.put(
                                entry.getKey(),
                                decodeNode(entry.getValue(), path + ".n." + entry.getKey()));
                    }
                    yield new UiPatchOp(
                            "add", parentId, index, null, subtreeRoot, Map.copyOf(decodedNodes),
                            null, false, null, false, null);
                }
                throw new CodecException(path + " cho op=add cần (id + node) hoặc (r + n)");
            }
            case "upd" -> {
                requireObject(obj, path, Set.of("op", "id", "p", "b", "a"));
                String targetId = requireString(obj, "id", path);
                ObjectNode props = null;
                if (obj.has("p")) {
                    if (obj.get("p").isNull()) {
                        throw new CodecException(path + ".p không được là null");
                    }
                    props = requireObject(obj.get("p"), path + ".p", Set.of());
                }
                boolean bindPresent = obj.has("b");
                String bind = null;
                if (bindPresent && !obj.get("b").isNull()) {
                    bind = requireString(obj, "b", path);
                }
                boolean actionPresent = obj.has("a");
                ObjectNode action = null;
                if (actionPresent && !obj.get("a").isNull()) {
                    action = requireObject(obj.get("a"), path + ".a", Set.of());
                }
                if (props == null && !bindPresent && !actionPresent) {
                    throw new CodecException(path + " cho op=upd cần ít nhất p, b hoặc a");
                }
                yield new UiPatchOp(
                        "upd", null, null, targetId, null, null,
                        props, bindPresent, bind, actionPresent, action);
            }
            case "del" -> {
                requireObject(obj, path, Set.of("op", "id"));
                String targetId = requireString(obj, "id", path);
                yield new UiPatchOp(
                        "del", null, null, targetId, null, null,
                        null, false, null, false, null);
            }
            case "mov" -> {
                requireObject(obj, path, Set.of("op", "id", "par", "idx"));
                String targetId = requireString(obj, "id", path);
                String parentId = requireString(obj, "par", path);
                Integer index = optionalNonNegativeInt(obj, "idx", path);
                yield new UiPatchOp(
                        "mov", parentId, index, targetId, null, null,
                        null, false, null, false, null);
            }
            default -> throw new CodecException(path + ".op chỉ hỗ trợ: add, upd, del, mov");
        };
    }

    private ObjectNode decodeCanonicalUi(JsonNode uNode) {
        ObjectNode u = requireObject(uNode, "u", Set.of("r", "n"));
        String rootId = requireString(u, "r", "u");
        ObjectNode rawNodes = requireObject(u.get("n"), "u.n", Set.of());

        ObjectNode canonicalUi = NODE_FACTORY.objectNode();
        canonicalUi.put("v", UiValidator.SUPPORTED_UI_VERSION);
        canonicalUi.put("root", rootId);
        ObjectNode canonicalNodes = canonicalUi.putObject("nodes");

        for (Map.Entry<String, JsonNode> entry : rawNodes.properties()) {
            canonicalNodes.set(entry.getKey(), decodeNode(entry.getValue(), "u.n." + entry.getKey()));
        }
        return canonicalUi;
    }

    /**
     * Decodes a compact {@code /edit-state} YAML block into an RFC 7386 JSON Merge Patch object.
     * Supports an explicit {@code sp:} wrapper or direct top-level state keys.
     *
     * @param yamlText raw YAML content representing the state merge patch
     * @return JSON Merge Patch object ready for {@link UiValidator#validateStateObject(JsonNode)}
     * @throws CodecException if YAML syntax is invalid or the root is not a YAML mapping
     */
    public ObjectNode decodeStatePatch(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        ObjectNode root = requireObject(rootNode, "state", Set.of());
        if (root.size() == 1 && root.has("sp")) {
            if (root.get("sp").isNull()) {
                throw new CodecException("Trường sp không được là null");
            }
            return requireObject(root.get("sp"), "sp", Set.of());
        }
        return root;
    }

    /**
     * Decodes a compact {@code /edit-state} YAML block into a complete replacement JSON state object.
     * Accepts an empty mapping ({@code {}}) when the user explicitly clears all state fields.
     *
     * @param yamlText raw YAML content representing the full replacement state object
     * @return canonical JSON object ready for {@link UiValidator#validateStateObject(JsonNode)}
     * @throws CodecException if YAML syntax is invalid or the root is not a YAML mapping
     */
    public ObjectNode decodeFullState(String yamlText) {
        JsonNode rootNode = parseStrictYaml(yamlText);
        return requireObject(rootNode, "state", Set.of());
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

    private static Integer optionalNonNegativeInt(ObjectNode obj, String key, String path) {
        if (!obj.has(key) || obj.get(key).isNull()) {
            return null;
        }
        JsonNode val = obj.get(key);
        if (!val.isIntegralNumber()) {
            throw new CodecException(path + "." + key + " phải là số nguyên không âm");
        }
        int num = val.asInt();
        if (num < 0) {
            throw new CodecException(path + "." + key + " không được âm");
        }
        return num;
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
