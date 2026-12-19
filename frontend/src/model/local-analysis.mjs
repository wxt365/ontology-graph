import { isLosslessNumber, stringify } from "lossless-json";

/** 专用定义由固定过程名决定，不能把任意对象参数扩展到MATCH。
 * @param {string} cypher @param {Record<string,unknown>} parameters
 * @returns {Record<string,import('./types').QueryParameter>} */
export function localAnalysisDefinitions(cypher, parameters) {
  const match =
    /^\s*CALL\s+algo\.(jaccard|cycleDetection)\(\s*\$([A-Za-z_][A-Za-z_0-9]*)\s*\)\s*;?\s*$/i.exec(
      cypher,
    );
  if (!match || Object.keys(parameters).length !== 1)
    throw new Error("请填写独立的3C固定过程和唯一同名的完整options参数");
  const value = parameters[match[2]];
  if (
    !value ||
    typeof value !== "object" ||
    Array.isArray(value) ||
    isLosslessNumber(value)
  )
    throw new Error("局部分析参数必须为完整options对象");
  return {
    [match[2]]: {
      type:
        match[1].toLowerCase() === "jaccard"
          ? "JACCARD_OPTIONS"
          : "CYCLE_OPTIONS",
      required: true,
      defaultJson: stringify(value),
    },
  };
}

/** @typedef {{elementId:string,title:string,labels:string[]}} AnalysisVertex */
/** 表单只接收画布已有身份和该版本关系；服务端再次校验身份、成员及可调预算。
 * @param {'jaccard'|'cycleDetection'} procedure @param {import('./types').Version} version
 * @param {string[]} ids @param {string[]} types @param {string} direction
 * @param {AnalysisVertex[]} vertices @param {string[]} availableTypes */
export function localAnalysisOptions(
  procedure,
  version,
  ids,
  types,
  direction,
  vertices,
  availableTypes,
) {
  if (!/^[1-9][0-9]*$/.test(String(version)))
    throw new Error("画布映射版本无效");
  if (
    !ids.length ||
    ids.some((id) => !vertices.some((vertex) => vertex.elementId === id))
  )
    throw new Error("请选择画布中已加载的节点");
  if (
    !types.length ||
    types.length > 32 ||
    new Set(types).size !== types.length ||
    types.some((type) => !availableTypes.includes(type))
  )
    throw new Error("请选择1～32种有效关系类型");
  const endpoints = ids.map((elementId) => ({ elementId }));
  if (procedure === "cycleDetection") {
    if (new Set(ids).size !== ids.length) throw new Error("诱导顶点不能重复");
    return {
      mappingVersion: version,
      vertices: endpoints,
      relationshipTypes: [...types],
    };
  }
  if (ids.length !== 2 || !["OUT", "IN", "BOTH"].includes(direction))
    throw new Error("请选择两个比较端点及有效方向");
  return {
    mappingVersion: version,
    pairs: [{ left: endpoints[0], right: endpoints[1] }],
    relationshipTypes: [...types],
    direction,
  };
}

/** 不把截断、错位或错误版本报告为完整分析。
 * @param {import('./types').Result} result @param {'jaccard'|'cycleDetection'} procedure
 * @param {import('./types').Version} version
 * @param {ReturnType<typeof localAnalysisOptions>} [request] */
export function assertLocalAnalysisResult(result, procedure, version, request) {
  const columns =
    procedure === "jaccard"
      ? [
          "leftElementId",
          "rightElementId",
          "leftNeighbors",
          "rightNeighbors",
          "commonNeighbors",
          "unionNeighbors",
          "jaccard",
          "inputConsistency",
        ]
      : [
          "hasCycle",
          "cycle",
          "topologicalOrder",
          "inputDigest",
          "inputConsistency",
        ];
  if (
    String(result.version) !== String(version) ||
    result.truncated ||
    result.rows.length !== 1 ||
    result.columns.length !== columns.length ||
    result.columns.some((value, i) => value !== columns[i]) ||
    result.rows[0].length !== columns.length ||
    result.rows[0].at(-1) !== "MATERIALIZED_OBSERVATION"
  )
    throw new Error("局部分析返回版本、列或完整性不符合请求");
  const row = result.rows[0];
  if (procedure === "jaccard") {
    const left = count(row[2]),
      right = count(row[3]),
      common = count(row[4]),
      union = count(row[5]);
    const score = row[6] == null ? null : countRatio(row[6]);
    if (
      typeof row[0] !== "string" ||
      typeof row[1] !== "string" ||
      common > Math.min(left, right) ||
      union !== left + right - common ||
      (union === 0
        ? score !== null
        : score == null || Math.abs(score - common / union) > 1e-12) ||
      (request?.pairs &&
        (row[0] !== request.pairs[0].left.elementId ||
          row[1] !== request.pairs[0].right.elementId))
    )
      throw new Error("相似度端点、计数或比例不符合请求");
  } else {
    if (
      typeof row[0] !== "boolean" ||
      typeof row[3] !== "string" ||
      !/^v1:[0-9a-f]{64}$/.test(row[3])
    )
      throw new Error("依赖分析的状态或摘要无效");
    const allowed = request?.vertices
      ? new Set(request.vertices.map((vertex) => vertex.elementId))
      : null;
    if (row[0]) {
      const path = row[1];
      if (
        row[2] !== null ||
        !object(path) ||
        path.type !== "path" ||
        !Array.isArray(path.vertices) ||
        !Array.isArray(path.edges) ||
        !path.edges.length ||
        path.vertices.length !== path.edges.length + 1
      )
        throw new Error("依赖环证据形状无效");
      const ids = path.vertices.map((vertex) =>
        object(vertex) && vertex.type === "vertex" ? vertex.elementId : null,
      );
      if (
        ids.some(
          (id) => typeof id !== "string" || (allowed && !allowed.has(id)),
        ) ||
        ids[0] !== ids.at(-1) ||
        path.edges.some(
          (edge, i) =>
            !object(edge) ||
            edge.type !== "edge" ||
            edge.source !== ids[i] ||
            edge.target !== ids[i + 1] ||
            (request &&
              !request.relationshipTypes.includes(String(edge.label))),
        )
      )
        throw new Error("依赖环证据不闭合或超出输入范围");
    } else {
      const order = row[2];
      if (
        row[1] !== null ||
        !Array.isArray(order) ||
        new Set(order).size !== order.length ||
        order.some(
          (id) => typeof id !== "string" || (allowed && !allowed.has(id)),
        ) ||
        (allowed && order.length !== allowed.size)
      )
        throw new Error("完整拓扑序不符合诱导顶点集合");
    }
  }
}

/** @param {unknown} value */
function countRatio(value) {
  if (!(typeof value === "number" || isLosslessNumber(value)))
    throw new Error("相似度比例无效");
  const number = Number(String(value));
  if (!Number.isFinite(number) || number < 0 || number > 1)
    throw new Error("相似度比例无效");
  return number;
}

/** @param {unknown} value @returns {value is Record<string,unknown>} */
function object(value) {
  return (
    !!value &&
    typeof value === "object" &&
    !Array.isArray(value) &&
    !isLosslessNumber(value)
  );
}

/** @param {unknown} value */
function count(value) {
  if (
    !(typeof value === "number" || isLosslessNumber(value)) ||
    !/^(0|[1-9][0-9]*)$/.test(String(value)) ||
    !Number.isSafeInteger(Number(String(value)))
  )
    throw new Error("相似度计数无效");
  return Number(String(value));
}
