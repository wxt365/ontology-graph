/** @typedef {import('./types').GraphVertex} Vertex */
/** @typedef {import('./types').GraphEdge} Edge */
/** @typedef {import('./types').CanvasElement} Element */
/** @param {unknown} value @returns {value is Record<string,unknown>} */
export const objectValue = (value) =>
  value !== null && typeof value === "object" && !Array.isArray(value);
/** @param {unknown} value @returns {value is Vertex} */
export const vertexValue = (value) =>
  objectValue(value) &&
  value.type === "vertex" &&
  typeof value.elementId === "string" &&
  (value.labels == null ||
    (Array.isArray(value.labels) &&
      value.labels.every((label) => typeof label === "string")));
/** @param {unknown} value @returns {value is Edge} */
export const edgeValue = (value) =>
  objectValue(value) &&
  value.type === "edge" &&
  typeof value.elementId === "string" &&
  typeof value.source === "string" &&
  typeof value.target === "string" &&
  typeof value.label === "string";
// 实例身份只使用服务端 elementId，不能用业务名称合并；端点占位不伪造属性。
/** @param {unknown} value @returns {string|null} */
function scalarText(value) {
  if (value == null || typeof value === "object") return null;
  const text = String(value);
  return text === "" ? null : text;
}
/**
 * 解析实例图的显示属性。
 *
 * 显式配置优先，未配置时约定优先使用常见的业务名称属性。这样旧映射
 * 不需要重新发布也能得到可读节点，同时仍允许建模者选择 code、title 等字段。
 * @param {Record<string, any>|undefined} appearance
 * @param {Record<string, unknown>} properties
 * @returns {string|null}
 */
function displayProperty(appearance, properties) {
  const configured = appearance?.displayProperty;
  if (
    typeof configured === "string" &&
    configured.trim() !== "" &&
    Object.hasOwn(properties, configured)
  )
    return configured;
  return Object.hasOwn(properties, "name") ? "name" : null;
}
/** @param {Vertex} value @param {Record<string,any>|undefined} appearances */
function vertexLabel(value, appearances) {
  const properties = value.properties ?? {};
  for (const label of value.labels ?? []) {
    const property = displayProperty(appearances?.[label], properties);
    const text =
      typeof property === "string" ? scalarText(properties[property]) : null;
    if (text != null) return text;
  }
  return (value.labels ?? []).join(" / ") + " · " + value.id;
}
/** @param {Edge} value @param {Record<string,any>|undefined} appearances */
function edgeLabel(value, appearances) {
  const properties = value.properties ?? {};
  const property = displayProperty(appearances?.[value.label], properties);
  const text =
    typeof property === "string"
      ? scalarText(properties[property])
      : null;
  return text ?? value.label;
}
/** @param {unknown} rows @param {number} [maxNodes] @param {number} [maxEdges] @param {{vertices?:Record<string,any>,edges?:Record<string,any>}} [display] */
export function instanceElements(rows, maxNodes = 400, maxEdges = 800, display) {
  const nodes = new Map(/** @type {[string,Element][]} */ ([])),
    edges = new Map(/** @type {[string,Edge][]} */ ([]));
  let omitted = 0;
  /** @param {Vertex} value */
  function vertex(value) {
    if (nodes.has(value.elementId) && !nodes.get(value.elementId)?.data.stub)
      return;
    if (nodes.size >= maxNodes && !nodes.has(value.elementId)) {
      omitted++;
      return;
    }
    nodes.set(value.elementId, {
      data: {
        id: "v:" + value.elementId,
        label: vertexLabel(value, display?.vertices),
        value,
        stub: false,
        color: "#126e65",
      },
    });
  }
  /** @param {unknown} value @returns {void} */
  function visit(value) {
    if (!value || typeof value !== "object") return;
    if (Array.isArray(value)) {
      value.forEach(visit);
      return;
    }
    if (vertexValue(value)) vertex(value);
    else if (edgeValue(value)) {
      if (edges.size >= maxEdges && !edges.has(value.elementId)) {
        omitted++;
        return;
      }
      edges.set(value.elementId, value);
    } else if (objectValue(value) && value.type === "path") {
      visit(value.vertices);
      visit(value.edges);
    }
  }
  visit(rows);
  /** @type {Element[]} */
  const drawn = [];
  for (const value of edges.values()) {
    const missing = [...new Set([value.source, value.target])].filter(
      (id) => !nodes.has(id),
    );
    if (nodes.size + missing.length > maxNodes) {
      omitted++;
      continue;
    }
    for (const id of missing)
      nodes.set(id, {
        data: {
          id: "v:" + id,
          label: "端点 · 未返回属性",
          stub: true,
          value: { elementId: id },
          color: "#92989b",
        },
      });
    drawn.push({
      data: {
        id: "e:" + value.elementId,
        source: "v:" + value.source,
        target: "v:" + value.target,
        label: edgeLabel(value, display?.edges),
        value,
      },
    });
  }
  return {
    elements: [...nodes.values(), ...drawn],
    omitted,
    nodes: nodes.size,
    edges: drawn.length,
  };
}
/** @param {import("./types").Draft} draft */
export function modelElements(draft) {
  /** @type {Element[]} */
  const elements = [];
  const { schema, editor } = draft;
  let ordinal = 0;
  for (const [label, mapping] of Object.entries(schema.vertices).sort(
    ([a], [b]) => a.localeCompare(b),
  )) {
    const appearance = editor.vertices[label] ?? {};
    elements.push({
      data: {
        id: "v:" + label,
        label: appearance.displayName || label,
        color: appearance.color || "#126e65",
        value: { label, ...mapping, ...appearance },
      },
      // 未保存位置的节点独立取得默认位置，不能因此重新布局已保存位置的节点。
      position:
        appearance.x != null && appearance.y != null
          ? { x: Number(appearance.x), y: Number(appearance.y) }
          : {
              x: 120 + (ordinal % 3) * 240,
              y: 120 + Math.floor(ordinal / 3) * 160,
            },
    });
    ordinal++;
  }
  for (const [label, mapping] of Object.entries(schema.edges))
    if (
      Object.hasOwn(schema.vertices, mapping.from ?? "") &&
      Object.hasOwn(schema.vertices, mapping.to ?? "")
    ) {
      elements.push({
        data: {
          id: "e:" + label,
          source: "v:" + mapping.from,
          target: "v:" + mapping.to,
          label: editor.edges[label]?.displayName || label,
          value: { label, ...mapping, ...editor.edges[label] },
        },
      });
    }
  return elements;
}
