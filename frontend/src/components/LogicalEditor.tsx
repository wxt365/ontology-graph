import { ElementForm } from "./LogicalElementForm";
import { useMemo, useState } from "react";
import type { ElementDefinition } from "cytoscape";
import { parse } from "lossless-json";
import { pretty } from "../model/client";
import { randomId } from "../model/ids.mjs";
import { assertDraft } from "../model/draft.mjs";
import {
  logicalDraft,
  logicalProjection,
  emptyLogicalElement,
} from "../model/logical.mjs";
import type {
  Draft,
  LogicalElement,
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
