import { useEffect, useMemo, useState } from "react";
import type { ElementDefinition } from "cytoscape";
import { parse } from "lossless-json";
import { api, pretty } from "../model/client";
import { randomId } from "../model/ids.mjs";
import { assertDraft } from "../model/draft.mjs";
import {
  logicalDraft,
  logicalProjection,
  emptyLogicalElement,
  emptyLogicalProperty,
} from "../model/logical.mjs";
import type {
  Draft,
  LogicalElement,
  LogicalProperty,
  LogicalModel,
} from "../model/types";
import { GraphCanvas } from "./GraphCanvas";

type Group = "vertices" | "edges";
/** 逻辑UUID是编辑索引，改技术名称只改变投影；所有未命名内容继续留在草稿和修订中。 */
export function LogicalEditor({
  value,
  disabled,
  onChange,
  mode,
  onMode,
  jsonText,
  onJsonText,
  onError,
}: {
  value: Draft;
  disabled: boolean;
  onChange: (draft: Draft) => void;
  mode: "form" | "json";
  onMode: (mode: "form" | "json") => void;
  jsonText: string;
  onJsonText: (value: string) => void;
  onError: (message: string) => void;
}) {
  const model = value.logical!;
  const [selected, setSelected] = useState<{ kind: Group; id: string } | null>(
    null,
  );
  const [kind, setKind] = useState<Group>("vertices");
  const projection = useMemo(() => logicalProjection(model), [model]);
  function update(next: LogicalModel) {
    try {
      onChange(logicalDraft(value.baseVersion, next) as Draft);
      onError("");
    } catch (e) {
      onError((e as Error).message);
    }
  }
  function element(next: LogicalElement) {
    if (selected)
      update({
        ...model,
        [selected.kind]: { ...model[selected.kind], [selected.id]: next },
      });
  }
  const current = selected ? model[selected.kind][selected.id] : null;
  const elements = useMemo(() => {
    const nodes = Object.entries(model.vertices).map(([id, e], i) => ({
      data: {
        id: "v:" + id,
        label: e.details.displayName || e.details.name || "未命名顶点",
        color: e.details.color || "#126e65",
        value: { logicalId: id, ...e },
      },
      position:
        e.details.x != null && e.details.y != null
          ? { x: Number(e.details.x), y: Number(e.details.y) }
          : { x: 120 + (i % 3) * 240, y: 120 + Math.floor(i / 3) * 160 },
    }));
    const edges: ElementDefinition[] = [];
    for (const [id, e] of Object.entries(model.edges))
      if (e.from && e.to && model.vertices[e.from] && model.vertices[e.to])
        edges.push({
          data: {
            id: "e:" + id,
            source: "v:" + e.from,
            target: "v:" + e.to,
            label: e.details.displayName || e.details.name || "未命名关系",
            value: { logicalId: id, ...e },
          },
        });
    for (const [id, e] of Object.entries(model.vertices))
      for (const [ref, title] of [
        [e.inherits, "继承说明"],
        [e.identityParent, "共享身份"],
      ] as const)
        if (ref && model.vertices[ref])
          edges.push({
            data: {
              id: `note:${title}:${id}`,
              source: "v:" + id,
              target: "v:" + ref,
              label: title,
              relationKind: title === "继承说明" ? "inheritance" : "identity",
              value: { logicalId: id, kind: title, target: ref },
            },
          });
    return [...nodes, ...edges];
  }, [model]);
  function position(positions: { id: string; x: number; y: number }[]) {
    const vertices = { ...model.vertices };
    for (const { id, x, y } of positions) {
      const key = id.slice(2);
      if (vertices[key])
        vertices[key] = {
          ...vertices[key],
          details: { ...vertices[key].details, x, y },
        };
    }
    update({ ...model, vertices });
  }
  return (
    <section aria-label="独立逻辑模型编辑器">
      <p className="notice">
        逻辑元素、属性和候选键按稳定标识保存。名称及Doris绑定可留空；保存不会发布，未完成项会阻止整图发布。
      </p>
      {projection.issues.length > 0 && (
        <details className="panel" open>
          <summary>逻辑模型待完成项 · {projection.issues.length}</summary>
          {projection.issues.map(
            (issue: { path: string; message: string }, i: number) => (
              <p key={i}>
                <button
                  disabled={disabled}
                  onClick={() => {
                    const parts = issue.path.split(".");
                    if (parts[1] === "vertices" || parts[1] === "edges")
                      setSelected({ kind: parts[1], id: parts[2] });
                  }}
                >
                  {issue.message} · {issue.path}
                </button>
              </p>
            ),
          )}
        </details>
      )}
      <div className="designer-columns">
        <aside className="panel model-list">
          <h3>逻辑点 / 边</h3>
          <fieldset disabled={disabled || mode === "json"}>
            <select
              aria-label="逻辑元素种类"
              value={kind}
              onChange={(e) => setKind(e.target.value as Group)}
            >
              <option value="vertices">顶点</option>
              <option value="edges">边</option>
            </select>
            <button
              onClick={() => {
                const id = randomId();
                update({
                  ...model,
                  [kind]: {
                    ...model[kind],
                    [id]: emptyLogicalElement(kind === "edges"),
                  },
                });
                setSelected({ kind, id });
              }}
            >
              添加未命名元素
            </button>
          </fieldset>
          {(["vertices", "edges"] as const).map((group) => (
            <div key={group}>
              <h4>
                {group === "vertices" ? "Vertex" : "Edge"} ·{" "}
                {Object.keys(model[group]).length}
              </h4>
              {Object.entries(model[group]).map(([id, e]) => (
                <button
                  key={id}
                  className={`model-item ${selected?.id === id ? "selected" : ""}`}
                  onClick={() => setSelected({ kind: group, id })}
                >
                  <span>
                    {e.details.displayName || e.details.name || "未命名"}
                  </span>
                  <code>{id.slice(0, 8)}</code>
                </button>
              ))}
            </div>
          ))}
        </aside>
        <section className="panel model-canvas">
          <GraphCanvas
            model
            disabled={disabled || mode === "json"}
            elements={elements}
            onPosition={(id, x, y) => position([{ id, x, y }])}
            onPositions={position}
          />
          <p className="subtle">
            实线为普通关系；虚线为继承说明或共享身份。继承说明不会自动改变查询身份。
          </p>
        </section>
        <section className="panel mapping-panel">
          <div className="tabs">
            <button
              disabled={disabled}
              onClick={() => {
                if (
                  mode !== "json" ||
                  jsonText === pretty(value) ||
                  window.confirm("放弃尚未应用的JSON编辑？")
                )
                  onMode("form");
              }}
            >
              逻辑模型表单
            </button>
            <button
              disabled={disabled}
              onClick={() => {
                onJsonText(pretty(value));
                onMode("json");
              }}
            >
              完整 JSON
            </button>
          </div>
          {mode === "json" ? (
            <>
              <p className="subtle">
                logical保存完整模型，schema/editor是投影。可仅保留baseVersion和logical让服务端生成投影；同时提供时必须一致。
              </p>
              <textarea
                aria-label="草稿 JSON"
                className="code full-json"
                value={jsonText}
                disabled={disabled}
                onChange={(e) => onJsonText(e.target.value)}
              />
              <button
                disabled={disabled}
                onClick={() => {
                  try {
                    const next = assertDraft(parse(jsonText)) as Draft;
                    if (!next.logical)
                      throw new Error(
                        "独立逻辑模型不能通过删除logical静默降级；请显式新建或恢复旧模型",
                      );
                    onChange(next);
                    onJsonText(pretty(next));
                    onMode("form");
                    onError("");
                  } catch (e) {
                    onError((e as Error).message);
                  }
                }}
              >
                应用 JSON
              </button>
            </>
          ) : current && selected ? (
            <fieldset disabled={disabled}>
              <p className="subtle">
                稳定元素标识 <code>{selected.id}</code>
              </p>
              <button
                className="danger"
                onClick={() => {
                  if (
                    window.confirm(
                      "删除当前逻辑元素？引用它的关系会保留并提示待修复，不自动重连。",
                    )
                  ) {
                    const values = { ...model[selected.kind] };
                    delete values[selected.id];
                    update({ ...model, [selected.kind]: values });
                    setSelected(null);
                  }
                }}
              >
                删除逻辑元素
              </button>
              <ElementForm
                key={selected.id}
                element={current}
                id={selected.id}
                edge={selected.kind === "edges"}
                vertices={model.vertices}
                onChange={element}
              />
            </fieldset>
          ) : (
            <p className="empty">
              添加或选择一个逻辑元素；无需先填写技术名称或物理映射
            </p>
          )}
        </section>
      </div>
    </section>
  );
}

function ElementForm({
  element: e,
  id,
  edge,
  vertices,
  onChange,
}: {
  element: LogicalElement;
  id: string;
  edge: boolean;
  vertices: Record<string, LogicalElement>;
  onChange: (value: LogicalElement) => void;
}) {
  const [tables, setTables] = useState<{ name: string; type: string }[]>([]),
    [columns, setColumns] = useState<{ name: string; type: string }[]>([]),
    [error, setError] = useState("");
  useEffect(() => {
    let active = true;
    setColumns([]);
    setError("");
    if (e.table)
      void api<{ name: string; type: string }[]>(
        `/workbench/api/catalog/tables/${encodeURIComponent(e.table)}/columns`,
      )
        .then((value) => {
          if (active) setColumns(value);
        })
        .catch((error) => {
          if (active) setError(error.message);
        });
    return () => {
      active = false;
    };
  }, [e.table]);
  const detail = (field: keyof LogicalElement["details"], value: string) =>
    onChange({ ...e, details: { ...e.details, [field]: value } });
  function reference(
    field: "from" | "to" | "identityParent" | "inherits",
    title: string,
  ) {
    const value = e[field] ?? "";
    return (
      <label>
        {title}
        <select
          aria-label={title}
          value={value}
          onChange={(event) =>
            onChange({ ...e, [field]: event.target.value || null })
          }
        >
          <option value="">尚未选择 / 无</option>
          {value && !vertices[value] && (
            <option value={value}>缺失引用 · {value}</option>
          )}
          {Object.entries(vertices)
            .filter(([key]) => edge || key !== id)
            .map(([key, v]) => (
              <option key={key} value={key}>
                {v.details.displayName || v.details.name || "未命名"} ·{" "}
                {key.slice(0, 8)}
              </option>
            ))}
        </select>
      </label>
    );
  }
  function key(
    field: "idColumns" | "sourceColumns" | "targetColumns",
    title: string,
  ) {
    return (
      <label>
        {title}
        <input
          aria-label={title}
          disabled={field === "idColumns" && !!e.selectedKey}
          list={`logical-columns-${id}`}
          value={(e[field] ?? []).join(",")}
          onChange={(event) =>
            onChange({
              ...e,
              [field]:
                event.target.value === ""
                  ? []
                  : event.target.value.split(",").map((value) => value.trim()),
            })
          }
        />
      </label>
    );
  }
  return (
    <>
      <label>
        技术名称
        <input
          aria-label="逻辑技术名称"
          value={e.details.name ?? ""}
          maxLength={128}
          onChange={(event) => detail("name", event.target.value)}
        />
      </label>
      <label>
        显示名称
        <input
          aria-label="逻辑显示名称"
          value={e.details.displayName ?? ""}
          maxLength={128}
          onChange={(event) => detail("displayName", event.target.value)}
        />
      </label>
      <label>
        说明
        <textarea
          aria-label="逻辑元素说明"
          value={e.details.description ?? ""}
          maxLength={4000}
          onChange={(event) => detail("description", event.target.value)}
        />
      </label>
      <label>
        颜色
        <input
          aria-label="逻辑元素颜色"
          type="color"
          value={e.details.color ?? "#126e65"}
          onChange={(event) => detail("color", event.target.value)}
        />
      </label>
      <label>
        Doris 表 / 视图
        <input
          aria-label="逻辑Doris表或视图"
          list={`logical-tables-${id}`}
          value={e.table ?? ""}
          onChange={(event) => onChange({ ...e, table: event.target.value })}
        />
      </label>
      <button
        onClick={() =>
          void api<{ name: string; type: string }[]>(
            `/workbench/api/catalog/tables?limit=100&search=${encodeURIComponent(e.table ?? "")}`,
          )
            .then((value) => {
              setTables(value);
              setError("");
            })
            .catch((error) => setError(error.message))
        }
      >
        浏览逻辑映射源表
      </button>
      <datalist id={`logical-tables-${id}`}>
        {tables.map((table) => (
          <option key={table.name} value={table.name}>
            {table.type}
          </option>
        ))}
      </datalist>
      <datalist id={`logical-columns-${id}`}>
        {columns.map((column) => (
          <option key={column.name} value={column.name}>
            {column.type}
          </option>
        ))}
      </datalist>
      {error && <p className="error">{error}</p>}
      {key("idColumns", "逻辑身份键列（按顺序逗号分隔）")}
      <h4>候选业务键</h4>
      <p className="subtle">
        声明用于选取图身份，不代表数据已通过唯一性诊断；未选择的候选键不会自动创建Doris约束。
      </p>
      <label>
        发布使用的候选键
        <select
          aria-label="所选候选业务键"
          value={e.selectedKey ?? ""}
          onChange={(event) =>
            onChange({ ...e, selectedKey: event.target.value || null })
          }
        >
          <option value="">使用直接指定的身份键列</option>
          {e.selectedKey && !e.candidateKeys[e.selectedKey] && (
            <option value={e.selectedKey}>缺失候选键</option>
          )}
          {Object.entries(e.candidateKeys).map(([key, k]) => (
            <option key={key} value={key}>
              {k.name || "未命名业务键"} · {key.slice(0, 8)}
            </option>
          ))}
        </select>
      </label>
      {Object.entries(e.candidateKeys).map(([key, k]) => (
        <section key={key} className="logical-property">
          <p className="subtle">候选键标识 {key}</p>
          <label>
            业务键名称
            <input
              aria-label={`候选键 ${key} 名称`}
              value={k.name ?? ""}
              onChange={(event) =>
                onChange({
                  ...e,
                  candidateKeys: {
                    ...e.candidateKeys,
                    [key]: { ...k, name: event.target.value },
                  },
                })
              }
            />
          </label>
          <label>
            候选键列
            <input
              aria-label={`候选键 ${key} 列`}
              value={(k.columns ?? []).join(",")}
              onChange={(event) =>
                onChange({
                  ...e,
                  candidateKeys: {
                    ...e.candidateKeys,
                    [key]: {
                      ...k,
                      columns:
                        event.target.value === ""
                          ? []
                          : event.target.value
                              .split(",")
                              .map((value) => value.trim()),
                    },
                  },
                })
              }
            />
          </label>
          <button
            onClick={() => {
              const keys = { ...e.candidateKeys };
              delete keys[key];
              onChange({ ...e, candidateKeys: keys });
            }}
          >
            移除此候选键
          </button>
        </section>
      ))}
      <button
        disabled={Object.keys(e.candidateKeys).length >= 16}
        onClick={() =>
          onChange({
            ...e,
            candidateKeys: {
              ...e.candidateKeys,
              [randomId()]: { name: "", columns: [] },
            },
          })
        }
      >
        添加候选业务键
      </button>
      {edge ? (
        <>
          {reference("from", "逻辑源顶点")}
          {key("sourceColumns", "逻辑源端点键列")}
          {reference("to", "逻辑目标顶点")}
          {key("targetColumns", "逻辑目标端点键列")}
          <label>
            业务期望基数
            <select
              aria-label="逻辑关系基数"
              value={e.cardinality ?? ""}
              onChange={(event) =>
                onChange({ ...e, cardinality: event.target.value || null })
              }
            >
              <option value="">未声明</option>
              {["one-to-one", "one-to-many", "many-to-one", "many-to-many"].map(
                (value) => (
                  <option key={value}>{value}</option>
                ),
              )}
            </select>
          </label>
        </>
      ) : (
        <>
          {reference("inherits", "逻辑继承说明父元素")}
          {reference("identityParent", "逻辑共享身份主元素")}
          <p className="subtle">
            继承仅为说明；只有显式共享身份才生成identityLabels，成员子集需单独质量检查。
          </p>
        </>
      )}
      <h4>属性与Doris列</h4>
      {Object.entries(e.properties).map(([pid, p]) => (
        <PropertyForm
          key={pid}
          id={pid}
          value={p}
          columns={columns}
          onChange={(property) =>
            onChange({ ...e, properties: { ...e.properties, [pid]: property } })
          }
          onRemove={() => {
            const properties = { ...e.properties };
            delete properties[pid];
            onChange({ ...e, properties });
          }}
        />
      ))}
      <button
        disabled={Object.keys(e.properties).length >= 128}
        onClick={() =>
          onChange({
            ...e,
            properties: {
              ...e.properties,
              [randomId()]: emptyLogicalProperty(),
            },
          })
        }
      >
        添加未命名属性
      </button>
      {columns.length > 0 && (
        <details>
          <summary>实际源列类型</summary>
          {columns.map((column) => (
            <p key={column.name}>
              {column.name} · {column.type}
            </p>
          ))}
        </details>
      )}
    </>
  );
}
function PropertyForm({
  id,
  value: p,
  columns,
  onChange,
  onRemove,
}: {
  id: string;
  value: LogicalProperty;
  columns: { name: string; type: string }[];
  onChange: (value: LogicalProperty) => void;
  onRemove: () => void;
}) {
  return (
    <section className="logical-property" aria-label={`逻辑属性 ${id}`}>
      <p className="subtle">属性稳定标识 {id}</p>
      <label>
        属性技术名称
        <input
          aria-label={`逻辑属性 ${id} 技术名称`}
          value={p.name ?? ""}
          onChange={(event) => onChange({ ...p, name: event.target.value })}
        />
      </label>
      <label>
        属性显示名称
        <input
          aria-label={`逻辑属性 ${id} 显示名称`}
          value={p.displayName ?? ""}
          onChange={(event) =>
            onChange({ ...p, displayName: event.target.value })
          }
        />
      </label>
      <label>
        源列
        <input
          aria-label={`逻辑属性 ${id} 源列`}
          value={p.column ?? ""}
          onChange={(event) => onChange({ ...p, column: event.target.value })}
        />
      </label>
      <p className="subtle">
        实际类型：
        {columns.find((column) => column.name === p.column)?.type ??
          "未绑定或尚未读取"}
      </p>
      <label>
        期望类型
        <select
          aria-label={`逻辑属性 ${id} 期望类型`}
          value={p.type ?? "unknown"}
          onChange={(event) =>
            onChange({
              ...p,
              type: event.target.value,
              enumValues:
                event.target.value === "enum" ? (p.enumValues ?? []) : null,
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
          ].map((type) => (
            <option key={type}>{type}</option>
          ))}
        </select>
      </label>
      <label>
        属性说明
        <textarea
          aria-label={`逻辑属性 ${id} 说明`}
          value={p.description ?? ""}
          onChange={(event) =>
            onChange({ ...p, description: event.target.value })
          }
        />
      </label>
      <label>
        单位
        <input
          aria-label={`逻辑属性 ${id} 单位`}
          value={p.unit ?? ""}
          onChange={(event) => onChange({ ...p, unit: event.target.value })}
        />
      </label>
      {p.type === "enum" && (
        <>
          <label>
            枚举成员（每行一个）
            <textarea
              aria-label={`逻辑属性 ${id} 枚举成员`}
              value={(p.enumValues ?? []).join("\n")}
              onChange={(event) =>
                onChange({
                  ...p,
                  enumValues:
                    event.target.value === ""
                      ? []
                      : event.target.value.split("\n"),
                })
              }
            />
          </label>
          <p className="subtle">
            枚举是模型声明，查询按真实数据返回；不据此过滤源数据或声称已验证全部取值。
          </p>
        </>
      )}
      <button onClick={onRemove}>移除此逻辑属性</button>
    </section>
  );
}
