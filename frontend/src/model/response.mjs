import {
  assertAnalysisListing,
  assertAnalysisPage,
  assertAnalysisStatus,
} from "./analysis-jobs.mjs";
import { isLosslessNumber, compareNumber } from "lossless-json";
import { assertExecutionSummary } from "./execution-summary.mjs";
import { assertDraft } from "./draft.mjs";

/** @typedef {(value:unknown)=>boolean} Check */
/** @param {unknown} value @returns {value is Record<string,unknown>} */
const object = (value) =>
  value !== null &&
  typeof value === "object" &&
  !Array.isArray(value) &&
  !isLosslessNumber(value);
/** @type {Check} */
const text = (value) => typeof value === "string";
/** @type {Check} */
const bool = (value) => typeof value === "boolean";
/** 版本只能是Long范围内的整数；不把无损数字转换成JS number。 @type {Check} */
const version = (value) =>
  ((typeof value === "number" && Number.isSafeInteger(value)) ||
    isLosslessNumber(value)) &&
  /^\d+$/.test(String(value)) &&
  compareNumber(String(value), "9223372036854775807") <= 0;
/** @param {Check} check @returns {Check} */
const nullable = (check) => (value) => value === null || check(value);
/** @param {Check} check @returns {Check} */
const optional = (check) => (value) => value == null || check(value);
/** @param {Check} check @returns {Check} */
const array = (check) => (value) => Array.isArray(value) && value.every(check);
/** @param {Record<string,Check>} fields @returns {Check} */
const shape = (fields) => (value) =>
  object(value) &&
  Object.entries(fields).every(([key, check]) => check(value[key]));
/** @param {Check} check @returns {Check} */
const record = (check) => (value) =>
  object(value) && Object.values(value).every(check);
/** @param {string[]} values @returns {Check} */
const member = (values) => (value) =>
  typeof value === "string" && values.includes(value);
/** @type {Check} */
const anything = () => true;
const strings = array(text);
/** 表格的每行必须与列数一致，预览和正式查询使用相同的结果约束。 @type {Check} */
const rowWidths = (value) => {
  if (!object(value)) return false;
  const columns = value.columns,
    rows = value.rows;
  return (
    Array.isArray(columns) &&
    Array.isArray(rows) &&
    rows.every((row) => Array.isArray(row) && row.length === columns.length)
  );
};
const mappingShape = shape({
  properties: record(text),
  table: optional(text),
  id: optional(text),
  from: optional(text),
  to: optional(text),
  src: optional(text),
  dst: optional(text),
  idColumns: optional(strings),
  srcColumns: optional(strings),
  dstColumns: optional(strings),
});
/** @type {Check} */
const mapping = (value) =>
  object(value) &&
  mappingShape(value) &&
  ((!value.table && !Object.hasOwn(value, "catalog") && !Object.hasOwn(value, "database")) ||
    (typeof value.catalog === "string" &&
      typeof value.database === "string" &&
      [value.catalog, value.database].every((v) =>
        /^[A-Za-z_][A-Za-z_0-9]*$/.test(v),
      )));
const schema = shape({
  vertices: record(mapping),
  edges: record(mapping),
  identityLabels: optional(record(text)),
});
/** @type {Check} */
const draft = (value) => {
  try {
    if (
      !object(value) ||
      !version(value.baseVersion) ||
      !schema(value.schema) ||
      !object(value.editor)
    )
      return false;
    assertDraft(value);
    return true;
  } catch {
    return false;
  }
};
/** @param {Check} check */
const document = (check) => shape({ revision: version, content: check });
const queryContent = shape({
  name: text,
  description: nullable(text),
  cypher: text,
  parameters: record(
    shape({
      type: member([
        "STRING",
        "INTEGER",
        "DECIMAL",
        "STRING_LIST",
        "NUMBER_LIST",
        "REACHABILITY_OPTIONS",
        "WEIGHTED_PATH_OPTIONS",
        "JACCARD_OPTIONS",
        "CYCLE_OPTIONS",
      ]),
      required: bool,
      defaultJson: optional(text),
    }),
  ),
});
const validation = shape({
  mappingVersion: version,
  bindings: schema,
  columnTypes: anything,
});
const asset = shape({
  id: text,
  revision: version,
  savedAt: text,
  content: queryContent,
  validation,
});
const inspection = shape({
  id: text,
  revision: version,
  mappingVersion: version,
  status: member(["READY", "REVIEW_REQUIRED", "NEEDS_REPAIR"]),
  message: text,
  bindingDigest: nullable(text),
  previous: validation,
  current: nullable(validation),
});
const card = shape({
  id: text,
  title: text,
  graph: text,
  cypher: nullable(text),
  parameters: text,
  view: member(["text", "table", "graph"]),
  span: (value) => version(value) && ["6", "12"].includes(String(value)),
  height: version,
  queryId: optional(text),
  queryRevision: optional(version),
  confirmedVersion: optional(version),
  confirmedBinding: optional(text),
});
const dashboard = document(shape({ title: text, cards: array(card) }));
const publicationFields = shape({
  publicationId: text,
  modelRevision: text,
  expectedVersion: version,
  status: member(["PREPARED", "COMMITTED"]),
  version: nullable(version),
});
/** 状态与版本必须同时给出一致证据，分页记录也使用同一校验。 @type {Check} */
const publication = (value) =>
  publicationFields(value) &&
  object(value) &&
  (value.status === "COMMITTED") === (value.version !== null);
const model = shape({ id: text, draftRevision: version, content: draft });
const change = shape({
  path: text,
  category: text,
  operation: text,
  before: anything,
  after: anything,
  risky: bool,
});
const issue = shape({ message: text });
const review = shape({
  digest: text,
  report: shape({
    publicationId: text,
    modelRevision: text,
    draftRevision: version,
    expectedVersion: version,
    currentVersion: version,
    reviewedAt: text,
    inventoryDigest: text,
    complete: bool,
    canCommit: bool,
    requiresAcknowledgement: bool,
    validation: shape({
      valid: bool,
      issues: array(issue),
      elements: array(
        shape({ issues: array(issue), properties: array(anything) }),
      ),
    }),
    changes: array(change),
    externalChanges: array(change),
    assets: array(
      shape({
        queryId: text,
        revision: version,
        name: text,
        currentStatus: text,
        candidateStatus: text,
        reason: text,
        changes: array(change),
      }),
    ),
    cards: array(
      shape({
        boardGraph: text,
        boardId: text,
        boardRevision: version,
        cardId: text,
        title: text,
        queryId: nullable(text),
        queryRevision: nullable(version),
        currentStatus: text,
        candidateStatus: text,
        reason: text,
      }),
    ),
    columnTypes: anything,
  }),
});
const inspectionIssue = shape({ path: text, code: text, message: text });
const inspectionProperty = shape({
  name: text,
  column: text,
  expectedType: text,
  actualType: text,
  status: text,
});
const inspectionElement = shape({
  target: text,
  label: text,
  path: text,
  structure: text,
  mapping: text,
  properties: array(inspectionProperty),
  issues: array(inspectionIssue),
});
const inspectionReport = shape({
  valid: bool,
  checkedAt: text,
  elapsedMs: version,
  issues: array(inspectionIssue),
  elements: array(inspectionElement),
});
const draftValidation = shape({
  draftRevision: version,
  modelRevision: text,
  baseVersion: version,
  report: inspectionReport,
});
const qualityCheck = shape({
  target: text,
  label: text,
  rule: text,
  status: text,
  violations: nullable(version),
  unit: text,
  examples: array(anything),
  examplesTruncated: bool,
  errorCode: nullable(text),
});
const qualityReportFields = shape({
  complete: bool,
  valid: nullable(bool),
  plannedChecks: version,
  completedChecks: version,
  elapsedMs: version,
  checks: array(qualityCheck),
});
/** 未完成检查只能返回未知结论，不能被页面当作检查通过。 @type {Check} */
const qualityReport = (value) =>
  qualityReportFields(value) &&
  object(value) &&
  value.complete === (value.valid !== null);
const draftQuality = shape({
  draftRevision: version,
  modelRevision: text,
  baseVersion: version,
  checkedAt: text,
  options: object,
  report: qualityReport,
});
const draftReviews = shape({
  draftRevision: version,
  modelRevision: nullable(text),
  validation: nullable(draftValidation),
  quality: nullable(draftQuality),
});
const draftPreviewFields = shape({
  draftRevision: version,
  modelRevision: text,
  baseVersion: version,
  target: member(["VERTEX", "EDGE"]),
  label: text,
  limit: version,
  mapping,
  columns: strings,
  rows: array(array(anything)),
  truncated: bool,
});
/** @type {Check} */
const draftPreview = (value) => draftPreviewFields(value) && rowWidths(value);
const versionComparison = shape({
  graph: text,
  beforeVersion: version,
  afterVersion: version,
  beforeModelRevision: nullable(text),
  afterModelRevision: nullable(text),
  changes: array(change),
});
const schemaVersions = shape({
  currentVersion: version,
  versions: array(shape({ version, current: bool })),
  nextBeforeVersion: nullable(version),
});
const cardInspection = shape({
  content: queryContent,
  boardRevision: version,
  cardId: text,
  queryId: text,
  queryRevision: version,
  latestRevision: version,
  query: inspection,
  confirmed: bool,
  executable: bool,
});
const querySummary = shape({
  id: text,
  revision: version,
  savedAt: text,
  name: text,
  mappingVersion: version,
});
/** @param {Check} item @param {string} [cursor] */
const page = (item, cursor = "nextAfter") =>
  shape({
    items: array(item),
    [cursor]: nullable(cursor === "nextBefore" ? version : text),
  });
/** @type {Check} */
const result = (value) => {
  return (
    shape({
      version,
      columns: strings,
      rows: array(array(anything)),
      truncated: bool,
    })(value) && rowWidths(value)
  );
};
const neighbors = shape({
  result,
  nextCursor: nullable(text),
  edges: version,
  neighbors: version,
  instanceId: optional(text),
});

/** 按真实API路径验证成功响应，不补默认值、不重试、不改写版本和发布证据。未知诊断接口保持独立合同。
 * @param {string} path @param {unknown} value @param {string} [method] @returns {unknown} */
export function decodeResponse(path, value, method = "GET") {
  const route = path.split("?")[0];
  // 与其他资源隔离，图名可以是 analysis，节点名也可以是 queries 等合法名称。
  const analysis =
    /^\/workbench\/api\/graphs\/[^/]+\/analysis(?:\/([^/]+)\/[^/]+(?:\/(results|cancel))?)?$/.exec(
      route,
    );
  if (analysis) {
    if (!analysis[1]) assertAnalysisListing(value);
    else if (analysis[2] === "results") assertAnalysisPage(value);
    else if (method === "DELETE") {
      if (!object(value) || value.deleted !== true)
        throw new Error("删除作业缺少成功确认，请按原标识核对");
    } else assertAnalysisStatus(value);
    return value;
  }
  if (/\/executions\/[^/]+\/summary$/.test(route))
    return assertExecutionSummary(value);
  /** @type {Check|undefined} */
  let check;
  if (route === "/workbench/api/bootstrap")
    check = shape({
      requiresAuthentication: bool,
      multiDatabaseEnabled: optional(bool),
    });
  else if (route === "/workbench/api/graphs")
    check = page(
      shape({
        graph: text,
        publishedVersion: version,
        draftRevision: version,
        draftBaseVersion: nullable(version),
        dashboardRevision: version,
      }),
    );
  else if (/^\/graphs\/[^/]+\/schema\/versions$/.test(route))
    check = schemaVersions;
  else if (/^\/graphs\/[^/]+\/schema(?:\/versions\/\d+)?$/.test(route))
    check = shape({ version, schema });
  else if (/\/exploration\/neighbors$/.test(route)) check = neighbors;
  else if (
    /\/query$|\/execute$|\/upgrade\/trial$|\/exploration\/(?:path|vertex)$/.test(
      route,
    )
  )
    check = result;
  else if (/\/catalog\/(catalogs|databases)$/.test(route))
    check = shape({
      items: array(shape({ name: text })),
      nextCursor: nullable(text),
    });
  else if (/\/catalog\/tables$/.test(route))
    check = array(shape({ name: text, type: text }));
  else if (/\/catalog\/tables\/[^/]+\/columns$/.test(route))
    check = array(
      shape({
        name: text,
        type: text,
        nullable: bool,
        key: text,
        description: text,
      }),
    );
  else if (/\/draft\/review$/.test(route)) check = draftReviews;
  else if (/\/draft\/validate$/.test(route)) check = draftValidation;
  else if (/\/draft\/preview$/.test(route)) check = draftPreview;
  else if (/\/draft\/quality$/.test(route)) check = draftQuality;
  else if (/\/draft$/.test(route)) check = document(draft);
  else if (/\/models\/[^/]+\/review$/.test(route)) check = draftReviews;
  else if (/\/versions\/\d+\/model$/.test(route))
    check = shape({ version, modelRevision: nullable(text), content: draft });
  else if (/\/versions\/comparison$/.test(route)) check = versionComparison;
  else if (/\/models\/[^/]+$/.test(route)) check = model;
  else if (/\/publications\/[^/]+\/prepare$/.test(route))
    check = shape({
      publicationId: text,
      modelRevision: text,
      draftRevision: version,
      expectedVersion: version,
    });
  else if (/\/publications\/[^/]+\/(?:review|reviews\/[^/]+)$/.test(route))
    check = review;
  else if (/\/publications\/[^/]+$/.test(route)) check = publication;
  else if (/\/publications$/.test(route)) check = page(publication);
  else if (/\/queries\/[^/]+\/history$/.test(route))
    check = page(querySummary, "nextBefore");
  else if (/\/queries\/[^/]+\/inspect$/.test(route)) check = inspection;
  else if (/\/queries\/[^/]+$/.test(route)) check = asset;
  else if (/\/queries$/.test(route)) check = page(querySummary);
  else if (/\/dashboards\/[^/]+\/cards\/[^/]+\/inspect$/.test(route))
    check = cardInspection;
  else if (/\/dashboards\/[^/]+\/cards\/[^/]+\/upgrade\/preview$/.test(route))
    check = shape({
      boardRevision: version,
      cardId: text,
      previous: asset,
      candidate: asset,
      inspection,
    });
  else if (
    /\/(?:dashboard|dashboards\/[^/]+)(?:\/cards\/[^/]+\/(?:confirm|upgrade))?$/.test(
      route,
    )
  )
    check = dashboard;
  else if (/\/dashboards$/.test(route))
    check = page(shape({ id: text, title: text, revision: version }));
  if (check && !check(value))
    throw new Error("响应字段不符合接口合同，请保留原操作标识并重新读取状态");
  return value;
}
