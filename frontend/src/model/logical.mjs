// @ts-check
/** @typedef {import('./types').Draft} Draft */
/** @typedef {import('./types').Mapping} Mapping */
/** @typedef {import('./types').LogicalModel} LogicalModel */
/** @typedef {import('./types').LogicalElement} LogicalElement */
/** @typedef {import('./types').LogicalProperty} LogicalProperty */
/** @typedef {{path:string, message:string}} ProjectionIssue */
import { locationOf } from "./source-location.mjs";
import { randomId } from "./ids.mjs";
import { sameJson } from "./equality.mjs";
/** @param {unknown} value @returns {value is Record<string, unknown>} */
const object = (value) =>
  value !== null &&
  typeof value === "object" &&
  !Array.isArray(value) &&
  Object.getPrototypeOf(value) === Object.prototype;
/** @param {unknown} value @returns {value is string} */
const uuid = (value) =>
  typeof value === "string" &&
  /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/.test(value);
/** @param {unknown} value @returns {value is string} */
const name = (value) =>
  typeof value === "string" && /^[A-Za-z_][A-Za-z_0-9]{0,127}$/.test(value);
/** @param {string[]|null|undefined} value */
const array = (value) => value ?? [];
const kinds = /** @type {const} */ (["vertices", "edges"]);
// 技术名称可以与Object原型字段同名；必须创建自有字段，不能触发__proto__赋值器。
/** @template T @param {Record<string,T>} target @param {string} key @param {T} value */
const put = (target, key, value) =>
  Object.defineProperty(target, key, {
    value,
    enumerable: true,
    writable: true,
    configurable: true,
  });
/** @param {Mapping} mapping @param {"id"|"src"|"dst"} single @param {"idColumns"|"srcColumns"|"dstColumns"} plural */
const keyColumns = (mapping, single, plural) =>
  mapping[plural] ??
  (mapping[single] == null || mapping[single] === "" ? [] : [mapping[single]]);

/** @returns {LogicalElement} */
export function emptyLogicalElement(edge = false) {
  return {
    details: {
      name: "",
      displayName: "",
      description: "",
      color: edge ? "#526a9b" : "#126e65",
      x: null,
      y: null,
      displayProperty: null,
    },
    table: "",
    idColumns: [],
    properties: {},
    candidateKeys: {},
    selectedKey: null,
    from: null,
    to: null,
    sourceColumns: edge ? [] : null,
    targetColumns: edge ? [] : null,
    identityParent: null,
    inherits: null,
    cardinality: null,
  };
}
/** @returns {LogicalProperty} */
export function emptyLogicalProperty() {
  return {
    name: "",
    displayName: "",
    column: "",
    type: "unknown",
    description: "",
    unit: "",
    enumValues: null,
  };
}

/** 一次显式迁移生成稳定UUID，此后改名不重新分配ID，也不替用户推断继承语义。 */
/** @param {Draft} draft @returns {Draft} */
export function migrateLogical(draft) {
  if (draft.logical) return draft;
  for (const mapping of Object.values(draft.schema.edges))
    for (const endpoint of [mapping.from, mapping.to])
      if (endpoint && !Object.hasOwn(draft.schema.vertices, endpoint))
        throw new Error(
          "旧草稿包含未定义端点标签，请先修复引用后转换，避免丢失原端点文本",
        );
  for (const [label, parent] of Object.entries(
    draft.schema.identityLabels ?? {},
  ))
    if (
      !Object.hasOwn(draft.schema.vertices, label) ||
      (parent && !Object.hasOwn(draft.schema.vertices, parent))
    )
      throw new Error("旧草稿共享身份引用未定义标签，请先修复后转换");
  const logical = /** @type {LogicalModel} */ ({
      formatVersion: 1,
      vertices: {},
      edges: {},
    }),
    vertices = new Map(
      Object.keys(draft.schema.vertices).map((label) => [label, randomId()]),
    );
  for (const kind of kinds)
    for (const [label, mapping] of Object.entries(draft.schema[kind])) {
      const appearance = draft.editor[kind][label] ?? {},
        edge = kind === "edges";
      const element = {
        ...emptyLogicalElement(edge),
        details: {
          name: label,
          displayName: appearance.displayName ?? null,
          description: appearance.description ?? null,
          color: appearance.color ?? null,
          x: appearance.x ?? null,
          y: appearance.y ?? null,
          displayProperty: appearance.displayProperty ?? null,
        },
        ...locationOf(mapping),
        table: mapping.table ?? "",
        idColumns: keyColumns(mapping, "id", "idColumns"),
        cardinality: appearance.cardinality ?? null,
      };
      for (const [property, column] of Object.entries(mapping.properties)) {
        const info = appearance.properties?.[property] ?? {};
        element.properties[randomId()] = {
          name: property,
          column,
          type: info.type ?? null,
          description: info.description ?? null,
          unit: info.unit ?? null,
          enumValues: info.enumValues ?? null,
          ...(info.displayName == null
            ? {}
            : { displayName: info.displayName }),
        };
      }
      if (edge) {
        element.from = vertices.get(mapping.from ?? "") ?? null;
        element.to = vertices.get(mapping.to ?? "") ?? null;
        element.sourceColumns = keyColumns(mapping, "src", "srcColumns");
        element.targetColumns = keyColumns(mapping, "dst", "dstColumns");
      } else
        element.identityParent =
          vertices.get(draft.schema.identityLabels?.[label] ?? "") ?? null;
      logical[kind][edge ? randomId() : (vertices.get(label) ?? "")] = element;
    }
  return logicalDraft(draft.baseVersion, logical);
}

/** 与服务端同一投影规则：无效/重复技术名称不生成假标签，问题作为发布阻断单独列出。 */
/** @param {LogicalModel} logical */
export function logicalProjection(logical) {
  const issues = /** @type {ProjectionIssue[]} */ ([]);
  const schema =
    /** @type {import('./types').Schema & {identityLabels:Record<string,string>}} */ ({
      vertices: {},
      edges: {},
      identityLabels: {},
    });
  const editor = /** @type {Draft['editor']} */ ({ vertices: {}, edges: {} });
  /** @template T @param {Record<string,T>} values @param {string} path
   * @param {(value:T)=>string|null|undefined} getName @param {boolean} [property]
   * @returns {Map<string,string>} */
  function names(values, path, getName, property = false) {
    const counts = new Map(/** @type {[string,number][]} */ ([]));
    Object.values(values).forEach((value) => {
      const n = getName(value);
      if (name(n)) counts.set(n, (counts.get(n) ?? 0) + 1);
    });
    return new Map(
      Object.entries(values).flatMap(([id, value]) => {
        const n = getName(value);
        if (!name(n) || counts.get(n) !== 1) {
          issues.push({
            path: `${path}.${id}${property ? ".name" : ".details.name"}`,
            message: property
              ? "属性技术名称未填写、不合法或重复"
              : "技术名称未填写、不合法或在同类中重复",
          });
          return [];
        }
        return [[id, n]];
      }),
    );
  }
  const vertexNames = names(
      logical.vertices,
      "logical.vertices",
      (element) => element.details.name,
    ),
    edgeNames = names(
      logical.edges,
      "logical.edges",
      (element) => element.details.name,
    );
  for (const kind of kinds)
    for (const [id, element] of Object.entries(logical[kind])) {
      const edge = kind === "edges",
        path = `logical.${kind}.${id}`,
        label = (edge ? edgeNames : vertexNames).get(id),
        properties = names(
          element.properties,
          path + ".properties",
          (property) => property.name,
          true,
        ),
        mapped = /** @type {Record<string,string>} */ ({}),
        info =
          /** @type {Record<string,import('./types').PropertyInfo>} */ ({});
      for (const [pid, p] of Object.entries(element.properties)) {
        if (!p.column?.trim())
          issues.push({
            path: `${path}.properties.${pid}.column`,
            message: "属性尚未绑定Doris源列",
          });
        const n = properties.get(pid);
        if (n) {
          put(mapped, n, p.column ?? "");
          put(info, n, {
            type: p.type ?? null,
            description: p.description ?? null,
            unit: p.unit ?? null,
            ...(p.enumValues == null ? {} : { enumValues: p.enumValues }),
            ...(p.displayName == null ? {} : { displayName: p.displayName }),
          });
        }
        if (p.type === "enum" && !p.enumValues?.length)
          issues.push({
            path: `${path}.properties.${pid}.enumValues`,
            message: "枚举属性尚未声明成员",
          });
      }
      let keys = array(element.idColumns);
      if (element.selectedKey) {
        const selected = element.candidateKeys[element.selectedKey];
        if (!selected)
          issues.push({
            path: path + ".selectedKey",
            message: "所选候选业务键不存在",
          });
        else keys = array(selected.columns);
      }
      if (!keys.length)
        issues.push({ path: path + ".idColumns", message: "尚未选择图身份键" });
      if (!element.table?.trim())
        issues.push({
          path: path + ".table",
          message: "尚未绑定Doris表或视图",
        });
      const from = edge ? vertexNames.get(element.from ?? "") : null,
        to = edge ? vertexNames.get(element.to ?? "") : null;
      if (edge && (!from || !to))
        issues.push({
          path: path + ".endpoints",
          message: "关系端点未选择、已删除或尚未配置有效技术名称",
        });
      if (!edge) {
        if (element.identityParent) {
          const primary = vertexNames.get(element.identityParent);
          if (!primary || primary === label)
            issues.push({
              path: path + ".identityParent",
              message: "共享身份主标签缺失、未命名或指向自身",
            });
          if (label) put(schema.identityLabels, label, primary ?? "");
        }
        if (element.inherits) {
          if (!logical.vertices[element.inherits] || id === element.inherits)
            issues.push({
              path: path + ".inherits",
              message: "继承说明引用缺失或指向自身",
            });
          const seen = new Set();
          /** @type {string|null|undefined} */
          let current = id;
          while (current && logical.vertices[current]) {
            if (seen.has(current)) {
              issues.push({
                path: path + ".inherits",
                message: "继承说明存在循环引用",
              });
              break;
            }
            seen.add(current);
            current = logical.vertices[current].inherits;
          }
        }
      }
      if (!label) continue;
      if (
        element.details.displayProperty &&
        !Object.hasOwn(mapped, element.details.displayProperty)
      )
        issues.push({
          path: `${path}.details.displayProperty`,
          message: "画布显示属性必须引用已有属性",
        });
      put(schema[kind], label, {
        ...locationOf(element),
        table: element.table ?? "",
        id: null,
        from: edge ? (from ?? "") : null,
        to: edge ? (to ?? "") : null,
        src: null,
        dst: null,
        properties: mapped,
        idColumns: keys,
        ...(edge
          ? {
              srcColumns: array(element.sourceColumns),
              dstColumns: array(element.targetColumns),
            }
          : {}),
      });
      const d = element.details;
      put(editor[kind], label, {
        displayName: d.displayName ?? null,
        description: d.description ?? null,
        color: d.color ?? null,
        x: d.x ?? null,
        y: d.y ?? null,
        displayProperty: d.displayProperty ?? null,
        cardinality: element.cardinality ?? null,
        properties: info,
      });
    }
  return { schema, editor, issues };
}
/** @param {import('./types').Version} baseVersion @param {LogicalModel} logical @returns {Draft} */
export function logicalDraft(baseVersion, logical) {
  assertLogical(logical);
  const { schema, editor } = logicalProjection(logical);
  return { baseVersion, schema, editor, logical };
}

/** JSON入口先验证安全呈现结构，服务端仍做完整长度/类型/UUID与投影一致性校验。 */
/** @param {unknown} logical @returns {LogicalModel} */
export function assertLogical(logical) {
  if (
    !object(logical) ||
    String(logical.formatVersion) !== "1" ||
    !object(logical.vertices) ||
    !object(logical.edges)
  )
    throw new Error("logical必须包含formatVersion=1及vertices/edges对象");
  const ids = new Set();
  /** @param {string} id */
  const unique = (id) => {
    if (!uuid(id) || ids.has(id))
      throw new Error("逻辑元素、属性和候选键必须使用模型内唯一小写UUID");
    ids.add(id);
  };
  /** @param {unknown} value @param {number} max */
  const text = (value, max) => {
    if (value != null && (typeof value !== "string" || value.length > max))
      throw new Error("逻辑模型文本类型或长度不合法");
  };
  /** @param {unknown} value */
  const columns = (value) => {
    if (
      value != null &&
      (!Array.isArray(value) ||
        value.length > 8 ||
        value.some(
          (column) => typeof column !== "string" || column.length > 256,
        ))
    )
      throw new Error("键列必须是最多8项字符串数组");
  };
  for (const kind of kinds) {
    const elements = /** @type {Record<string,unknown>} */ (logical[kind]);
    if (Object.keys(elements).length > 256)
      throw new Error("每类最多256个逻辑元素");
    for (const [id, e] of Object.entries(elements)) {
      unique(id);
      if (
        !object(e) ||
        !object(e.details) ||
        !object(e.properties) ||
        !object(e.candidateKeys)
      )
        throw new Error(
          "逻辑元素必须包含details、properties和candidateKeys对象",
        );
      text(e.details.name, 128);
      text(e.details.displayName, 128);
      text(e.details.description, 4000);
      text(e.details.color, 7);
      text(e.details.displayProperty, 128);
      locationOf(e);
      text(e.table, 256);
      for (const ref of [
        e.selectedKey,
        e.from,
        e.to,
        e.identityParent,
        e.inherits,
      ])
        if (ref != null && ref !== "" && !uuid(ref))
          throw new Error("逻辑引用必须为小写UUID");
      for (const value of [e.idColumns, e.sourceColumns, e.targetColumns])
        columns(value);
      if (
        Object.keys(e.properties).length > 128 ||
        Object.keys(e.candidateKeys).length > 16
      )
        throw new Error("属性或候选业务键数量超过上限");
      for (const [pid, p] of Object.entries(e.properties)) {
        unique(pid);
        if (!object(p)) throw new Error("属性必须为对象");
        text(p.name, 128);
        text(p.displayName, 128);
        text(p.column, 256);
        text(p.description, 2000);
        text(p.unit, 64);
        if (
          p.type != null &&
          ![
            "unknown",
            "string",
            "integer",
            "decimal",
            "double",
            "boolean",
            "date",
            "datetime",
            "enum",
          ].includes(typeof p.type === "string" ? p.type : "")
        )
          throw new Error("属性期望类型不合法");
        if (
          p.enumValues != null &&
          (!Array.isArray(p.enumValues) ||
            p.enumValues.length > 256 ||
            p.enumValues.some(
              (value) => typeof value !== "string" || value.length > 256,
            ) ||
            new Set(p.enumValues).size !== p.enumValues.length)
        )
          throw new Error("枚举成员必须是最多256项不重复字符串");
      }
      for (const [kid, k] of Object.entries(e.candidateKeys)) {
        unique(kid);
        if (!object(k)) throw new Error("候选业务键必须为对象");
        text(k.name, 128);
        columns(k.columns);
      }
    }
  }
  return /** @type {LogicalModel} */ (/** @type {unknown} */ (logical));
}
/** @param {Draft} draft @returns {Draft} */
export function assertLogicalProjection(draft) {
  if (!draft.logical) return draft;
  assertLogical(draft.logical);
  const projected = logicalDraft(draft.baseVersion, draft.logical);
  if (
    !sameJson(draft.schema, projected.schema) ||
    !sameJson(draft.editor, projected.editor)
  )
    throw new Error(
      "逻辑模型与schema/editor投影不一致，请在逻辑模型表单编辑，或只提交logical由服务端生成投影",
    );
  return draft;
}
