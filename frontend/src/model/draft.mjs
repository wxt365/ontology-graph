import { locationOf } from "./source-location.mjs";
import {
  assertLogicalProjection,
  assertLogical,
  logicalDraft,
} from "./logical.mjs";
// JSON 编辑先校验可呈现结构，避免错误输入在服务端返回校验结果之前破坏编辑器。
/** @param {unknown} value @returns {import('./types').Draft} */
export function assertDraft(value) {
  /** @param {unknown} v @returns {v is Record<string, unknown>} */
  const object = (v) =>
    v !== null &&
    typeof v === "object" &&
    !Array.isArray(v) &&
    Object.getPrototypeOf(v) === Object.prototype;
  /** @param {unknown} valid @param {string} message @returns {asserts valid} */
  function require(valid, message) {
    if (!valid) throw new Error(message);
  }
  require(object(value) &&
    value.baseVersion != null &&
    /^\d+$/.test(String(value.baseVersion)), "baseVersion 必须为非负整数");
  let draft = value;
  if (draft.logical) {
    if (draft.schema == null && draft.editor == null)
      draft = logicalDraft(
        /** @type {import("./types").Version} */ (draft.baseVersion),
        assertLogical(draft.logical),
      );
    assertLogicalProjection(/** @type {import("./types").Draft} */ (draft));
  }
  require(object(draft.schema) &&
    object(draft.editor), "必须包含 schema 和 editor 对象");
  const schema = draft.schema,
    editor = draft.editor;
  for (const kind of /** @type {const} */ (["vertices", "edges"])) {
    const mappings = schema[kind],
      appearances = editor[kind];
    require(object(mappings) && object(appearances), `${kind} 必须为对象`);
    require(Object.keys(mappings).length <= 256, "每类最多 256 个标签");
    for (const [label, mapping] of Object.entries(mappings)) {
      require(/^[A-Za-z_][A-Za-z_0-9]{0,127}$/.test(
        label,
      ), `标签 ${label} 不合法`);
      require(object(mapping) &&
        object(mapping.properties), `${label} 必须包含映射与 properties 对象`);
      locationOf(mapping);
      for (const key of ["table", "id", "from", "to", "src", "dst"])
        require(mapping[key] == null ||
          typeof mapping[key] === "string", `${label}.${key} 必须为字符串`);
      for (const key of ["idColumns", "srcColumns", "dstColumns"])
        require(mapping[key] == null ||
          (Array.isArray(mapping[key]) &&
            mapping[key].every(
              (v) => typeof v === "string",
            )), `${label}.${key} 必须为字符串数组`);
      require(Object.entries(mapping.properties).every(
        ([key, column]) =>
          /^[A-Za-z_][A-Za-z_0-9]{0,127}$/.test(key) &&
          typeof column === "string",
      ), `${label} 的属性映射不合法`);
    }
    for (const [label, appearance] of Object.entries(appearances)) {
      require(Object.hasOwn(mappings, label) &&
        object(appearance), "展示配置必须引用已有标签");
      for (const key of [
        "displayName",
        "description",
        "color",
        "cardinality",
        "displayProperty",
      ])
        require(appearance[key] == null ||
          typeof appearance[key] === "string", `展示字段 ${key} 必须为字符串`);
      require(
        appearance.displayProperty == null ||
          appearance.displayProperty === "" ||
          Object.hasOwn(
            /** @type {Record<string, unknown>} */ (
              /** @type {Record<string, unknown>} */ (mappings[label]).properties
            ),
            String(appearance.displayProperty),
          ),
        "画布显示属性必须引用已有属性",
      );
      require(appearance.properties == null ||
        object(appearance.properties), "属性说明必须为对象");
      if (appearance.properties)
        for (const [name, property] of Object.entries(appearance.properties))
          require(object(property) &&
            Object.hasOwn(
              /** @type {Record<string, unknown>} */ (
                /** @type {Record<string,unknown>} */ (mappings[label])
                  .properties
              ),
              name,
            ), "属性说明必须引用已有属性");
      for (const key of ["x", "y"])
        require(appearance[key] == null ||
          (Number.isFinite(Number(appearance[key])) &&
            Math.abs(Number(appearance[key])) <= 100000), "画布坐标不合法");
    }
  }
  require(draft.schema.identityLabels == null ||
    (object(draft.schema.identityLabels) &&
      Object.values(draft.schema.identityLabels).every(
        (v) => typeof v === "string",
      )), "identityLabels 必须是字符串映射");
  return /** @type {import("./types").Draft} */ (draft);
}
