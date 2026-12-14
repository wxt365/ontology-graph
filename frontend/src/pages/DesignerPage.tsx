import { WorkspaceDrawer } from "../components/WorkspaceDrawer";
import { SourceMappingBuilder } from "../components/SourceMappingBuilder";
import { addSourceMapping, mappingKeys } from "../model/source-mapping.mjs";
import { LogicalEditor } from "../components/LogicalEditor";
import { migrateLogical } from "../model/logical.mjs";
import { useEffect, useMemo, useState } from "react";
import { parse } from "lossless-json";
import { Save, Upload, Undo2, Redo2, Plus, Trash2 } from "lucide-react";
import { api, ApiError, pretty, resource } from "../model/client";
import { useDraftEditor } from "../model/workflows/useDraftEditor";
import { usePublicationFlow } from "../model/workflows/usePublicationFlow";
import type {
  Draft,
  Published,
  Mapping,
  Appearance,
} from "../model/types";
import { undo, redo } from "../model/history.mjs";
import { modelElements } from "../model/graph.mjs";
import { assertDraft } from "../model/draft.mjs";
import { DraftReview } from "../components/DraftReview";
import { PublicationHistory } from "../components/PublicationHistory";
import { GraphCanvas } from "../components/GraphCanvas";
import { PublicationReview } from "../components/PublicationReview";
import { DraftReconciliation } from "../components/DraftReconciliation";

type Props = {
  graph: string;
  onSaved: () => void;
  onDirty: (value: boolean) => void;
};
const validName = (name: string) => /^[A-Za-z_][A-Za-z_0-9]{0,127}$/.test(name);
export function DesignerPage({ graph, onSaved, onDirty }: Props) {
  const editor = useDraftEditor(graph, onSaved);
  const { history, setHistory, value, revision, setRevision, saved, setSaved,
    busy, setBusy, ready, message, setMessage, failure, setFailure,
    selected, setSelected, jsonText, setJsonText, mode, setMode, dirty,
    update, load, reviewDraft } = editor;
  const { attempt, review, publicationRefresh, clearReview, endRecovery,
    action, checkPublication, retryPublication, restoreModel, confirmReview } = usePublicationFlow(graph, editor, onSaved);
  const [newName, setNewName] = useState("");
  const [kind, setKind] = useState<"vertices" | "edges">("vertices");
  const [reconciling, setReconciling] = useState(false);
  const [sourceOpen, setSourceOpen] = useState(false),
    [sourceKind, setSourceKind] = useState<"vertices" | "edges">("vertices"),
    [sourcePending, setSourcePending] = useState(false),
    [sourceSession, setSourceSession] = useState(0);
  const [tool, setTool] = useState<
    "check" | "history" | "reconcile" | "more" | null
  >(null);
  const blocked = busy || !ready || reconciling;
  useEffect(() => {
    onDirty(dirty || reconciling || sourcePending);
  }, [dirty, reconciling, sourcePending, onDirty]);
  function add() {
    if (!validName(newName) || Object.hasOwn(value.schema[kind], newName)) {
      setFailure("技术名称须为字母或下划线开头的合法标识符，且同类中唯一");
      return;
    }
    const mapping: Mapping = {
      table: "",
      id: "",
      properties: {},
      ...(kind === "edges" ? { from: "", to: "", src: "", dst: "" } : {}),
    };
    update({
      ...value,
      schema: {
        ...value.schema,
        [kind]: { ...value.schema[kind], [newName]: mapping },
      },
    });
    setSelected({ kind, label: newName });
    setNewName("");
  }
  function changeMapping(mapping: Mapping) {
    if (!selected) return;
    const appearance = value.editor[selected.kind][selected.label];
    const properties = Object.fromEntries(
      Object.entries(appearance?.properties ?? {}).filter(([name]) =>
        Object.hasOwn(mapping.properties, name),
      ),
    );
    update({
      ...value,
      schema: {
        ...value.schema,
        [selected.kind]: {
          ...value.schema[selected.kind],
          [selected.label]: mapping,
        },
      },
      editor: {
        ...value.editor,
        [selected.kind]: {
          ...value.editor[selected.kind],
          ...(appearance
            ? { [selected.label]: { ...appearance, properties } }
            : {}),
        },
      },
    });
  }
  function changeAppearance(appearance: Appearance) {
    if (!selected) return;
    update({
      ...value,
      editor: {
        ...value.editor,
        [selected.kind]: {
          ...value.editor[selected.kind],
          [selected.label]: appearance,
        },
      },
    });
  }
  function remove() {
    if (
      !selected ||
      !window.confirm(
        `删除 ${selected.label}？引用该顶点的边和共享身份需要一并检查。`,
      )
    )
      return;
    const next = parse(pretty(value)) as Draft;
    delete next.schema[selected.kind][selected.label];
    delete next.editor[selected.kind][selected.label];
    if (selected.kind === "vertices") {
      delete next.schema.identityLabels?.[selected.label];
      for (const [label, target] of Object.entries(
        next.schema.identityLabels ?? {},
      ))
        if (target === selected.label)
          delete next.schema.identityLabels![label];
    }
    update(next);
    setSelected(null);
  }
  const elements = useMemo(() => modelElements(value), [value]);
  const mapping = selected ? value.schema[selected.kind][selected.label] : null;
  function openSource(kind: "vertices" | "edges") {
    if (kind !== sourceKind) {
      if (
        sourcePending &&
        !window.confirm("另一类映射尚未添加到草稿，放弃本次向导配置并继续？")
      )
        return;
      setSourceKind(kind);
      setSourcePending(false);
      setSourceSession((session) => session + 1);
    }
    setSourceOpen(true);
  }
  return (
    <div className="designer">
      <div className="toolbar model-toolbar">
        <div>
          <h2>编辑图模型</h2>
          <span className="version">
            草稿 revision {String(revision)} · 基准 version{" "}
            {String(value.baseVersion)}
            {dirty ? " · 未保存" : ""}
          </span>
        </div>
        <div className="actions">
          <button
            disabled={blocked || !history.past.length}
            onClick={() => setHistory(undo)}
            title="撤销"
          >
            <Undo2 />
          </button>
          <button
            disabled={blocked || !history.future.length}
            onClick={() => setHistory(redo)}
            title="重做"
          >
            <Redo2 />
          </button>
          <button
            disabled={blocked || mode === "json"}
            onClick={() => void action(false)}
          >
            <Save />
            保存草稿
          </button>
          <button
            className="primary"
            disabled={blocked || mode === "json"}
            onClick={() => {
              if (
                window.confirm(
                  "将整个图映射发布到查询服务？服务端将校验表列、键与端点类型，失败不会替换当前版本。",
                )
              )
                void action(true);
            }}
          >
            <Upload />
            校验并发布
          </button>
        </div>
      </div>
      {failure && tool === null && (
        <p role="alert" className="error">
          {failure}
        </p>
      )}
      {message && tool === null && (
        <p role="status" className="notice">
          {message}
        </p>
      )}
      {attempt && (
        <section
          className="panel publication-recovery"
          aria-label="当前发布恢复"
        >
          <div>
            <strong>
              {attempt.status === "COMMITTED"
                ? `本次已提交 version ${attempt.version}${attempt.currentVersion != null && String(attempt.currentVersion) !== String(attempt.version) ? ` · 观察到当前 version ${attempt.currentVersion}` : ""}`
                : attempt.status === "REJECTED"
                  ? "本次发布已拒绝"
                  : "发布结果待确认"}
            </strong>
            <p className="subtle">
              发布标识 <code>{attempt.publicationId}</code>
              {attempt.modelRevision && (
                <> · 模型 {attempt.modelRevision.slice(0, 16)}…</>
              )}
            </p>
          </div>
          <div className="actions">
            <button
              disabled={blocked}
              onClick={() => void checkPublication(attempt.publicationId)}
            >
              查询原提交结果
            </button>
            <button
              disabled={blocked}
              onClick={() => void retryPublication(attempt)}
            >
              按原标识重试
            </button>
            <button
              disabled={blocked}
              onClick={() => {
                if (
                  window.confirm(
                    "结束本次页面恢复？发布记录仍保留，结果未知的请求仍可能已提交，新发布继续检查原基准版本。",
                  )
                ) {
                  endRecovery();
                }
              }}
            >
              结束本次恢复
            </button>
          </div>
        </section>
      )}
      {review && (
        <PublicationReview
          key={review.digest}
          value={review}
          disabled={blocked}
          changed={
            dirty || String(revision) !== String(review.report.draftRevision)
          }
          onConfirm={(ack) => void confirmReview(ack)}
        />
      )}
      <div className="workspace-toolstrip" aria-label="模型工具">
        <div className="actions">
          <button
            disabled={blocked || mode === "json"}
            onClick={() => openSource("vertices")}
          >
            从表添加顶点
          </button>
          <button
            disabled={
              blocked ||
              mode === "json" ||
              !Object.values(value.schema.vertices).some(
                (vertex) => vertex.table && mappingKeys(vertex).length,
              )
            }
            title="先为至少一个顶点配置来源表和身份键"
            onClick={() => openSource("edges")}
          >
            从表添加边
          </button>
        </div>
        <div className="actions">
          <button onClick={() => setTool("check")}>检查与预览</button>
          <button onClick={() => setTool("history")}>版本历史</button>
          <button onClick={() => setTool("reconcile")}>冲突与副本</button>
          <button onClick={() => setTool("more")}>更多操作</button>
        </div>
      </div>
      {ready && !Object.keys(value.schema.vertices).length && (
        <p className="notice">
          先从 Doris
          表或视图添加顶点，选择身份键和属性；再添加边、检查样例并发布。也可以在下方手工编辑。
        </p>
      )}
      {sourcePending && !sourceOpen && (
        <p className="notice">
          有尚未添加到草稿的{sourceKind === "vertices" ? "顶点" : "边"}
          配置，收起时已保留。{" "}
          <button onClick={() => setSourceOpen(true)}>继续配置映射</button>
        </p>
      )}
      <WorkspaceDrawer
        open={sourceOpen}
        title={sourceKind === "vertices" ? "从表添加顶点" : "从表添加边"}
        onClose={() => setSourceOpen(false)}
      >
        <SourceMappingBuilder
          key={`${sourceKind}/${sourceSession}`}
          kind={sourceKind}
          open={sourceOpen}
          disabled={blocked || mode === "json"}
          vertices={value.schema.vertices}
          onDirty={setSourcePending}
          onDiscard={() => {
            setSourceOpen(false);
            setSourcePending(false);
            setSourceSession((session) => session + 1);
          }}
          onAdd={(input, columns) => {
            const next = addSourceMapping(value, input, columns) as Draft;
            update(next);
            if (!next.logical)
              setSelected({ kind: input.kind, label: input.label });
            setSourceOpen(false);
            setSourcePending(false);
            setSourceSession((session) => session + 1);
            setFailure("");
            setMessage(
              `已添加${input.kind === "vertices" ? "顶点" : "边"} ${input.label} · 尚未保存。可继续从表添加，再打开“检查与预览”查看样例，最后校验并发布。`,
            );
          }}
        />
      </WorkspaceDrawer>
      {reconciling && tool !== "reconcile" && (
        <p className="notice">
          草稿对照尚未结束，原编辑已保留{" "}
          <button onClick={() => setTool("reconcile")}>继续处理草稿对照</button>
        </p>
      )}
      <WorkspaceDrawer
        open={tool !== null}
        title={
          tool === "check"
            ? "检查与预览"
            : tool === "history"
              ? "版本历史"
              : tool === "reconcile"
                ? "冲突与副本"
                : "更多操作"
        }
        onClose={() => setTool(null)}
      >
        {failure && (
          <p className="error" role="alert">
            {failure}
          </p>
        )}
        {message && (
          <p className="notice" role="status">
            {message}
          </p>
        )}
        <div hidden={tool !== "more"} className="model-more-actions">
          {" "}
          <button
            disabled={busy || reconciling}
            onClick={() => {
              if (!dirty || window.confirm("放弃当前未保存编辑并重新读取？"))
                void load();
            }}
          >
            重读草稿
          </button>
          <button
            disabled={blocked || mode === "json"}
            onClick={() => {
              setBusy(true);
              setFailure("");
              api<Published>(`/graphs/${graph}/schema`)
                .then((p) =>
                  setMessage(
                    `当前发布 version ${p.version} · 草稿基准 version ${value.baseVersion}${String(p.version) !== String(value.baseVersion) ? " · 版本已变化，请先对照处理" : ""}`,
                  ),
                )
                .catch((e) => setFailure(e.message))
                .finally(() => setBusy(false));
            }}
          >
            核对发布版本
          </button>
          {!value.logical && (
            <button
              disabled={blocked || mode === "json"}
              onClick={() => {
                if (
                  window.confirm(
                    "转换为独立逻辑模型？将为元素、属性和候选键分配稳定标识，保留原映射与说明；之后在逻辑模型表单中编辑。",
                  )
                ) {
                  try {
                    const next = migrateLogical(value);
                    update(next);
                    setSelected(null);
                    setJsonText(pretty(next));
                    setMode("form");
                    setTool(null);
                  } catch (e) {
                    setFailure((e as Error).message);
                  }
                }
              }}
            >
              启用独立逻辑模型
            </button>
          )}
        </div>
        <div hidden={tool !== "check"}>
          {" "}
          <DraftReview
            expanded={tool === "check"}
            graph={graph}
            value={value}
            revision={revision}
            dirty={dirty}
            disabled={blocked || mode === "json"}
            onRun={reviewDraft}
          />
        </div>
        <div hidden={tool !== "history"}>
          {" "}
          <PublicationHistory
            expanded={tool === "history"}
            graph={graph}
            refresh={publicationRefresh}
            disabled={blocked}
            onCheck={(id) => {
              setTool(null);
              void checkPublication(id);
            }}
            onRetry={(record) => {
              setTool(null);
              void retryPublication(record);
            }}
            onRestore={(source) => {
              setTool(null);
              void restoreModel(source);
            }}
          />
        </div>
        <div hidden={tool !== "reconcile"}>
          {" "}
          <DraftReconciliation
            expanded={tool === "reconcile"}
            graph={graph}
            base={parse(saved) as Draft}
            local={value}
            revision={revision}
            disabled={busy || !ready || mode === "json"}
            onLock={setReconciling}
            onSaved={onSaved}
            onApply={(next, remote) => {
              setTool(null);
              update(next);
              setRevision(remote.revision);
              setSaved(pretty(remote.content));
              setJsonText(pretty(next));
              setMode("form");
              setSelected(null);
              clearReview();
              setFailure("");
            }}
          />
        </div>
      </WorkspaceDrawer>
      {value.logical ? (
        <LogicalEditor
          value={value}
          disabled={blocked}
          onChange={update}
          mode={mode}
          onMode={setMode}
          jsonText={jsonText}
          onJsonText={setJsonText}
          onError={setFailure}
        />
      ) : (
        <div className="designer-columns">
          <aside className="panel model-list">
            <h3>点 / 边</h3>
            <fieldset disabled={blocked}>
              <div className="add-label">
                <select
                  aria-label="元素种类"
                  value={kind}
                  onChange={(e) => setKind(e.target.value as typeof kind)}
                >
                  <option value="vertices">顶点</option>
                  <option value="edges">边</option>
                </select>
                <input
                  aria-label="新元素技术名称"
                  value={newName}
                  onChange={(e) => setNewName(e.target.value)}
                  placeholder="技术名称"
                />
                <button onClick={add} aria-label="添加元素">
                  <Plus />
                </button>
              </div>
            </fieldset>
            {(["vertices", "edges"] as const).map((group) => (
              <div key={group}>
                <h4>
                  {group === "vertices" ? "Vertex" : "Edge"} ·{" "}
                  {Object.keys(value.schema[group]).length}
                </h4>
                {Object.keys(value.schema[group]).map((label) => (
                  <button
                    key={label}
                    className={`model-item ${selected?.kind === group && selected.label === label ? "selected" : ""}`}
                    onClick={() => setSelected({ kind: group, label })}
                  >
                    <span>
                      {value.editor[group][label]?.displayName || label}
                    </span>
                    <code>{label}</code>
                  </button>
                ))}
              </div>
            ))}
          </aside>
          <section className="panel model-canvas">
            <GraphCanvas
              elements={elements}
              model
              disabled={blocked || mode === "json"}
              onPositions={(positions) => {
                if (blocked || mode === "json" || !positions.length) return;
                const vertices = { ...value.editor.vertices };
                for (const { id, x, y } of positions) {
                  const label = id.slice(2);
                  vertices[label] = { ...vertices[label], x, y };
                }
                update({ ...value, editor: { ...value.editor, vertices } });
              }}
              onPosition={(id, x, y) => {
                if (blocked || mode === "json") return;
                const label = id.slice(2);
                update({
                  ...value,
                  editor: {
                    ...value.editor,
                    vertices: {
                      ...value.editor.vertices,
                      [label]: { ...value.editor.vertices[label], x, y },
                    },
                  },
                });
              }}
            />
            <p className="subtle">
              画布展示标签关系；拖动节点保存布局。未绑定端点的边在右侧完成映射后显示
            </p>
          </section>
          <section className="panel mapping-panel">
            <div className="tabs">
              <button
                disabled={blocked}
                className={mode === "form" ? "selected" : ""}
                onClick={() => {
                  if (
                    mode === "json" &&
                    jsonText !== pretty(value) &&
                    !window.confirm("放弃尚未应用的 JSON 编辑？")
                  )
                    return;
                  setMode("form");
                }}
              >
                映射表单
              </button>
              <button
                disabled={blocked}
                className={mode === "json" ? "selected" : ""}
                onClick={() => {
                  setJsonText(pretty(value));
                  setMode("json");
                }}
              >
                完整 JSON
              </button>
            </div>
            {mode === "json" ? (
              <>
                <p className="subtle">
                  含 schema 与
                  editor；应用后保存。发布会冻结完整模型，查询执行只使用 schema
                </p>
                <textarea
                  aria-label="草稿 JSON"
                  className="code full-json"
                  value={jsonText}
                  onChange={(e) => setJsonText(e.target.value)}
                  disabled={blocked}
                />
                <button
                  disabled={blocked}
                  onClick={() => {
                    try {
                      const next = assertDraft(parse(jsonText)) as Draft;
                      if (
                        !next?.schema?.vertices ||
                        !next.schema.edges ||
                        !next.editor?.vertices ||
                        !next.editor.edges ||
                        next.baseVersion == null
                      )
                        throw new Error(
                          "必须包含 baseVersion、schema 和 editor 对象",
                        );
                      update(next);
                      setJsonText(pretty(next));
                      setMode("form");
                      setFailure("");
                    } catch (e) {
                      setFailure((e as Error).message);
                    }
                  }}
                >
                  应用 JSON
                </button>
              </>
            ) : selected && mapping ? (
              <fieldset disabled={blocked}>
                <div className="panel-title">
                  <h3>{selected.label}</h3>
                  <button
                    onClick={remove}
                    className="danger"
                    aria-label="删除当前元素"
                  >
                    <Trash2 />
                  </button>
                </div>
                <MappingEditor
                  mapping={mapping}
                  edge={selected.kind === "edges"}
                  vertices={Object.keys(value.schema.vertices)}
                  onChange={changeMapping}
                />
                {selected.kind === "vertices" && (
                  <label>
                    共享身份主标签
                    <select
                      value={
                        value.schema.identityLabels?.[selected.label] ?? ""
                      }
                      onChange={(e) => {
                        const labels = { ...value.schema.identityLabels };
                        if (e.target.value)
                          labels[selected.label] = e.target.value;
                        else delete labels[selected.label];
                        update({
                          ...value,
                          schema: { ...value.schema, identityLabels: labels },
                        });
                      }}
                    >
                      <option value="">独立身份</option>
                      {Object.keys(value.schema.vertices)
                        .filter((l) => l !== selected.label)
                        .map((l) => (
                          <option key={l}>{l}</option>
                        ))}
                    </select>
                  </label>
                )}
                <AppearanceEditor
                  value={value.editor[selected.kind][selected.label] ?? {}}
                  edge={selected.kind === "edges"}
                  onChange={changeAppearance}
                  mapping={mapping}
                />
              </fieldset>
            ) : (
              <p className="empty">选择一个顶点或边配置映射</p>
            )}
          </section>
        </div>
      )}
    </div>
  );
}
function MappingEditor({
  mapping,
  edge,
  vertices,
  onChange,
}: {
  mapping: Mapping;
  edge: boolean;
  vertices: string[];
  onChange: (mapping: Mapping) => void;
}) {
  const [tables, setTables] = useState<{ name: string; type: string }[]>([]),
    [columns, setColumns] = useState<{ name: string; type: string }[]>([]),
    [error, setError] = useState(""),
    [name, setName] = useState("");
  const table = mapping.table ?? "";
  useEffect(() => {
    let active = true;
    setError("");
    setColumns([]);
    if (table)
      api<{ name: string; type: string }[]>(
        `/workbench/api/catalog/tables/${encodeURIComponent(table)}/columns`,
      )
        .then((v) => {
          if (active) setColumns(v);
        })
        .catch((e) => {
          if (active) setError(e.message);
        });
    return () => {
      active = false;
    };
  }, [table]);
  async function browse() {
    try {
      setTables(
        await api(
          `/workbench/api/catalog/tables?limit=100&search=${encodeURIComponent(table)}`,
        ),
      );
      setError("");
    } catch (e) {
      setError((e as Error).message);
    }
  }
  function key(field: "id" | "src" | "dst") {
    const plural = `${field}Columns` as
      "idColumns" | "srcColumns" | "dstColumns";
    const composite = mapping[plural] != null;
    return (
      <div className="key-field" key={field}>
        <label>
          {field === "id"
            ? "身份键"
            : field === "src"
              ? "源端点键"
              : "目标端点键"}
          <input
            aria-label={field + " 键列"}
            list="catalog-columns"
            value={
              composite ? mapping[plural]!.join(",") : (mapping[field] ?? "")
            }
            onChange={(e) => {
              const next = { ...mapping };
              if (composite)
                next[plural] = e.target.value.split(",").map((v) => v.trim());
              else next[field] = e.target.value;
              onChange(next);
            }}
            placeholder={composite ? "按顺序填写列，用逗号分隔" : "列名"}
          />
        </label>
        <label className="check">
          <input
            type="checkbox"
            checked={composite}
            onChange={(e) => {
              const next = { ...mapping };
              if (e.target.checked) {
                next[plural] = [mapping[field] ?? ""];
                delete next[field];
              } else {
                next[field] = mapping[plural]?.[0] ?? "";
                delete next[plural];
              }
              onChange(next);
            }}
          />
          复合键（1～8 列）
        </label>
      </div>
    );
  }
  return (
    <>
      <label>
        Doris 表 / 视图
        <div className="inline">
          <input
            aria-label="Doris 表或视图"
            list="catalog-tables"
            value={table}
            onChange={(e) => onChange({ ...mapping, table: e.target.value })}
          />
          <button onClick={() => void browse()}>查找</button>
        </div>
      </label>
      <datalist id="catalog-tables">
        {tables.map((v) => (
          <option key={v.name} value={v.name}>
            {v.type}
          </option>
        ))}
      </datalist>
      <datalist id="catalog-columns">
        {columns.map((v) => (
          <option key={v.name} value={v.name}>
            {v.type}
          </option>
        ))}
      </datalist>
      {error && <p className="error">{error}</p>}
      {key("id")}
      {edge && (
        <>
          <label>
            源顶点标签
            <select
              aria-label="源顶点标签"
              value={mapping.from ?? ""}
              onChange={(e) => onChange({ ...mapping, from: e.target.value })}
            >
              <option value="">请选择</option>
              {vertices.map((v) => (
                <option key={v}>{v}</option>
              ))}
            </select>
          </label>
          {key("src")}
          <label>
            目标顶点标签
            <select
              aria-label="目标顶点标签"
              value={mapping.to ?? ""}
              onChange={(e) => onChange({ ...mapping, to: e.target.value })}
            >
              <option value="">请选择</option>
              {vertices.map((v) => (
                <option key={v}>{v}</option>
              ))}
            </select>
          </label>
          {key("dst")}
        </>
      )}
      <h4>属性映射</h4>
      {Object.entries(mapping.properties).map(([property, column]) => (
        <div className="property-row" key={property}>
          <code>{property}</code>
          <input
            aria-label={`属性 ${property} 源列`}
            list="catalog-columns"
            value={column}
            onChange={(e) =>
              onChange({
                ...mapping,
                properties: {
                  ...mapping.properties,
                  [property]: e.target.value,
                },
              })
            }
          />
          <button
            aria-label={`删除属性 ${property}`}
            onClick={() => {
              const properties = { ...mapping.properties };
              delete properties[property];
              onChange({ ...mapping, properties });
            }}
          >
            移除
          </button>
        </div>
      ))}
      <div className="inline">
        <input
          aria-label="新属性名称"
          placeholder="属性技术名称"
          value={name}
          onChange={(e) => setName(e.target.value)}
        />
        <button
          onClick={() => {
            if (!validName(name) || Object.hasOwn(mapping.properties, name)) {
              setError("属性名不合法或已存在");
              return;
            }
            onChange({
              ...mapping,
              properties: { ...mapping.properties, [name]: "" },
            });
            setName("");
            setError("");
          }}
        >
          添加属性
        </button>
      </div>
      {columns.length > 0 && (
        <details>
          <summary>源列及物理类型 · {columns.length}</summary>
          {columns.map((c) => (
            <div className="source-column" key={c.name}>
              <code>{c.name}</code>
              <span>{c.type}</span>
            </div>
          ))}
        </details>
      )}
    </>
  );
}
function AppearanceEditor({
  value,
  edge,
  onChange,
  mapping,
}: {
  value: Appearance;
  edge: boolean;
  onChange: (v: Appearance) => void;
  mapping: Mapping;
}) {
  return (
    <>
      <details className="mapping-secondary">
        <summary>显示名称与说明</summary>
        <label>
          显示名称
          <input
            value={value.displayName ?? ""}
            onChange={(e) =>
              onChange({ ...value, displayName: e.target.value })
            }
          />
        </label>
        <label>
          说明
          <textarea
            value={value.description ?? ""}
            onChange={(e) =>
              onChange({ ...value, description: e.target.value })
            }
          />
        </label>
        <label>
          颜色
          <input
            type="color"
            value={value.color ?? "#126e65"}
            onChange={(e) => onChange({ ...value, color: e.target.value })}
          />
        </label>
        {edge && (
          <label>
            关系基数（说明）
            <select
              value={value.cardinality ?? ""}
              onChange={(e) =>
                onChange({ ...value, cardinality: e.target.value || undefined })
              }
            >
              <option value="">未声明</option>
              {["one-to-one", "one-to-many", "many-to-one", "many-to-many"].map(
                (v) => (
                  <option key={v}>{v}</option>
                ),
              )}
            </select>
          </label>
        )}
      </details>
      <details className="mapping-secondary">
        <summary>属性期望类型</summary>
        {Object.keys(mapping.properties).map((name) => (
          <label key={name}>
            {name} 期望类型
            <select
              value={value.properties?.[name]?.type ?? "unknown"}
              onChange={(e) =>
                onChange({
                  ...value,
                  properties: {
                    ...value.properties,
                    [name]: {
                      ...value.properties?.[name],
                      type: e.target.value,
                    },
                  },
                })
              }
            >
              {[
                "unknown",
                "string",
                "integer",
                "decimal",
                "double",
                "boolean",
                "date",
                "datetime",
                "enum",
              ].map((v) => (
                <option key={v}>{v}</option>
              ))}
            </select>
          </label>
        ))}
        <p className="subtle">
          期望类型不转换源数据，与 Doris
          类型不兼容时发布会拒绝。基数和枚举值范围仅作说明
        </p>
      </details>
    </>
  );
}
