import { isLosslessNumber, stringify } from "lossless-json";

export const weightedShortestPathCypher = "CALL algo.weightedShortestPath($options)";

/** 为3B固定过程生成专用参数定义，保存接口仍负责映射和权重列校验。
 * @param {string} cypher @param {Record<string,unknown>} parameters
 * @returns {Record<string,import('./types').QueryParameter>} */
export function weightedShortestPathDefinitions(cypher, parameters) {
  const match = /^\s*CALL\s+algo\.weightedShortestPath\(\s*\$([A-Za-z_][A-Za-z_0-9]*)\s*\)\s*;?$/i.exec(cypher);
  if (!match || Object.keys(parameters).length !== 1)
    throw new Error("请填写独立的algo.weightedShortestPath调用及唯一的options参数");
  const value = parameters[match[1]];
  if (!value || typeof value !== "object" || Array.isArray(value) || isLosslessNumber(value))
    throw new Error("加权路径参数必须为完整options对象");
  return {[match[1]]: {type: "WEIGHTED_PATH_OPTIONS", required: true, defaultJson: stringify(value)}};
}
