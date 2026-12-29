/** @typedef {import('./types').CanvasBatch} Batch */
import { stringify } from "lossless-json";
import {
  instanceElements,
  objectValue,
  vertexValue,
  edgeValue,
} from "./graph.mjs";

/** 批次只合并同图同版本的元素；属性取最后一次完整读取，移除后可恢复较早观察。 */
/** @param {Batch[]} batches @param {string[]} [hidden] @param {import('./types').Draft['editor']} [display] */
export function canvasBatches(batches, hidden = [], display) {
  const vertices = new Map(
      /** @type {[string,import("./types").GraphVertex][]} */ ([]),
    ),
    edges = new Map(/** @type {[string,import("./types").GraphEdge][]} */ ([])),
    origins = new Map(/** @type {[string,string[]][]} */ ([])),
    winners = new Map(/** @type {[string,string][]} */ ([]));
  const hiddenSet = new Set(hidden);
  const first = batches[0];
  /** @param {string} id @param {Batch} batch */
  function origin(id, batch) {
    if (!origins.has(id)) origins.set(id, []);
    const values = origins.get(id);
    if (values && !values.includes(batch.id)) values.push(batch.id);
  }
  /** @param {unknown} value @param {Batch} batch @returns {void} */
  function visit(value, batch) {
    if (!value || typeof value !== "object") return;
    if (Array.isArray(value))
      return value.forEach((item) => visit(item, batch));
    if (!objectValue(value)) return;
    if (value.type === "path") {
      visit(value.vertices, batch);
      visit(value.edges, batch);
      return;
    }
    if (typeof value.elementId !== "string") return;
    if (vertexValue(value)) {
      vertices.set(value.elementId, value);
      winners.set("v:" + value.elementId, batch.id);
      origin("v:" + value.elementId, batch);
    } else if (edgeValue(value)) {
      edges.set(value.elementId, value);
      winners.set("e:" + value.elementId, batch.id);
      origin("e:" + value.elementId, batch);
      origin("v:" + value.source, batch);
      origin("v:" + value.target, batch);
    }
  }
  for (const batch of batches) {
    if (
      batch.graph !== first.graph ||
      String(batch.version) !== String(first.version)
    )
      throw new Error("不能合并不同图或映射版本的画布批次");
    visit(batch.rows, batch);
  }
  const allNodes = new Set(vertices.keys());
  edges.forEach((edge) => {
    allNodes.add(edge.source);
    allNodes.add(edge.target);
  });
  const values = [...vertices.values()].filter(
    (value) => !hiddenSet.has("v:" + value.elementId),
  );
  const visibleEdges = [...edges.values()].filter(
    (value) =>
      !hiddenSet.has("e:" + value.elementId) &&
      !hiddenSet.has("v:" + value.source) &&
      !hiddenSet.has("v:" + value.target),
  );
  const graph = instanceElements([values, visibleEdges], 400, 800, display);
  graph.elements = graph.elements.map((element) => ({
    ...element,
    data: {
      ...element.data,
      provenance: {
        batches: origins.get(element.data.id) ?? [],
        propertyBatch: winners.get(element.data.id) ?? null,
      },
    },
  }));
  return { ...graph, totalNodes: allNodes.size, totalEdges: edges.size };
}

/** @param {unknown} rows */
export function batchSize(rows) {
  return new TextEncoder().encode(stringify(rows)).byteLength;
}

/** @param {Batch[]} batches @param {Batch} candidate @param {import('./types').Draft['editor']} [display] */
export function appendBatch(batches, candidate, display) {
  if (batches.some((batch) => batch.id === candidate.id))
    throw new Error("批次标识已存在");
  if (
    batches.length >= 32 ||
    batches.reduce((size, batch) => size + batch.bytes, candidate.bytes) >
      32 * 1024 * 1024
  )
    throw new Error("画布批次达到32批或32 MiB上限，请先移除批次或缩小范围");
  const current = canvasBatches(batches, [], display),
    next = canvasBatches([...batches, candidate], [], display);
  if (
    next.totalNodes > Math.max(400, current.totalNodes) ||
    next.totalEdges > Math.max(800, current.totalEdges)
  )
    throw new Error("追加后超过400点或800边上限，请缩小范围或移除批次");
  return [...batches, candidate];
}
