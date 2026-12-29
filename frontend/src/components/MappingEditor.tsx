import { useEffect, useRef, useState } from "react";
import { SourcePicker } from "./SourcePicker";
import { locationQuery } from "../model/source-location.mjs";
import { api } from "../model/client";
import type { Mapping } from "../model/types";

export const validName = (name: string) =>
  /^[A-Za-z_][A-Za-z_0-9]{0,127}$/.test(name);

export function MappingEditor({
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
  const scope = locationQuery(mapping);
  const listing = useRef<AbortController | null>(null);
  useEffect(() => {
    setTables([]);
    return () => listing.current?.abort();
  }, [scope]);
  const [tables, setTables] = useState<{ name: string; type: string }[]>([]),
    [columns, setColumns] = useState<{ name: string; type: string }[]>([]),
    [error, setError] = useState(""),
    [name, setName] = useState("");
  const table = mapping.table ?? "";
  useEffect(() => {
    const controller = new AbortController();
    setError("");
    setColumns([]);
    if (table)
      api<{ name: string; type: string }[]>(
        `/workbench/api/catalog/tables/${encodeURIComponent(table)}/columns` +
          (scope ? "?" + scope : ""),
        undefined,
        "GET",
        { signal: controller.signal },
      )
        .then((v) => {
          if (!controller.signal.aborted) setColumns(v);
        })
        .catch((e) => {
          if (!controller.signal.aborted) setError(e.message);
        });
    return () => {
      controller.abort();
    };
  }, [table, scope]);
  async function browse() {
    listing.current?.abort();
    const request = new AbortController();
    listing.current = request;
    try {
      const values = await api<{ name: string; type: string }[]>(
        `/workbench/api/catalog/tables?limit=100&search=${encodeURIComponent(table)}` +
          (scope ? "&" + scope : ""),
        undefined,
        "GET",
        { signal: request.signal },
      );
      if (request.signal.aborted) return;
      setTables(values);
      setError("");
    } catch (e) {
      if (!request.signal.aborted) setError((e as Error).message);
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
      <SourcePicker
        value={mapping}
        onChange={(location) => {
          if (!mapping.database && !mapping.table) {
            onChange({ ...mapping, ...location });
            return;
          }
          if (
            table &&
            !window.confirm("切换数据库会清空当前表、键列和属性绑定，继续？")
          )
            return;
          onChange({
            ...location,
            table: "",
            id: "",
            from: mapping.from,
            to: mapping.to,
            properties: Object.fromEntries(
              Object.keys(mapping.properties).map((key) => [key, ""]),
            ),
          });
        }}
      />
      <label>
        Doris 表 / 视图
        <div className="inline">
          <input
            aria-label="Doris 表或视图"
          disabled={!scope}
            list="catalog-tables"
            value={table}
            onChange={(e) => onChange({ ...mapping, table: e.target.value })}
          />
          <button disabled={!scope} onClick={() => void browse()}>查找</button>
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
