import { isLosslessNumber, stringify } from "lossless-json";

export const weightedShortestPathCypher =
  "CALL algo.weightedShortestPath($options)";

/** 为3B固定过程生成专用参数定义，保存接口仍负责映射和权重列校验。
 * @param {string} cypher @param {Record<string,unknown>} parameters
 * @returns {Record<string,import('./types').QueryParameter>} */
export function weightedShortestPathDefinitions(cypher, parameters) {
  const match =
    /^\s*CALL\s+algo\.weightedShortestPath\(\s*\$([A-Za-z_][A-Za-z_0-9]*)\s*\)\s*;?$/i.exec(
      cypher,
    );
  if (!match || Object.keys(parameters).length !== 1)
    throw new Error(
      "请填写独立的algo.weightedShortestPath调用及唯一的options参数",
    );
  const value = parameters[match[1]];
  if (
    !value ||
    typeof value !== "object" ||
    Array.isArray(value) ||
    isLosslessNumber(value)
  )
    throw new Error("加权路径参数必须为完整options对象");
  return {
    [match[1]]: {
      type: "WEIGHTED_PATH_OPTIONS",
      required: true,
      defaultJson: stringify(value),
    },
  };
}

/** 只接受固定过程的完整结果，成本始终保留精确十进制字符串。
 * @param {import("./types").Result} result @param {import("./types").Version} version */
export function weightedPathSummary(result, version) {
  const row = result.rows[0];
  if (
    String(result.version) !== String(version) ||
    result.truncated !== false ||
    JSON.stringify(result.columns) !==
      JSON.stringify([
        "path",
        "totalCost",
        "found",
        "inputDigest",
        "inputConsistency",
      ]) ||
    result.rows.length !== 1 ||
    row.length !== 5 ||
    typeof row[3] !== "string" ||
    !/^[0-9a-f]{64}$/.test(row[3]) ||
    row[4] !== "MATERIALIZED_OBSERVATION"
  )
    throw new Error("加权路径响应不完整或版本不一致");
  const [path, cost, found] = row;
  if (found === false && path === null && cost === null)
    return "所选关系和方向不可达，未追加批次";
  if (
    found !== true ||
    typeof cost !== "string" ||
    !/^\d+(\.\d+)?$/.test(cost) ||
    !path ||
    typeof path !== "object" ||
    !("edges" in path) ||
    !Array.isArray(path.edges) ||
    !("vertices" in path) ||
    !Array.isArray(path.vertices) ||
    path.vertices.length !== path.edges.length + 1
  )
    throw new Error("加权路径与成本不一致");
  return "最低总成本 " + cost + " · " + path.edges.length + " 跳";
}
