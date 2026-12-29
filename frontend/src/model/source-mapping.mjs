import { locationOf } from "./source-location.mjs";
import { randomId } from "./ids.mjs";
import {
  emptyLogicalElement,
  emptyLogicalProperty,
  logicalDraft,
} from "./logical.mjs";

/** @param {string} name */
export const validMappingName = (name) =>
  /^[A-Za-z_][A-Za-z_0-9]{0,127}$/.test(name);
/** @param {import("./types").Mapping|null|undefined} mapping @returns {string[]} */
export const mappingKeys = (mapping) =>
  mapping?.idColumns ?? (mapping?.id ? [mapping.id] : []);

/** 仅生成本地映射；不推断主键唯一性，不转换旧模型，也不替代发布时的Doris类型校验。 */
/** @param {import('./types').Draft} draft
 * @param {import('./types').SourceMappingInput} input
 * @param {import('./types').SourceColumn[]} columns */
export function addSourceMapping(draft, input, columns) {
  const {
    kind,
    label,
    table,
    idColumns,
    properties,
    from,
    to,
    srcColumns,
    dstColumns,
  } = input;
  if (!["vertices", "edges"].includes(kind)) throw new Error("请选择顶点或边");
  if (!validMappingName(label))
    throw new Error("标签须为字母或下划线开头的技术名称，最长128字符");
  const values = draft.logical?.[kind] ?? draft.schema[kind];
  if (Object.keys(values).length >= 256)
    throw new Error("同类元素已达到256个上限");
  if (
    draft.logical
      ? Object.values(draft.logical[kind]).some(
          (element) => element.details.name === label,
        )
      : Object.hasOwn(values, label)
  )
    throw new Error("同类标签已存在，请更换标签");
  if (!table || !columns.length) throw new Error("请先读取所选源表的字段");
  const available = new Set(columns.map((column) => column.name));
  /** @param {string[]} keys @param {string} title */
  function keys(keys, title) {
    if (
      !Array.isArray(keys) ||
      !keys.length ||
      keys.length > 8 ||
      new Set(keys).size !== keys.length ||
      keys.some((key) => !available.has(key))
    )
      throw new Error(
        `${title}须选择1～8个不重复的实际源列，复合键按选择顺序匹配`,
      );
  }
  keys(idColumns, "身份键");
  if (!Array.isArray(properties) || properties.length > 128)
    throw new Error("最多映射128个属性");
  const names = new Set();
  for (const property of properties) {
    if (
      !available.has(property.column) ||
      !validMappingName(property.name) ||
      names.has(property.name)
    )
      throw new Error("属性须绑定实际源列，技术名称合法且不重复");
    names.add(property.name);
  }
  const edge = kind === "edges";
  if (edge) {
    for (const [
      endpoint,
      mapped,
      title,
    ] of /** @type {[string,string[],string][]} */ ([
      [from, srcColumns, "源端点"],
      [to, dstColumns, "目标端点"],
    ])) {
      if (!endpoint || !Object.hasOwn(draft.schema.vertices, endpoint))
        throw new Error(`请选择${title}顶点`);
      const vertex = draft.schema.vertices[endpoint];
      if (!vertex.table || !mappingKeys(vertex).length)
        throw new Error(`${title}顶点尚未配置来源和身份键`);
      keys(mapped, title);
      if (mapped.length !== mappingKeys(vertex).length)
        throw new Error(`${title}键列数量与顶点身份键不一致`);
    }
  }
  if (draft.logical) {
    const model = draft.logical,
      element = emptyLogicalElement(edge);
    element.details.name = label;
    Object.assign(element, locationOf(input));
    element.table = table;
    element.idColumns = [...idColumns];
    for (const property of properties)
      element.properties[randomId()] = {
        ...emptyLogicalProperty(),
        name: property.name,
        column: property.column,
      };
    if (edge) {
      /** @param {string} label */
      const ref = (label) =>
        Object.entries(model.vertices).find(
          ([, vertex]) => vertex.details.name === label,
        )?.[0];
      element.from = ref(from);
      element.to = ref(to);
      element.sourceColumns = [...srcColumns];
      element.targetColumns = [...dstColumns];
    }
    return logicalDraft(draft.baseVersion, {
      ...model,
      [kind]: { ...model[kind], [randomId()]: element },
    });
  }
  const mapping = {
    ...locationOf(input),
    table,
    idColumns: [...idColumns],
    properties: Object.fromEntries(
      properties.map((property) => [property.name, property.column]),
    ),
    ...(edge
      ? { from, to, srcColumns: [...srcColumns], dstColumns: [...dstColumns] }
      : {}),
  };
  return {
    ...draft,
    schema: {
      ...draft.schema,
      [kind]: { ...draft.schema[kind], [label]: mapping },
    },
  };
}
