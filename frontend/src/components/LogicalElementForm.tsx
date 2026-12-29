import { useEffect, useRef, useState } from "react";
import { SourcePicker } from "./SourcePicker";
import { locationQuery } from "../model/source-location.mjs";
import { api } from "../model/client";
import { randomId } from "../model/ids.mjs";
import { emptyLogicalProperty } from "../model/logical.mjs";
import type { LogicalElement } from "../model/types";
import { PropertyForm } from "./LogicalPropertyForm";

export function ElementForm({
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
  const scope = locationQuery(e);
  const listing = useRef<AbortController | null>(null);
  useEffect(() => {
    setTables([]);
    return () => listing.current?.abort();
  }, [scope]);
  const [tables, setTables] = useState<{ name: string; type: string }[]>([]),
    [columns, setColumns] = useState<{ name: string; type: string }[]>([]),
    [error, setError] = useState("");
  useEffect(() => {
    const controller = new AbortController();
    setColumns([]);
    setError("");
    if (e.table)
      void api<{ name: string; type: string }[]>(
        `/workbench/api/catalog/tables/${encodeURIComponent(e.table)}/columns` +
          (scope ? "?" + scope : ""),
        undefined,
        "GET",
        { signal: controller.signal },
      )
        .then((value) => {
          if (!controller.signal.aborted) setColumns(value);
        })
        .catch((error) => {
          if (!controller.signal.aborted) setError(error.message);
        });
    return () => {
      controller.abort();
    };
  }, [e.table, scope]);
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
      <SourcePicker
        value={e}
        onChange={(location) => {
          if (!e.database && !e.table) {
            onChange({ ...e, ...location });
            return;
          }
          if (
            e.table &&
            !window.confirm("切换数据库会清空当前表、键列和属性绑定，继续？")
          )
            return;
          onChange({
            ...e,
            ...location,
            table: "",
            idColumns: [],
            candidateKeys: {},
            selectedKey: null,
            sourceColumns: edge ? [] : null,
            targetColumns: edge ? [] : null,
            properties: Object.fromEntries(
              Object.entries(e.properties).map(([key, property]) => [
                key,
                { ...property, column: "" },
              ]),
            ),
          });
        }}
      />
      <label>
        Doris 表 / 视图
        <input
          aria-label="逻辑Doris表或视图"
          disabled={!scope}
          list={`logical-tables-${id}`}
          value={e.table ?? ""}
          onChange={(event) => onChange({ ...e, table: event.target.value })}
        />
      </label>
      <label>
        画布显示属性
        <select
          aria-label="逻辑画布显示属性"
          value={e.details.displayProperty ?? ""}
          onChange={(event) => detail("displayProperty", event.target.value)}
        >
          <option value="">自动（优先 name）</option>
          {Object.values(e.properties).map((property) =>
            property.name ? (
              <option key={property.name} value={property.name}>
                {property.displayName || property.name}
                {property.name === "name" ? "（推荐）" : ""}
              </option>
            ) : null,
          )}
        </select>
        <span className="subtle">
          留空时自动使用 name，找不到可用值再回退到标签和身份。
        </span>
      </label>
      <button
        disabled={!scope}
        onClick={() => {
          listing.current?.abort();
          const request = new AbortController();
          listing.current = request;
          void api<{ name: string; type: string }[]>(
            `/workbench/api/catalog/tables?limit=100&search=${encodeURIComponent(e.table ?? "")}` +
              (scope ? "&" + scope : ""),
            undefined,
            "GET",
            { signal: request.signal },
          )
            .then((value) => {
              if (request.signal.aborted) return;
              setTables(value);
              setError("");
            })
            .catch((error) => {
              if (!request.signal.aborted) setError(error.message);
            });
        }}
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
