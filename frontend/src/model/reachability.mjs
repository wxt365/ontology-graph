import { isLosslessNumber, stringify } from "lossless-json";

export const reachabilityCypher = "CALL algo.reachability($options)";
const columns = ["elementId", "distance", "sourceElementId"];

/** 仅生成固定过程的专用声明；完整结构、身份和依赖仍由保存接口校验。
 * @param {string} cypher @param {Record<string,unknown>} parameters
 * @returns {Record<string,import('./types').QueryParameter>} */
export function reachabilityDefinitions(cypher, parameters) {
  const match =
    /^\s*CALL\s+algo\.reachability\(\s*\$([A-Za-z_][A-Za-z_0-9]*)\s*\)\s*;?\s*$/i.exec(
      cypher,
    );
  if (!match || Object.keys(parameters).length !== 1)
    throw new Error("请填写独立的algo.reachability调用及唯一的完整options参数");
  const name = match[1],
    value = parameters[name];
  if (
    !value ||
    typeof value !== "object" ||
    Array.isArray(value) ||
    isLosslessNumber(value)
  )
    throw new Error("影响范围参数必须为完整options对象");
  return {
    [name]: {
      type: "REACHABILITY_OPTIONS",
      required: true,
      defaultJson: stringify(value),
    },
  };
}

/** @typedef {{elementId:string,title:string,labels:string[]}} ReachabilityVertex */
/** @typedef {{elementId:string,label?:string}} ReachabilitySource */
/** @typedef {{mappingVersion:import('./types').Version,sources:ReachabilitySource[],direction:string,relationshipTypes:string[],maxHops:number}} ReachabilityOptions */

/** 同一身份只选一次，标签约束由表单显式设置，不用显示名称重建节点身份。 */
/** @param {ReachabilitySource[]} sources @param {string} elementId @returns {ReachabilitySource[]} */
export function toggleReachabilitySource(sources, elementId) {
  return sources.some((source) => source.elementId === elementId)
    ? sources.filter((source) => source.elementId !== elementId)
    : [...sources, { elementId }];
}

/** 表单只校验可见合同；实例数量/时间预算始终由服务端校验，不能固定成前端默认值。 */
/** @param {import('./types').Version} version @param {ReachabilitySource[]} sources
 * @param {string} direction @param {string[]} types @param {string} hops
 * @param {string[]} availableTypes @returns {ReachabilityOptions} */
export function reachabilityOptions(
  version,
  sources,
  direction,
  types,
  hops,
  availableTypes,
) {
  if (!/^[1-9][0-9]*$/.test(String(version)))
    throw new Error("缺少有效的画布映射版本");
  if (!sources.length) throw new Error("请先从画布或节点列表选择起点");
  if (
    sources.some(
      (source) =>
        !source.elementId || (source.label != null && !source.label.trim()),
    )
  )
    throw new Error("起点身份或标签不能为空");
  if (
    new Set(sources.map((source) => source.elementId)).size !== sources.length
  )
    throw new Error("起点身份不能重复");
  if (!["OUT", "IN", "BOTH"].includes(direction))
    throw new Error("请选择有效方向");
  if (!/^(0|[1-9][0-9]{0,9})$/.test(hops) || Number(hops) > 2147483647)
    throw new Error("最大跳数必须为0到2147483647的整数");
  if (
    types.length > 32 ||
    new Set(types).size !== types.length ||
    types.some((type) => !availableTypes.includes(type))
  )
    throw new Error("关系类型不存在、重复或超过32种");
  return {
    mappingVersion: version,
    sources: sources.map((source) => ({ ...source })),
    direction,
    relationshipTypes: [...types],
    maxHops: Number(hops),
  };
}

/** 校验完整过程结果，拒绝把普通截断结果、错误版本或来源错位当作成功范围。 */
/** @param {import('./types').Result} result @param {ReachabilityOptions} options */
export function assertReachabilityResult(result, options) {
  if (
    String(result.version) !== String(options.mappingVersion) ||
    result.truncated ||
    result.columns.length !== columns.length ||
    result.columns.some((column, index) => column !== columns[index])
  )
    throw new Error(
      "影响范围返回版本、列或完整性不符合请求，请重新核对执行状态",
    );
  const sources = new Set(options.sources.map((source) => source.elementId)),
    seen = new Set();
  let previousDistance = -1,
    previousId = "";
  for (const row of result.rows) {
    const [id, distance, source] = row;
    const number =
      typeof distance === "number" || isLosslessNumber(distance)
        ? String(distance)
        : "";
    if (
      row.length !== 3 ||
      typeof id !== "string" ||
      typeof source !== "string" ||
      !/^(0|[1-9][0-9]*)$/.test(number) ||
      Number(number) > options.maxHops ||
      !sources.has(source) ||
      seen.has(id)
    )
      throw new Error("影响范围返回了无效身份、距离或来源");
    const depth = Number(number);
    if (
      depth < previousDistance ||
      (depth === previousDistance && id < previousId)
    )
      throw new Error("影响范围返回顺序不符合距离及身份顺序");
    if (
      (depth === 0 && (!sources.has(id) || source !== id)) ||
      (sources.has(id) && depth !== 0)
    )
      throw new Error("影响范围起点的零跳结果不符合请求");
    seen.add(id);
    previousDistance = depth;
    previousId = id;
  }
  if ([...sources].some((id) => !seen.has(id)))
    throw new Error("影响范围未完整返回所选起点");
}
