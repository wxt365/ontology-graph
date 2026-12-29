import type { LosslessNumber } from "lossless-json";
export type Version = number | LosslessNumber;
export type ExecutionState =
  | "RESERVED"
  | "RUNNING"
  | "CANCEL_REQUESTED"
  | "SUCCEEDED"
  | "FAILED"
  | "CANCELLED"
  | "CANCEL_UNCONFIRMED"
  | "EXPIRED";
export type ExecutionStatus = {
  instanceId: string;
  id: string;
  graph: string;
  path: string;
  state: ExecutionState;
  errorCode: string | null;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
};
export type SourceLocation = { catalog?: string; database?: string };
export type Mapping = SourceLocation & {
  table?: string | null;
  id?: string | null;
  from?: string | null;
  to?: string | null;
  src?: string | null;
  dst?: string | null;
  idColumns?: string[];
  srcColumns?: string[];
  dstColumns?: string[];
  properties: Record<string, string>;
};
export type Schema = {
  vertices: Record<string, Mapping>;
  edges: Record<string, Mapping>;
  identityLabels?: Record<string, string>;
};
export type PropertyInfo = {
  displayName?: string | null;
  type?: string | null;
  description?: string | null;
  unit?: string | null;
  enumValues?: string[] | null;
};
export type Appearance = {
  displayName?: string | null;
  description?: string | null;
  color?: string | null;
  x?: number | null;
  y?: number | null;
  cardinality?: string | null;
  /** 画布优先显示的业务属性，未配置时回退到标签和身份。 */
  displayProperty?: string | null;
  properties?: Record<string, PropertyInfo>;
};
export type Draft = {
  baseVersion: Version;
  schema: Schema;
  editor: {
    vertices: Record<string, Appearance>;
    edges: Record<string, Appearance>;
  };
  logical?: LogicalModel;
};
export type LogicalProperty = {
  displayName?: string | null;
  name?: string | null;
  column?: string | null;
  type?: string | null;
  description?: string | null;
  unit?: string | null;
  enumValues?: string[] | null;
};
export type LogicalElement = SourceLocation & {
  details: {
    name?: string | null;
    displayName?: string | null;
    description?: string | null;
    color?: string | null;
    x?: number | null;
    y?: number | null;
    displayProperty?: string | null;
  };
  table?: string | null;
  idColumns?: string[] | null;
  properties: Record<string, LogicalProperty>;
  candidateKeys: Record<
    string,
    { name?: string | null; columns?: string[] | null }
  >;
  selectedKey?: string | null;
  from?: string | null;
  to?: string | null;
  sourceColumns?: string[] | null;
  targetColumns?: string[] | null;
  identityParent?: string | null;
  inherits?: string | null;
  cardinality?: string | null;
};
export type LogicalModel = {
  formatVersion: number;
  vertices: Record<string, LogicalElement>;
  edges: Record<string, LogicalElement>;
};
export type Document<T> = { revision: Version; content: T };
export type Published = { version: Version; schema: Schema };
export type GraphInfo = {
  graph: string;
  publishedVersion: Version;
  draftRevision: Version;
  draftBaseVersion: Version | null;
  dashboardRevision: Version;
};
export type Result = {
  version: Version;
  columns: string[];
  rows: unknown[][];
  truncated: boolean;
};
export type Card = {
  id: string;
  title: string;
  graph: string;
  cypher: string | null;
  parameters: string;
  view: "text" | "table" | "graph";
  span: 6 | 12;
  height: number;
  queryId?: string;
  queryRevision?: Version;
  confirmedVersion?: Version;
  confirmedBinding?: string;
};
export type Dashboard = { title: string; cards: Card[] };
export const emptyDraft = (): Draft => ({
  baseVersion: 0,
  schema: { vertices: {}, edges: {}, identityLabels: {} },
  editor: { vertices: {}, edges: {} },
});
export type ModelRevision = {
  id: string;
  draftRevision: Version;
  content: Draft;
};
export type PublicationIntent = {
  publicationId: string;
  modelRevision: string;
  draftRevision: Version;
  expectedVersion: Version;
};
export type PublicationResult = {
  publicationId: string;
  modelRevision: string;
  expectedVersion: Version;
  status: "PREPARED" | "COMMITTED";
  version: Version | null;
};
/** 页面恢复证据；UNKNOWN只表示尚未确认，不能据此创建替代发布。 */
export type PublicationAttempt = {
  publicationId: string;
  modelRevision?: string;
  draftRevision?: Version;
  expectedVersion?: Version;
  status: "UNKNOWN" | "PREPARED" | "COMMITTED" | "REJECTED";
  version?: Version | null;
  currentVersion?: Version;
};
export type VersionModel = {
  version: Version;
  modelRevision: string | null;
  content: Draft;
};
export type QueryParameter = {
  type:
    | "STRING"
    | "INTEGER"
    | "DECIMAL"
    | "STRING_LIST"
    | "NUMBER_LIST"
    | "REACHABILITY_OPTIONS"
    | "WEIGHTED_PATH_OPTIONS"
    | "JACCARD_OPTIONS"
    | "CYCLE_OPTIONS";
  required: boolean;
  defaultJson?: string | null;
};
export type QueryContent = {
  name: string;
  description: string | null;
  cypher: string;
  parameters: Record<string, QueryParameter>;
};
export type QueryAsset = {
  id: string;
  revision: Version;
  savedAt: string;
  content: QueryContent;
  validation: {
    mappingVersion: Version;
    bindings: Schema;
    columnTypes: unknown;
  };
};
export type QuerySummary = {
  id: string;
  revision: Version;
  savedAt: string;
  name: string;
  mappingVersion: Version;
};
export type QueryInspection = {
  id: string;
  revision: Version;
  mappingVersion: Version;
  status: "READY" | "REVIEW_REQUIRED" | "NEEDS_REPAIR";
  message: string;
  bindingDigest: string | null;
  previous: QueryAsset["validation"];
  current: QueryAsset["validation"] | null;
};
export type BoardSummary = { id: string; title: string; revision: Version };
export type CardInspection = {
  content: QueryContent;
  boardRevision: Version;
  cardId: string;
  queryId: string;
  queryRevision: Version;
  latestRevision: Version;
  query: QueryInspection;
  confirmed: boolean;
  executable: boolean;
};
export type UpgradePreview = {
  boardRevision: Version;
  cardId: string;
  previous: QueryAsset;
  candidate: QueryAsset;
  inspection: QueryInspection;
};
export type ExecutionSource = {
  graph: string;
  cypher: string;
  parameters: Record<string, unknown>;
  query: { id: string; revision: Version } | null;
  startedAt: string;
  receivedAt: string;
  timeBasis: string;
  origin: {
    type: string;
    boardId?: string;
    boardRevision?: Version;
    cardId?: string;
  };
};
export type PublicationChange = {
  path: string;
  category: string;
  operation: string;
  before: unknown;
  after: unknown;
  risky: boolean;
};
export type PublicationReview = {
  digest: string;
  report: {
    publicationId: string;
    modelRevision: string;
    draftRevision: Version;
    expectedVersion: Version;
    currentVersion: Version;
    reviewedAt: string;
    inventoryDigest: string;
    complete: boolean;
    canCommit: boolean;
    requiresAcknowledgement: boolean;
    validation: {
      valid: boolean;
      issues: { message: string }[];
      elements: { issues: { message: string }[]; properties: unknown[] }[];
    };
    changes: PublicationChange[];
    externalChanges: PublicationChange[];
    assets: {
      queryId: string;
      revision: Version;
      name: string;
      currentStatus: string;
      candidateStatus: string;
      reason: string;
      changes: PublicationChange[];
    }[];
    cards: {
      boardGraph: string;
      boardId: string;
      boardRevision: Version;
      cardId: string;
      title: string;
      queryId: string | null;
      queryRevision: Version | null;
      currentStatus: string;
      candidateStatus: string;
      reason: string;
    }[];
    columnTypes: unknown;
  };
};

/** 查询结果中的实例元素；身份只使用服务端elementId。 */
export type GraphVertex = {
  type: "vertex";
  elementId: string;
  id?: unknown;
  labels?: string[];
  properties?: Record<string, unknown>;
};
export type GraphEdge = {
  type: "edge";
  elementId: string;
  source: string;
  target: string;
  label: string;
  properties?: Record<string, unknown>;
};
export type CanvasElement = {
  data: {
    id: string;
    label?: string;
    value: unknown;
    stub?: boolean;
    color?: string;
    source?: string;
    target?: string;
    provenance?: { batches: string[]; propertyBatch: string | null };
  };
  position?: { x: number; y: number };
};

export type SourceColumn = {
  name: string;
  type: string;
  nullable: boolean;
  key: string;
  description: string;
};
export type SourceMappingInput = SourceLocation & {
  kind: "vertices" | "edges";
  table: string;
  label: string;
  idColumns: string[];
  properties: { name: string; column: string }[];
  from: string;
  to: string;
  srcColumns: string[];
  dstColumns: string[];
};

export type CanvasBatch = {
  id: string;
  graph: string;
  version: Version;
  title: string;
  at: string;
  request?: unknown;
  rows: unknown[][];
  bytes: number;
};

export type QueryExecutionSummary = {
  schemaVersion: Version;
  mode: string;
  reason: string;
  outcome: string;
  stage: string;
  elapsedMs: Version;
  stageMs: Record<string, Version>;
  backfillMs: Version | null;
  sqlAttempts: Version;
  sqlExecutions: Version;
  jdbcRows: Version;
  work: Record<string, Version>;
  omittedLayers: Version;
  layers: {
    sequence: Version;
    segment: Version;
    depth: Version;
    inputVertices: Version;
    recordKind: string;
    adjacencyBatches: Version;
    adjacencyRecords: Version;
    completed: boolean;
    targetFound: boolean;
  }[];
  failure: {
    code: string;
    stage: string;
    layer: Version | null;
    limit: {
      constraint: string;
      maximum: Version;
      observed: Version | null;
    } | null;
  } | null;
  returnedRows: Version | null;
  resultTruncated: boolean | null;
  dorisScannedRows: Version | null;
  profiledStatements: Version;
  profileStatus: string;
};
export type ExecutionSummaryData = {
  execution: ExecutionStatus;
  query: QueryExecutionSummary | null;
};

/** 节点持久异步WCC作业，不与在线查询执行账本混用。 */
export type WccProjection = {
  mappingVersion: Version;
  vertexLabels: string[];
  relationshipTypes: string[];
  sourceVersion?: string | null;
};
export type AnalysisJobStatus = {
  id: string;
  graph: string;
  ownerNode: string;
  ownerInstance: string;
  projection: WccProjection;
  submittedAt: string;
  updatedAt: string;
  expiresAt: string | null;
  state: string;
  progress: {
    vertices: Version;
    edges: Version;
    sqlExecutions: Version;
    jdbcRows: Version;
    workBytes: Version;
    stageMs: Record<string, Version>;
  };
  failure: {
    code: string;
    constraint: string | null;
    maximum: Version | null;
    observed: Version | null;
  } | null;
  resultRows: Version | null;
  resultBytes: Version | null;
  components: Version | null;
  inputDigest: string | null;
  mappingDigest: string | null;
  consistency: string | null;
};
export type AnalysisJobListing = {
  ownerNode: string;
  instanceId: string;
  availableNodes: string[];
  items: AnalysisJobStatus[];
  nextAfter: string | null;
};
export type AnalysisJobPage = {
  columns: string[];
  rows: unknown[][];
  nextAfter: string | null;
  inputDigest: string;
  mappingVersion: Version;
};
