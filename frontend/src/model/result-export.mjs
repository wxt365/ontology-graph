import { parse, stringify } from "lossless-json";

/** 从冻结查询定义计算实际参数；仅复制值，不执行类型转换或业务查询。 */
/** @param {Record<string,import("./types").QueryParameter>|null|undefined} definitions @returns {Record<string,unknown>} */
export function effectiveParameters(
  definitions,
  saved = "{}",
  overrides = "{}",
) {
  const values = Object.create(null);
  for (const [name, definition] of Object.entries(definitions ?? {}))
    if (definition.defaultJson != null)
      values[name] = parse(definition.defaultJson);
  for (const source of [saved, overrides]) {
    const supplied = parse(source);
    if (!supplied || typeof supplied !== "object" || Array.isArray(supplied))
      throw new Error("参数必须为JSON对象");
    Object.assign(values, supplied);
  }
  return values;
}

/** 在收到成功结果时冻结来源；以后编辑语句、切换修订或保留旧数据都不能改写它。 */
/** @param {string} graph @param {string} cypher @param {Record<string,unknown>} parameters
 * @param {import('./types').ExecutionSource['query']|undefined} query @param {string} startedAt @param {string} receivedAt
 * @param {import('./types').ExecutionSource['origin']} origin @returns {import('./types').ExecutionSource} */
export function executionSource(
  graph,
  cypher,
  parameters,
  query,
  startedAt,
  receivedAt,
  origin = { type: "QUERY" },
) {
  return /** @type {import("./types").ExecutionSource} */ (
    parse(
      stringify({
        graph,
        cypher,
        parameters,
        query: query ?? null,
        startedAt,
        receivedAt,
        timeBasis: "browser-observed",
        origin,
      }) ?? "null",
    )
  );
}

/** 导出当前已有返回值，不重新查询；服务端截断与画布裁剪是不同边界。 */
/** @param {import("./types").Result} result @param {import("./types").ExecutionSource|null} source @param {string} exportedAt */
export function resultExport(result, source, exportedAt) {
  if (!source || !source.graph || !source.cypher || !source.receivedAt)
    throw new Error("结果缺少实际执行来源，不能导出");
  const text = stringify(
    {
      format: "org.ontograph.result.v1",
      exportedAt,
      source,
      mappingVersion: result.version,
      truncated: result.truncated,
      rowCount: result.rows.length,
      columns: result.columns,
      rows: result.rows,
    },
    null,
    2,
  );
  if (text == null) throw new Error("结果序列化失败");
  return text;
}
